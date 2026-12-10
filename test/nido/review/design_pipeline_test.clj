;; test/nido/review/design_pipeline_test.clj
(ns nido.review.design-pipeline-test
  "The decision round driven as a loop. Its terminal state is an ESCALATION, not
   a convergence — everything derivable is derived so that what reaches a human
   is only the judgement that cannot be. Both agents are seams."
  (:require
   [nido.test.launches :as launches]
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [malli.core :as m]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.design.check :as design-check]
   [nido.review.loop :as rloop]
   [nido.review.posing :as posing]
   [nido.review.record :as record]
   [nido.review.settled :as settled]
   [nido.review.stages :as stages]
   [nido.review.tree :as tree]))

(defn- with-tmp-nido-root
  "Every stage here writes where the real stage writes — run dirs, answer files
   — so without this the suite scatters run directories through the user's live
   ~/.nido/runs/. Redirecting the root is the fix rather than stubbing the calls
   that bite, because the hazard is structural: the next side effect a stage
   grows would land there too."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- with-no-reviewer
  "No test here launches a reviewer: a round a test does not answer itself answers nothing — so a
   stop's reconciling read yields no set — and a stop's posing judge keeps the words it is shown
   (`posing/posing`). A test that answers rounds itself rebinds `record/run-round!` inside."
  [f]
  (with-redefs [record/run-round! (posing/posing (fn [_] {:outcome :no-output :detail "no reviewer in tests"}))]
    (f)))

(use-fixtures :each with-tmp-nido-root with-no-reviewer)

(def ^:private a-design
  {:format :design
   :summary "rounding moves to one point"
   :shape "one rounding boundary"
   :standing {:relation :challenges :note "n"}
   :baseline {:seq 1 :relation :revisit :breaks ["p"] :note "n"}
   :intent {:seq 0}
   :invariants ["one rounding boundary"]
   :effort :L})

(defn- check [c status] {:check c :status status :note (str (name c) " note")})

;; ── The premise the round stands on ─────────────────────────────────────────
;;
;; Three of the four derivations are made AGAINST the baseline, so a baseline nobody
;; verified makes them worthless in a way the round cannot see from inside: its
;; only honest exit is :resurvey. The first workstream to run this loop took that
;; exit seven times out of seven and never reached a decision, paying for a full
;; derivation each time to rediscover something already legible in the ledger.


;; The join itself now lives in `standing`, which asks two questions where this
;; asked one — verified, and not retracted since — and is tested there against a
;; real ledger. What is left here is the adaptation: the gate asks, and reports
;; what it is told in the shape a round's outcome takes.

(defn- gate-says [st]
  (with-redefs [standing/of-design (constantly st)]
    (record/unverified-premise :nido "ws-1" a-design)))

(deftest an-undecidable-premise-becomes-the-round-s-outcome
  (let [out (gate-says {:decidable? false
                        :blocked {:reason :premise-unverified :seq 1
                                  :detail "the design cites the baseline at entry 1, and no round has found that baseline sufficient"}})]
    (is (= :premise-unverified (:outcome out)))
    (is (str/includes? (:detail out) "entry 1")
        "which baseline went unverified is the whole of what the reader has to act on")))

(deftest a-retracted-premise-keeps-its-own-name
  ;; Not collapsed to :premise-unverified. A baseline nobody checked and a baseline
  ;; somebody found false want different things from a reader, and the remedy
  ;; line is chosen by this keyword.
  (let [out (gate-says {:decidable? false
                        :blocked {:reason :premise-retracted :seq 9
                                  :detail "the baseline at entry 1 was retracted by entry 9"}})]
    (is (= :premise-retracted (:outcome out)))
    (is (str/includes? (:detail out) "entry 9"))))

(deftest a-decidable-premise-does-not-gate
  (is (nil? (gate-says {:decidable? true})))
  (is (nil? (gate-says {:decidable? true :approved-by nil}))
      "an uncleared design is decidable — its clearance comes from this round, and a
       gate that wanted it first would make the round unreachable"))

(deftest a-design-citing-no-baseline-is-not-gated
  (with-redefs [standing/of-design (fn [& _] (throw (ex-info "must not be asked" {})))]
    (is (nil? (record/unverified-premise :nido "ws-1" (dissoc a-design :baseline)))
        "there is no premise to verify, and the prompt says so")))

(deftest the-gate-is-read-before-a-judge-is-spent
  (let [launched (atom 0)
        run (fn [entries]
              (reset! launched 0)
              (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                            ws/latest-entry (fn [_ _ k] (when (= :design k) a-design))
                            standing/of-design (constantly {:decidable? (boolean (seq entries))
                                                            :blocked {:reason :premise-unverified
                                                                      :detail "stub"}})
                            stages/read-stance (constantly nil)
                            record/discover-intent (constantly nil)
                            record/run-round! (fn [_] (swap! launched inc)
                                                {:outcome :no-output :detail "stub"})]
                (record/design-decision! {:cwd "/w" :run-id "r1" :label "l"})))]
    (is (= :premise-unverified (:outcome (run []))))
    (is (zero? @launched)
        "the answer is in nido's own ledger; paying an agent to rediscover it is the defect")
    ;; The control, and it is what makes the assertion above mean anything: with
    ;; the baseline verified the same call DOES reach the judge, so a zero count is
    ;; the gate refusing rather than the seam failing to bite.
    (is (= :no-output (:outcome (run [{:format :baseline-review
                                       :verdict :sufficient :baseline-seq 1}]))))
    (is (= 1 @launched))))

(def ^:private a-model-design
  (-> a-design
      (dissoc :invariants)
      (assoc :model {:elements [{:id "canvas.order/aggregate" :sort :module}]
                     :claims   [{:id "rounded-once" :about ["canvas.order/aggregate"]
                                 :statement "a total is rounded exactly once"
                                 :falsified-by "a total rounded twice"
                                 :evidence {:by :round}}]})))

(deftest a-design-claim-about-nothing-declared-spends-no-judge
  (let [launched (atom 0)
        seen     (atom nil)
        run (fn [rows]
              (reset! launched 0)
              (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                            ws/latest-entry (fn [_ _ k] (when (= :design k) a-model-design))
                            standing/of-design (constantly {:decidable? true})
                            stages/read-stance (constantly nil)
                            stages/cited-baseline (constantly nil)
                            record/discover-intent (constantly nil)
                            design-check/elements (fn [_ worktree]
                                                    (reset! seen worktree)
                                                    {:status :listed :elements rows})
                            record/run-round! (fn [_] (swap! launched inc)
                                                {:outcome :no-output :detail "stub"})]
                (record/design-decision! {:cwd "/w" :code-cwd "/tree" :run-id "r1" :label "l"})))]
    (let [out (run [])]
      (is (= :subjects-undeclared (:outcome out)))
      (is (str/includes? (:detail out) "canvas.order/aggregate"))
      (is (= "/tree" @seen) "resolved at the tree carrying the design's own declaration")
      (is (zero? @launched)))
    (is (= :no-output (:outcome (run [{:id "canvas.order/aggregate"
                                       :sort :fukan.common.vocab.code.module/Module}]))))
    (is (= 1 @launched) "the control: every subject declared, and the judge is reached")))

(deftest a-baseline-claim-the-design-breaks-is-not-owed-a-subject
  ;; A revisit deletes code its baseline's claims were about. Those claims are the ones it names in
  ;; :breaks, so holding the design to their subjects would stop every round on exactly the change
  ;; it declared.
  (let [launched (atom 0)
        baseline {:format :baseline :seq 1
                  :model {:elements [{:id "canvas.order/legacy" :sort :module}]
                          :claims   [{:id "legacy-rounds" :about ["canvas.order/legacy"]
                                      :statement "the legacy path rounds"
                                      :falsified-by "it does not" :evidence {:by :round}}]}}
        run (fn [breaks]
              (reset! launched 0)
              (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                            ws/latest-entry (fn [_ _ k]
                                              (when (= :design k)
                                                (assoc-in a-model-design [:baseline :breaks] breaks)))
                            standing/of-design (constantly {:decidable? true})
                            stages/read-stance (constantly nil)
                            stages/cited-baseline (constantly baseline)
                            record/discover-intent (constantly nil)
                            design-check/elements (fn [_ _]
                                                    {:status :listed
                                                     :elements [{:id "canvas.order/aggregate"
                                                                 :sort :fukan.common.vocab.code.module/Module}]})
                            record/run-round! (fn [_] (swap! launched inc)
                                                {:outcome :no-output :detail "stub"})]
                (record/design-decision! {:cwd "/w" :code-cwd "/tree" :run-id "r1" :label "l"})))]
    (let [out (run ["p"])]
      (is (= :subjects-undeclared (:outcome out)) "the control: a kept baseline claim is still owed")
      (is (str/includes? (:detail out) "canvas.order/legacy")))
    (is (= :no-output (:outcome (run ["p" "legacy-rounds"]))))
    (is (= 1 @launched))))

(deftest a-design-declaring-it-moves-nothing-still-reaches-the-round
  ;; The declarations never decide whether the round runs — and only a
  ;; proceeding round writes the clearance such a design needs. Skipping the round left exactly those designs
  ;; with nothing that could ever clear them.
  (let [launched (atom 0)
        modest   (assoc a-design :standing {:relation :conforms}
                        :baseline {:seq 1 :relation :within} :effort :S)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ k] (when (= :design k) modest))
                  standing/of-design (constantly {:decidable? true})
                  stages/cited-baseline (fn [_ _] nil)
                  stages/read-stance (constantly nil)
                  record/discover-intent (constantly nil)
                  record/run-round! (fn [_] (swap! launched inc)
                                      {:outcome :no-output :detail "stub"})]
      (is (= :no-output (:outcome (record/design-decision!
                                   {:cwd "/w" :run-id "r1" :label "l"}))))
      (is (= 1 @launched)))))

(deftest a-round-holds-a-reversal-on-an-unmoved-record-to-the-last-ruling
  ;; Seen live: rulings re-derived cold each round flipped on text no amendment touched, and each
  ;; flip was enforced against :breaks as an amend round the next flip undid.
  (let [calls    (atom [])
        baseline {:format :baseline :seq 1
                  :load-bearing [{:id "p" :property "one rounding boundary"}]
                  :modules [{:id "m-rounding" :module "rounding" :hides "h" :interface "i"}]}
        design   (assoc a-design :seq 5)
        last     {:format :design-decision :seq 6 :design-seq 5 :recommend :proceed
                  :relation-rulings [{:id "p" :ruling :breaks :reason "moves"}
                                     {:id "m-rounding" :ruling :stands :reason "kept"}]}
        answer   {:recommend "proceed" :reason "r" :asks "worth it?"
                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                  :findings [] :confirmed [] :unchecked []
                  :relation_rulings [{:id "p" :ruling "breaks" :reason "moves" :cause ""}
                                     {:id "m-rounding" :ruling "breaks" :reason "its interface moves"
                                      :cause ""}]}
        out      (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                               ws/latest-entry (fn [_ _ k] (case k :design design :design-decision last nil))
                               ws/entry-at-seq (fn [_ _ n] (when (= 5 n) design))
                               standing/of-design (constantly {:decidable? true})
                               stages/cited-baseline (fn [_ _] baseline)
                               stages/read-stance (constantly nil)
                               record/discover-intent (constantly nil)
                               record/run-round! (fn [opts]
                                                   (swap! calls conj opts)
                                                   {:ok (json/generate-string answer)})]
                   (record/design-decision! {:cwd "/w" :run-id "r1" :label "l"}))]
    (is (str/includes? (:prompt (first @calls)) "[m-rounding] stands — (unmoved) kept")
        "the judge was shown the ruling it reversed")
    (is (= [{:id "m-rounding" :ruling :breaks :reason "its interface moves"}] (:relation-reversals out)))
    (is (= :stands (:ruling (second (:relation-rulings out)))))
    (is (= :proceed (:recommend out)) "the judge's variance did not become an amend round")
    (is (= 1 (count @calls)) "the held check now agrees with the rulings, so nothing is re-asked")
    (is (report/validate-event :design-decision out) "and the ledger takes the decision")))

(defn- decision
  "A design decision recommending `recommend`. Only an :ask holds a question: a non-blank :asks on
   any other recommendation is a question left open, which stops the run."
  [recommend & {:keys [checks findings]}]
  (cond-> {:format :design-decision :design-seq 4 :recommend recommend
           :reason "r"
           :checks (or checks [(check :relation-honest :broken)])}
    (= :ask recommend) (assoc :asks "is this worth doing now?")
    findings (assoc :findings findings)))

(defn- ctx [& {:as over}]
  (merge {:config {:cwd "/w" :run-id "r1"} :iter 1 :control :continue} over))

(defn- run [stage c] ((:run stage) c))

(defn- clearing
  "`f` called with every design read as cleared on the ledger, as a proceeding decision's append
   clears it when the ledger is real (`record/append!`)."
  [f]
  (with-redefs-fn {#'record/cleared? (constantly true)} f))

;; ── What identifies a design finding ────────────────────────────────────────

(deftest a-design-finding-is-the-check-not-the-prose
  ;; The prose quotes the record, and every amendment rewrites the record. The
  ;; check vocabulary is four closed values no amendment can move.
  (is (= (record/design-finding-base-key (check :relation-honest :broken))
         (record/design-finding-base-key
          (assoc (check :relation-honest :broken) :note "completely different words"))))
  (is (not= (record/design-finding-base-key (check :relation-honest :broken))
            (record/design-finding-base-key (check :goal-served :broken)))))

(deftest a-design-finding-against-a-claim-is-told-apart-by-the-claims-id
  (let [against #(assoc (check :goal-served :broken) :claim-ids %)]
    (testing "one check broken against another claim is another finding, not a stall"
      (is (not= (record/design-finding-base-key (against ["merge-combines-by-id"]))
                (record/design-finding-base-key (against ["fork-writes-nothing-on-parent"])))))
    (testing "the same claims in another order, or named twice, are the same finding"
      (is (= (record/design-finding-base-key (against ["a" "b"]))
             (record/design-finding-base-key (against ["b" "a" "a"]))))))
  (testing "the judge stage hands a broken check only the claim ids of the findings naming it"
    (with-redefs [record/design-decision! (fn [_] (decision :amend
                                                            :findings [{:cites ["c"] :claim "x" :check :relation-honest
                                                                        :claim-id "merge-combines-by-id"}
                                                                       {:cites ["d"] :claim "y" :check :goal-served
                                                                        :claim-id "fork-writes-nothing-on-parent"}]))
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= [["merge-combines-by-id"]]
               (mapv :claim-ids (filter :check (:findings out))))
            "a claim found against another check moves this finding's identity not at all")))))

(deftest a-finding-that-breaks-no-check-is-told-apart-by-its-claim
  ;; :amend is "a derivable defect in the record itself" and :resurvey is "the premise is
  ;; wrong" — neither has a check a finding could name — so the claim is the only handle
  ;; such a finding has, and without one it could be neither disputed nor called stalled.
  (let [about #(hash-map :claim-ids %)]
    (is (not= (record/design-finding-base-key (about ["consistency-reported"]))
              (record/design-finding-base-key (about ["reconnect-invisible"]))))
    (is (not= (record/design-finding-base-key (about ["consistency-reported"]))
              (record/design-finding-base-key
               (assoc (check :goal-served :broken) :claim-ids ["consistency-reported"])))
        "the same claim under a broken check is a different finding: one names a derivation"))
  (testing "the judge stage keys a check-less finding on the claim it is about"
    (with-redefs [record/design-decision!
                  (fn [_] (decision :amend
                                    :checks [(check :goal-served :held)]
                                    :findings [{:cites ["c"] :claim "z" :claim-id "consistency-reported"}]))
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= [[:check nil :claims ["consistency-reported"]]]
               (mapv record/design-finding-base-key (:findings out))))))))

(deftest a-finding-about-no-claim-is-told-apart-by-the-code-it-cites
  ;; A goal the record does not serve names no claim, so on the check alone every such finding
  ;; shared one handle: unrelated goal gaps pooled their disputes and their give-up count, and two
  ;; rounds holding different ones read as a stall.
  (let [gap #(assoc (check :goal-served :broken) :evidence %)]
    (is (not= (record/design-finding-base-key (gap ["src/queue.clj:40"]))
              (record/design-finding-base-key (gap ["src/view.clj:12"]))))
    (is (= (record/design-finding-base-key (gap ["b:2" "a:1"]))
           (record/design-finding-base-key (gap ["a:1" "b:2" "a:1"]))))
    (is (= (record/design-finding-base-key (assoc (gap ["src/queue.clj:40"]) :claim-ids ["c"]))
           (record/design-finding-base-key (assoc (gap ["src/view.clj:12"]) :claim-ids ["c"])))
        "a claim is still the whole identity of a finding that names one"))
  (testing "the judge stage hands each claimless filing under a broken check its own line, told by its evidence"
    (with-redefs [record/design-decision!
                  (fn [_] (decision :amend :checks [(check :goal-served :broken)]
                                    :findings [{:cites ["c"] :claim "x" :check :goal-served
                                                :evidence ["src/queue.clj:40"]}
                                               {:cites ["d"] :claim "y" :check :goal-served
                                                :evidence ["src/view.clj:12"]}]))
                  record/append! (fn [_ _] nil)]
      (is (= [[:check :goal-served :claims [] :evidence ["src/queue.clj:40"]]
              [:check :goal-served :claims [] :evidence ["src/view.clj:12"]]]
             (mapv record/design-finding-base-key (:findings (run record/design-judge-stage (ctx)))))))))

(deftest a-design-claim-refuted-again-elsewhere-after-an-amend-is-movement
  (let [against (fn [ev] (assoc (check :goal-served :broken) :claim-ids ["one-rendering"] :evidence ev))
        prior   [{:iter 1 :amended? true :findings [(against ["standing.clj:425"])]}]]
    (is (true? (record/design-round-changed? {:iter 2 :findings [(against ["pipeline.clj:544"])]} prior)))
    (is (false? (record/design-round-changed? {:iter 2 :findings [(against ["standing.clj:425"])]} prior)))))

;; ── The judge stage ─────────────────────────────────────────────────────────

;; ── A claim's declaration ───────────────────────────────────────────────────

(def ^:private a-claimed-design
  (assoc a-design
         :seq 4
         :model {:elements [{:id "canvas.order/aggregate" :sort :module}]
                 :claims   [{:id "one-summing-path" :about ["canvas.order/aggregate"]
                             :statement "the aggregate is the only summing path"
                             :falsified-by "a caller that sums lines itself"
                             :evidence {:by :round}}
                            {:id "sums-once" :about ["canvas.order/aggregate"]
                             :statement "each line is summed once; never twice"
                             :falsified-by "a line visited twice"
                             :evidence {:by :round}}]}))

(defn- claim-row [id doc]
  {:name id :id (str "canvas.claims/" id) :sort :canvas.vocab.claim/Claim :doc doc
   :refs {:reads ["canvas.order/aggregate"]}})

(deftest a-claim-declared-with-another-statement-is-found-before-a-judge-reads-it
  ;; Seen live: two claims' canvas/ docstrings had drifted from the record before the run began,
  ;; no amendment touched either, and the drift was found only at the eighth reading — the one
  ;; that happened to open the declaration. The landing would have refused it all along.
  (let [listed {:status :listed
                :elements [(claim-row "one-summing-path" "the aggregate is the only\n   summing path")
                           (claim-row "sums-once" "each line is summed once")]}]
    (is (= ["sums-once"] (mapv :claim-id (record/drifted-statements a-claimed-design listed)))
        "a docstring stating less than the record is drift; one that only wraps differently is not,
         since the landing compares the two with whitespace squashed")
    (is (str/includes? (:claim (first (record/drifted-statements a-claimed-design listed)))
                       "\"each line is summed once\"")
        "the amender is shown what canvas/ declares, so it can tell which of the two is wrong")
    (is (= [] (record/drifted-statements a-claimed-design
                                         {:status :listed :elements [(claim-row "sums-once"
                                                                                "each line is summed once; never twice")]}))
        "a claim the declaration does not hold yet is the landing's to refuse, not a round's drift")
    (is (= [] (record/drifted-statements a-claimed-design {:status :unmodelled}))
        "a project declaring no design has no docstring to drift from")
    (testing "a round the judge would proceed on goes to the amender while a statement has drifted"
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    ws/latest-entry (fn [_ _ k] (when (= :design k) a-claimed-design))
                    ws/entries-of (constantly [])
                    record/reading-for (fn [_ _ _] {:listing listed :reading {}})
                    record/design-decision! (fn [_] (decision :proceed :checks [(check :goal-served :held)]))
                    record/append! (fn [_ _] nil)]
        (let [out (run record/design-judge-stage (ctx))]
          (is (not= :proceed (:status out))
              "a proceed over a record its declaration contradicts would end the run on a landing
               that refuses")
          (is (= [["sums-once"]] (mapv :claim-ids (:findings out)))
              "handed in the round that could first repair it, under the claim it is about"))))))

(deftest a-drifted-statement-after-a-refutation-of-its-claim-is-not-that-refutation-repeating
  ;; Seen live: the round after an amend's only finding was the drift template, keyed on the bare
  ;; claim id the last refutation of that claim had used; citing nothing, it could not read as
  ;; moved, and the run ended :no-progress before the amender had its one round of repair.
  (let [listed  {:status :listed :elements [(claim-row "sums-once" "each line is summed once")]}
        drift   (assoc (first (record/drifted-statements a-claimed-design listed)) :claim-ids ["sums-once"])
        refuted {:claim-id "sums-once" :claim-ids ["sums-once"] :claim "summed twice" :cites ["src/a.clj:9"]}]
    (is (not= (record/design-finding-base-key refuted) (record/design-finding-base-key drift)))
    (is (true? (record/design-round-changed?
                {:iter 2 :findings [drift]} [{:iter 1 :amended? true :findings [refuted]}])))
    (is (false? (record/design-round-changed?
                 {:iter 2 :findings [drift]} [{:iter 1 :amended? true :findings [drift]}]))
        "the same drift surviving an amend is still a stall")))

(deftest a-proceed-clears-the-design-and-asks-nobody
  ;; A proceed's asks stops nobody: the design it clears goes on to be built.
  (with-redefs [record/design-decision! (fn [_] (decision :proceed))
                record/append! (fn [_ _] nil)]
    (let [out (clearing #(run record/design-judge-stage (ctx)))]
      (is (= :cleared (:status out)))
      (is (= :advance (:control out))))
    (let [out (run record/design-judge-stage (ctx))]
      (is (= :clearance-contended (:status out)) "a clearance not on the ledger is still a write owed")
      (is (not= :escalate (:control out))))))

(deftest a-proceed-over-unruled-claims-goes-to-the-next-round
  ;; A proceed reached the person with claims the judge was handed and never ruled on. It does not
  ;; proceed: the next round's judge rules them, and `stalled?` ends a run that keeps leaving them.
  (let [appended (atom [])]
    (with-redefs [record/design-decision! (fn [_] (assoc (decision :proceed :checks [(check :relation-honest :held)])
                                                        :unruled ["lines-exact"]))
                  record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
      (let [first (run record/design-judge-stage (ctx))]
        (is (= :next-round (:control first)))
        (is (nil? (:status first)))
        (is (= 1 (count @appended)) "the round is on the ledger all the same")
        (let [second (run record/design-judge-stage (ctx :carry (:carry first)))]
          (is (nil? (:status second)) "nothing is re-asked within a round, nor ended on a count")
          (is (= :next-round (:control second))))))))

(deftest a-judged-round-names-the-entry-its-decision-became
  ;; The seq is read off the append that wrote it and nowhere else: the newest entry once the lock
  ;; is released may be another writer's.
  (with-redefs [record/design-decision! (fn [_] (decision :amend
                                                          :findings [{:cites ["c"] :claim "x"
                                                                      :check :relation-honest}]))
                record/append! (fn [_ _] {:seq 17})]
    (is (= 17 (:appended-seq (run record/design-judge-stage (ctx))))))
  (with-redefs [record/design-decision! (fn [_] (decision :amend
                                                          :findings [{:cites ["c"] :claim "x"
                                                                      :check :relation-honest}]))
                record/append! (fn [_ _] nil)]
    (is (not (contains? (run record/design-judge-stage (ctx)) :appended-seq))
        "a round whose append was lost names no entry rather than a wrong one")))

(deftest a-clearance-the-ledger-kept-refusing-is-not-an-ask
  ;; Contention is not a question for a person. Escalating would park a design
  ;; its round proceeded on, on interference alone.
  (with-redefs [record/design-decision! (fn [_] (decision :proceed))
                record/append! (fn [_ _] {:contended true})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= :clearance-contended (:status out)))
      (is (not= :escalate (:control out))))))

(deftest a-clearance-still-owed-is-never-a-person-s-gate
  ;; Contention is one way a clearance goes unwritten; a write that threw inside
  ;; `append!` is another, and it answers nil. Both are a write the clearance
  ;; stage makes, and a design that no longer stands goes where standing says —
  ;; neither parks as the round's ask, whatever the design declares.
  (let [modest   (assoc a-design :standing {:relation :conforms}
                        :baseline {:seq 1 :relation :within})
        run-with (fn [design st]
                   (with-redefs [record/design-decision! (fn [_] (decision :proceed))
                                 record/append! (fn [_ _] nil)
                                 stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                 ws/entries-of (constantly [])
                                 ws/entry-at-seq (constantly design)
                                 standing/of-design (constantly st)]
                     (run record/design-judge-stage (ctx))))]
    (testing "still standing: the clearance stage takes it"
      (let [out (run-with modest {:decidable? true})]
        (is (= :clearance-contended (:status out)))
        (is (not= :escalate (:control out)))))
    (testing "no longer standing: standing's own reason"
      (let [out (run-with modest {:decidable? false
                                  :blocked {:reason :premise-retracted :detail "d"}})]
        (is (= :premise-retracted (:status out)))
        (is (not= :escalate (:control out)))))
    (testing "and a design challenging the stance and revisiting the baseline the same"
      (let [out (run-with a-design {:decidable? true})]
        (is (= :clearance-contended (:status out)))
        (is (not= :escalate (:control out)))))))

(defn- clearance-ledger
  "A real workstream on disk, built up to a design with the given `standing`,
   plus a thunk appending `decision` (default: a clean :proceed) over it.

   Every entry goes through `ws/append-entry!`, so the append boundary's own
   checks run here as they run in production — which is the whole reason to pay
   for a ledger rather than stub `record/append!`. The boundary is a reader of
   the clearance answer, and a stub is how one that disagreed with
   `report/proceeds?` sat behind a green suite."
  ([standing] (clearance-ledger standing nil))
  ([standing decision]
   (let [id   (:id (ws/create! :brian {:external-refs []}))
         add! (fn [kind record]
                (if (= :design-decision kind) (ws/append-decision! :brian id (pr-str record)) (ws/append-entry! :brian id {:kind kind} (pr-str record)))
                (count (:entries (ws/read-ws :brian id))))
         _    (add! :intent {:format :intent :goal "g" :done-when ["d"]})
         b    (add! :baseline
                    {:format :baseline :strata [] :intent {:seq 1}
                     :area "a" :bounded-by "b" :shape "s"
                     :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
                             :claims [{:id "c1" :about ["m"] :statement "p" :falsified-by "f"
                                       :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
                     :read ["src/a.clj"]})
         _    (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "holds"})
         d    (add! :design {:format :design :strata [] :summary "s" :shape "sh"
                             :model {:elements [{:id "m" :sort :module}]
                                     :claims [{:id "one-path" :about ["m"] :statement "one path"
                                               :falsified-by "a second path"
                                               :evidence {:by :round}}]}
                             :standing standing
                             :baseline {:seq b :relation :within}
                             :intent {:seq 1} :effort :S})]
     [id #(add! :design-decision
                (assoc (or decision
                           {:recommend :proceed
                            :checks [{:check :relation-honest :status :held :note "n"}]})
                       :format :design-decision :design-seq d
                       :reason "r" :asks "worth it?"
                       :premise-rulings (get decision :premise-rulings
                                             [{:id "c1" :ruling :confirmed :reason "read it"}])
                       :premise-baseline b))])))

(defn- clearances [id] (count (ws/entries-of :brian id :design-cleared)))

(deftest the-clearance-stage-writes-the-clearance-and-runs-no-round
  ;; The round that ended :clearance-contended already appended its decision, so
  ;; what is left is one write, made as often as it takes. Nothing here may
  ;; re-run the round, or clear a design that no proceeding decision names.
  (with-redefs [record/run-round! (fn [_] (throw (ex-info "no round may run" {})))]
    (testing "a design conforming to the stance"
      (let [[id decide!] (clearance-ledger {:relation :conforms})]
        (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian id])]
          (is (= :nothing-to-clear (record/clear! "/w")) "no decision, nothing to clear")
          (decide!)
          (is (= :cleared (record/clear! "/w")))
          (is (= 1 (clearances id)))
          (is (= :cleared (record/clear! "/w")) "asked again, it answers")
          (is (= 1 (clearances id)) "without writing a second clearance"))))
    (testing "a design challenging the stance is cleared the same"
      (let [[id decide!] (clearance-ledger {:relation :challenges :note "n"})]
        (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian id])]
          (decide!)
          (is (= :cleared (record/clear! "/w")))
          (is (= 1 (clearances id))))))
    (testing "a proceed carrying a question the reading before it asked is nothing to clear"
      (let [[id decide!] (clearance-ledger {:relation :conforms}
                                           {:recommend :proceed
                                            :checks [{:check :relation-honest :status :held :note "n"}]
                                            :unpaired-recommend {:was :ask :seq 3 :asks "worth it?"}})]
        (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian id])]
          (decide!)
          (is (= :nothing-to-clear (record/clear! "/w")))
          (is (zero? (clearances id)) "the question is a person's until they answer it"))))))

(deftest a-proceed-that-confirmed-no-premise-clears-nothing-it-can-land-on
  ;; clearance-needs-confirmed-premises: the clearance is written, recording what was confirmed —
  ;; nothing — and standing does not call the design cleared.
  (with-redefs [record/run-round! (fn [_] (throw (ex-info "no round may run" {})))]
    (let [[id decide!] (clearance-ledger {:relation :conforms}
                                         {:recommend :proceed
                                          :checks [{:check :relation-honest :status :held :note "n"}]
                                          :premise-rulings [{:id "c1" :ruling :unchecked :reason "no access"}]})]
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian id])]
        (decide!)
        (is (= :premise-unconfirmed (record/clear! "/w")))
        (is (= 1 (clearances id)) "the clearance is written, short of its premise")
        (is (= {:baseline {:seq 2} :confirmed []}
               (:premises (first (ws/entries-of :brian id :design-cleared)))))
        (is (= :premise-unconfirmed (record/clear! "/w")) "asked again, it says the same")
        (is (= 1 (clearances id)) "without a second clearance")))))

(deftest a-proceed-over-a-premise-out-of-the-code-s-reach-clears-and-carries-it
  ;; design-loop-dab69716: ended :premise-unconfirmed advising another round over a premise about a
  ;; production ledger, which every round before it had ruled unchecked for that same reason.
  (with-redefs [record/run-round! (fn [_] (throw (ex-info "no round may run" {})))]
    (let [[id decide!] (clearance-ledger {:relation :conforms}
                                         {:recommend :proceed
                                          :checks [{:check :relation-honest :status :held :note "n"}]
                                          :premise-rulings [{:id "c1" :ruling :unchecked :out-of-reach true
                                                             :reason "production ledger state"}]})]
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian id])]
        (decide!)
        (is (= :cleared (record/clear! "/w")))
        (is (= {:baseline {:seq 2} :confirmed [] :out-of-reach ["c1"]}
               (:premises (first (ws/entries-of :brian id :design-cleared)))))))))

(deftest an-advisory-only-decision-clears-through-the-real-append-boundary
  ;; The append boundary is a reader of the clearance answer too, and the one a
  ;; stubbed `record/append!` never reaches. Asking for a literal :proceed there
  ;; left a conforming design whose round complained only about the cut with no
  ;; way out at all: the boundary refused the clearance, and nothing else clears
  ;; a design.
  (doseq [r [:amend :recut]]
    (let [[id decide!] (clearance-ledger
                        {:relation :conforms}
                        {:recommend r
                         :checks [{:check :decomposable :status :broken :note "n"}]
                         :findings [{:check :decomposable :cites ["src/a.clj:1"] :claim "the cut is wrong"}]})]
      (with-redefs [record/run-round! (fn [_] (throw (ex-info "no round may run" {})))
                    stages/project+ws-from-cwd (fn [_] [:brian id])]
        (decide!)
        (is (= :cleared (record/clear! "/w")) (str "recommended " r))
        (is (= 1 (clearances id)) "and the clearance is on the ledger")))))

(deftest clearance-gives-up-with-an-answer-rather-than-silence
  (let [writes (atom 0)]
    (with-redefs [ws/read-ws (constantly {:entries []})
                  ws/entry-at-seq (constantly (assoc a-design
                                                     :standing {:relation :conforms}
                                                     :baseline {:seq 1 :relation :within}))
                  standing/of-design (constantly {:decidable? true})
                  ws/append-entry-at! (fn [& _] (swap! writes inc) {:refused :stale})]
      (binding [*err* (java.io.StringWriter.)]
        (is (= :contended (@#'record/clear-proceeding! :nido "ws-1" 4))))
      (is (< 100 @writes) "every refusal was asked again before it gave up"))))

(deftest a-layering-complaint-alone-does-not-hold-a-design-round
  ;; Layers do not survive: the stack is collapsed into one commit before it
  ;; lands, so a bad cut costs the attention of the reviewers reading it now and
  ;; nothing afterwards. `decomposable` was 143 of 357 findings and the sole
  ;; complaint in 41 of 193 finding-bearing rounds before this guard existed.
  (testing "whatever the judge recommended, a decomposable-only break proceeds"
    (doseq [r [:amend :recut]]
      (with-redefs [record/design-decision!
                    (fn [_] (decision r :checks [(check :decomposable :broken)
                                                 (check :goal-served :held)]))
                    record/append! (fn [_ _] nil)]
        (let [out (clearing #(run record/design-judge-stage (ctx)))]
          (is (= :cleared (:status out)) (str "recommended " r))
          (is (= :advance (:control out)))
          (is (empty? (:findings out))
              "nothing is handed to an amender")))))
  (testing "and the complaint still reaches the human on the record"
    (with-redefs [record/design-decision!
                  (fn [_] (decision :amend :checks [(check :decomposable :broken)]))
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= [:broken] (mapv :status (filter #(= :decomposable (:check %))
                                               (:checks (:record out)))))
            "the broken check is not quietly flipped to :held")))))

(deftest a-commitment-complaint-still-blocks-even-beside-a-layering-one
  ;; The guard is for the ONE check about packaging. As soon as a check about
  ;; what the change commits to breaks, the round routes to the amender as
  ;; before and the layering rides along with it.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :decomposable :broken)
                                                  (check :goal-served :broken)]))
                record/append! (fn [_ _] nil)]
    (let [out (run record/design-judge-stage (ctx))]
      (is (not= :proceed (:status out)))
      (is (= [:decomposable :goal-served] (sort (mapv :check (:findings out))))))))

(deftest a-clean-round-is-not-the-advisory-case
  ;; `every?` over an empty sequence is true, so a round with nothing broken
  ;; would otherwise take the guard's branch rather than its own recommendation.
  (is (false? (report/proceeds? (decision :amend :checks [(check :goal-served :held)]))))
  (is (true?  (report/proceeds? (decision :amend :checks [(check :decomposable :broken)]))))
  (is (false? (report/proceeds? (decision :amend :checks [(check :decomposable :broken)
                                                          (check :goal-served :broken)])))))

(deftest an-advisory-only-decision-is-cleared-not-parked
  ;; The judge treats it as proceeding, so the clearance path has to as well —
  ;; testing the recorded :recommend instead parked it for a person.
  (let [modest (assoc a-design :standing {:relation :conforms}
                      :baseline {:seq 1 :relation :within})]
    (with-redefs [record/design-decision!
                  (fn [_] (decision :amend :checks [(check :decomposable :broken)]))
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/entries-of (constantly [])
                  ws/entry-at-seq (constantly modest)
                  standing/of-design (constantly {:decidable? true})]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= :clearance-contended (:status out))
            "what is owed is the clearance write")
        (is (not= :escalate (:control out)))))))

(deftest a-held-check-is-never-what-a-round-hands-over
  ;; A check that held and a check with no yardstick are both things an amender must not
  ;; be sent to repair. What it IS sent is every finding the round made.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :relation-honest :broken)
                                                  (check :goal-served :held)
                                                  (check :decomposable :underivable)]
                                  :findings [{:cites ["c"] :claim "x" :check :relation-honest}]))
                record/append! (fn [_ _] nil)]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= [:relation-honest] (mapv :check (:findings out))))
      (is (= [:decomposable] (mapv :check (:underivable out)))))))

(deftest a-check-with-no-yardstick-is-never-sent-to-an-amender
  ;; nido's own work has no stance document, so relation-honest has nothing to
  ;; check against. An amender told to fix that would amend a true record until
  ;; the complaint went away.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :relation-honest :underivable)
                                                  (check :goal-served :held)]
                                  :findings [{:cites ["c"] :claim "x" :check :relation-honest}]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= :underivable (:status out)))
      (is (= :escalate (:control out)))
      (is (= [] (:findings out))))))

(deftest a-refuted-premise-under-an-underivable-check-is-still-re-surveyed
  ;; The finding naming the premise is filed under a check the round could not derive, so it hands
  ;; nothing on as a finding; the decision still refuted the premise, and the survey is repaired.
  (with-redefs [record/design-decision!
                (fn [_] (assoc (decision :resurvey :checks [(check :relation-honest :underivable)
                                                            (check :goal-served :held)]
                                         :findings [{:cites ["c"] :claim "x" :check :relation-honest
                                                     :claim-id "agg-sums"}])
                               :premise-rulings [{:id "agg-sums" :ruling :refuted :reason "x"}]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (nil? (:status out)) "another round, which re-surveys — not an :underivable end")
      (is (= :resurvey (get-in out [:record :recommend]))))))

(deftest a-defect-under-no-check-reaches-the-amender-rather-than-a-human
  ;; Six design runs ended :underivable holding a real, repairable record defect and no
  ;; underivable check. Reading "nothing broke" as "nothing to repair" is what did it: an
  ;; amend or a resurvey has no check its findings could name, so those findings named
  ;; none — and one of the six forced a hand-written design that no amender and no retreat
  ;; check ever saw.
  (doseq [r [:amend :recut :resurvey]]
    (with-redefs [record/design-decision!
                  (fn [_] (decision r :checks [(check :goal-served :held)
                                               (check :routing-coherent :held)]
                                    :findings [{:cites ["canvas/claims.clj:47"] :claim "the record says both"
                                                :claim-id "lens-can-say-no-level"}]))
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (nil? (:status out)) (str "recommended " r ": another round, not a terminal"))
        (is (= ["lens-can-say-no-level"] (mapcat :claim-ids (:findings out)))
            "and the finding is what the amender is handed")))))

(deftest a-round-with-nothing-to-repair-and-no-missing-yardstick-says-so
  ;; :underivable is a claim about the CHECKS — one of them had no yardstick — so a round
  ;; with none of those may not end there. What is left when a round will not proceed,
  ;; breaks nothing, and makes no finding an amender could act on is the judge
  ;; contradicting itself, and a person is told that rather than told a yardstick is
  ;; missing.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :goal-served :held)]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= :nothing-to-amend (:status out)))
      (is (= :escalate (:control out)))
      (is (= [] (:findings out))))))

(deftest a-finding-filed-under-a-check-the-round-held-is-carried-under-its-claim
  ;; The amender is handed the judge's raw findings and repairs this one whatever the round
  ;; carries, so a round that dropped it hid a repair from the report, the figures and every
  ;; stall and dispute identity — and a round whose only finding was one ended
  ;; :nothing-to-amend over a defect it had named.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :goal-served :broken)
                                                  (check :stratified :held)]
                                  :findings [{:cites ["a"] :claim "x" :check :goal-served
                                              :claim-id "goal"}
                                             {:cites ["b"] :claim "y" :check :stratified
                                              :claim-id "stale-page-untouched"}]))
                record/append! (fn [_ _] nil)]
    (let [out  (run record/design-judge-stage (ctx))
          held (last (:findings out))]
      (is (nil? (:status out)) "there is something to repair, so the round goes on")
      (is (= [:goal-served nil] (mapv :check (:findings out)))
          "a held check is not a broken one: the amender is never told stratified failed")
      (is (= ["stale-page-untouched"] (:claim-ids held)))
      (is (= :stratified (:filed-under held)) "what the judge named still reaches the report")
      (is (= (record/design-finding-base-key {:claim-ids ["stale-page-untouched"]})
             (record/design-finding-base-key held))
          "its identity is its claim's, the same as a check-less finding about it")))
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :goal-served :held)]
                                  :findings [{:cites ["c"] :claim "x" :check :routing-coherent
                                              :claim-id "r"}]))
                record/append! (fn [_ _] nil)]
    (let [out (run record/design-judge-stage (ctx))]
      (is (nil? (:status out))
          "a round whose only finding names a held check has named a defect, not nothing")
      (is (= [["r"]] (mapv :claim-ids (:findings out)))))))

(deftest a-check-less-finding-is-handed-over-even-beside-a-missing-yardstick
  ;; The two are independent: a yardstick nobody could reach does not make the defect the
  ;; round DID find unrepairable, and the amender is handed the finding without being
  ;; asked to do anything about the check.
  (with-redefs [record/design-decision!
                (fn [_] (decision :amend :checks [(check :relation-honest :underivable)
                                                  (check :goal-served :held)]
                                  :findings [{:cites ["c"] :claim "x" :claim-id "benchmark-writes-only-its-own-state"}]))
                record/append! (fn [_ _] nil)]
    (let [out (run record/design-judge-stage (ctx))]
      (is (nil? (:status out)) "there is something to repair, so the round goes on")
      (is (= ["benchmark-writes-only-its-own-state"] (mapcat :claim-ids (:findings out))))
      (is (= [:relation-honest] (mapv :check (:underivable out)))
          "the missing yardstick still travels to the human the run ends at"))))

(deftest a-check-less-finding-restated-after-two-objections-goes-to-a-human
  ;; The appeal channel is what makes a finding answerable rather than merely visible, and
  ;; it runs on the identity key. A finding that had none could be disputed forever.
  (let [k (record/design-finding-base-key {:claim-ids ["consistency-reported"]})
        objection {:key k :claim "the record says both" :because "b"}]
    (with-redefs [record/design-decision!
                  (fn [_] (decision :amend :checks [(check :goal-served :held)]
                                    :findings [{:cites ["c"] :claim "the record says both"
                                                :claim-id "consistency-reported"}]))
                  record/append! (fn [_ _] {:seq 1})]
      (is (nil? (:status (run record/design-judge-stage
                              (ctx :history [{:disputes [objection]}])))))
      (is (= :disputed
             (:status (run record/design-judge-stage
                           (ctx :history (vec (repeat 2 {:disputes [objection]}))))))))))

(deftest a-check-restated-after-two-objections-goes-to-a-human
  (let [k (record/design-finding-base-key (check :relation-honest :broken))]
    (with-redefs [record/design-decision! (fn [_] (decision :amend))
                  record/append! (fn [_ _] {:seq 1})]
      (is (nil? (:status (run record/design-judge-stage
                              (ctx :history [{:disputes [{:key k :claim "c" :because "b"}]}])))))
      (is (= :disputed
             (:status (run record/design-judge-stage
                           (ctx :history (vec (repeat 2 {:disputes [{:key k :claim "c" :because "b"}]}))))))))))

(deftest a-refuted-premise-outranks-every-other-end-of-the-round
  ;; The survey is wrong there, so the re-survey comes first: before a dispute reaches the person,
  ;; and before a first reading is read again.
  (let [k         (record/design-finding-base-key {:claim-ids ["consistency-reported"]})
        objection {:key k :claim "the record says both" :because "b"}
        refuting  (fn [& more]
                    (apply assoc (decision :resurvey :checks [(check :goal-served :held)]
                                           :findings [{:cites ["c"] :claim "the record says both"
                                                       :claim-id "consistency-reported"}
                                                      {:cites ["src/b.clj:9"] :claim "a second path"
                                                       :claim-id "agg-sums"}])
                           :premise-rulings [{:id "agg-sums" :ruling :refuted :reason "x"}]
                           more))]
    (testing "a finding disputed twice"
      (with-redefs [record/design-decision! (fn [_] (refuting :judge-recommended :amend))
                    record/append! (fn [_ _] {:seq 1})]
        (let [out (run record/design-judge-stage (ctx :history (vec (repeat 2 {:disputes [objection]}))))]
          (is (nil? (:status out)) "another round, which re-surveys — not :disputed")
          (is (= :resurvey (get-in out [:record :recommend]))))))
    (testing "a first reading"
      (with-redefs [record/design-decision! (fn [_] (refuting :read-once ["c9"]))
                    record/append! (fn [_ _] {:seq 1})]
        (let [out (run record/design-judge-stage (ctx))]
          (is (nil? (:status out)))
          (is (= :resurvey (get-in out [:record :recommend])))
          (is (seq (:findings out)) "and the amender after the re-survey is handed what it found"))))))

(deftest a-round-that-could-not-run-keeps-its-own-name
  (doseq [outcome [:codex-failed :no-record :premise-unverified :unusable-answer]]
    (with-redefs [record/design-decision! (fn [_] {:outcome outcome :detail "d"})
                  record/append! (fn [_ _] nil)]
      (is (= outcome (:status (run record/design-judge-stage (ctx))))))))

(deftest a-judge-the-account-refused-stops-the-design-run-usage-limited
  (let [limit {:agent "judge" :type "seven_day" :resets-at "2026-11-29T06:00:00Z"}]
    (with-redefs [record/design-decision! (fn [_] {:outcome :usage-limited :usage-limit limit :detail "d"})
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= :usage-limited (:status out)))
        (is (= limit (:usage-limit out)) "the reset is what tells a reader when a re-run can answer")))))

(deftest an-escalated-decision-carries-how-it-was-arrived-at
  ;; The whole reason the trajectory field exists: the gate shows the LATEST
  ;; ledger entry, so this is the only place a weakening can reach the human it
  ;; was escalated to.
  (let [appended (atom nil)]
    (with-redefs [record/design-decision! (fn [_] (decision :proceed))
                  record/append! (fn [_ r] (reset! appended r))]
      (run record/design-judge-stage
           (ctx :history [{:findings [(check :relation-honest :broken)]
                           :retreats [{:what :effort-lowered :detail ":L → :M"}]
                           :disputes [] :amended? true}]))
      (is (= [{:round 1 :found ["relation-honest"] :amended true
               :weakened ["effort-lowered — :L → :M"]}]
             (:trajectory @appended))))))

(deftest a-first-round-decision-carries-no-trajectory
  (let [appended (atom nil)]
    (with-redefs [record/design-decision! (fn [_] (decision :proceed))
                  record/append! (fn [_ r] (reset! appended r))]
      (run record/design-judge-stage (ctx))
      (is (not (contains? @appended :trajectory))
          "a round with nothing behind it must not write an empty one"))))

;; ── The amend stage ─────────────────────────────────────────────────────────

(defn- with-amend
  "Run the design amend stage with every seam stubbed. `writes` stands in for the
   answer the amender left at the out-path; `moves` for the paths it wrote in the
   tree, each named in its transcript by an Edit; `declared` for the project's
   design configuration. Answers [ctx the design appended, each decision appended];
   `ask-throws?` makes the ledger refuse a decision."
  [{:keys [prev writes recommend append-throws? ask-throws? refusals prompts moves declared launch]
    :or {prev a-design recommend :amend refusals 0 launch {:num-turns 3}}} c]
  (let [appended (atom nil)
        decided  (atom [])
        refused  (atom 0)
        state    (atom {:identity "t0" :entries {}})]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] prev)
                  stages/cited-baseline (fn [_ _] nil)
                  design-check/design-of (fn [_ _] declared)
                  ;; a declaration that lists, before the amender and after it
                  design-check/elements (fn [& _] {:status :listed :elements []})
                  stages/working-copy-state (fn [_] @state)
                  ws/append-entry! (fn [_ _ _ payload]
                                     (when (or append-throws? (< @refused refusals))
                                       (swap! refused inc)
                                       (throw (ex-info "schema said no" {})))
                                     (reset! appended payload)
                                     5)
                  ws/append-decision! (fn [_ _ payload]
                                        (when ask-throws? (throw (ex-info "the ledger said no" {})))
                                        (swap! decided conj (read-string payload))
                                        6)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message out-file]}]
                                  (some-> prompts (swap! conj first-message))
                                  (when writes
                                    (writes (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))))
                                  (when (seq moves)
                                    (reset! state {:identity "t1" :entries (zipmap moves (repeat "new"))})
                                    (spit out-file
                                          (str/join "\n"
                                                    (for [m moves]
                                                      (json/generate-string
                                                       {:type "assistant"
                                                        :message {:content [{:type "tool_use" :name "Edit"
                                                                             :input {:file_path (str "/w/" m)}}]}})))))
                                  launch))]
      [(run record/design-amend-stage
            (assoc-in c [:record :recommend] recommend))
       @appended
       @decided])))

(deftest an-amender-repairs-the-design-its-judge-read
  ;; A design appended while the judge ran is the newest when the amend stage starts: the amender
  ;; must still be handed the one judged.
  (let [judged  (assoc a-design :seq 3 :summary "the judged design")
        other   (assoc a-design :seq 4 :summary "a design appended mid-judge")
        prompts (atom [])]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] ({3 judged 4 other} n))]
      (with-amend {:prev other :prompts prompts
                   :writes (fn [p] (spit p (pr-str {:record (dissoc (assoc judged :effort :M) :seq)})))}
                  (ctx :judged-seq 3 :findings [(check :relation-honest :broken)]
                       :record (decision :amend)))
      (is (str/includes? (first @prompts) "the judged design"))
      (is (not (str/includes? (first @prompts) "a design appended mid-judge"))))))

(deftest the-canvas-edit-a-declared-design-requires-is-part-of-the-amendment
  ;; The element-id rule makes a moved element's id valid only once the canvas
  ;; lists it, so a faithful amendment in a modelled project edits canvas/ — and
  ;; the guard used to discard every one of them, leaving the canvas declaring an
  ;; amendment the ledger never received.
  (let [fixed (assoc a-design :effort :L)
        [out appended] (with-amend {:declared {:spec-dirs ["canvas"]}
                                    :moves ["canvas/review/core.clj"]
                                    :writes (fn [p] (spit p (pr-str {:record fixed})))}
                                   (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))]
    (is (nil? (:status out)) "the round goes on, and the next judge reads the canvas edit")
    (is (= fixed (read-string appended)))
    (is (= ["canvas/review/core.clj"] (get-in out [:amend-tree :permitted])))))

(deftest a-design-amender-writing-outside-the-declaration-is-still-caught
  (let [[out appended] (with-amend {:declared {:spec-dirs ["canvas"]}
                                    :moves ["canvas/review/core.clj" "src/nido/review/record.clj"]
                                    :writes (fn [p] (spit p (pr-str {:record a-design})))}
                                   (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))]
    (is (= :amend-touched-code (:status out)))
    (is (= ["src/nido/review/record.clj"] (get-in out [:amend-tree :attributed])))
    (is (nil? appended))))

(deftest a-project-declaring-no-design-permits-no-edit-at-all
  (let [[out _] (with-amend {:moves ["canvas/review/core.clj"]
                             :writes (fn [p] (spit p (pr-str {:record a-design})))}
                            (ctx :findings [(check :relation-honest :broken)]
                                 :record (decision :amend)))]
    (is (= :amend-touched-code (:status out)))))

(deftest the-design-amender-is-told-the-canvas-edit-is-its-to-make
  (let [p (record/design-amend-prompt {:design a-design :recommend :amend :raised []
                                       :out-path "/x" :declared? true})]
    (is (str/includes? p "change its declaration\nunder canvas/ to match")))
  (is (not (str/includes? (record/design-amend-prompt {:design a-design :recommend :amend
                                                       :raised [] :out-path "/x"})
                          "under canvas/"))
      "a project with no declaration is not told to edit one"))

(deftest a-superseding-design-is-appended-and-the-loop-continues
  (let [fixed (assoc a-design :invariants ["one rounding boundary" "totals never re-round"])
        [out appended] (with-amend {:writes (fn [p] (spit p (pr-str {:record fixed})))}
                                   (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))]
    (is (nil? (:status out)))
    (is (= fixed (read-string appended)))
    (is (= [] (:retreats out)))))

(deftest a-refused-design-amendment-is-handed-back-and-the-repair-appended
  ;; Seen live: an amender put :removed at the design's top level instead of under
  ;; :model, and the round lost its whole amendment to one disallowed key.
  (let [prompts (atom [])
        fixed   (assoc a-design :effort :L)
        [out appended] (with-amend {:refusals 1 :prompts prompts
                                    :writes (fn [p] (spit p (pr-str {:record fixed})))}
                                   (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))]
    (is (nil? (:status out)))
    (is (= 2 (count @prompts)))
    (is (str/includes? (second @prompts) "The ledger refused the design record"))
    (is (= (first @prompts)
           (slurp (str (fs/path (cstate/run-dir "r1") "design-amend-round-1-prompt.txt"))))
        "what the design amender was told is readable from the run, since its transcript omits it")
    (is (= fixed (read-string appended)))
    (is (= ["schema said no"] (:amend-refusals out)))))

(deftest a-design-the-ledger-keeps-refusing-ends-amend-invalid
  (let [[out appended] (with-amend {:append-throws? true
                                    :writes (fn [p] (spit p (pr-str {:record a-design})))}
                                   (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))]
    (is (= :amend-invalid (:status out)))
    (is (= "schema said no" (:amend-error out)))
    (is (nil? appended))))

;; ── What a design amendment cites ───────────────────────────────────────────

(deftest a-design-amendment-cites-the-design-it-corrects
  ;; The amender is shown the design unstamped, so it guessed this field — the
  ;; round's decision one run, the design's own stale citation the next — and the
  ;; ledger refused the first guess and forked the lineage on the second.
  (let [[_ appended] (with-amend {:prev (assoc a-design :seq 21)
                                  :writes (fn [p] (spit p (pr-str {:record a-design})))}
                                 (ctx :findings [(check :relation-honest :broken)]
                                      :record (decision :amend)))]
    (is (= 21 (get-in (read-string appended) [:supersedes :seq])))
    (is (str/includes? (get-in (read-string appended) [:supersedes :why]) "round 1"))))

(deftest a-citation-copied-off-the-design-is-replaced-and-its-reason-carried
  ;; Seen live: every amendment of one run cited the grandparent and repeated its
  ;; :why, so the ledger held no reason for any of them — and the author's :why
  ;; was the only record of the base revision the chain was surveyed at.
  (let [prev    (assoc a-design :seq 21 :supersedes {:seq 19 :why "surveyed at d045c958"})
        [_ app] (with-amend {:prev prev
                             :writes (fn [p] (spit p (pr-str {:record (dissoc prev :seq)})))}
                            (ctx :findings [(check :relation-honest :broken)]
                                 :record (decision :amend)))
        cited   (:supersedes (read-string app))]
    (is (= 21 (:seq cited)) "the design corrected, not its predecessor")
    (is (str/includes? (:why cited) "round 1"))
    (is (str/includes? (:why cited) "surveyed at d045c958")
        "the author's reason travels down the chain instead of being overwritten")))

(deftest a-reason-carried-twice-is-carried-once
  ;; A carried reason that nested another per amendment would grow without bound
  ;; across a run, which is the growth the amend prompts exist to stop.
  (let [at    {:iter 3 :run-id "r" :resolve (constantly nil)}
        once  (record/cite-corrected :design {:seq 5 :supersedes {:seq 4 :why "the pin"}} {} at)
        twice (record/cite-corrected :design (assoc once :seq 6) {} at)]
    (is (= (get-in once [:supersedes :why]) (get-in twice [:supersedes :why])))
    (is (= 6 (get-in twice [:supersedes :seq])))))

(deftest a-carried-reason-is-quoted-with-the-entry-that-wrote-it
  ;; Seen live: the newest design's carried :why said stored responses keep a size gate the record
  ;; itself had removed, and read as a description of that record. The entry it was authored at is
  ;; what tells a reader it is history.
  (let [at     {:iter 3 :run-id "r" :resolve (constantly nil)}
        once   (record/cite-corrected :design {:seq 5 :supersedes {:seq 4 :why "keeps the gate"}} {} at)
        twice  (record/cite-corrected :design (assoc once :seq 6) {} at)
        legacy (record/cite-corrected :design {:seq 7 :supersedes
                                               {:seq 6 :why (str "corrected against the code after round 2 of run q"
                                                                 " — carried from the record it corrects: the pin")}}
                                      {} at)]
    (is (str/ends-with? (get-in once [:supersedes :why]) " — carried, as authored at entry 5: \"keeps the gate\"")
        "the reason is quoted and dated by the design that gave it, not the one carrying it")
    (is (str/ends-with? (get-in twice [:supersedes :why]) "authored at entry 5: \"keeps the gate\"")
        "and keeps the entry it was authored at however far it travels")
    (is (str/ends-with? (get-in legacy [:supersedes :why]) "carried from the record it corrects: the pin")
        "a reason carried before its entry was recorded still travels, without inventing one")))

(deftest a-citation-of-no-design-is-replaced-and-the-loop-says-why
  ;; An amender's :why credited a person with a change a judge asked for, and the next judge read
  ;; the :why as provenance. What the amendment answered is the round's to say.
  (let [[_ appended]
        (with-redefs [ws/entry-at-seq (fn [_ _ n] (when (= 20 n) {:format :design-decision :seq 20}))]
          (with-amend {:prev (assoc a-design :seq 21)
                       :writes (fn [p] (spit p (pr-str {:record (assoc a-design :supersedes
                                                                         {:seq 20 :why "the person narrowed goal-served"})})))}
                      (ctx :findings [(check :relation-honest :broken)]
                           :record (decision :amend))))
        cited (:supersedes (read-string appended))]
    (is (= 21 (:seq cited)))
    (is (str/starts-with? (:why cited) "corrected against the code after round 1 of run r1, answering [relation-honest]")
        "the :why names the round and the line it answered")
    (is (not (str/includes? (:why cited) "the person"))
        "and an amender's own account of the change is not what the ledger keeps")))

(deftest the-design-amender-holds-what-it-writes-beside-a-repair-to-the-code
  ;; Each clause was a round spent on a subject whose repair was right: an added `stay as today`
  ;; refuted the reading after, a new code fact true only beneath the caller's function, a size
  ;; bypass the repair had orphaned kept in place, and a sibling :about a rewritten element left
  ;; stating its old interface.
  (let [p (record/design-amend-prompt {:design a-design :recommend :amend :raised [] :out-path "/x"})]
    (is (str/includes? p "HOLD EVERY CLAUSE YOU WRITE TO THE CODE, NOT ONLY THE REPAIR"))
    (is (str/includes? p "\"unverified: <the clause>\"")
        "a current-code clause the amender could not check reaches the next judge as a question, not a cold read")
    (is (str/includes? p "the function the\n    record's caller actually invokes")
        "a fact true only beneath the caller's function reads as confirmed and is refuted rounds later")
    (is (str/includes? p "is removed in the same amendment")
        "a provision the repair left with no caller is a dead branch the next judge has to find")
    (is (str/includes? p "either restate it to agree")
        "a claim :about a changed element is re-read against the change, not kept word for word")
    (is (str/includes? p "or your repair of it, makes false")
        "the answer file names the knock-ons of a repair, not only of a finding")))

(deftest the-design-amender-is-held-to-the-intent-the-strata-and-what-was-read
  ;; Each was missing from the design amender and each cost rounds: a narrowing to an `accepted
  ;; limit` a done-when rules out, a stratum added at the end of :strata, an element extended into
  ;; code the baseline never read, and the instance repaired while its siblings stayed false.
  (let [p (record/design-amend-prompt
           {:design (assoc a-design :strata ["floor" "top"] :model {:elements [] :claims []})
            :baseline {:format :baseline :bounded-by "the store namespaces only"}
            :intent {:goal "every page renders without furniture" :done-when ["no page has a sidebar"]}
            :recommend :amend :raised [] :out-path "/x"})]
    (is (str/includes? p "every page renders without furniture"))
    (is (str/includes? p "- no page has a sidebar"))
    (is (str/includes? p "is a scope decision, not a repair: it goes under :out-of-reach")
        "a residual a done-when names is the person's, not the record's")
    (is (str/includes? p "STRATA ARE LISTED FLOOR FIRST"))
    (is (str/includes? p "the store namespaces only"))
    (is (str/includes? p "baseline is not this record to widen")
        "a design amender answers bounded-out code by narrowing or asking, never by widening the baseline")
    (is (str/includes? p "AND WHEN YOU CORRECT SOMETHING, REPLACE IT"))
    (is (str/includes? p "SWEEP THE RECORD FOR EVERY FINDING YOU ACCEPT"))
    (is (str/includes? p "or name it under :open")
        "a design parks an unchecked universal where a design keeps open questions")
    (is (str/includes? p "OMIT :supersedes")))
  (let [p (record/design-amend-prompt {:design a-design :recommend :amend :raised [] :out-path "/x"})]
    (is (not (str/includes? p "WHAT THE TASK IS FOR")) "no intent cited, none invented")
    (is (not (str/includes? p "STRATA ARE LISTED FLOOR FIRST")) "a design naming no strata is told nothing of them")))

(deftest the-design-amender-is-shown-what-its-subjects-were-refuted-with-before
  (let [p (record/design-amend-prompt
           {:design a-design :recommend :amend :out-path "/x"
            :raised [{:check :goal-served :status :broken :claim-ids ["c1"] :note "n"}]
            :findings [{:claim-id "c1" :claim "the rollout races" :cites ["src/a.clj:1"]}]
            :refuted-with {"c1" [{:seq 40 :claim "listings overlap during deploy" :cites ["src/b.clj:9"]}
                                 {:seq 44 :claim "the rollout races" :cites ["src/a.clj:1"]}]}})]
    (is (str/includes? p "entry 40: listings overlap during deploy")
        "an earlier counterexample a rewrite could bring back")
    (is (not (str/includes? p "entry 44: the rollout races"))
        "this round's finding is already in front of it, and is not shown twice")
    (is (str/includes? p "A rewrite must not bring one back"))))

(deftest a-refused-design-amendment-is-named-and-its-objections-kept
  ;; A round that ended on a refusal read `continued`, named no file, and dropped
  ;; the amender's disputes — so the one complete answer to the round, and the
  ;; objections the next reader most needs, were visible only in the run dir.
  (let [[out _] (with-amend {:append-throws? true
                             :writes (fn [p] (spit p (pr-str {:record a-design
                                                             :disputes [{:finding 1 :because "the code routes it"
                                                                         :evidence ["src/x.clj:4"]}]})))}
                            (ctx :findings [(check :relation-honest :broken)]
                                 :record (decision :amend)))]
    (is (= :amend-invalid (:status out)))
    (is (str/ends-with? (:amend-unappended out) "design-amend-round-1-reask-2.edn")
        "the last record the ledger refused, which is the one worth recovering by hand")
    (is (= 1 (count (:disputes out))))))

(deftest the-design-amender-is-told-the-laws-it-is-held-to
  (let [p (record/design-amend-prompt {:design (assoc a-design :seq 21 :model {:elements [] :claims []})
                                       :recommend :amend :raised [] :out-path "/x"
                                       :check-cmd "bb nido:review:amend:check :file /x"})]
    (is (str/includes? p ":revisit — :seq int?, :breaks [:vector {:min 1} string?], :note string?")
        "the relation shapes as the write schema states them, so a :revisit carries :breaks")
    (is (str/includes? p "for a moved module boundary, that module's\ninterface")
        "and what a moved boundary names there, which is what the judge calls :revisit")
    (is (str/includes? p "carries a :stratified/level reading"))
    (is (str/includes? p "bb nido:review:amend:check :file /x") "the check it can run first")
    (is (str/includes? p "OMIT :supersedes. The loop sets it to entry 21"))
    (is (str/includes? p "a number you guess names someone else's")
        "a follow-up ref it cannot file, it must not mint")))

(deftest the-design-amender-is-handed-a-check-of-its-own-answer
  (let [prompts (atom [])]
    (with-amend {:prompts prompts} (ctx :findings [(check :relation-honest :broken)]
                                        :record (decision :amend)))
    (is (re-find #"nido:review:amend:check :project 'nido' :ws-id 'ws-1' :kind 'design' :file '\S+design-amend-round-1\.edn'"
                 (first @prompts)))))

(deftest the-judge-says-what-a-moved-boundary-breaks
  ;; The judge called a moved boundary :revisit and the schema requires :revisit to
  ;; name what it breaks, so an amender following the judge wrote a record the
  ;; ledger refused, or softened it to :within to get it taken.
  (is (str/includes? (record/design-prompt {:design a-design}) "names under :breaks")))

(deftest the-design-amender-is-told-where-removals-go
  (let [p (record/design-amend-prompt {:design (assoc a-design :model {:elements [] :claims []})
                                       :recommend :amend :raised [] :out-path "/x"})]
    (is (str/includes? p "under :model :removed"))
    (is (str/includes? p "never at the record's top level")))
  (testing "and so is the repair of a refused one"
    (is (str/includes? (record/refusal-prompt {:kind :design
                                               :record (assoc a-design :model {:elements [] :claims []})
                                               :refusal "no" :out-path "/x"})
                       "under :model :removed"))))

(deftest a-design-amended-to-claim-it-moves-nothing-is-still-judged
  ;; Declaring :within, :conforms and a modest effort used to stop the loop here,
  ;; because the round would then have refused to run. The round is never
  ;; skipped now, so the amended design goes back to the judge — and the
  ;; weakening still reaches the human, on the retreats and the trajectory.
  (let [gutted (assoc a-design :baseline {:seq 1 :relation :within}
                      :standing {:relation :conforms} :effort :M)
        [out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record gutted})))}
                            (ctx :findings [(check :relation-honest :broken)]
                                 :record (decision :amend)))]
    (is (nil? (:status out)) "the loop continues to another round")
    (is (true? (:amended? out)))
    (is (contains? (set (map :what (:retreats out))) :effort-lowered))))

(deftest an-amendment-extending-breaks-shows-in-its-delta
  ;; Extending :breaks is how an amendment repairs a broken relation-honest. A delta that
  ;; omitted the citation reported that round as having moved nothing, so the report hid
  ;; the one repair the round was for.
  (let [extended (assoc-in a-design [:baseline :breaks] ["p" "q"])
        [out _]  (with-amend {:writes (fn [p] (spit p (pr-str {:record extended})))}
                             (ctx :findings [(check :relation-honest :broken)]
                                  :record (decision :amend)))]
    (is (= {:changed ["baseline"]
            :fields  {"baseline" {:breaks {:was ["p"] :now ["p" "q"]}}}}
           (:amend-delta out))
        "the citation's change is named, under the key the report reads, with what moved in it"))
  (testing "and an amendment that leaves the citation alone does not name it"
    (let [reworded (assoc a-design :shape "one rounding boundary, at the invoice")
          [out _]  (with-amend {:writes (fn [p] (spit p (pr-str {:record reworded})))}
                               (ctx :findings [(check :relation-honest :broken)]
                                    :record (decision :amend)))]
      (is (= ["shape"] (:changed (:amend-delta out))))
      (is (= {"shape" {:value {:was "one rounding boundary" :now "one rounding boundary, at the invoice"}}}
             (:fields (:amend-delta out)))
          "a subject that is a sentence reports the sentence either side"))))

(deftest an-amendment-names-what-it-rewrote-outside-every-subject
  ;; impl-br-6005: an amendment whose substance was in :phases and :rejected reported
  ;; {:changed ["shape"]}, and a phase repair moved no subject at all, so its delta read as no change.
  (let [rephased (assoc a-design
                        :phases [{:n 1 :habitable "every change to them is appended"}]
                        :rejected ["a second rounding site"])
        [out _]  (with-amend {:writes (fn [p] (spit p (pr-str {:record rephased})))}
                             (ctx :findings [(check :relation-honest :broken)]
                                  :record (decision :amend)))]
    (is (= [:phases :rejected] (:also-changed (:amend-delta out)))
        "a repair to the record outside its subjects is named, or the report says the round moved nothing")
    (is (nil? (:changed (:amend-delta out))) "and no subject is claimed to have moved")))

(deftest an-amendment-shows-each-open-note-it-rewrote
  ;; ws-20261013-1d89a0: an amender wrote a code fact into an :open note, and the delta named
  ;; only :also-changed [:open], so nothing said what the note now claimed.
  (let [noted   (assoc a-design :open ["who files the ref" "v3 keeps serving its heading set"])
        [out _] (with-amend {:prev    (assoc a-design :open ["who files the ref" "v2 keeps serving"])
                             :writes (fn [p] (spit p (pr-str {:record noted})))}
                            (ctx :findings [(check :relation-honest :broken)]
                                 :record (decision :amend)))]
    (is (= {"open-2" {:was "v2 keeps serving" :now "v3 keeps serving its heading set"}}
           (:open (:amend-delta out)))
        "the note is named by the id its clauses are ruled by, with its text either side")
    (is (nil? (:also-changed (:amend-delta out))) "and is not also reported as a bare field")))

(deftest an-edit-the-amenders-sweep-omits-is-reported
  ;; ws-20261013-ffb221: the amender narrowed the Shape and listed it in its sweep nowhere.
  (let [reworded (assoc a-design :shape "one rounding boundary, at the invoice"
                        :open ["v3 keeps serving"])
        go       (fn [answer]
                   (first (with-amend {:writes (fn [p] (spit p (pr-str (assoc answer :record reworded))))}
                                      (ctx :findings [(check :relation-honest :broken)]
                                           :record (decision :amend)))))]
    (is (= ["open-1" "shape"] (:unswept (go {:swept [{:finding 1 :amended []}]})))
        "read from the delta, so an edit missing from the sweep shows")
    (is (nil? (:unswept (go {:swept [{:finding 1 :amended ["shape"]}]
                             :stale [{:id "open-1" :because "unverified: v3 keeps serving"}]})))
        "an edit named under :swept or :stale is accounted for")))

(deftest the-design-amender-holds-an-open-note-it-writes
  (is (str/includes? (record/design-amend-prompt {:design a-design :recommend :amend :raised [] :out-path "/x"})
                     "AN :open NOTE YOU ADD OR REWRITE IS HELD THE SAME")))

(deftest recut-and-amend-are-given-different-jobs
  (let [prompts (atom [])]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] nil)
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (swap! prompts conj first-message) {:num-turns 1}))]
      (doseq [r [:amend :recut]]
        (run record/design-amend-stage
             (assoc (ctx :findings [(check :decomposable :broken)])
                    :record (decision r))))
      (let [[amend recut] @prompts]
        (is (str/includes? amend "RECORD has a derivable defect"))
        (is (str/includes? recut "DECOMPOSITION does not hold"))
        (is (str/includes? recut "restating the claims will not fix it"))))))

(deftest the-round-s-refutation-count-reaches-the-design-amender
  ;; The judge stage counts it onto ctx; an amender that never sees it rewords a spent claim again.
  (let [prompt (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] nil)
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! prompt first-message) {:num-turns 1}))]
      (run record/design-amend-stage
           (ctx :findings [{:claim-ids ["c1"] :claim "a second writer reorders"}]
                :record (decision :amend)
                :refuted-running {"c1" 3}))
      (is (str/includes? @prompt "A CLAIM NO REWORDING HAS SETTLED. [c1] has been refuted 3 readings running")))))

;; ── Resurvey: the loop that calls the other loop ────────────────────────────

(def ^:private corrected-baseline
  {:format :baseline :seq 11 :area "a" :bounded-by "b" :shape "s"
   :load-bearing [{:id "c1" :property "p" :evidence ["src/x.clj:1"]}] :read ["src/x.clj"]})

(defn- with-resurvey
  "Stub every seam the two-step re-survey touches. `amends` stands in for what
   the amender wrote after the nested loop came back."
  [{:keys [nested amends corrected out] :or {corrected corrected-baseline}} c]
  (let [prompt (atom nil) appended (atom nil)]
    ;; In :carry, where the engine actually leaves it. Stubbing the old
    ;; top-level shape here is why this test passed against an engine that
    ;; dropped the key every round: the stub asserted a contract nothing kept.
    (with-redefs [rloop/run-loop (fn [_] (or out {:status nested
                                                  :carry {:under-repair corrected}}))
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ kind]
                                    (if (= :baseline kind) corrected-baseline a-design))
                  stages/cited-baseline (fn [_ _] {:format :baseline :seq 8})
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  ;; The re-survey reads its worktree as a baseline round would; which tree that is
                  ;; is the tree tests' business, and "/w" is no repository to read one from.
                  tree/reading (fn [_ _ cwd _] {:dir cwd})
                  ws/append-entry! (fn [_ _ _ payload] (reset! appended payload) "/e")
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! prompt first-message)
                                  (when amends
                                    (amends (second (re-find #"Write EDN to:\n\n  (\S+)"
                                                             first-message))))
                                  {:num-turns 3}))]
      [(run record/design-amend-stage c) @prompt @appended])))

(deftest the-amender-is-told-the-number-it-is-asked-to-cite
  ;; The record below the instruction is printed unstamped — a :seq is the
  ;; ledger's to give and a record carrying one is refused on write — so an
  ;; amender told to cite the corrected baseline by :seq and shown no :seq
  ;; anywhere was being asked to guess the one field the ledger checks.
  (let [[_ prompt _]
        (with-resurvey {:nested :sufficient}
                       (assoc (ctx :findings [(check :relation-honest :broken)])
                              :record (decision :resurvey)))]
    (is (str/includes? prompt "Set :baseline :seq to 11"))))

(deftest an-unstamped-corrected-baseline-does-not-invent-a-number
  ;; Degraded read-back: better to say "the corrected baseline" than to name an
  ;; entry that is not the one on disk.
  (let [[_ prompt _]
        (with-resurvey {:nested :sufficient
                        :corrected (dissoc corrected-baseline :seq)}
                       (assoc (ctx :findings [(check :relation-honest :broken)])
                              :record (decision :resurvey)))]
    (is (not (str/includes? prompt "Set :baseline :seq to")))
    (is (str/includes? prompt "Point :baseline :seq at the corrected baseline"))))

(deftest the-design-amender-is-told-not-to-restate-what-held
  ;; Same churn guard the baseline amender has, and for a sharper reason: every
  ;; check is re-derived over the whole record, so a rewritten neighbour can
  ;; break a derivation that was passing.
  (let [[_ prompt _]
        (with-resurvey {:nested :sufficient}
                       (assoc (ctx :findings [(check :relation-honest :broken)])
                              :record (decision :amend)))]
    (is (str/includes? prompt "CHANGE ONLY WHAT WAS REFUTED"))))

(deftest a-resurvey-reads-what-a-baseline-round-would
  ;; Not the design round's tree: that carries the design's declaration over the
  ;; base, and a baseline describes the area before the change. A tree the caller
  ;; named travels as :survey-cwd and is read as given.
  (let [nested (atom []) asked (atom [])]
    (with-redefs [rloop/run-loop (fn [cfg] (swap! nested conj (:code-cwd cfg))
                                   {:status :sufficient :carry {:under-repair corrected-baseline}})
                  tree/reading   (fn [kind _ _ _] (swap! asked conj kind) {:rev "abc" :overlay []})
                  tree/with-reading! (fn [_ _ _ _ f] (f "/base-tree"))
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ kind] (if (= :baseline kind) corrected-baseline a-design))
                  stages/cited-baseline (fn [_ _] {:format :baseline :seq 8})
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  agent/launch! (launches/as-answer (fn [_] {:num-turns 1}))]
      (doseq [config [{:cwd "/w" :run-id "r1" :code-cwd "/design-tree"}
                      {:cwd "/w" :run-id "r1" :code-cwd "/named" :survey-cwd "/named"}]]
        (run record/design-amend-stage
             (assoc (ctx :findings [(check :relation-honest :broken)] :record (decision :resurvey))
                    :config config))))
    (is (= ["/base-tree" "/named"] @nested))
    (is (= [:baseline] @asked) "a named tree asks for no reading")))

(deftest a-resurvey-is-only-half-the-repair
  ;; The failure this catches: discover-baseline resolves the CITED baseline, so
  ;; repairing the latest one changes nothing the next round can see. The design
  ;; would be judged against the same stale baseline, reach the same verdict, and
  ;; re-survey until the cap.
  (let [repointed (assoc a-design :baseline {:seq 11 :relation :extends :note "n"})
        [out prompt appended]
        (with-resurvey {:nested :sufficient
                        :amends (fn [p] (spit p (pr-str {:record repointed})))}
                       (assoc (ctx :findings [(check :relation-honest :broken)])
                              :record (decision :resurvey)))]
    (is (nil? (:status out)) "the round continues once the design is re-stated")
    (is (some? appended) "and the design is what gets superseded")
    (is (= 11 (get-in (read-string appended) [:baseline :seq])))
    (testing "the amender sees the CORRECTED baseline, not the one that was wrong"
      (is (str/includes? prompt "PREMISE was wrong"))
      ;; By its content, not by its :seq — the stamp is the reader's and is
      ;; stripped before the record is shown, precisely so it can be written back.
      (is (str/includes? prompt "src/x.clj:1"))
      (is (not (str/includes? prompt ":seq 11"))))
    (testing "and is told a bare re-citation is not the job"
      (is (str/includes? prompt "not a re-citation"))
      (is (str/includes? prompt "nobody has re-checked it")))
    (testing "the two halves are recorded as one round"
      (is (= 1 (count (:history out))))
      (is (= :sufficient (:resurveyed (first (:history out))))))))

(deftest the-nested-loop-does-not-emit-into-this-run
  ;; Its rounds are not this run's rounds; folding them in would renumber both.
  (let [seen (atom nil)]
    (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] {:format :baseline :seq 8})
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  agent/launch! (launches/as-answer (fn [_] {:num-turns 0}))]
      (run record/design-amend-stage
           (assoc (ctx :findings []) :record (decision :resurvey)))
      (is (= {:format :baseline :seq 8} (:baseline @seen))
          "the nested loop repairs the baseline the design CITES, not the newest one")
      (is (= record/baseline-pipeline (:pipeline @seen)))
      (is (= record/baseline-finding-key (:finding-key @seen)))
      (is (fn? (:emit @seen)))
      (is (nil? ((:emit @seen) {:event :phase-started}))))))

(deftest a-resurvey-that-did-not-hold-is-terminal-here
  ;; A design round cannot proceed on a baseline the baseline loop could not make
  ;; true; re-judging against it would build a decision on the failed premise.
  (doseq [s [:retreated :no-progress :amend-noop]]
    (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop (fn [_] {:status s})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] {:format :baseline :seq 8})]
      (let [out (run record/design-amend-stage
                     (assoc (ctx :findings []) :record (decision :resurvey)))]
        (is (= (keyword (str "resurvey-" (name s))) (:status out)))
        (is (= :stop (:control out)))))))

;; What the design round refuted: the fallback clause (#2) of a premise a re-survey then corrects.
(def ^:private surveyed
  {:format :baseline :seq 8 :area "a" :bounded-by "b" :shape "s"
   :load-bearing [{:id "c1" :property (str "Bar answers the last publish from memory. "
                                           "A restart forgets it and bar reads only the latest landing from Control.")
                   :evidence ["src/x.clj:1"]}]
   :read ["src/x.clj"]})

(defn- nested-review [n read & {:as over}]
  (merge {:format :baseline-review :seq n :run-id "r1-resurvey-1" :baseline-seq read :verdict :falsified}
         over))

(def ^:private gave-up-after-correcting
  "The nested loop's reviews in runs 6c2fed6e and ad8d07de, in small: refuted, confirmed once
   amended, then a clause its own amendment added refuted until it stopped."
  [(nested-review 9 8 :clause-readings {"c1#2" {:ruling :false :text "A restart forgets it and bar reads only the latest landing from Control."}})
   (nested-review 12 11 :verdict :sufficient :confirmed ["c1"])
   (nested-review 14 13 :clause-readings {"c1#2" {:ruling :held :text "A restart forgets it; Control answers none."}
                                          "c1#3" {:ruling :false :text "state = essential — nothing else held keeps the outcome."}})])

(defn- resurvey-ending [status reviews]
  (let [prompt (atom nil)]
    (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop (fn [_] {:status status :iter 4
                                          :history [{:appended-seq 11} {:appended-seq 13}]
                                          :carry {:under-repair corrected-baseline}})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ kind] (if (= :baseline kind) corrected-baseline a-design))
                  ws/entries-of (fn [_ _ kind] (if (= :baseline-review kind) reviews []))
                  stages/cited-baseline (fn [_ _] surveyed)
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  ws/append-entry! (fn [_ _ _ _] "/e")
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! prompt first-message)
                                  (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                        (pr-str {:record (assoc a-design :baseline {:seq 11 :relation :extends :note "n"})}))
                                  {:num-turns 1}))]
      [(run record/design-amend-stage
            (assoc (ctx :findings [])
                   :record (decision :resurvey
                                     :findings [{:claim-id "c1" :claim "The fallback supplies no landing."
                                                 :cites ["[c1] A restart forgets it and bar reads only the latest landing from Control."]}])))
       @prompt])))

(deftest a-resurvey-that-gave-up-after-correcting-the-premise-goes-on-to-the-design-amend
  ;; design-loop-ad8d07de and -6c2fed6e: the clause the round refuted was repaired and confirmed,
  ;; the nested loop then stalled on a clause the round never cited, and the run ended with the
  ;; design findings it also made unamended.
  (let [[out prompt] (resurvey-ending :no-progress gave-up-after-correcting)]
    (is (nil? (:status out)) "the round goes on to amend the design")
    (is (= :corrected (:resurvey-outcome out)))
    (is (= ["c1#3"] (get-in out [:resurvey-run :remainder])))
    (is (str/includes? prompt "Set :baseline :seq to 11"))
    (is (str/includes? prompt "c1#3: state = essential") "the amender is told what stays open")))

(deftest a-resurvey-that-gave-up-stays-terminal-unless-it-corrected-what-the-round-cited
  (testing "the clause the round cited is what stays open"
    (let [cited-open (assoc-in gave-up-after-correcting [2 :clause-readings "c1#2"]
                               {:ruling :false :text "A restart forgets it and bar reads only the latest landing from Control."})]
      (is (= :resurvey-no-progress (:status (first (resurvey-ending :no-progress cited-open)))))))
  (testing "no judge confirmed the premise as amended"
    (is (= :resurvey-no-progress
           (:status (first (resurvey-ending :no-progress (vec (remove :confirmed gave-up-after-correcting))))))))
  (testing "an ending that asks something of a reader"
    (is (= :resurvey-asked (:status (first (resurvey-ending :asked gave-up-after-correcting)))))))

(deftest re-surveying-is-not-capped
  ;; A re-survey is only half a repair: the design is re-stated against the
  ;; corrected baseline afterwards, so every cycle changes the record the next
  ;; round judges. A count would stop the loop while it was still making
  ;; progress, which is the one thing a convergence loop must not do — the
  ;; engine's stall detector is what ends a run that has stopped getting
  ;; anywhere.
  (let [nested (atom 0)]
    (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop (fn [_] (swap! nested inc) {:status :sufficient})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] nil)
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  agent/launch! (launches/as-answer (fn [_] {:num-turns 0}))]
      (doseq [prior (range 5)]
        (let [hist (vec (repeat prior {:resurveyed :sufficient}))
              out  (run record/design-amend-stage
                        (assoc (ctx :findings [] :history hist) :record (decision :resurvey)))]
          (is (not= :resurvey-exhausted (:status out))
              (str "descent " (inc prior) " must still be allowed to run"))))
      (is (= 5 @nested) "every one of them reached the baseline loop"))))

;; ── Driven by the engine ────────────────────────────────────────────────────

(deftest the-pipeline-clears-the-design-once-nothing-derivable-is-left
  (let [round (atom 0)]
    (with-redefs [record/design-decision!
                  (fn [_] (if (= 1 (swap! round inc))
                            (decision :amend :findings [{:cites ["c"] :claim "x"}])
                            (decision :proceed)))
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-design)
                  stages/cited-baseline (fn [_ _] nil)
                  stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                  ws/append-entry! (fn [_ _ _ _] 5)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                        (pr-str {:record a-design}))
                                  {:num-turns 3}))]
      (let [out (clearing #(rloop/run-loop {:run-id "r-design" :cwd "/w"
                                            :pipeline record/design-pipeline
                                            :finding-key record/design-finding-key}))]
        (is (= :cleared (:status out)))
        (is (= 3 (:iter out)) "the amendment's proceed is read a second time before it stands")))))

(deftest an-amender-that-changes-nothing-stalls-instead-of-spinning
  (with-redefs [record/design-decision! (fn [_] (decision :amend))
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] a-design)
                stages/cited-baseline (fn [_ _] nil)
                stages/working-copy-state (fn [_] {:identity "t" :entries {}})
                ws/append-entry! (fn [_ _ _ _] 5)
                agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                      (pr-str {:record a-design}))
                                {:num-turns 3}))]
    (let [out (rloop/run-loop {:run-id "r-stall-design" :cwd "/w"
                               :pipeline record/design-pipeline
                               :finding-key record/design-finding-key})]
      (is (= :no-progress (:status out))))))

;; ── The prompt ──────────────────────────────────────────────────────────────

(deftest the-design-amend-prompt-names-the-cheap-wrong-answer-in-its-own-vocabulary
  (let [p (record/design-amend-prompt
           {:design a-design :recommend :amend :reason "r"
            :raised [(check :relation-honest :broken)]
            :findings [{:cites ["c"] :claim "x"}]
            :out-path "/run/a.edn"})]
    (is (str/includes? p "make the record TRUE"))
    (is (str/includes? p "It is NOT to make the\nchecks pass"))
    (is (str/includes? p "softening :revisit to :within"))
    (is (str/includes? p "1. relation-honest"))
    (is (str/includes? p "IF A NUMBERED LINE IS WRONG ABOUT THE CODE"))))

(deftest the-design-amender-numbers-a-defect-that-broke-no-check
  ;; Disputes are made BY NUMBER against the lines as they were listed, so a finding left
  ;; out of the numbering is one the amender can neither answer nor object to — and the
  ;; line has to say which claim it is about, since that is the finding's whole identity.
  (let [p (record/design-amend-prompt
           {:design a-design :recommend :amend :reason "r"
            :raised [(check :relation-honest :broken)
                     {:claim-ids ["consistency-reported"]
                      :claim "the record reports a consistency it also says it cannot reach"}]
            :out-path "/run/a.edn"})]
    (is (str/includes? p "1. relation-honest"))
    (is (str/includes? p "2. consistency-reported — the record reports a consistency"))
    (is (str/includes? p "breaks none of them")
        "the amender is told which kind of line it is reading")))

(deftest the-design-amender-is-given-the-baseline-amenders-rule-for-an-elements-id
  (doseq [declared? [true false]]
    (is (str/includes? (record/design-amend-prompt
                        {:design a-design :recommend :amend :reason "r"
                         :raised [(check :relation-honest :broken)]
                         :out-path "/run/a.edn" :declared? declared?})
                       (#'record/element-id-rule declared?))
        (str "declared? " declared?))))

(deftest a-failed-resurvey-carries-its-reason-out-of-the-nested-loop
  ;; Seen live: the terminal said :resurvey-amend-invalid and stopped. A reader
  ;; cannot act on a refusal whose reason stayed inside a loop they never saw.
  (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})
                rloop/run-loop (fn [_] {:status :amend-invalid
                                        :amend-error "{:at [\"disallowed key\"]}"})
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] a-design)
                stages/cited-baseline (fn [_ _] {:format :baseline :seq 8})]
    (let [out (run record/design-amend-stage
                   (assoc (ctx :findings []) :record (decision :resurvey)))]
      (is (= :resurvey-amend-invalid (:status out)))
      (is (= "{:at [\"disallowed key\"]}" (:amend-error out))))))

(deftest a-resurvey-that-leaves-less-than-a-round-launches-no-amender
  (let [launched (atom 0)
        go (fn [left-ms]
             (with-redefs-fn {#'record/resurvey! (fn [c] (assoc c :resurveyed-baseline {:seq 9}))
                              #'record/amend-design! (fn [c & _] (swap! launched inc) c)
                              #'stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])}
               #(binding [nido.review.launch/*deadline-ms* (+ (System/currentTimeMillis) left-ms)
                          nido.review.launch/*deadline-source* :turn-deadline]
                  (run record/design-amend-stage
                       (assoc (ctx :findings [] :shortest-round-ms 600000)
                              :record (decision :resurvey))))))]
    (testing "two minutes after the re-survey, against a ten-minute round"
      (let [out (go 120000)]
        (is (= :timed-out (:status out)) "the run ends on the terminator the loop already has")
        (is (zero? @launched) "an amender the clock would kill records nothing")
        (is (str/includes? (:error out) "cut to its core turn's deadline"))))
    (testing "a re-survey that leaves a round's worth goes on to the amender"
      (is (nil? (:status (go 3600000))))
      (is (= 1 @launched)))))

(deftest a-round-needs-one-launch-s-budget-where-no-earlier-run-says-otherwise
  (is (= 1800000 (record/round-need-ms nil :design 1800000))))

(deftest the-judge-prompt-and-its-schema-agree-about-a-finding-with-no-check
  ;; Two documents the same judge reads in one call, and they disagreed: the schema's
  ;; check enum admits "" for a finding bearing on none of the four, while the prompt said
  ;; every finding names the check it shows broken. The judge produced check-less findings
  ;; anyway — the settled-claims block asks for exactly that shape — so what the
  ;; contradiction bought was a prompt nobody could follow.
  (let [enum (->> (json/parse-string
                   (slurp (jio/resource "review/design_decision_schema.json")) true)
                  :properties :findings :items :properties :check :enum)
        p    (record/design-prompt {:design a-design})]
    (is (contains? (set enum) "") "the schema is the half that was right")
    (is (not (str/includes? p "every\nfinding names the check it shows broken")))
    (is (str/includes? p "leaves check empty")
        "and the prompt now says what the schema admits")))

;; ── What a declared relation actually says ──────────────────────────────────

(deftest a-declared-relation-is-shown-with-what-makes-it-checkable
  ;; relation-honest is entirely about these two declarations, and the prompt
  ;; rendered each as a bare keyword. Watched: a design declared :revisit and
  ;; named the two properties it breaks — in the field the closed schema
  ;; requires them in, so it could not have been appended without them — and the
  ;; round reported it as failing to name them, three rounds running, sending
  ;; the amender to rewrite the field it already occupied.
  (let [d (assoc a-design
                 :standing {:relation :challenges :note "the stance is wrong here"
                            :principles ["one" "two"]}
                 :baseline {:seq 3 :relation :revisit
                            :breaks ["aggregate-is-the-only-summing-path"]
                            :note "the boundary has to move"})
        p (record/design-prompt {:design d})]
    (testing "the baseline declaration"
      (is (str/includes? p "Declared against the baseline: revisit"))
      (is (str/includes? p "breaks: aggregate-is-the-only-summing-path"))
      (is (str/includes? p "because: the boundary has to move")))
    (testing "the stance declaration"
      (is (str/includes? p "Declared against the stance: challenges"))
      (is (str/includes? p "principles: one; two"))
      (is (str/includes? p "because: the stance is wrong here")))))

(deftest a-judging-round-is-shown-no-provenance
  ;; The rule the two judging prompts kept by accident. Both transcribed a record
  ;; field by field and never reached for :supersedes, so nothing said the
  ;; omission was intended — and an amendment is the first thing on this arc that
  ;; carries a delta at all. A round told it is looking at an amendment judges the
  ;; delta: it reads a small change as small and stops asking whether the whole
  ;; record still serves the goal that moved.
  (let [d (assoc a-design :supersedes {:seq 41 :why "the goal moved"})
        b {:format :baseline :area "the arc" :bounded-by "the vocabulary"
           :supersedes {:seq 40 :why "corrected against the code"}}]
    (testing "the decision prompt"
      (let [p (record/design-prompt {:design d :baseline b})]
        (is (not (str/includes? p "41")))
        (is (not (str/includes? p "the goal moved")))
        (is (not (str/includes? p "corrected against the code")))
        (is (str/includes? p "rounding moves to one point")
            "and the record itself is still shown — this withholds provenance,
             not the subject")))
    (testing "the verification prompt"
      (let [p (record/baseline-prompt {:baseline b})]
        (is (not (str/includes? p "corrected against the code")))
        (is (str/includes? p "the arc")
            "same: the area is shown, that it replaced an earlier survey is not")))))

(deftest an-extends-declaration-says-where-it-lands
  (let [d (assoc a-design :baseline {:seq 3 :relation :extends
                                     :at "the lens registry" :note "a new lens"})
        p (record/design-prompt {:design d})]
    (is (str/includes? p "at: the lens registry"))))

(deftest a-declaration-with-nothing-to-qualify-it-renders-bare
  ;; :within needs no note and usually carries none; a label with nothing after
  ;; it would read as a field the author left empty.
  (let [d (assoc a-design :baseline {:seq 3 :relation :within})
        p (record/design-prompt {:design d})]
    ;; The line ends right after the relation. Checked that way rather than by
    ;; the absence of "because:", which the stance declaration also uses.
    (is (str/includes? p "Declared against the baseline: within\n"))
    (is (not (str/includes? p "breaks:")))
    (is (not (str/includes? p "at:")))))

;; ── A round names the run that appended it ───────────────────────────────────

(deftest a-decision-names-the-run-that-appended-it
  (let [appended (atom [])]
    (with-redefs [record/design-decision! (fn [_] (decision :amend :checks [(check :goal-served :broken)]
                                                            :findings [{:cites ["c"] :claim "x" :check :goal-served}]))
                  record/append! (fn [_ r] (swap! appended conj r) nil)]
      (run record/design-judge-stage (ctx))
      (is (= ["r1"] (mapv :run-id @appended)))
      (is (not-any? :within-run @appended) "a design run is nested in nothing"))))

(deftest a-rounds-outcome-is-left-unnamed
  ;; An outcome is why there is no record; it is not appended as one, and stamping it would make it
  ;; look like a decision.
  (let [appended (atom [])]
    (with-redefs [record/design-decision! (fn [_] {:outcome :codex-failed :detail "d"})
                  record/append! (fn [_ r] (swap! appended conj r) nil)]
      (run record/design-judge-stage (ctx))
      (is (every? #(not (contains? % :run-id)) @appended)))))

(deftest a-resurvey-is-told-the-design-run-it-is-nested-in
  (let [seen (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                  ws/latest-entry            (constantly a-design)
                  stages/cited-baseline   (constantly {:format :baseline})
                  tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
      (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"}))
      (is (= "design-loop-7" (:within-run @seen)))
      (is (str/starts-with? (:run-id @seen) "design-loop-7-resurvey-")))))

(deftest a-resurveys-events-go-to-the-design-runs-stream
  (let [seen (atom nil)
        kept (atom [])]
    (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                  ws/latest-entry            (constantly a-design)
                  stages/cited-baseline      (constantly {:format :baseline})
                  tree/reading               (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
      (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"
                                        :emit-within (fn [id e] (swap! kept conj [id e]))}))
      ((:emit @seen) {:event :run-started})
      (is (= [[(:run-id @seen) {:event :run-started}]] @kept)
          "the nested loop's events are the design run's, each naming the re-survey that emitted it"))))

;; ── A re-survey that cannot pass by carrying ────────────────────────────────
;;
;; Three runs on one workstream refuted a baseline claim, re-surveyed, and had the nested loop find
;; every subject settled and carry an old review with no judge. The amender was then told the
;; baseline "now holds", and the next round re-found the refutation verbatim.

(def ^:private a-finding-against-c1
  {:claim-ids ["c1"] :claim "the unlocked read answers nil while a fenced leg still holds the row"
   :evidence ["src/x.clj:9"]})

(def ^:private a-decision-refuting-c1
  "The decision whose :premise-rulings say which premises the round refuted — the one reading of it."
  {:format :design-decision :recommend :resurvey
   :premise-rulings [{:id "c1" :ruling :refuted :reason "r"}]
   :findings [a-finding-against-c1 {:claim-ids ["design-own"] :claim "the design's own claim"}]})

(def ^:private a-design-resting-on-c1
  (assoc a-design :summary "rounding moves to one point, which [c1] makes the only place to put it"))

(deftest a-resurvey-reports-what-its-nested-loop-did-whatever-it-ended-on
  ;; 6c2fed6e, ad8d07de, 5b3db7e5: the amend phase read only `:resurveyed`, though the nested loop
  ;; had run 4-6 rounds and appended baselines, and its arc was rebuilt by hand from its run dir.
  (doseq [[status nested] [[:no-progress {:status :no-progress :iter 4
                                          :history [{:iter 1 :amended? true :appended-seq 8}
                                                    {:iter 2 :amended? false}
                                                    {:iter 3 :amended? true :appended-seq 11}]
                                          :unfixable [["c1"]]
                                          :veto {:changed? false :amended? true
                                                 :repeats [{:key ["c1"] :moved? false}]
                                                 :spent {"c1" 3}}}]
                           [:sufficient {:status :sufficient :iter 2
                                         :history [{:iter 1 :amended? true :appended-seq 8}]}]]]
    (testing (name status)
      (let [nested-id "design-loop-7-resurvey-1"
            entries   [{:format :baseline-review :seq 7 :run-id nested-id
                        :findings [{:claim-ids ["c1"] :claim "refuted"}] :confirmed ["c9"]}
                       {:format :baseline-review :seq 9 :run-id nested-id
                        :confirmed ["c1" "c9"]}
                       {:format :baseline-review :seq 12 :run-id nested-id
                        :findings [{:claim-ids ["c1"] :claim "refuted again"}] :spent {"c1" 3 "c9" 1}}
                       {:format :baseline-review :seq 3 :run-id "another-run"
                        :findings [{:claim-ids ["c1"] :claim "an earlier run's"}]}]]
        (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                      ws/latest-entry            (constantly a-design-resting-on-c1)
                      stages/cited-baseline      (constantly corrected-baseline)
                      ws/entries-of              (fn [_ _ kind] (when (= :baseline-review kind) entries))
                      tree/reading               (fn [_ _ cwd _] {:dir cwd})
                      rloop/run-loop             (constantly nested)]
          (let [out (#'record/resurvey!
                         (ctx :config {:cwd "/w" :run-id "design-loop-7"}
                              :appended-seq 14 :record a-decision-refuting-c1
                              :findings [a-finding-against-c1]))
                r   (:resurvey-run out)]
            (is (= {:run-id nested-id :status (name status) :rounds (:iter nested)}
                   (select-keys r [:run-id :status :rounds])))
            (is (= (vec (keep :appended-seq (:history nested))) (:amended-seqs r))
                "the baselines its amendments appended, by seq")
            (is (= {"c1" "F,C,F"} (:readings r))
                "each reading of the subjects it was narrowed to, from its own reviews alone")
            (is (= {"c1" 3} (:spent r)) "and how spent they are, not the rest of the survey's")
            (is (= (:unfixable nested) (:unfixable r)))
            (is (= (:veto nested) (:veto r)) "the stall check's last reading, which decided a :no-progress")))))))

(deftest a-resurvey-hands-the-nested-loop-the-baseline-claims-it-refuted
  (let [seen (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                  ws/latest-entry            (constantly a-design-resting-on-c1)
                  stages/cited-baseline   (constantly corrected-baseline)
                  tree/reading (fn [_ _ cwd _] {:dir cwd})
                  rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
      (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"}
                               :appended-seq 14 :record a-decision-refuting-c1
                               :findings [a-finding-against-c1
                                          {:claim-ids ["design-own"] :claim "the design's own claim"}]))
      (is (= #{"c1"} (set (keys (:refuted @seen))))
          "only the cited baseline's claims: a finding about the design is not the baseline's to answer")
      (is (= {:ws-id "ws-1" :seq 14} (select-keys (get-in @seen [:refuted "c1"]) [:ws-id :seq]))
          "named as the decision that found it, so a judge confirming past it records an overturn")
      (is (= ["src/x.clj:9"] (get-in @seen [:refuted "c1" :finding :evidence])))
      (is (= #{"c1"} (:only @seen)) "and the nested round re-checks that premise and no other")))
  (testing "a refuted survey claim the design does not rest on is no premise, and is not handed on"
    (let [seen (atom nil)]
      (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                    ws/latest-entry            (constantly a-design)
                    stages/cited-baseline   (constantly corrected-baseline)
                    tree/reading (fn [_ _ cwd _] {:dir cwd})
                    rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
        (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"}
                                 :appended-seq 14 :record a-decision-refuting-c1
                                 :findings [a-finding-against-c1]))
        (is (empty? (:refuted @seen))))))
  (testing "a premise finding filed under the design's claim is found by the premise its cites quote"
    ;; acabc5: the finding cited 'Baseline [editor-values-live-in-signals]' with no claim id, and
    ;; the nested loop was handed nothing to re-read.
    (let [seen (atom nil)
          by-cites {:claim-ids ["design-own"] :claim "x" :evidence ["src/x.clj:12"]
                    :cites ["Baseline [c1] the unlocked read answers nil"]}]
      (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                    ws/latest-entry            (constantly a-design-resting-on-c1)
                    stages/cited-baseline   (constantly corrected-baseline)
                    tree/reading (fn [_ _ cwd _] {:dir cwd})
                    rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
        (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"}
                                 :appended-seq 14
                                 :record (assoc a-decision-refuting-c1 :findings [by-cites])
                                 :findings [by-cites]))
        (is (= #{"c1"} (set (keys (:refuted @seen)))))
        (is (= ["src/x.clj:12"] (get-in @seen [:refuted "c1" :finding :evidence]))
            "handed the finding that quoted it, not only the ruling's reason"))))
  (testing "with no premise refuted, the survey subjects the findings name, elements included"
    (let [seen   (atom nil)
          survey {:format :baseline :seq 11
                  :model {:elements [{:id "m" :sort :module :hides "how totals round"}
                                     {:id "other" :sort :module :hides "how lines load"}
                                     {:id "bare" :sort :operation}]
                          :claims [{:id "c1" :about ["m"] :statement "s" :evidence {:by :round}}
                                   {:id "c2" :about ["m"] :statement "s" :evidence {:by :round}}]}}
          run    (fn [findings]
                   (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                                 ws/latest-entry            (constantly a-design)
                                 stages/cited-baseline      (constantly survey)
                                 tree/reading (fn [_ _ cwd _] {:dir cwd})
                                 rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :no-progress})]
                     (#'record/resurvey!
                      (ctx :config {:cwd "/w" :run-id "design-loop-7"} :appended-seq 14
                           :record {:format :design-decision :recommend :resurvey
                                    :premise-rulings [{:id "c2" :ruling :confirmed}]
                                    :findings findings}))
                     @seen))
          out    (run [{:claim-id "m" :claim "it hides nothing" :evidence ["src/m.clj:3"]}
                       {:claim-id "design-own" :claim "x" :cites ["[c1] s"]}])]
      (is (= #{"m" "c1"} (:only out) (set (keys (:refuted out)))))
      (is (= ["src/m.clj:3"] (get-in out [:refuted "m" :finding :evidence])))
      (is (empty? (:only (run [{:claim-id "bare" :claim "it is not there"}])))
          "a subject no judge can rule on narrows nothing: every check would be held outside")))
  (testing "and nothing when the round named no claim of the baseline"
    (let [seen (atom nil)]
      (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                    ws/latest-entry            (constantly a-design)
                    stages/cited-baseline   (constantly corrected-baseline)
                    tree/reading (fn [_ _ cwd _] {:dir cwd})
                    rloop/run-loop             (fn [cfg] (reset! seen cfg) {:status :no-progress})]
        (#'record/resurvey! (ctx :config {:cwd "/w" :run-id "design-loop-7"} :findings []))
        (is (nil? (:refuted @seen)))))))

(deftest the-amender-is-told-what-the-re-survey-actually-did
  (let [prompt-for (fn [out]
                     (second (with-resurvey {:out out}
                                            (assoc (ctx :findings [a-finding-against-c1])
                                                   :record (decision :resurvey)))))]
    (testing "a baseline the nested loop appended is the corrected one"
      (let [p (prompt-for {:status :sufficient :carry {:under-repair corrected-baseline}})]
        (is (str/includes? p "re-surveyed and corrected"))
        (is (str/includes? p "Set :baseline :seq to 11"))))
    (testing "a judge that upheld the cited baseline corrected nothing, and is not said to have"
      (let [p (prompt-for {:status :sufficient
                           :record {:format :baseline-review :verdict :sufficient}})]
        (is (not (str/includes? p "corrected baseline")))
        (is (not (str/includes? p "now holds")))
        (is (str/includes? p "keep :baseline :seq where it is"))))
))

(deftest a-resurvey-no-judge-read-ends-the-run-before-the-amender
  ;; acabc5: the nested loop carried an old review as sufficient, the amender disputed the finding,
  ;; and the next round withdrew it as "a baseline defect" while the baseline still held the false
  ;; clause. A premise nobody re-checked is not one a design amendment can stand on.
  (let [round   (fn [out]
                  (with-resurvey {:out out}
                                 (assoc (ctx :findings [a-finding-against-c1])
                                        :record (decision :resurvey))))
        [carried prompt] (round {:status :sufficient
                         :record {:format :baseline-review :verdict :sufficient :carried-from 52}})]
    (is (= :resurvey-carried (:status carried)))
    (is (nil? prompt) "no amender was launched")
    (is (= :stop (:control carried)))
    (is (= [:carried] (map :resurveyed (:history carried))) "the round is still recorded")
    (testing "a re-survey a judge read goes on to the amender"
      (is (some? (second (round {:status :sufficient
                                 :record {:format :baseline-review :verdict :sufficient}})))))))

;; ── What a run's rounds did ──────────────────────────────────────────────────

(deftest the-figures-are-read-off-the-decisions-a-run-appended
  (let [d  (fn [& checks] {:format :design-decision :checks (vec checks)})
        es [(d (check :relation-honest :broken) (check :stratified :broken))
            ;; a round that proceeds: the report drops this, the decision keeps it
            (d (check :decomposable :broken) (check :goal-served :held))
            (d (check :stratified :broken))]
        f  (record/run-figures es)]
    (is (= 3 (:decisions f)))
    (is (= {:derived 2 :held 0 :underivable 0 :broken 2 :alone 1 :at-end true}
           (get-in f [:checks :stratified])))
    (is (= {:derived 1 :held 0 :underivable 0 :broken 1 :alone 1 :at-end false :cleared :reread}
           (get-in f [:checks :decomposable]))
        "a check a proceeding round broke is counted")
    (is (= {:derived 1 :held 0 :underivable 0 :broken 1 :alone 0 :at-end false :cleared :reread}
           (get-in f [:checks :relation-honest])))
    (is (= {:derived 1 :held 1 :underivable 0 :broken 0 :alone 0 :at-end false}
           (get-in f [:checks :goal-served]))
        "a check that only ever held still has a row, or a clean run prints what a run that derived nothing prints")))

(deftest a-clean-runs-figures-say-what-it-answered
  (let [d (fn [& checks] {:format :design-decision :checks (vec checks)})
        f (record/run-figures [(d (check :stratified :held) (check :relation-honest :underivable))])]
    (is (seq (:checks f)) "four held checks and none derived must not print the same empty map")
    (is (= 1 (get-in f [:checks :stratified :held])))
    (is (= 1 (get-in f [:checks :relation-honest :underivable]))
        "an underivable check is the status most worth watching across runs")))

(deftest a-claim-refuted-with-no-check-broken-is-counted
  (let [d (fn [findings & checks] {:format :design-decision :checks (vec checks) :findings findings})
        f (record/run-figures [(d [{:check :stratified :claim-id "c1"} {:claim-id "c2"}]
                                  (check :stratified :broken))
                               (d [{:claim-id "c2"}] (check :stratified :held))])]
    (is (= {:broken 2 :alone 1 :at-end true} (get-in f [:claims "c2"]))
        "a run whose only defect was a check-less refutation read as a clean one")
    (is (= 0 (get-in f [:checks :stratified :alone]))
        "a check is not the only defect of a round that also refuted a claim")))

(deftest a-claim-filed-under-a-broken-check-is-counted-under-it
  ;; agentic-rag: the claims on both goal-served findings carried the run, and the figures named
  ;; only the check — and called a claim repaired whose substance the last breach still carried.
  (let [d (fn [findings & checks] {:format :design-decision :checks (vec checks) :findings findings})
        f (record/run-figures [(d [{:check :goal-served :claim-id "legacy-set"}]
                                  (check :goal-served :broken))
                               (d [{:claim-id "atomic-blocks"}] (check :goal-served :held))
                               (d [{:check :goal-served :claim-id "atomic-blocks"}
                                   {:check :goal-served :claim-id "legacy-set"}]
                                  (check :goal-served :broken))])]
    (is (= {:broken 2 :alone 0 :at-end true :under {:goal-served 2}} (get-in f [:claims "legacy-set"]))
        "a claim behind a broken check is the defect the check stands for; counted only as the check, which claim carried the run has to be recounted from the report")
    (is (= {:broken 2 :alone 1 :at-end true :under {:goal-served 1}} (get-in f [:claims "atomic-blocks"]))
        "a claim whose substance moved into the final breach is not clear at the end")))

(deftest a-cleared-check-says-how-it-cleared
  (let [d (fn [seq recommend findings & checks]
            {:format :design-decision :design-seq seq :recommend recommend :asks "q"
             :checks (vec checks) :findings findings})]
    (testing "its claim went on broken under another check"
      ;; explore/student: routing-coherent broke on a claim, the amend touched only :breaks, and the
      ;; next round filed the same claim under goal-served — and the figures read routing repaired.
      (let [f (record/run-figures [(d 1 :amend [{:check :routing-coherent :claim-id "drained"}]
                                      (check :routing-coherent :broken) (check :goal-served :held))
                                   (d 2 :amend [{:check :goal-served :claim-id "drained"}]
                                      (check :routing-coherent :held) (check :goal-served :broken))])]
        (is (= {:cleared :moved :moved-to [:goal-served]}
               (select-keys (get-in f [:checks :routing-coherent]) [:cleared :moved-to]))
            "a check whose claim only changed handle was not repaired, and must not read as if it were")))
    (testing "an amendment intervened"
      (let [f (record/run-figures [(d 1 :amend [{:check :stratified :claim-id "c"}] (check :stratified :broken))
                                   (d 2 :proceed [] (check :stratified :held))])]
        (is (= :amended (get-in f [:checks :stratified :cleared])))))
    (testing "the same record read again"
      (let [f (record/run-figures [(d 1 :amend [{:check :stratified :claim-id "c"}] (check :stratified :broken))
                                   (d 1 :proceed [] (check :stratified :held))])]
        (is (= :reread (get-in f [:checks :stratified :cleared]))
            "a check nothing amended cleared on the judge's say-so; reading it as repaired hides the variance")))
    (testing "the last decision asks about it"
      ;; agentic-rag: goal-served broke on whole-block reads, then held while the decision asked
      ;; whether whole-block reads were allowed — the figures read it repaired.
      (let [f (record/run-figures [(d 1 :amend [{:check :goal-served :claim-id "whole-block-reads"}]
                                      (check :goal-served :broken))
                                   (d 2 :ask [] (check :goal-served :held))])
            g (record/run-figures [(d 1 :amend [{:check :goal-served :claim-id "edges"}]
                                      (check :goal-served :broken))
                                   (d 2 :ask [{:claim-id "edges" :claim "x" :for-person true}]
                                      (check :goal-served :held))])]
        (is (= :amended (get-in f [:checks :goal-served :cleared]))
            "an ask about something else does not make a check the person's")
        (is (= :asked (get-in g [:checks :goal-served :cleared]))
            "a check broken on what the decision asks a person is waiting on them, not repaired")
        (is (= :asked (get-in (record/run-figures
                               [(d 1 :amend [{:check :goal-served :claim-id "edges"}] (check :goal-served :broken))
                                (assoc (d 2 :ask [] (check :goal-served :held)) :asks "may edges be read whole?")])
                              [:checks :goal-served :cleared]))
            "the :asks naming the claim is the ask being about it")))
    (testing "a check never broken, or broken at the end, says nothing of clearing"
      (let [f (record/run-figures [(d 1 :amend [{:check :stratified :claim-id "c"}] (check :stratified :broken)
                                      (check :goal-served :held))])]
        (is (nil? (get-in f [:checks :stratified :cleared])))
        (is (nil? (get-in f [:checks :goal-served :cleared])))))))

(deftest a-check-held-over-a-finding-filed-under-it-counts-the-filing
  ;; agentic-rag R5: the finding was filed under routing-coherent, routing held, and the figures
  ;; read routing {:broken 0} as though nothing had been said of it.
  (let [f (record/run-figures [{:format :design-decision :checks [(check :routing-coherent :held)]
                                :findings [{:filed-under :routing-coherent :claim-id "retrieval" :claim "x"}]}])]
    (is (= 1 (get-in f [:checks :routing-coherent :filed])))
    (is (= {:routing-coherent 1} (get-in f [:claims "retrieval" :under])))))

(deftest a-check-ruled-otherwise-on-one-record-at-one-tree-is-a-flip
  ;; tool-call-wire-format: goal-served held in R4, R5, R6 and broke in R7, all at one record and
  ;; one tree, and the figures read a plain :broken 1.
  (let [d (fn [seq id status] {:format :design-decision :seq seq :design-seq 53 :code-identity id
                               :checks [(check :goal-served status)]})
        f (record/run-figures [(d 1 "t" :held) (d 2 "t" :held) (d 3 "t" :held) (d 4 "t" :broken)
                               (d 5 "u" :held)])]
    (is (= {:goal-served {:held->broken 1}} (:check-flips f))
        "the judge's variance must be told from a defect an amendment introduced")))

(deftest a-check-broken-only-to-ask-a-person-is-no-flip
  ;; 5d4084: round 1 filed its person question under goal-served, round 2 filed the same question
  ;; under no check and derived goal-served held, and the figures read a broken->held flip.
  (let [d (fn [seq status findings] {:format :design-decision :seq seq :design-seq 53 :code-identity "t"
                                     :recommend :ask :checks [(check :goal-served status)] :findings findings})
        q {:claim-id "edges" :claim "may edges be read whole?" :for-person true}]
    (is (nil? (:check-flips (record/run-figures [(d 1 :broken [(assoc q :check :goal-served)])
                                                  (d 2 :held [q])])))
        "one question asked twice is not the judge changing its mind about the check")
    (is (= {:goal-served {:broken->held 1}}
           (:check-flips (record/run-figures [(d 1 :broken [{:check :goal-served :claim-id "edges" :claim "x"}])
                                              (d 2 :held [])])))
        "a check broken on a defect and then held is still a flip")))

(deftest a-claim-refuted-under-a-check-the-decision-held-is-counted
  (let [d (fn [findings & checks] {:format :design-decision :checks (vec checks) :findings findings})
        f (record/run-figures [(d [{:check :stratified :claim-id "c1"}]
                                  (check :stratified :held) (check :goal-served :broken))
                               (d [{:check :relation-honest :claim-id "c2"}]
                                  (check :relation-honest :underivable))])]
    (is (= {:broken 1 :alone 0 :at-end false :under {:stratified 1}} (get-in f [:claims "c1"]))
        "a refutation the amender repaired must not vanish from the figures for naming a held check")
    (is (= {:broken 1 :alone 0 :at-end true :under {:relation-honest 1}} (get-in f [:claims "c2"]))
        "a claim is counted whatever check it is filed under, an underivable one included")
    (is (= 0 (get-in f [:checks :stratified :broken])) "and the check it named stays held")))

(deftest a-proceed-carrying-a-question-is-counted-as-asking
  ;; impl-br-5702: a proceed over a design owing a grant stopped for a person every round, and the
  ;; figures read :asks {:rounds 1 :at-end false}; wider-activation printed no :asks at all.
  (let [d (fn [recommend asks & checks]
            (cond-> {:format :design-decision :recommend recommend :checks (vec checks)}
              asks (assoc :asks asks)))
        f (record/run-figures [(d :amend "lock risk or saving?" (check :goal-served :broken))
                               (d :proceed "lock risk or saving?" (check :goal-served :held))
                               (d :proceed "is the :revisit worth it?" (check :goal-served :held))])]
    (is (= {:carried 3 :recommended-ask 0 :at-end true :proceeding 2 :backed 1
            :question "is the :revisit worth it?"}
           (:asks f))
        "how often a design stops at a person, not only how often a judge recommended :ask")
    (is (= [:carried :recommended-ask] (take 2 (keys (:asks f))))
        "a run whose every decision carried a question does not open on a zero")))

;; design-loop-59390625: the run ended :asked over the amender's :out-of-reach after a judge
;; recommended :amend, carrying the question, and the figures said :at-end false.
(deftest a-run-ending-on-any-decision-that-carries-a-question-ends-asking
  (is (true? (get-in (record/run-figures [{:format :design-decision :recommend :ask :asks "q?"}
                                          {:format :design-decision :recommend :amend :asks "q, once repaired?"}])
                     [:asks :at-end])))
  (is (false? (get-in (record/run-figures [{:format :design-decision :recommend :ask :asks "q?"}
                                           {:format :design-decision :recommend :proceed}])
                      [:asks :at-end]))
      "a question an earlier round asked and the last did not carry is not open at the end"))

;; design-loop-c76f3334: separation-holds read {:broken 0 :alone 1} though R7 refuted it, because
;; the same decision also asked about it.
(deftest a-claim-a-decision-both-asks-about-and-refutes-is-counted-both
  (let [f (record/run-figures [{:format :design-decision :recommend :ask :asks "which?"
                                :checks [(check :goal-served :broken)]
                                :findings [{:check :goal-served :claim-id "sep" :for-person true}
                                           {:claim-id "sep" :claim "the seam leaks"}]}])]
    (is (= {:broken 1 :alone 1 :at-end true :asked 1 :asked-at-end true}
           (dissoc (get-in f [:claims "sep"]) :under)))))

;; design-loop-d7c4c8f7: the second reading filed its question under no claim, and the claim the
;; first reading asked about read {:asked 1 :asked-at-end false}.
(deftest a-second-reading-s-ask-is-about-the-claims-it-carried
  (let [f (record/run-figures
           [{:format :design-decision :recommend :ask :asks "may the criterion change?"
             :checks [(check :goal-served :broken)]
             :findings [{:check :goal-served :claim-id "ctx" :for-person true}]}
            {:format :design-decision :recommend :ask :asks "the finish line still says…"
             :checks [(check :goal-served :broken)]
             :findings [{:check :goal-served :for-person true}]
             :asks-about ["ctx" "ctx#2" "m-element"]}])]
    (is (= {:broken 0 :alone 0 :at-end false :asked 2 :asked-at-end true}
           (dissoc (get-in f [:claims "ctx"]) :under)))
    (is (nil? (get-in f [:claims "m-element"]))
        "an id no finding of the run named as a claim is not read as one")))

(deftest an-amendment-no-judge-read-is-not-broken-at-the-end
  ;; commit-msg-gate: relation-honest was repaired by the amendment after the last decision and
  ;; the figures still said :at-end true.
  (let [f (record/run-figures [{:format :design-decision :seq 15 :recommend :amend
                                :checks [(check :relation-honest :broken)]
                                :findings [{:check :relation-honest :claim-id "c1" :claim "x"}]}]
                              nil nil {17 #{"c1"}})]
    (is (= 17 (:amended-after f)))
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:checks :relation-honest]) [:at-end :amended-unjudged])))
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:claims "c1"]) [:at-end :amended-unjudged])))
    (is (true? (get-in (record/run-figures [{:format :design-decision :seq 15 :recommend :amend
                                             :checks [(check :relation-honest :broken)]}]
                                           nil nil {14 #{}})
                       [:checks :relation-honest :at-end]))
        "an amendment the last decision already read changes nothing")))

(deftest an-amendment-is-read-against-the-subjects-a-finding-is-about
  ;; design-loop-f4e81f7b: the amendment rewrote `shape` and an element's interface, and the
  ;; findings keyed `across-shape`, `across-<element>`, and one citing `across-shape#8`, still read
  ;; broken at the end.
  (let [d {:format :design-decision :seq 5 :recommend :amend
           :findings [{:claim-id "across-shape" :cites ["across-shape#8: stands unchanged"]}
                      {:claim-id "across-canvas.m/el" :cites ["across-canvas.m/el#1: interface"]}
                      {:claim-id "told" :cites ["told#1: quotes the words" "across-shape#8: unchanged"]}
                      {:claim-id "left" :cites ["left#1: never granted" "other#1: granted"]}]}
        f (record/run-figures [d] nil nil {6 #{"shape" "canvas.m/el"}})]
    (doseq [id ["across-shape" "across-canvas.m/el" "told"]]
      (is (= {:at-end false :amended-unjudged true}
             (select-keys (get-in f [:claims id]) [:at-end :amended-unjudged]))
          (str id " is about a subject the amendment rewrote")))
    (is (= {:at-end true} (select-keys (get-in f [:claims "left"]) [:at-end :amended-unjudged]))
        "a finding about nothing the amendment rewrote is still broken")))

;; design-loop-a8df2c74: the amendment repaired relation-honest by extending :baseline :breaks, as
;; ruled, and relation-honest and the claim its finding named still read broken at the end.
(deftest a-relation-honest-finding-is-amended-by-a-rewritten-baseline-citation
  (let [d {:format :design-decision :seq 4 :recommend :amend
           :checks [(check :relation-honest :broken) (check :goal-served :broken)]
           :findings [{:check :relation-honest :claim-id "refusals" :claim "omits the writer from :breaks"}
                      {:check :goal-served :claim-id "teardown" :claim "no blocker"}]}
        f (record/run-figures [d] nil nil {8 #{"baseline"}})]
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:checks :relation-honest]) [:at-end :amended-unjudged])))
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:claims "refusals"]) [:at-end :amended-unjudged])))
    (is (= {:at-end true} (select-keys (get-in f [:claims "teardown"]) [:at-end :amended-unjudged]))
        "a finding under another check is not about the citation")
    (is (= {:at-end true} (select-keys (get-in f [:checks :goal-served]) [:at-end :amended-unjudged]))))
  (let [f (record/run-figures [{:format :design-decision :seq 5 :recommend :ask :asks "which?"
                                :checks [(check :relation-honest :broken) (check :goal-served :broken)]
                                :findings [{:check :goal-served :claim-id "held" :for-person true}
                                           {:check :relation-honest :claim-id "held" :claim "drop x"}]}]
                              nil nil {8 #{"baseline"}})]
    (is (= {:at-end true} (select-keys (get-in f [:claims "held"]) [:at-end :amended-unjudged]))
        "a claim held for the person is not repaired by a rewritten citation")))

(deftest a-premise-a-later-baseline-review-confirmed-is-resurveyed-not-broken
  ;; design-loop-439379cb: the run re-surveyed the premise its last decision refuted, two baseline
  ;; reviews confirmed it, and the figures still said :at-end.
  (let [entries [{:format :design-decision :seq 31 :recommend :resurvey
                  :checks [(check :goal-served :broken)]
                  :findings [{:claim-id "premise" :claim "omits :merge"}
                             {:check :goal-served :claim-id "kept" :claim "contradicts entry 28"}]}
                 {:format :baseline-review :seq 30 :verdict :sufficient :confirmed ["kept"]}
                 {:format :baseline-review :seq 34 :verdict :sufficient :confirmed ["premise"]}]
        f (record/run-figures entries)]
    (is (= {:at-end false :resurveyed true}
           (select-keys (get-in f [:claims "premise"]) [:at-end :resurveyed])))
    (is (= {:at-end true} (select-keys (get-in f [:claims "kept"]) [:at-end :resurveyed]))
        "a confirmation the last decision already read clears nothing")
    (is (true? (get-in f [:checks :goal-served :at-end])))))

(deftest an-amendment-that-left-a-claim-in-the-judged-words-leaves-it-broken-at-the-end
  ;; design-loop-1c649648: the claim held for the person was put back verbatim, the amendment
  ;; rewrote another, and the figures called both amended, not re-judged.
  (let [f (record/run-figures [{:format :design-decision :seq 15 :recommend :amend
                                :checks [(check :relation-honest :broken) (check :goal-served :broken)]
                                :findings [{:check :relation-honest :claim-id "held" :claim "x"}
                                           {:check :goal-served :claim-id "rewritten" :claim "y"}
                                           {:claim-id "kept" :claim "z"}]}]
                              nil nil {17 #{"rewritten"}})]
    (is (= {:at-end true} (select-keys (get-in f [:claims "held"]) [:at-end :amended-unjudged])))
    (is (= {:at-end true} (select-keys (get-in f [:claims "kept"]) [:at-end :amended-unjudged])))
    (is (= {:at-end true} (select-keys (get-in f [:checks :relation-honest]) [:at-end :amended-unjudged]))
        "a check is amended through the claims filed under it")
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:claims "rewritten"]) [:at-end :amended-unjudged])))
    (is (= {:at-end false :amended-unjudged true}
           (select-keys (get-in f [:checks :goal-served]) [:at-end :amended-unjudged]))))
  (is (true? (get-in (record/run-figures [{:format :design-decision :seq 15 :recommend :amend
                                           :checks [(check :relation-honest :broken)]}]
                                         nil nil {17 #{}})
                     [:checks :relation-honest :at-end]))
      "a put-back that rewrote nothing leaves even a claim-less check broken"))

(deftest a-confirmation-a-later-reading-denied-is-counted-beside-the-confirmations
  ;; structure-deadline: :confirmed {set-store 3} beside :splits {set-store 1}, the R1 reading denied.
  (let [f (record/run-figures [{:format :design-decision :confirmed ["set-store"]}
                               {:format :design-decision :confirmed ["set-store"]
                                :contradicts-read-once [{:id "set-store" :seq 3}]}])]
    (is (= {"set-store" 2} (:confirmed f)))
    (is (= {"set-store" 1} (:contradicted f)) "so the confirmations that stood are the difference")))

(deftest a-claim-less-refutation-is-in-the-falsified-figures
  ;; title-row-embeddings: two of six findings named no claim, and :falsified listed four.
  (let [f (record/run-figures [{:format :baseline-review :verdict :falsified
                                :findings [{:claim-id "c1" :claim "x"} {:claim "no strata declared"}]}])]
    (is (= {"c1" 1 "the record" 1} (:falsified f)))))

(deftest what-a-decision-asked-a-person-is-counted-asked-not-broken
  ;; A run that ended on a question read `broken at the end` exactly like one that ended on an
  ;; unrepaired defect, and an underivable check carrying the ask read as not outstanding at all.
  (let [d (fn [recommend findings & checks]
            {:format :design-decision :recommend recommend :asks "scope?"
             :checks (vec checks) :findings findings})
        f (record/run-figures
           [(d :amend [{:claim-id "role" :claim "x"}] (check :goal-served :broken))
            (d :ask [{:claim-id "role" :claim "x" :for-person true}
                     {:check :stratified :claim-id "door" :for-person true}
                     {:claim "which scope?" :for-person true}]
               (check :stratified :broken) (check :goal-served :underivable))])]
    (is (= {:broken 1 :alone 0 :at-end false :asked 1 :asked-at-end true} (get-in f [:claims "role"]))
        "a claim the last decision asked about is outstanding as the person's, not broken")
    (is (= {:broken 0 :alone 0 :at-end false :asked 1 :asked-at-end true}
           (select-keys (get-in f [:checks :stratified]) [:broken :alone :at-end :asked :asked-at-end]))
        "a broken check whose every filing is the person's is asked, not broken")
    (is (true? (get-in f [:checks :goal-served :asked-at-end]))
        "an underivable check an :ask carries is what the run stopped on, so it is outstanding")
    (is (nil? (get-in f [:claims "the record"]))
        "a claim-less question is the ask itself, not a broken claim called `the record`")
    (is (= {:recommended-ask 1 :at-end true} (select-keys (:asks f) [:recommended-ask :at-end]))
        "a round that asked is counted whether or not it filed anything the question keys on")))

(deftest outstanding-splits-the-amenders-from-the-persons
  (let [dec {:format :design-decision :recommend :ask
             :checks [(check :stratified :broken) (check :goal-served :broken)]
             :findings [{:check :stratified :claim-id "a" :for-person true}
                        {:check :goal-served :claim-id "b"}]}]
    (is (= {:broken #{[:check :goal-served]} :asked #{[:check :stratified]}}
           (record/outstanding dec)))
    (is (= {:broken #{[:check :goal-served] [:check :stratified]} :asked #{}}
           (record/outstanding (assoc dec :recommend :amend)))
        "only an :ask hands anything to a person; on any other recommendation it is all the amender's")))

(deftest a-runs-figures-count-confirmations-and-who-judged
  (let [f (record/run-figures [{:format :baseline-review :verdict :sufficient :confirmed ["c1" "c2"]
                                :judged-by {:reviewer :claude :instead-of :codex}}
                               {:format :baseline-review :verdict :sufficient :confirmed ["c1"]
                                :judged-by {:reviewer :codex}}
                               {:format :baseline-review :verdict :sufficient}])]
    (is (= {"c1" 2 "c2" 1} (:confirmed f))
        "a clean baseline run says which subjects were checked, not only that it ended")
    (is (= {"claude for codex" 1 "codex" 1} (:judged-by f))
        "a comparison across runs has to be able to hold the instrument fixed")))

(deftest a-baseline-runs-figures-count-gaps-and-falsified-claims
  (let [es [{:format :baseline-review :verdict :insufficient
             :findings [{:blocks :relation-honest :cites ["a"] :claim "c" :needs "n"}]}
            {:format :baseline-review :verdict :falsified
             :findings [{:cites ["a"] :claim "c" :claim-id "one-gate"}]}
            {:format :baseline-review :verdict :sufficient}]
        f  (record/run-figures es)]
    (is (= 3 (:reviews f)))
    (is (= {:broken 1 :alone 1 :at-end false} (get-in f [:derivations :relation-honest])))
    (is (= {"one-gate" 1} (:falsified f)))))

(deftest a-gap-is-counted-under-the-derivation-it-blocks-whatever-the-verdict
  (let [f (record/run-figures
           [{:format :baseline-review :verdict :falsified
             :findings [{:blocks :relation-honest :cites ["a"] :claim "c" :needs "n" :claim-id "shape"}
                        {:blocks :goal-served :cites ["a"] :claim "c" :needs "n" :claim-id "shape"}
                        {:cites ["a"] :claim "c" :claim-id "one-gate"}]}])]
    (is (= #{:relation-honest :goal-served} (set (keys (:derivations f))))
        "two gaps blocking different derivations are two derivations, not one claim")
    (is (= {"one-gate" 1} (:falsified f)) "only a finding blocking no derivation is a falsified claim")))

(deftest a-design-amender-that-died-stops-on-the-launch-not-as-a-decline
  ;; design-loop-351cd37a, verbatim: one thinking block, seven output tokens, no result event —
  ;; reported :amend-noop with the amend phase ok.
  (let [[out appended] (with-amend {:launch {:exit-code 0 :num-turns nil}}
                                   (ctx :findings [(check :relation-honest :broken)]))]
    (is (= :amend-launch-failed (:status out)))
    (is (nil? appended))
    (is (str/includes? (:amend-error out) "ended with no result event"))))

(deftest a-round-is-judged-only-when-a-verdict-was-parsed
  ;; baseline-loop-f0fb8970 reported "1 rounds, 1 judged" over a codex failure: the judge launched,
  ;; and nothing it said was a verdict.
  (let [report {:rounds [{:phases [{:phase "judge" :verdict "sufficient"}]}
                         {:phases [{:phase "judge" :recommend "proceed"}]}
                         {:phases [{:phase "judge" :outcome "codex-failed"}]}
                         {:phases [{:phase "judge" :outcome "goal-superseded"}]}]}]
    (is (= 3 (record/judges-launched report)))
    (is (= 2 (record/rounds-judged report))
        "a launched judge with no verdict is counted launched and never judged")
    (is (zero? (record/rounds-judged nil)))))

(deftest a-run-that-launched-no-judge-counts-none
  (let [round (fn [outcome] {:phases [{:phase :judge :outcome outcome} {:phase :amend}]})]
    (is (= 2 (record/judges-launched {:rounds [(round nil) (round "codex-failed")]}))
        "a verdict and a failed judge were both launched")
    (is (= 1 (record/judges-launched {:rounds [(round nil) (round "reviewer-unavailable")]}))
        "a judge its vendor refused read nothing, so a run that only ever met the refusal is not
         sent to an analysis — while one that judged before the refusal still is")
    (is (= 1 (record/judges-launched {:rounds [(round nil) (round "premise-unverified")]})))
    (is (= 0 (record/judges-launched {:rounds [(round "subjects-undeclared")]})))
    (is (= 0 (record/judges-launched {:rounds [(round "goal-superseded") (round "premise-retracted")]}))
        "a premise `standing` refused launched no judge, whatever it is called —
         a reason nobody listed is counted as not judged, never as judged")
    (is (= 1 (record/judges-launched {:rounds [{:phases [{:phase "judge" :verdict "sufficient"}]}]})))
    (is (= 0 (record/judges-launched nil)))))

;; ── Each named stratum read by a judge of its own ────────────────────────────

(def ^:private a-listing
  {:status :listed
   :elements [{:id "canvas.coordinator.report/coordinator-report" :sort :fukan.common.vocab.code.module/Module}
              {:id "canvas.strata/record-vocabulary" :sort :fukan.common.vocab.code.stratum/Stratum
               :doc "Typed ledger records: what each kind may carry."
               :refs {:provided-by ["canvas.coordinator.report/coordinator-report"]}}
              {:id "canvas.strata/record-model" :sort :fukan.common.vocab.code.stratum/Stratum
               :doc "Any record read as one model."
               :refs {:provided-by ["canvas.coordinator.report.model/report-model"]
                      :rests-on ["canvas.strata/record-vocabulary"]}}]})

(def ^:private a-stratified-design
  (-> a-design
      (dissoc :invariants)
      (assoc :model {:elements [{:id "canvas.coordinator.report/coordinator-report" :sort :module}
                                {:id "canvas.review.record/review-record" :sort :module}
                                {:id "canvas.strata/record-vocabulary" :sort :stratum}]
                     :claims [{:id "decision-records-levels" :about ["canvas.coordinator.report/coordinator-report"]
                               :statement "a decision records each level's reading" :falsified-by "f"
                               :evidence {:by :round}}
                              {:id "elsewhere" :about ["canvas.review.record/review-record"]
                               :statement "a claim about another module" :falsified-by "f"
                               :evidence {:by :round}}]}
             :strata ["canvas.strata/record-vocabulary"])))

(def ^:private a-proceeding-answer
  (json/generate-string {:recommend "proceed" :reason "r" :asks "worth it?" :findings [] :confirmed []
                         :checks (for [c ["relation_honest" "goal_served" "stratified" "routing_coherent"]]
                                   {:check c :status "held" :note "n"})}))

(defn- decide [design stratum-answer]
  (let [calls (atom [])]
    (with-redefs [stages/project+ws-from-cwd  (fn [_] [:nido "ws-1"])
                  ws/latest-entry             (fn [_ _ k] (when (= :design k) design))
                  standing/of-design          (constantly {:decidable? true})
                  record/undeclared-subjects  (constantly nil)
                  settled/code-identity       (constantly "tree")
                  stages/read-stance          (constantly nil)
                  stages/cited-baseline    (constantly nil)
                  record/discover-intent      (constantly nil)
                  record/run-round!           (fn [{:keys [kind prompt]}]
                                                (swap! calls conj {:kind kind :prompt prompt})
                                                (if (= :stratum-reading kind)
                                                  stratum-answer
                                                  {:ok a-proceeding-answer}))]
      {:decision (record/design-decision! {:cwd "/w" :run-id "r1" :label "l" :listing a-listing})
       :calls    @calls})))

(deftest each-named-stratum-is-read-before-the-deciding-judge
  (let [{:keys [decision calls]}
        (decide a-stratified-design
                {:ok (json/generate-string {:verdict "widens" :reason "no primitive for a judge's evidence"
                                            :cites []})})]
    (is (= [:stratum-reading :design-decision] (mapv :kind calls)) "one level judge, then the one that decides")
    (is (str/includes? (:prompt (second calls)) "WHAT EACH LEVEL SAID"))
    (is (str/includes? (:prompt (second calls))
                       "canvas.strata/record-vocabulary — provides: Typed ledger records: what each kind may carry.")
        "the deciding judge sees the level's declared vocabulary")
    (is (str/includes? (:prompt (second calls)) "its judge: widens — no primitive for a judge's evidence"))
    (is (= [{:stratum "canvas.strata/record-vocabulary" :verdict :widens
             :reason "no primitive for a judge's evidence"}]
           (:strata-read decision)))
    (is (= :proceed (:recommend decision)) "the recommendation is the deciding judge's alone")))

(deftest a-level-judge-sees-only-its-level
  (let [{:keys [calls]} (decide a-stratified-design {:outcome :no-output :detail "d"})
        p (:prompt (first calls))]
    (is (str/includes? p "THE LEVEL: canvas.strata/record-vocabulary"))
    (is (str/includes? p "Its modules: canvas.coordinator.report/coordinator-report"))
    (is (str/includes? p "Resting on it: canvas.strata/record-model"))
    (is (str/includes? p "[decision-records-levels]") "a claim about one of its modules")
    (is (not (str/includes? p "[elsewhere]")) "not a claim about a module outside it")
    (is (not (str/includes? p "Any record read as one model")) "nor another level's vocabulary")))

(deftest a-failed-level-judge-leaves-the-round-to-decide-without-it
  (let [{:keys [decision calls]} (decide a-stratified-design {:outcome :codex-failed :detail "exit 1"})]
    (is (= :proceed (:recommend decision)))
    (is (= [{:stratum "canvas.strata/record-vocabulary" :outcome :codex-failed :detail "exit 1"}]
           (:strata-read decision)))
    (is (str/includes? (:prompt (second calls)) "its judge did not answer (codex-failed)"))))

(deftest a-design-naming-no-stratum-reads-no-level
  (let [{:keys [decision calls]} (decide (assoc a-stratified-design :strata []) {:ok "{}"})]
    (is (= [:design-decision] (mapv :kind calls)))
    (is (not (contains? decision :strata-read)))))

(deftest a-level-judges-answer-is-closed
  (is (= {:stratum "s" :verdict :fits :reason "r"}
         (record/parse-stratum-reading (json/generate-string {:verdict "fits" :reason "r" :cites []}) "s")))
  (is (nil? (record/parse-stratum-reading (json/generate-string {:verdict "proceed" :reason "r"}) "s")))
  (is (nil? (record/parse-stratum-reading (json/generate-string {:verdict "fits" :reason " "}) "s")))
  (is (nil? (record/parse-stratum-reading "not json" "s"))))

(deftest a-runs-figures-count-the-checks-left-without-a-ruling
  (let [f (record/run-figures [{:format :baseline-review :verdict :sufficient :unruled ["h1"]}
                               {:format :design-decision :checks [] :unruled ["h1" "c2"]}])]
    (is (= {"c2" 1 "h1" 2} (:unruled f))))
  (is (nil? (:unruled (record/run-figures [{:format :baseline-review :verdict :sufficient}])))))

(deftest a-runs-figures-name-what-it-ended-without-anyone-ruling-on
  ;; A run ended sufficient with one claim unchecked in all four of its judgements, and its figures
  ;; printed confirmed and falsified only — the one subject nobody ruled on was nowhere.
  (let [u (fn [& ids] {:format :baseline-review :verdict :sufficient
                       :unchecked (mapv #(hash-map :id % :reason "needs production history") ids)})
        f (record/run-figures [(u "tools-unused" "rows-span")
                               (assoc (u "tools-unused") :confirmed ["rows-span"])
                               (u "tools-unused")])]
    (is (= {"rows-span" 1 "tools-unused" 3} (:unchecked f)))
    (is (= ["tools-unused"] (:still-unchecked f))
        "a subject confirmed after it was unchecked was ruled on, and is not still owed"))
  (is (nil? (:still-unchecked (record/run-figures [{:format :baseline-review :verdict :sufficient}])))))

(deftest a-subject-the-final-record-dropped-is-not-still-unchecked
  ;; impl-br-6770: two observations left the record in R1 and were never judged again, and the
  ;; figures listed both as what the run ended without ruling on.
  (let [es [{:format :design-decision :checks [] :seq 1
             :unchecked [{:id "resume-own-device" :reason "r"} {:id "kept" :reason "r"}]}
            {:format :design-decision :checks [] :seq 2 :confirmed ["other"]}]]
    (is (= ["kept"] (:still-unchecked (record/run-figures es #{"kept" "other"})))
        "an id no longer in the record is nobody's to rule on")
    (is (= ["kept" "resume-own-device"] (:still-unchecked (record/run-figures es)))
        "without the final record, a dropped id cannot be told from one that stayed")))

(deftest a-runs-figures-count-relation-ids-apart-from-unruled-checks
  (let [f (record/run-figures [{:format :design-decision :checks [] :unruled ["c1"]
                                :relation-unruled ["c1" "m1"]}
                               {:format :design-decision :checks [] :relation-unruled ["m1"]}])]
    (is (= {"c1" 1} (:unruled f)) "a claim left unruled is not counted again for its relation")
    (is (= {"c1" 1 "m1" 2} (:relation-unruled f))
        "a judge skipping module rulings round after round shows as its own tally")))

(deftest a-runs-level-figures-are-read-off-its-decisions
  (let [f (record/run-figures [{:format :design-decision :checks []
                                :strata-read [{:stratum "s" :verdict :widens :reason "r"}]}
                               {:format :design-decision :checks []
                                :strata-read [{:stratum "s" :outcome :codex-failed}]}])]
    (is (= {"s" {:read 2 :fits 0 :widens 1 :misplaced 0 :not-a-level 0 :failed 1}} (:strata f)))))

(deftest a-level-judge-asks-first-whether-its-stratum-is-a-level
  (let [{:keys [calls]} (decide a-stratified-design {:outcome :no-output :detail "d"})
        p (:prompt (first calls))]
    (is (str/includes? p "0. Is this a level at all?"))
    (is (str/includes? p "Verdict — the FIRST that holds: not-a-level"))))

(deftest a-level-judge-can-say-its-stratum-is-no-level
  (is (= {:stratum "s" :verdict :not-a-level :reason "nothing rests on it; it is an output sink"}
         (record/parse-stratum-reading
          (json/generate-string {:verdict "not-a-level" :reason "nothing rests on it; it is an output sink"
                                 :cites []})
          "s")))
  (is (= {"s" {:read 1 :fits 0 :widens 0 :misplaced 0 :not-a-level 1 :failed 0}}
         (:strata (record/run-figures [{:format :design-decision :checks []
                                        :strata-read [{:stratum "s" :verdict :not-a-level :reason "r"}]}])))))

(defn- decide-as-the-tree-moves
  "`a-stratified-design`, its strata dropped, decided with `settled` taken as read, the tree moving
   from tree-a to tree-b under the judge along `moved`, and the elements' identities read as the
   judge launched `ids` and as it returned `now`."
  [settled moved ids now]
  (with-redefs [stages/project+ws-from-cwd  (fn [_] [:nido "ws-1"])
                ws/latest-entry             (fn [_ _ k] (when (= :design k) a-stratified-design))
                standing/of-design          (constantly {:decidable? true})
                record/undeclared-subjects  (constantly nil)
                settled/code-identity       (constantly "tree-b")
                settled/moved-paths         (constantly moved)
                settled/subject-identities  (constantly now)
                design-check/spec-dirs      (constantly ["canvas"])
                stages/read-stance          (constantly nil)
                stages/cited-baseline       (constantly nil)
                record/discover-intent      (constantly nil)
                record/run-round!           (constantly {:ok a-proceeding-answer})]
    (record/design-decision! {:cwd "/w" :run-id "r1" :label "l" :listing a-listing
                              :design (dissoc a-stratified-design :strata)
                              :settled settled :code-identity "tree-a" :subject-identities ids})))

(deftest a-tree-moving-away-from-the-settled-claims-grounds-keeps-the-decision
  ;; fcb9d9: viewer files moved under the judge, the one settled claim was about the reference
  ;; prompt, and the whole decision — two repairs confirmed, two findings — was discarded.
  (let [report  "canvas.coordinator.report/coordinator-report"
        record  "canvas.review.record/review-record"
        ids     {report "r1" record "c1"}
        settled {"decision-records-levels" {:ws-id "ws-1" :seq 3}}]
    (testing "a move under neither element appends the decision, banking both"
      (let [d (decide-as-the-tree-moves settled ["test/viewer_test.clj"] ids ids)]
        (is (= :design-decision (:format d)))
        (is (nil? (:code-identity d)) "no whole-tree identity: the tree it read is not one tree")
        (is (= ids (:subject-identities d)))))
    (testing "a move under another claim's element appends it, banking only what held"
      (let [d (decide-as-the-tree-moves settled ["src/nido/review/record.clj"] ids (assoc ids record "c2"))]
        (is (= :design-decision (:format d)))
        (is (= {report "r1"} (:subject-identities d)))))
    (testing "a move under the settled claim's own element refuses the decision"
      (let [d (decide-as-the-tree-moves settled ["src/nido/coordinator/report.clj"] ids (assoc ids report "r2"))]
        (is (= :code-moved (:outcome d)))
        (is (= :design-decision (get-in d [:answer :format])) "the refused judgment is kept for the report")))
    (testing "what moved unknown refuses it, as a settled claim's grounds cannot be shown to hold"
      (is (= :code-moved (:outcome (decide-as-the-tree-moves settled nil ids ids)))))))

(deftest the-stratified-check-asks-whether-declared-strata-are-levels
  (let [{:keys [calls]} (decide a-stratified-design {:outcome :no-output :detail "d"})
        p (:prompt (second calls))]
    (is (str/includes? p "LEVEL — every stratum the design declares or restates is"))
    (is (str/includes? p "Four\n                      questions of the COMMITMENT"))))

(defn- named-by
  "`answer` as a launched judge returns it: a judgement names the reviewer `opts` asked."
  [answer opts]
  (cond-> answer
    (:format answer) (assoc :judged-by {:reviewer (or (:reviewer opts) :codex)})))

(defn- judging-a-model-design
  "`f` called with the design stage reading `a-model-design` at seq 4 over an empty ledger, its
   judge answering `answer`, every append landing in `appended`, and a proceeding round finding
   the clearance its append writes (`clearing`)."
  [answer appended f]
  (with-redefs [record/design-decision! (fn [opts] (named-by answer opts))
                ;; A stop's reconciling read answers nothing, and its posing judge keeps the words.
                record/run-round! (posing/posing (fn [_] {:outcome :no-output :detail "no round"}))
                record/append! (fn [_ r] (swap! appended conj r) nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ k] (when (= :design k) (assoc a-model-design :seq 4)))
                stages/cited-baseline (constantly nil)
                settled/code-identity (constantly "tree")
                settled/ledgers (constantly [])
                design-check/elements (constantly {:status :listed :elements []})]
    (clearing f)))

(deftest a-proceed-on-a-first-reading-is-read-again-before-anyone-is-asked
  ;; A design loop proceeded on one clean reading, and the next run broke the same claims on text
  ;; that had not changed. The first reading is kept, proceeds on no reader's reading of it, and so
  ;; clears nothing; the second is the one that proceeds and clears the design.
  (let [appended (atom [])
        read     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})]
    (judging-a-model-design
     read appended
     (fn []
       (let [r1 (run record/design-judge-stage (ctx))]
         (is (= :next-round (:control r1)))
         (is (= ["rounded-once"] (:read-once (first @appended))))
         (is (false? (report/proceeds? (first @appended))) "so appending it writes no clearance")
         (let [r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
           (is (= :cleared (:status r2)))
           (is (= :advance (:control r2)))))))))

(deftest a-quiet-reading-is-a-round-of-the-decisions-account
  ;; agentic-rag: 'How this was arrived at' listed the amends as rounds 1 and 2 when the report had
  ;; them in rounds 1 and 3, and the proceeds a re-read overturned were absent altogether.
  (let [appended (atom [])
        read     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})]
    (judging-a-model-design
     read appended
     (fn []
       (let [r1 (run record/design-judge-stage (ctx :iter 3 :history [{:iter 2 :amended? true :findings []}]))]
         (is (= {:iter 3 :quiet true :read-once ["rounded-once"]}
                (select-keys (last (:history r1)) [:iter :quiet :amended? :read-once]))
             "the quiet round enters the history at its own round number")
         (let [r2 (run record/design-judge-stage (ctx :iter 4 :history (:history r1) :carry (:carry r1)))]
           (is (= :cleared (:status r2)))
           (is (= [{:round 2 :amended true} {:round 3 :quiet true :recommend "proceed"}]
                  (:trajectory (last @appended)))
               "rounds are named by the run's number, and the quiet one is said, not skipped")))))))

(deftest only-a-subject-the-judge-was-asked-to-confirm-is-read-once
  ;; A decision round asks for its claims by id and shows its elements as what they are about, so a
  ;; judge that does not confirm an element again has not left it :unruled. Held for a second
  ;; reading, three of four such subjects were cleared by a later judge saying nothing about them,
  ;; and the run proceeded on a second reading nobody made.
  (let [appended (atom [])
        read     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :confirmed ["rounded-once" "canvas.order/aggregate"]
                        :checked-at {"rounded-once" ["src/a.clj:1"] "canvas.order/aggregate" ["src/a.clj:2"]})]
    (judging-a-model-design
     read appended
     (fn []
       (run record/design-judge-stage (ctx))
       (is (= ["rounded-once"] (:read-once (first @appended)))
           "the claim, whose silence the next round counts as :unruled — never the element")))))

(deftest a-proceed-on-a-design-this-run-amended-is-read-again-though-it-confirms-nothing
  ;; An amendment that rewrote only the summary left every claim settled, so the judge after it had
  ;; nothing to confirm and its one clean reading ended the run — where a second reading of the
  ;; record before it had broken a check on text no claim carries.
  (let [appended (atom [])
        amended  [{:iter 1 :amended? true}]]
    (judging-a-model-design
     (decision :proceed :checks [(check :relation-honest :held)]) appended
     (fn []
       (let [r1 (run record/design-judge-stage (ctx :iter 2 :history amended))]
         (is (= :next-round (:control r1)) "read again before anyone is asked")
         (is (true? (:amendment-read-once (first @appended))))
         (is (false? (report/proceeds? (first @appended))) "so appending it writes no clearance")
         (let [r2 (run record/design-judge-stage (ctx :iter 3 :history amended :carry (:carry r1)))]
           (is (= :cleared (:status r2)) "the second reading of the amendment proceeds")
           (is (nil? (:amendment-read-once (last @appended))))))))))

;; Watched twice on one workstream: a design not yet built had every claim held :owed, so nothing
;; was read once and the run proceeded on one judge — the second time clearing three claims the
;; round before had refuted. An owed ruling is a reading like a confirmation, and is paired like one.
(deftest a-proceed-holding-every-claim-owed-is-read-again
  (let [appended (atom [])
        read     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :owed ["rounded-once"])]
    (judging-a-model-design
     read appended
     (fn []
       (let [r1 (run record/design-judge-stage (ctx))]
         (is (= :next-round (:control r1)) "one judge's word that a claim is sound is a sample of it")
         (is (= ["rounded-once"] (:read-once (first @appended))))
         (let [r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
           (is (= :cleared (:status r2)) "a second owed ruling pairs the first, so the run proceeds")
           (is (nil? (:read-once (last @appended))))))))))

;; Watched: a round asked the person with no derivable finding, and the round after it broke three
;; checks on text no amendment had touched — the person would have been asked over an unrepaired
;; record. An ask with nothing derivable ends the run as a proceed does, so it is read twice too.
(deftest an-ask-over-nothing-derivable-is-read-again-before-the-person-is-asked
  (let [appended (atom [])
        read     (assoc (decision :ask :checks [(check :goal-served :broken)]
                                  :findings [{:cites ["c"] :claim "over-serves the goal"
                                              :check :goal-served :claim-id "pool-in-scope"
                                              :for-person true}])
                        :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})]
    (judging-a-model-design
     read appended
     (fn []
       (with-redefs [record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx))]
           (is (= :next-round (:control r1)) "a single reading must not be what a person is asked over")
           (is (= ["rounded-once"] (:read-once (first @appended))))
           (let [r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
             (is (= :asked (:status r2)) "the second reading agreeing is what stops for the person")
             (is (= :escalate (:control r2))))))))))

(def ^:private asks-the-person
  "An :ask over nothing derivable: the person's question filed against `pool-in-scope`, and a claim
   confirmed once beside it, so the round is read again before the person is asked."
  (assoc (decision :ask :checks [(check :goal-served :broken)]
                   :findings [{:cites ["c"] :claim "over-serves the goal"
                               :check :goal-served :claim-id "pool-in-scope"
                               :for-person true}])
         :asks "is a week's delay before tutors see it acceptable?"
         :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]}))

;; Watched (ws-20261012-6f68ad): codex asked whether a week's delay was acceptable, claude's second
;; reading of the same record proceeded with no :asks, and per-claim pairing agreed — so the proceed
;; stood, nothing recorded the split, and the question never reached the person.
(deftest a-proceed-after-an-ask-carries-the-ask-to-the-person
  (let [appended (atom [])
        proceed  (-> (decision :proceed :checks [(check :goal-served :held)])
                     (dissoc :asks)
                     (assoc :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:2"]}))
        answers  (atom [asks-the-person proceed])]
    (judging-a-model-design
     asks-the-person appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx))
               r2 (run record/design-judge-stage (ctx :carry (:carry r1)))
               d2 (second @appended)]
           (is (= :next-round (:control r1)))
           (is (= {:was :ask :seq 1 :asks (:asks asks-the-person)} (:unpaired-recommend d2))
               "the later reading must not replace the ask with nothing to show there was one")
           (is (= (:asks asks-the-person) (:asks d2))
               "a judge never shown the question has not answered it, so the proceed carries it")
           (is (= :asked (:status r2)) "the proceed does not proceed: the round stops for the person")
           (is (= :escalate (:control r2)))
           (is (false? (report/proceeds? d2)) "so its append clears nothing")
           (is (report/validate-event :design-decision d2) "and the ledger takes it")))))))

;; Watched (ws-20261013-f8b578): a first reading asked two questions, the cold second reading of the
;; same record asked only the first, and the second — whether an amendment still met the person's
;; own grant — never reached the person.
(deftest an-ask-about-other-claims-after-an-ask-keeps-both-questions
  (let [appended (atom [])
        again    (-> (decision :ask :checks [(check :goal-served :broken)]
                               :findings [{:cites ["c"] :claim "over-serves the goal"
                                           :check :goal-served :claim-id "pool-in-scope"
                                           :for-person true}])
                     (assoc :asks "is the delay worth the saving?"
                            :asks-about ["rounded-once"]
                            :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:2"]}))
        answers  (atom [asks-the-person again])]
    (judging-a-model-design
     asks-the-person appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx :iter 1))
               r2 (run record/design-judge-stage (ctx :iter 2 :history (:history r1) :carry (:carry r1)))
               d2 (second @appended)]
           (is (= :next-round (:control r1)))
           (is (= ["pool-in-scope"] (mapv :claim-id (:asked-findings r1)))
               "a read-once ask hands nothing on, but the report still shows what it asked over")
           (is (= {:iter 1 :quiet true :recommend :ask :asks (:asks asks-the-person)}
                  (select-keys (last (:history r1)) [:iter :quiet :recommend :asks]))
               "the quiet round keeps its question, for the account of how the decision was reached")
           (is (= :asked (:status r2)))
           (is (= {:seq 1 :asks (:asks asks-the-person)} (:paired-ask d2))
               "the two readings worded their questions apart, and the record says so")
           (is (str/includes? (:asks d2) "is the delay worth the saving?"))
           (is (str/includes? (:asks d2) (:asks asks-the-person))
               "a question only the first reading raised still reaches the person")
           (is (= [{:round 1 :quiet true :recommend "ask" :asks (:asks asks-the-person)}]
                  (:trajectory d2)))
           (is (report/validate-event :design-decision d2) "and the ledger takes it")))))))

;; Watched (ws-20261016-ad62b9, ws-20261018-ed52e9): each reading's ask about the same claims under the
;; same check was joined onto the one before, so the person read one question two and three times.
(deftest an-ask-about-the-same-claims-after-an-ask-is-put-once
  (let [appended (atom [])
        again    (-> (decision :ask :checks [(check :goal-served :broken)]
                               :findings [{:cites ["c"] :claim "over-serves the goal"
                                           :check :goal-served :claim-id "pool-in-scope"
                                           :for-person true}])
                     (assoc :asks "is the delay worth the saving?"
                            :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:2"]}))
        answers  (atom [asks-the-person again])]
    (judging-a-model-design
     asks-the-person appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx :iter 1))
               r2 (run record/design-judge-stage (ctx :iter 2 :history (:history r1) :carry (:carry r1)))
               d2 (second @appended)]
           (is (= :asked (:status r2)))
           (is (= {:seq 1 :asks (:asks asks-the-person) :agreed true} (:paired-ask d2))
               "the earlier wording is kept on the record, marked as the same question")
           (is (= (str "is the delay worth the saving?\n\n"
                       "The reading before this one (entry 1) asked this too, about the same claims.")
                  (:asks d2))
               "the person reads the question once, and that a second reading asked it")
           (is (report/validate-event :design-decision d2) "and the ledger takes it")))))))

(deftest an-ask-in-the-same-words-is-not-asked-twice
  (let [appended (atom [])
        same     (assoc asks-the-person :checked-at {"rounded-once" ["src/a.clj:2"]})
        answers  (atom [asks-the-person same])]
    (judging-a-model-design
     asks-the-person appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx))
               _  (run record/design-judge-stage (ctx :carry (:carry r1)))
               d2 (second @appended)]
           ;; 09512c5b: paired as :agreed, so the weight the reading before gave it stands.
           (is (= {:seq 1 :asks (:asks asks-the-person) :agreed true} (:paired-ask d2)))
           (is (= (:asks asks-the-person) (:asks d2)) "one question, put once")))))))

(deftest a-proceed-over-a-standing-ask-writes-no-clearance
  ;; A design is cleared by its proceeding decision's append, which here would answer the carried
  ;; question for nobody.
  (let [cleared (atom 0)]
    (with-redefs [ws/append-decision! (fn [& _] 7)
                  record/clear-proceeding! (fn [& _] (swap! cleared inc) nil)]
      (record/append! [:nido "ws-1"] {:format :design-decision :recommend :proceed :design-seq 4
                                      :checks [(check :goal-served :held)] :asks "a"
                                      :unpaired-recommend {:was :ask :seq 3 :asks "a"}})
      (is (zero? @cleared) "the person's question stands until a person answers it")
      (record/append! [:nido "ws-1"] {:format :design-decision :recommend :proceed :design-seq 4
                                      :checks [(check :goal-served :held)]})
      (is (= 1 @cleared) "a proceed carrying no standing ask still clears"))))

;; Watched (ws-20261012-8c5fb7): the first reading of an amendment asked over four claims it filed
;; for the person, the second held those four :owed and proceeded, and their being read once bought
;; a third round that re-asked the same question — no reading of them could change that the run
;; stopped for the person.
(deftest a-claim-the-standing-ask-is-about-is-not-read-once
  (let [appended (atom [])
        amended  [{:iter 1 :amended? true}]
        ask      (assoc (decision :ask :checks [(check :goal-served :broken)]
                                  :findings [{:cites ["c"] :claim "is the cutoff the person's to set?"
                                              :check :goal-served :claim-id "rounded-once"
                                              :for-person true}])
                        :asks "which cutoff does the person want?")
        proceed  (-> (decision :proceed :checks [(check :goal-served :held)])
                     (dissoc :asks)
                     (assoc :owed ["rounded-once"]))
        answers  (atom [ask proceed])]
    (judging-a-model-design
     ask appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx :iter 2 :history amended))
               r2 (run record/design-judge-stage (ctx :iter 3 :history amended :carry (:carry r1)))]
           (is (= :next-round (:control r1)) "an amendment's first reading is read again")
           (is (nil? (:read-once (second @appended)))
               "the person's answer settles a claim they are asked about; another judge cannot")
           (is (= :asked (:status r2)) "so this reading ends the run, at the person")
           (is (= (:asks ask) (:asks (second @appended))) "holding the question it was asked")))))))

;; Watched: a 'carries no X' claim, X not yet built, alternated holds and owed for two rounds — both
;; meaning sound — while pairing read them as disagreement. From two judges they pair; the flip is
;; still kept, so the later ruling does not overwrite the earlier one unseen.
(deftest an-owed-reading-then-a-holds-one-by-another-judge-pairs
  (let [appended (atom [])
        owed     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :owed ["rounded-once"])
        holds    (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})
        answers  (atom [owed holds])
        asked    (atom [])]
    (judging-a-model-design
     owed appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts]
                                               (swap! asked conj (:reviewer opts))
                                               (let [a (first @answers)] (swap! answers rest) (named-by a opts)))]
         (let [r1 (run record/design-judge-stage (ctx))
               r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
           (is (= [nil :claude] @asked) "the second reading is asked of the other judge")
           (is (= :cleared (:status r2)) "two judges calling the claim sound is the pair")
           (is (= [{:id "rounded-once" :was :owed :now :holds}] (:unpaired (second @appended)))
               "the flip is on the ledger, not overwritten by the later ruling")))))))

;; Watched: a claim confirmed on round 1 and left unchecked on round 2, at one tree, ended the run
;; :sufficient — confirmed once, never paired, and unchecked once is below the amender's bar.
(deftest a-confirmation-the-next-round-leaves-unchecked-is-still-read-once
  (let [appended (atom [])
        holds    (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})
        unchecked (assoc (decision :proceed :checks [(check :relation-honest :held)])
                         :unchecked [{:id "rounded-once" :reason "needs response data"}])
        answers  (atom [holds unchecked])]
    (judging-a-model-design
     holds appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))]
         (let [r1 (run record/design-judge-stage (ctx))
               r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
           (is (= :next-round (:control r2)) "one confirmation and one shrug are not two readings")
           (is (= ["rounded-once"] (:read-once (second @appended))))
           (is (= :unchecked (get-in r2 [:carry :quiet :read "rounded-once" :ruling]))
               "what is carried is the shrug, which a confirmation does not pair with")))))))

;; Watched (design-loop-9998c8bd, cutover-observed): a claim only the deployed change can show was
;; left unchecked by codex and ruled owed by claude, alternately, for six rounds, until :stalled.
(deftest an-owed-reading-and-an-unchecked-one-by-another-judge-pair
  (let [owed  (assoc (decision :proceed :checks [(check :relation-honest :held)])
                     :owed ["rounded-once"] :owed-at {"rounded-once" ["src/a.clj:1"]})
        shrug (assoc (decision :proceed :checks [(check :relation-honest :held)])
                     :unchecked [{:id "rounded-once" :reason "only the deployed service shows it"}])
        pair  (fn [answers]
                (let [appended (atom [])
                      answers  (atom answers)]
                  (judging-a-model-design
                   (first @answers) appended
                   (fn []
                     (with-redefs [record/design-decision! (fn [opts]
                                                             (let [a (first @answers)]
                                                               (swap! answers rest)
                                                               (named-by a opts)))]
                       (let [r1 (run record/design-judge-stage (ctx))
                             r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
                         {:r2 r2 :appended @appended}))))))]
    (let [{:keys [r2 appended]} (pair [owed shrug])]
      (is (= ["rounded-once"] (:read-once (first appended))) "an owed ruling is one reading")
      (is (= :cleared (:status r2)) "and the other judge's unchecked one is its pair")
      (is (nil? (:read-once (second appended))))
      (is (nil? (:unpaired (second appended))) "with no flip between holds and owed to keep"))))

;; Watched (75 of 590 design runs; ws-20261104-fd9b8f, ws-20261117-cbf398, ws-20261119-2dea50): a
;; claim whose evidence the build or the landing produces came back unchecked twice and was handed to
;; the amender, whose every repair — reword, move to :open, drop — removed the obligation, and the
;; guards refused each when a person had granted or written it; a run its judge ruled proceed then
;; asked the person.
(deftest a-design-subject-unchecked-twice-stays-owed-and-reaches-no-amender
  (let [shrug   {:id "rounded-once" :reason "only the landing run shows it"}
        earlier (assoc (decision :proceed :checks [(check :relation-honest :held)])
                       :seq 5 :unchecked [shrug])
        read    (assoc (decision :proceed :checks [(check :relation-honest :held)]) :unchecked [shrug])
        judge   (fn [answers]
                  (let [appended (atom [])
                        out      (atom nil)]
                    (judging-a-model-design
                     read appended
                     (fn []
                       (with-redefs [ws/entries-of   (fn [_ _ kind] (if (= :design-decision kind) [earlier] []))
                                     record/answered (fn [& _] answers)]
                         (reset! out (run record/design-judge-stage (ctx))))))
                    @out))]
    (doseq [[who answers] [["nobody" {}]
                           ["a grant of its words" {:grant-holds {"rounded-once" (#'record/clauses "a total is rounded exactly once")}}]
                           ["a grant of other words" {:grant-holds {"rounded-once" (#'record/clauses "a total is rounded at checkout")}}]
                           ["a person writing it" {:authored #{"rounded-once"}}]]]
      (let [out (judge answers)]
        (is (empty? (:findings out)) (str who ": coming back unchecked is no defect for an amender"))
        (is (not= :asked (:status out)) (str who ": nor a question for a person"))))))

(def ^:private accepted-design
  "`a-model-design` at seq 4 with [rounded-once] accepted as unchecked until the landing."
  (assoc a-model-design :seq 4
         :accepted-unchecked [{:id "rounded-once" :until :landing
                               :because "\"Proceed, with the test run owed before landing.\""}]))

;; Watched (BR-7085, design-loop-e2d40c9d): four claims the person accepted as unchecked until the
;; landing gate came back unchecked reading after reading, and the round handed them to the amender
;; as subjects no reading can rule on — which began rewording, reopening and dropping them, undoing
;; the person's approval.
(deftest a-subject-a-person-accepted-as-unchecked-is-not-handed-to-the-amender
  (let [appended (atom [])
        shrug    {:id "rounded-once" :reason "only the landing run shows it"}
        earlier  (assoc (decision :proceed :checks [(check :relation-honest :held)])
                        :seq 5 :unchecked [shrug])
        read     (assoc (decision :proceed :checks [(check :relation-honest :held)]) :unchecked [shrug])]
    (judging-a-model-design
     read appended
     (fn []
       (with-redefs [ws/entries-of  (fn [_ _ kind] (if (= :design-decision kind) [earlier] []))
                     ws/latest-entry (fn [_ _ k] (when (= :design k) accepted-design))]
         (let [out (run record/design-judge-stage (ctx))]
           (is (empty? (:findings out)) "what the person accepted is no defect for an amender")
           (is (= :cleared (:status out)) "and does not by itself hold the design back from clearing")
           (is (nil? (:read-once (last @appended))))))))))

(deftest an-accepted-subject-read-once-and-then-unchecked-does-not-hold-the-run
  (let [appended  (atom [])
        holds     (assoc (decision :proceed :checks [(check :relation-honest :held)])
                         :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:1"]})
        unchecked (assoc (decision :proceed :checks [(check :relation-honest :held)])
                         :unchecked [{:id "rounded-once" :reason "needs the landing run"}])
        answers   (atom [holds unchecked])]
    (judging-a-model-design
     holds appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     ws/latest-entry (fn [_ _ k] (when (= :design k) accepted-design))]
         (let [r1 (run record/design-judge-stage (ctx))
               r2 (run record/design-judge-stage (ctx :carry (:carry r1)))]
           (is (= ["rounded-once"] (:read-once (first @appended))) "a first confirmation is still one reading")
           (is (nil? (:read-once (second @appended)))
               "but the unchecked reading after it is the acceptance, not a reading owed again")
           (is (= :cleared (:status r2)))))))))

(deftest an-accepted-subject-a-reading-refutes-still-reaches-the-amender
  (let [appended (atom [])
        refuted  (assoc (decision :amend :checks [(check :relation-honest :held)])
                        :findings [{:claim-id "rounded-once" :cites ["src/a.clj:9 rounds the total twice"]
                                    :claim "a total is rounded twice on the refund path"}])]
    (judging-a-model-design
     refuted appended
     (fn []
       (with-redefs [ws/latest-entry (fn [_ _ k] (when (= :design k) accepted-design))]
         (let [out (run record/design-judge-stage (ctx))]
           (is (= [["rounded-once"]] (map :claim-ids (:findings out)))
               "accepted as unchecked is not accepted as false")))))))

(deftest the-design-amender-is-told-nothing-of-acceptance-or-unsettled-subjects
  (let [amend (record/design-amend-prompt {:design accepted-design :recommend :amend
                                           :reason "r" :out-path "/x" :raised []})]
    (is (not (str/includes? amend "ACCEPTED AS UNCHECKED")))
    (is (not (str/includes? (record/design-prompt {:design accepted-design}) "ACCEPTED")))
    (is (not (str/includes? amend "A SUBJECT NO READING CAN RULE ON")))))

(deftest a-design-judge-is-not-told-a-runtime-claim-is-out-of-code
  (let [reading #'record/judge-reading]
    (is (not (str/includes? (reading :design-decision) "out-of-code"))
        "of a design, what only running the change shows is what it will build, which is owed")
    (is (str/includes? (reading :baseline-review) "cause out-of-code"))
    (is (str/includes? (reading :design-decision) "--ignore-working-copy"))))

;; ── A decision that is a person's to make ───────────────────────────────────

(deftest a-scope-decision-stops-for-a-person-instead-of-reaching-the-amender
  ;; Handed a finding whose only repair was the scope question in :asks, amenders dropped a
  ;; 309-line module the branch was building and reversed a decision the record's :open stated.
  ;; An :ask whose every finding is the person's ends the run there, and nothing is handed to an
  ;; amender.
  (let [appended (atom [])]
    (with-redefs [record/design-decision!
                  (fn [_] (decision :ask :checks [(check :goal-served :broken)]
                                    :findings [{:cites ["c"] :claim "over-serves the goal"
                                                :check :goal-served :claim-id "pool-in-scope"
                                                :for-person true}]))
                  record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
      (let [out (run record/design-judge-stage (ctx))]
        (is (= :asked (:status out)))
        (is (= :escalate (:control out)))
        (is (= [:goal-served] (mapv :check (:findings out)))
            "the round stops holding what it found, so the report's broken check has a case behind it")
        (is (= [:ask] (mapv :recommend @appended)) "the decision is on the ledger for the person")))))

(deftest an-ask-the-ledger-never-took-ends-unrecorded
  ;; An :ask decision reached no ledger and the run still ended :asked: the person was parked on a
  ;; question no grant could answer, the next round never read it, and the figures disagreed with
  ;; the headline. The status a run ends on has to be one the ledger backs.
  (with-redefs [record/design-decision! (fn [_] (decision :ask :checks [(check :goal-served :held)]))
                record/append! (fn [_ _] nil)]
    (let [out (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "r1" :ledger [:nido "ws-1"]}))]
      (is (= :unrecorded (:status out)) "a terminal decision that wrote nothing must not read as recorded")
      (is (= :escalate (:control out)) "the decision exists only in the report, so a person has to read it there")
      (is (= {:would-have-ended :asked :ledger "nido/ws-1"} (:unrecorded out))
          "the report has to say what the run decided and where it failed to write it")
      (is (not (contains? out :appended-seq))))))

(deftest a-round-appends-to-the-ledger-resolved-when-the-run-started
  ;; Resolving the session from cwd again at the append answered nil mid-run, and the judged
  ;; decision went nowhere. The ledger the run started on is the one every round writes to.
  (let [wrote-to (atom nil)]
    (with-redefs [record/design-decision! (fn [_] (decision :ask :checks [(check :goal-served :held)]))
                  stages/project+ws-from-cwd (fn [_] nil)
                  record/append! (fn [ledger _] (reset! wrote-to ledger) {:seq 9})]
      (let [out (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "r1" :ledger [:nido "ws-1"]}))]
        (is (= [:nido "ws-1"] @wrote-to) "a cwd that resolves nothing now must not lose the decision")
        (is (= :asked (:status out)))
        (is (= 9 (:appended-seq out)))))))

(deftest an-ask-that-also-found-a-derivable-defect-repairs-it-before-asking
  ;; One round asked a scope question and said in its reason that two derivable defects also needed
  ;; repair — then escalated with no findings at all, so the run resuming after the answer had to
  ;; find both again and spend a round amending them.
  (let [scope   {:cites ["c"] :claim "over-serves the goal" :check :goal-served
                 :claim-id "pool-in-scope" :for-person true}
        breaks  {:cites ["[tutor-context]"] :claim "ruled breaks, missing from :breaks"
                 :check :relation-honest}
        record  (decision :ask :checks [(check :goal-served :broken) (check :relation-honest :broken)]
                          :findings [scope breaks])
        seen    (atom nil)]
    (with-redefs [record/design-decision! (fn [_] record)
                  record/append! (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx))]
        (is (nil? (:status out)) "the round goes on to the amender rather than stopping for the person")
        (is (= [:relation-honest] (mapv :check (:findings out)))
            "only the defect the question does not cover is the amender's")))
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ k] (when (= :design k) a-design))
                  stages/cited-baseline (fn [_ _] nil)
                  design-check/design-of (constantly nil)
                  record/launch-amender! (fn [_ {:keys [first-message]}] (reset! seen first-message) {})]
      (run record/design-amend-stage (ctx :record record :findings [(check :relation-honest :broken)]))
      (is (str/includes? @seen "ruled breaks, missing from :breaks"))
      (is (not (str/includes? @seen "over-serves the goal"))
          "a finding only the question repairs is never put to the amender, which would answer it")
      (is (str/includes? @seen "is this worth doing now?") "the question is shown as not its to answer"))))

(deftest an-ask-whose-derivable-finding-was-objected-to-twice-stops-for-the-person
  ;; Objected to twice, a derivable finding is a disagreement only a person settles — and the ask
  ;; is already stopping for one.
  (with-redefs [record/design-decision!
                (fn [_] (decision :ask :checks [(check :relation-honest :broken)]
                                  :findings [{:cites ["c"] :claim "x" :check :relation-honest}]))
                record/append! (fn [_ _] {:seq 1})
                record/disputed-n (constantly 2)]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= :asked (:status out)))
      (is (= [:relation-honest] (mapv :check (:findings out)))))))

(deftest an-ask-parks-even-where-a-proceed-would-clear
  ;; A proceed clears the design and nobody reads its ask. The judge's way to reach a person there is :ask, and nothing may read an :ask
  ;; as proceeding — not even when the only check it broke is the advisory one.
  (is (false? (report/proceeds? (decision :ask :checks [(check :decomposable :broken)]))))
  (let [modest (assoc a-design :standing {:relation :conforms}
                      :baseline {:seq 1 :relation :within})]
    (with-redefs [record/design-decision!
                  (fn [_] (decision :ask :checks [(check :goal-served :held)]))
                  record/append! (fn [_ _] {:seq 1})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/entries-of (constantly [])
                  ws/entry-at-seq (constantly modest)
                  standing/of-design (constantly {:decidable? true})]
      (is (= :asked (:status (run record/design-judge-stage (ctx))))))))

(deftest the-amender-is-shown-the-question-it-may-not-answer
  ;; It was handed :reason and never :asks, and its only way to decline was a finding wrong about
  ;; the code — so a finding right about the code whose repair was the ask got answered by it.
  (let [p (record/design-amend-prompt {:design a-design :recommend :amend :reason "r"
                                       :asks "is the candidate pool in scope?"
                                       :raised [(check :goal-served :broken)] :out-path "/o"})]
    (is (str/includes? p "is the candidate pool in scope?"))
    (is (str/includes? p ":out-of-reach [{:finding 2")
        "declining to answer it has a channel of its own, which goes to the person")))

;; ── A person's question never reaches the amender as a repair order ─────────

(deftest a-broken-check-with-nothing-filed-under-it-goes-to-the-amender
  ;; routing-coherent broke with a concrete note and no finding filed under it. `every?` over no
  ;; filings called it the person's, so on an :ask it reached neither the amender nor the asks, and
  ;; vanished from the round's findings while the figures still counted it broken.
  (with-redefs [record/design-decision!
                (fn [_] (decision :ask :checks [(check :goal-served :broken) (check :routing-coherent :broken)]
                                  :findings [{:cites ["c"] :claim "over-serves" :check :goal-served
                                              :claim-id "pool-in-scope" :for-person true}]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (nil? (:status out)) "a check broken on its note alone is a defect an amender can repair")
      (is (= [:routing-coherent] (mapv :check (:findings out))))
      (is (= [:goal-served] (mapv :check (:asked-findings out)))
          "the person's half is kept for the round's history rather than dropped"))))

(deftest a-check-mixing-a-person-claim-with-a-derivable-one-hands-the-amender-the-derivable-claim
  ;; Handed the whole check, the amender repaired the derivable claim and disputed the line for the
  ;; person's half — and the dispute was keyed on the claim it had repaired.
  (with-redefs [record/design-decision!
                (fn [_] (decision :ask :checks [(check :goal-served :broken)]
                                  :findings [{:cites ["c"] :claim "no tool internals on the wire?"
                                              :check :goal-served :claim-id "no-tool-internals"
                                              :for-person true}
                                             {:cites ["src/a.clj:3"] :claim "the event is split"
                                              :check :goal-served :claim-id "event-is-whole"}]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= [["event-is-whole"]] (mapv :claim-ids (:findings out)))
          "the amender's handle, and so any dispute it files, names only what it can repair")
      (is (= [:check :goal-served :claims ["event-is-whole"]]
             (record/design-finding-base-key (first (:findings out)))))
      (is (= [["no-tool-internals"]] (mapv :claim-ids (:asked-findings out)))))))

(deftest every-filing-under-a-broken-check-gets-a-numbered-line-of-its-own
  ;; One line per check carried two claims; the amender answered per claim, numbered a line past
  ;; the list, and its :out-of-reach was dropped. A claimless filing beside a claim-bound one was in
  ;; no line at all, and the amender left it alone.
  (with-redefs [record/design-decision!
                (fn [_] (decision :ask :checks [(check :goal-served :broken)]
                                  :findings [{:cites ["c"] :claim "the hold is the attach"
                                              :check :goal-served :claim-id "attach-is-a-hold"}
                                             {:cites ["c"] :claim "one writer only"
                                              :check :goal-served :claim-id "one-writer"}
                                             {:cites ["c"] :claim "no clause commits to the SIGKILL test"
                                              :evidence ["src/a.clj:9"] :check :goal-served}
                                             {:cites ["c"] :claim "settle before landing?"
                                              :check :goal-served :claim-id "asked" :for-person true}]))
                record/append! (fn [_ _] {:seq 1})]
    (let [out (run record/design-judge-stage (ctx))]
      (is (= [["attach-is-a-hold"] ["one-writer"] []] (mapv :claim-ids (:findings out))))
      (is (= ["src/a.clj:9"] (:evidence (nth (:findings out) 2))))
      (is (= [["asked"]] (mapv :claim-ids (:asked-findings out)))
          "the person's half is their question, kept whole")
      (let [p (record/design-amend-prompt
               {:design a-design :recommend :amend :reason "r" :out-path "/o"
                :raised (:findings out)
                :findings (vec (remove :for-person (:findings (:record out))))})]
        (is (str/includes? p "1. goal-served [attach-is-a-hold] — the hold is the attach\n"))
        (is (str/includes? p "2. goal-served [one-writer] — one writer only\n"))
        (is (str/includes? p "3. goal-served — no clause commits to the SIGKILL test"))))))

(deftest an-answer-naming-a-number-no-line-carries-goes-back-to-the-amender
  (let [line    (assoc (check :goal-served :broken) :claim-ids ["one-row-per-content"])
        prompts (atom [])
        n       (atom 0)
        writes  (fn [p] (spit p (pr-str (if (= 1 (swap! n inc))
                                           {:out-of-reach [{:finding 2 :because "the done-when says zero"}]}
                                           {:out-of-reach [{:finding 1 :because "the done-when says zero"}]}))))
        [out _] (with-amend {:writes writes :prompts prompts}
                            (ctx :findings [line] :record (decision :ask)))]
    (is (= 2 (count @prompts)) "handed back once")
    (is (str/includes? (second @prompts) "under :out-of-reach, :finding 2"))
    (is (str/includes? (second @prompts) "1 numbered line, 1 to 1"))
    (is (nil? (:status out)) "the amend stage stops the run for nobody")
    (is (some #(str/includes? % "the done-when says zero") (get-in out [:carry :amend-questions]))
        "the renumbered :out-of-reach joins the run's chain as a question")
    (is (= [[{:field :out-of-reach :finding 2}]] (:amend-renumbered out))))
  (testing "and one that keeps naming it ends the round, as a refused amendment does"
    (let [prompts (atom [])
          [out _] (with-amend {:writes (fn [p] (spit p (pr-str {:disputes [{:finding 9 :because "x"}]})))
                               :prompts prompts}
                              (ctx :findings [(check :goal-served :broken)] :record (decision :amend)))]
      (is (= 3 (count @prompts)))
      (is (= :amend-invalid (:status out)))
      (is (= :stop (:control out))))))

(deftest the-amender-s-numbered-line-reads-as-the-claims-filed-under-it
  ;; The line showed the check's note, which carried the person's question, while the claim filed
  ;; under it was a derivable overstatement. The amender fixed the claim and then answered the
  ;; note as a dispute — a person's question had reached it as a repair order.
  (let [p (record/design-amend-prompt
           {:design a-design :recommend :amend :reason "r" :out-path "/o"
            :raised [(assoc (check :goal-served :broken)
                            :note "does the extractor still need a request connection?"
                            :claim-ids ["stats-reach-rows"])]
            :findings [{:check :goal-served :claim-id "stats-reach-rows" :cites ["c"]
                        :claim "stats reach rows through the domain is overbroad"}]})]
    (is (str/includes? p "1. goal-served [stats-reach-rows] — stats reach rows through the domain is overbroad"))
    (is (not (str/includes? p "does the extractor still need a request connection?"))))
  (is (str/includes? (record/design-amend-prompt
                      {:design a-design :recommend :amend :reason "r" :out-path "/o"
                       :raised [(check :routing-coherent :broken)]})
                     "1. routing-coherent — routing-coherent note")
      "a check with nothing filed is still told by its note"))

(deftest a-line-the-amender-cannot-reach-joins-the-run-s-chain
  ;; detail-never-interrupts: the amend stage stops the run for no person's decision. A line it
  ;; cannot repair joins the chain as a question, and the run goes on to its next judge. The line
  ;; states the finding by its note, under the claim it is keyed to: design-loop-3699c0aa asked
  ;; 'the judge found: goal-served — may it change so?', the note that held the repair left out.
  (let [line     (assoc (check :goal-served :broken) :claim-ids ["one-row-per-content"]
                        :note "two rows per content reach the index")
        [out _ decided]
        (with-amend {:writes (fn [p] (spit p (pr-str {:record a-design
                                                        :out-of-reach [{:finding 1 :because "the done-when says zero duplicates"}]})))}
                    (ctx :findings [line] :record (decision :ask)))]
    (is (nil? (:status out)) "the run goes on")
    (is (not= :escalate (:control out)))
    (is (empty? decided) "no ask is appended")
    (is (= [{:finding line :key (record/design-finding-base-key line)
             :claim "[one-row-per-content] two rows per content reach the index"
             :because "the done-when says zero duplicates"}]
           (:out-of-reach out))
        "the report still shows the line itself")
    (is (= ["[one-row-per-content] two rows per content reach the index — the done-when says zero duplicates"]
           (get-in out [:carry :amend-questions]))
        "the line is a question for the next judge")
    (is (true? (:amended? out)) "what the amender could repair beside it is still appended"))
  (testing "and with nothing amended beside it"
    (let [[out _ decided] (with-amend {:writes (fn [p] (spit p (pr-str {:out-of-reach [{:finding 1 :because "a ref to file"}]})))}
                                      (ctx :findings [(check :goal-served :broken)] :record (decision :ask)))]
      (is (nil? (:status out)))
      (is (empty? decided))
      (is (= ["goal-served note — a ref to file"] (get-in out [:carry :amend-questions]))
          "a finding keyed to no claim is stated by its note alone, never by its check's name")))
  (testing "and when the round stops the run on a refused append, for the run's end to reconcile"
    (let [[out] (with-amend {:append-throws? true
                             :writes (fn [p] (spit p (pr-str {:record (assoc a-design :effort :M)
                                                              :out-of-reach [{:finding 1 :because "a ref to file"}]})))}
                            (ctx :findings [(check :goal-served :broken)] :record (decision :ask)))]
      (is (some? (:status out)) "the refusal stops the run")
      (is (= ["goal-served note — a ref to file"] (get-in out [:carry :amend-questions]))))))

(deftest the-next-judge-is-handed-the-amend-stage-s-lines-as-questions
  ;; detail-never-interrupts: the next round's judge keeps or settles each line.
  (let [seen (atom nil)]
    (with-redefs [record/design-decision! (fn [opts] (reset! seen opts) (decision :amend))
                  record/append!            (fn [_ _] {:seq 7})]
      (let [out (run record/design-judge-stage
                     (ctx :iter 2 :record (assoc (decision :amend) :seq 5)
                          :carry {:amend-questions ["goal-served — scope?"]}))]
        (is (= ["goal-served — scope?"] (:amend-questions @seen)))
        (is (= 5 (:asked-at @seen)) "opened at the decision the amend stage worked from")
        (is (nil? (get-in out [:carry :amend-questions]))
            "handed once: the decision appended holds them")))))

;; ── The question the amender is told to leave standing ──────────────────────

(def ^:private asked-design
  (assoc a-design :model {:elements []
                          :claims [{:id "keyed-on-medium" :statement "resolution is keyed on medium"}
                                   {:id "sent-upright" :statement "a sent image is upright"}]}))

(defn- restating [design id text]
  (update-in design [:model :claims]
             (fn [cs] (mapv #(if (= id (:id %)) (assoc % :statement text) %) cs))))

(deftest a-claim-a-ledger-ask-still-holds-is-put-back
  ;; Watched (ws-20261018-d14cab): the run after an :asked stop amended the held claim before any
  ;; person had answered the question about it.
  (let [prompts (atom [])
        open    {:format :design-decision :seq 3 :design-seq 2 :recommend :ask :asks "which stands?"
                 :findings [{:claim-id "keyed-on-medium" :claim "q" :cites ["c"] :for-person true}]}
        [out appended]
        (with-redefs [record/answered (fn [& _] {:asked-of {"keyed-on-medium" [{:seq 3 :asks "which stands?"}]}})
                      ws/entry-at-seq (fn [_ _ n] (when (= 3 n) open))]
          (with-amend {:prev asked-design :prompts prompts
                       :writes (fn [p] (spit p (pr-str {:record (restating asked-design "keyed-on-medium" "narrowed")})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                           :record (assoc (decision :amend) :asks "which stands?"))))]
    (is (str/includes? (first @prompts) "It is about [keyed-on-medium]")
        "the amender is told the claim is a person's question before it writes")
    (is (= ["keyed-on-medium"] (get-in out [:held-put-back :ids])))
    (is (nil? appended) "with the claim put back nothing of the amendment is left to append")))

(deftest the-amender-is-told-which-claims-the-question-is-about
  ;; Shown only the asks prose, an amender's stale sweep restated the claim the question was about
  ;; with the fallback the person was being asked to accept — the question answered in the record.
  (let [p (record/design-amend-prompt {:design asked-design :recommend :amend :reason "r"
                                       :asks "accept the 512px fallback?" :asks-about ["keyed-on-medium"]
                                       :raised [(check :goal-served :broken)] :out-path "/o"})]
    (is (str/includes? p "It is about [keyed-on-medium]. Leave each of them"))
    (is (str/includes? p ":standing-ask [{:id")
        "saying the question still stands has a slot that is not a line out of reach")
    (is (not (str/includes? p "a scope decision, the\nquestion left for a person"))
        "the standing question is no longer offered as an out-of-reach line"))
  (is (not (str/includes? (record/design-amend-prompt {:design a-design :recommend :amend :reason "r"
                                                       :raised [] :out-path "/o"})
                          ":standing-ask"))
      "with no question asked there is nothing to say still stands"))

(deftest an-amendment-rewording-an-asked-claim-is-handed-back
  (let [prompts (atom [])
        n       (atom 0)
        fixed   (assoc asked-design :effort :M)
        [out appended]
        (with-amend {:prev asked-design :prompts prompts
                     :writes (fn [p] (spit p (pr-str {:record (if (zero? (dec (swap! n inc)))
                                                                (restating fixed "keyed-on-medium" "with a 512px fallback")
                                                                fixed)})))}
                    (ctx :findings [(assoc (check :relation-honest :broken) :claim-ids ["sent-upright"])]
                         :record (assoc (decision :ask) :asks-about ["keyed-on-medium"])))]
    (is (nil? (:status out)))
    (is (str/includes? (first @prompts) "It is about [keyed-on-medium]")
        "the amend stage hands the decision's asks_about to the amender")
    (is (= 1 (count @prompts))
        "the round puts the asked claim back itself rather than launching the amender again")
    (is (= ["keyed-on-medium"] (get-in out [:held-put-back :ids])))
    (is (= fixed (read-string appended)) "the repair beside it is what lands"))
  (testing "a claim a numbered line hands the amender is held as well"
    (let [prompts (atom [])
          fixed   (restating asked-design "keyed-on-medium" "narrowed")
          [out appended]
          (with-amend {:prev asked-design :prompts prompts
                       :writes (fn [p] (spit p (pr-str {:record fixed})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["keyed-on-medium"])]
                           :record (assoc (decision :ask) :asks-about ["keyed-on-medium"])))]
      (is (= 1 (count @prompts)))
      (is (= ["keyed-on-medium"] (get-in out [:held-put-back :ids]))
          "a derivable line on an asked claim is no licence to change what the question is about")
      (is (nil? appended) "with the claim put back nothing of the amendment is left to append")
      (is (not (:amended? out))))))

;; Watched (ws-20261013-a392f7, e4a424): a derivable finding on the claim a person was being asked
;; about let the amender narrow that claim along the very axis of the question, or widen scope to
;; answer it, because the claim was exempt from the hold.
(def ^:private two-clause-design
  (restating asked-design "keyed-on-medium"
             "Resolution is keyed on medium. A missing medium falls back to 512px."))

(deftest a-derivable-repair-on-an-asked-claim-leaves-the-question-standing
  (let [line [(assoc (check :goal-served :broken) :claim-ids ["keyed-on-medium"])]]
    (testing "named whole, the claim changes only beside a :standing-ask on it"
      (let [fixed (restating asked-design "keyed-on-medium" "resolution is keyed on medium, read once")
            [out appended]
            (with-amend {:prev asked-design
                         :writes (fn [p] (spit p (pr-str {:record fixed
                                                          :standing-ask [{:id "keyed-on-medium"
                                                                          :because "reading it once settles nothing of the fallback"}]})))}
                        (ctx :findings line :record (assoc (decision :ask) :asks-about ["keyed-on-medium"])))]
        (is (empty? (:amend-refusals out))
            "an amender that says how its repair bears on the question keeps the question the person's")
        (is (= fixed (read-string appended)))))
    (testing "named by clause, the clauses it names are held word for word"
      (let [prompts (atom [])
            n       (atom 0)
            other   (restating two-clause-design "keyed-on-medium"
                               "Resolution is keyed on medium, read once. A missing medium falls back to 512px.")
            answer  (restating two-clause-design "keyed-on-medium"
                               "Resolution is keyed on medium. A missing medium is refused.")
            c       (ctx :findings line :record (assoc (decision :ask) :asks-about ["keyed-on-medium#2"]))
            [out appended]
            (with-amend {:prev two-clause-design :prompts prompts
                         :writes (fn [p] (spit p (pr-str {:record (if (= 1 (swap! n inc)) answer other)})))}
                        c)]
        (is (str/includes? (first @prompts) "keep these clauses word for word")
            "the amender is shown which clauses are the person's before it writes")
        (is (str/includes? (first @prompts) "      A missing medium falls back to 512px.\n"))
        (is (str/includes? (second @prompts) "a clause the person's question names in [keyed-on-medium]")
            "a repair that rewrites the clause the question is about answers it, and is handed back")
        (is (nil? (:status out)))
        (is (= other (read-string appended))
            "a repair of the claim's other clause is the amender's, and lands")))
    ;; Watched (ws-20261117-d48f57, review-analysis-5b2252e9): a derivable finding naming the asked
    ;; claim only by a clause key carried no claim id, so the question froze all of the claim and the
    ;; repair reached the person as a question.
    (testing "a line citing only a clause key hands the claim over, the named clauses held"
      (let [prompts (atom [])
            fixed   (restating two-clause-design "keyed-on-medium"
                               "Resolution is keyed on medium, read once. A missing medium falls back to 512px.")
            cited   {:check :goal-served :status :broken
                     :cites ["keyed-on-medium#1: Resolution is keyed on medium."] :claim "it is read twice"}
            [out appended]
            (with-amend {:prev two-clause-design :prompts prompts
                         :writes (fn [p] (spit p (pr-str {:record fixed})))}
                        (ctx :findings [cited]
                             :record (assoc (decision :ask) :asks-about ["keyed-on-medium#2"])))]
        (is (str/includes? (first @prompts) "keep these clauses word for word"))
        (is (not (str/includes? (first @prompts) "It is about"))
            "a claim a line hands over is not also frozen whole")
        (is (empty? (:amend-refusals out)))
        (is (= fixed (read-string appended)) "the repair of the cited clause lands")))
    ;; Watched (ws-20261117-f7fd75): a question scoped to one clause froze the whole claim, and the
    ;; amender left standing a clause the same round had refuted.
    (testing "a claim no line hands over keeps only the clauses the question names"
      (let [prompts (atom [])
            swept   (restating two-clause-design "keyed-on-medium"
                               "Resolution is keyed on medium, read once. A missing medium falls back to 512px.")
            [out appended]
            (with-amend {:prev two-clause-design :prompts prompts
                         :writes (fn [p] (spit p (pr-str {:record swept})))}
                        (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                             :record (assoc (decision :ask) :asks-about ["keyed-on-medium#2"])))]
        (is (str/includes? (first @prompts) "It is about [keyed-on-medium#2]")
            "the amender is told the clause, not the claim")
        (is (str/includes? (first @prompts) "  [keyed-on-medium#2] A missing medium falls back to 512px.\n"))
        (is (empty? (:amend-refusals out)))
        (is (nil? (:held-put-back out)) "a sweep of the clause the question does not name is the amender's")
        (is (= swept (read-string appended)))))))

;; `ws/entries-of` of a ledger whose one entry of its kind is a person's approval of the design at
;; `n`, with `note`.
(defn- approving [n note]
  (fn [_ _ k] (if (= :design-approved k) [{:format :design-approved :seq (inc n) :design {:seq n} :note note}] [])))

;; Watched (ws-20261013-0dca52): a judge filed a grant-widening repair for_person false and the
;; amender carried it into the granted claim; whether it was asked depended on which reader drew
;; the round.
(deftest an-undeclared-change-to-a-granted-claim-goes-back-to-the-amender
  (let [granted  (-> asked-design
                     (assoc :seq 4 :supersedes {:seq 2 :why "the person's rewrite"}))
        widened  (restating granted "sent-upright" "a sent image is upright, and so is a received one")
        prompts  (atom [])
        n        (atom 0)
        [out appended]
        (with-redefs [ws/amended-seqs (constantly #{})
                      ws/entry-at-seq (fn [_ _ k] (when (= 4 k) granted))
                      ws/entries-of   (approving 4 "additive shape")]
          (with-amend {:prev granted :prompts prompts
                       :writes (fn [p] (spit p (pr-str {:record (if (= 1 (swap! n inc)) widened granted)})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                           :record (decision :amend :checks [(check :goal-served :broken)]))))]
    ;; held-changes-declared-and-judged: refused back once, naming the clause, to declare or undo.
    (is (= 2 (count @prompts)) "the amender is asked again over its undeclared change")
    (is (str/includes? (second @prompts) "[sent-upright] clause sent-upright#1"))
    (is (str/includes? (second @prompts) ":held-changes"))
    (is (nil? appended) "it undid the change, and nothing is left to append")
    (is (nil? (:status out)) "the amend stage asks no one")
    (is (empty? (get-in out [:carry :amend-questions])) "a held clause's change is never the person's here")))

(deftest a-declared-change-to-a-granted-claim-is-appended-and-a-stale-one-dropped
  (let [granted  (-> asked-design (assoc :seq 4 :supersedes {:seq 2 :why "the person's rewrite"}))
        widened  (-> (restating granted "sent-upright" "a sent image is upright, and so is a received one")
                     (assoc :held-changes [{:clause "sent-upright#1" :as :keeps-meaning}
                                           {:clause "keyed-on-medium#1" :as :keeps-meaning}
                                           {:clause "sent-upright" :as :keeps-meaning}]))
        prompts  (atom [])
        [out appended]
        (with-redefs [ws/amended-seqs (constantly #{})
                      ws/entry-at-seq (fn [_ _ k] (when (= 4 k) granted))
                      ws/entries-of   (approving 4 "additive shape")]
          (with-amend {:prev granted :prompts prompts
                       :writes (fn [p] (spit p (pr-str {:record widened})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                           :record (decision :amend :checks [(check :goal-served :broken)]))))
        r (read-string appended)]
    (is (= 1 (count @prompts)) "a declared change is not refused")
    (is (nil? (:status out)))
    (is (= [{:clause "sent-upright#1" :as :keeps-meaning}] (:held-changes r))
        "only the declaration of a held clause the amendment changed is kept")
    (is (= "a sent image is upright, and so is a received one"
           (:statement (second (get-in r [:model :claims])))))))

;; Watched (design-loop-f647dfd9, -6ab2ccf5, -5042826d, -4cff9202): a session's record carried a
;; grant under its :supersedes, every claim it only carried was held at its text, and the session
;; wrote the refused repair itself within a minute.
(deftest a-repair-to-a-claim-a-carried-grant-only-carried-lands
  (let [before  (assoc asked-design :seq 2)
        carried (assoc asked-design :seq 4 :supersedes {:seq 2 :why "the person's answer" :granted "additive shape"})
        widened (restating carried "sent-upright" "a sent image is upright, and so is a received one")
        [out appended]
        (with-redefs [ws/amended-seqs (constantly #{})
                      ws/entry-at-seq (fn [_ _ k] ({2 before 4 carried} k))
                      ws/entries-of   (constantly [])]
          (with-amend {:prev carried :writes (fn [p] (spit p (pr-str {:record widened})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                           :record (decision :amend :checks [(check :goal-served :broken)]))))]
    (is (empty? (:held-for-person out)) "a claim the grant neither changed, named nor answered for is the amender's")
    (is (= "a sent image is upright, and so is a received one"
           (:statement (second (get-in (read-string appended) [:model :claims])))))))

;; Watched (ws-20261018-1eb888, 0bbaaf, 878e54, fa81cc): the refusal put the held claim back and kept
;; the shape, element and route edits made for the same finding, so the appended record stated both
;; the claim the person had and the repair they were asked about.
(def ^:private swept-design
  (-> asked-design
      (assoc :shape "one boundary [sent-upright]")
      (assoc-in [:model :elements] [{:id "m-send" :sort :module :hides ["the send"]}
                                    {:id "m-other" :sort :module :hides ["the rest"]}])))

;; Watched (design-loop-c3d68825, -c8e27522, -67f5b9b6, -bbadfc8b): every held move went back
;; verbatim, the rest of the repair closed every finding, and the run stopped :asked without a
;; judge ever reading it.
(deftest a-held-claim-is-put-back-with-its-finding-s-whole-repair
  (let [granted (assoc swept-design :seq 4 :supersedes {:seq 2 :why "the person's rewrite"})
        answer  (-> granted
                    (dissoc :seq :supersedes)
                    (restating "sent-upright" "a sent image is upright, and so is a received one")
                    (restating "keyed-on-medium" "resolution is keyed on medium, read once")
                    (assoc :shape "one boundary, both directions [sent-upright]")
                    (assoc-in [:model :elements 0 :hides] ["the send" "the receive"])
                    (assoc-in [:model :elements 1 :hides] ["the rest, read once"]))
        findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])
                  (assoc (check :relation-honest :broken) :claim-ids ["keyed-on-medium"])]
        go (fn [swept & over]
             (with-redefs [ws/amended-seqs (constantly #{})
                           ws/entry-at-seq (fn [_ _ k] (when (= 4 k) granted))
                           ws/entries-of   (approving 4 "keyed-on-medium is yours to repair")]
               (with-amend {:prev granted
                            :writes (fn [p] (spit p (pr-str {:record answer :swept swept})))}
                           (apply ctx :findings findings
                                  :record (decision :amend :checks [(check :goal-served :broken)])
                                  over))))
        both [{:finding 1 :amended ["sent-upright" "shape" "m-send"]}
              {:finding 2 :amended ["keyed-on-medium" "m-other"]}]]
    (testing "what the sweep attributes to the held claim's finding goes back with it"
      (let [[out appended] (go both)
            r (read-string appended)]
        (is (= (:shape granted) (:shape r)) "the shape rewritten for the held finding is put back")
        (is (= ["the send"] (get-in r [:model :elements 0 :hides])) "so is its element's :hides")
        (is (= "a sent image is upright" (:statement (second (get-in r [:model :claims])))))
        (is (= "resolution is keyed on medium, read once" (:statement (first (get-in r [:model :claims]))))
            "another finding's repair stands")
        (is (= ["the rest, read once"] (get-in r [:model :elements 1 :hides])))
        (is (= [1] (get-in out [:held-put-back :findings])))
        (is (nil? (:status out))
            "every held move went back and the rest of the repair stands, so the next judge reads it first")
        (is (nil? (get-in out [:carry :held-restored]))
            "a granted claim put back stays the amender's finding, and is asked of no one")
        (let [why (get-in r [:supersedes :why])]
          (is (str/includes? why "[relation-honest]") "the repair that stood is what the record answered")
          (is (not (str/includes? why "[goal-served]"))
              "the finding whose claim went back in the words it was refuted in is not answered"))))
    (testing "an amendment that is wholly the held finding's repair appends nothing"
      (let [[out appended] (go [{:finding 1 :amended ["sent-upright" "keyed-on-medium" "shape" "m-send" "m-other"]}])]
        (is (nil? appended))
        (is (true? (get-in out [:held-put-back :whole?])))
        (is (nil? (:status out)) "the amend stage asks no one")
        (is (empty? (get-in out [:carry :amend-questions])) "a granted clause is not the person's")))
    (testing "a granted hold an earlier round carried is asked of no one either"
      (let [[out] (go both :carry {:held-restored {"sent-upright" {:id "sent-upright" :held :granted
                                                                   :why "[sent-upright]"}}})]
        (is (nil? (:status out)))
        (is (empty? (get-in out [:carry :amend-questions])))))))

(deftest a-held-move-a-round-remains-to-judge-joins-the-run-s-chain
  ;; detail-never-interrupts: a move a guard holds for the person joins the run's chain as a
  ;; question — also when the rest of the amendment is appended and a round remains to judge it.
  ;; Kept only under :held-restored it reached neither the next judge nor the run's end.
  (let [dropped (-> asked-design
                    (update-in [:model :claims] (fn [cs] (filterv #(not= "keyed-on-medium" (:id %)) cs)))
                    (assoc :effort :M))
        [out appended]
        (with-redefs [record/answered (fn [& _] {:authored #{"keyed-on-medium"}})]
          (with-amend {:prev asked-design
                       :writes (fn [p] (spit p (pr-str {:record dropped})))}
                      (ctx :findings [(assoc (check :goal-served :broken) :claim-ids ["sent-upright"])]
                           :record (decision :amend :checks [(check :goal-served :broken)]))))]
    (is (nil? (:status out)) "the amend stage stops the run for nobody")
    (is (true? (:amended? out)) "the rest of the amendment is appended")
    (is (some #(= "keyed-on-medium" (:id %)) (get-in (read-string appended) [:model :claims]))
        "the held claim is back as the record had it")
    (is (= ["keyed-on-medium"] (map :id (:held-for-person out))))
    (is (some #(str/starts-with? % "resolution is keyed on medium — That repair drops a claim you wrote")
              (get-in out [:carry :amend-questions]))
        "the held move is a question in the run's chain, for the next judge and the run's end, as the claim's text and what the repair made of it")
    (is (empty? (get-in out [:carry :held-restored])) "and is not kept aside where neither reads it"))
  (testing "what the judge found is stated by its note under the claim, never by the check's name"
    ;; design-loop-1b2a6e15: 'the judge found: relation-honest — may it change so?', the note that
    ;; held the finding and its repair left out of the question.
    (let [dropped (-> asked-design
                      (update-in [:model :claims] (fn [cs] (filterv #(not= "keyed-on-medium" (:id %)) cs)))
                      (assoc :effort :M))
          [out]   (with-redefs [record/answered (fn [& _] {:authored #{"keyed-on-medium"}})]
                    (with-amend {:prev asked-design
                                 :writes (fn [p] (spit p (pr-str {:record dropped})))}
                                (ctx :findings [(assoc (check :relation-honest :broken) :claim-ids ["keyed-on-medium"]
                                                       :note "medium is read twice on resolve")]
                                     :record (decision :amend :checks [(check :relation-honest :broken)]))))
          q       (first (filter #(str/includes? % "That repair drops") (get-in out [:carry :amend-questions])))]
      (is (str/includes? q "the judge found: [keyed-on-medium] medium is read twice on resolve. That repair drops"))
      (is (not (str/includes? q "relation-honest")))))
  (testing "the amender's own line about the held claim and the hold are one question, in the amender's words"
    (let [dropped (-> asked-design
                      (update-in [:model :claims] (fn [cs] (filterv #(not= "keyed-on-medium" (:id %)) cs)))
                      (assoc :effort :M))
          [out]   (with-redefs [record/answered (fn [& _] {:authored #{"keyed-on-medium"}})]
                    (with-amend {:prev asked-design
                                 :writes (fn [p] (spit p (pr-str {:record dropped
                                                                  :out-of-reach [{:finding 1 :because "may it be read twice?"}]})))}
                                (ctx :findings [(assoc (check :relation-honest :broken) :claim-ids ["keyed-on-medium"])]
                                     :record (decision :amend :checks [(check :relation-honest :broken)]))))
          qs      (filter #(str/includes? % "may it be read twice?") (get-in out [:carry :amend-questions]))]
      (is (nil? (:status out)))
      (is (= 1 (count qs)) "asked once")
      (is (= 1 (count (filter #(some #{"keyed-on-medium"} (:claim-ids %)) (:out-of-reach out))))))))

(deftest a-held-claim-s-declaration-is-put-back-by-its-form
  (let [before (str "(ns canvas.claims.x)\n\n"
                    "(Claim sent-upright\n  \"a sent image is upright\"\n  {:evidence \"test\" :reads [send] :kind \"guarantee\" :source \"judged\"})\n\n"
                    "(Claim keyed-on-medium\n  \"resolution is keyed on medium\"\n  {:reads [send] :kind \"guarantee\" :source \"judged\"})\n")
        now    (-> before
                   (str/replace "a sent image is upright" "a sent image is upright (and \\\"received\\\")")
                   (str/replace "keyed on medium\"" "keyed on medium, read once\""))
        put    (#'record/put-back-claim-forms before now ["sent-upright"])]
    (is (str/includes? put "\"a sent image is upright\"") "the held claim's docstring is as it stood")
    (is (str/includes? put "keyed on medium, read once") "every other declaration the amender changed stays")
    (is (= {"sent-upright" "a sent image is upright"
            "keyed-on-medium" "resolution is keyed on medium, read once"}
           (#'record/declared-statements {"x.clj" put})))
    (is (= #{"keyed-on-medium"} (#'record/touched-claims {"x.clj" before} {"x.clj" put}))
        "which declarations an amender's writes changed is read off the text")
    (is (not (str/includes? (#'record/put-back-claim-forms nil now ["sent-upright"]) "(Claim sent-upright"))
        "a held claim's declaration the amender added is removed")))

;; Watched (ws-20261018-71eddb, 16ba3c): an amender rewrote a claim and left its canvas/ docstring
;; alone; its dry-run said ok, and the drift was found only by the next round's listing.
(deftest an-amendment-leaving-its-claim-and-declaration-apart-is-handed-back
  (let [listed (fn [doc] {:status :listed :elements [(claim-row "sent-upright" doc)]})
        moved  (restating asked-design "sent-upright" "a sent image is upright, always")]
    (is (str/includes? (str (record/drift-refusal asked-design moved (listed "a sent image is upright") #{} #{}))
                       "mirrored word for word in its Claim's docstring")
        "a claim the amendment changed must say what its declaration says")
    (is (nil? (record/drift-refusal asked-design asked-design (listed "something else") #{} #{}))
        "drift neither the record nor the declaration was changed for is not the amendment's")
    (is (some? (record/drift-refusal asked-design asked-design (listed "something else") #{"sent-upright"} #{}))
        "a declaration the amender rewrote is held to the record")
    (is (str/includes? (:claim (first (record/drifted-statements asked-design (listed "something else")
                                                                 #{"sent-upright"})))
                       "Bring canvas/ to the granted statement")
        "on a claim a grant holds, the finding names the repair the grant allows")))

;; review-analysis-ff557ebf/1.0: the dry-run reads each Claim off the canvas text, never a listing.
(deftest the-dry-run-finds-drift-from-the-canvas-text-alone
  (let [moved (restating asked-design "sent-upright" "a sent image is upright, always")]
    (with-redefs [record/newest-design (fn [_ _] asked-design)
                  record/answered      (fn [& _] nil)
                  design-check/elements (fn [& _] (throw (ex-info "listed" {})))]
      (is (str/includes? (str (record/design-drift-refusal :nido "ws-1" moved {"sent-upright" "a sent image is upright"}
                                                           {"sent-upright" "a sent image is upright"}))
                         "mirrored word for word in its Claim's docstring")
          "a changed claim its Claim does not state is refused")
      (is (nil? (record/design-drift-refusal :nido "ws-1" moved {} {"sent-upright" "a sent image is upright, always"}))
          "a changed claim its Claim states is taken"))))

;; Watched (ws-20261013-9d71b9): a cold second reading recommended :amend over the first reading's
;; :ask, and the amender narrowed the asked claims — the repair decided the scope question R1 asked.
(deftest an-amend-over-a-standing-ask-holds-the-amender-to-the-asked-claims
  (let [appended (atom [])
        amend    (-> (decision :amend :checks [(check :goal-served :broken)]
                               :findings [{:cites ["src/a.clj:3"] :claim "misses a path"
                                           :check :goal-served :claim-id "pool-in-scope"}])
                     (dissoc :asks)
                     (assoc :confirmed ["rounded-once"] :checked-at {"rounded-once" ["src/a.clj:2"]}))
        answers  (atom [asks-the-person amend])]
    (judging-a-model-design
     asks-the-person appended
     (fn []
       (with-redefs [record/design-decision! (fn [opts] (let [a (first @answers)] (swap! answers rest) (named-by a opts)))
                     record/append! (fn [_ r] {:seq (count (swap! appended conj r))})]
         (let [r1 (run record/design-judge-stage (ctx))
               r2 (run record/design-judge-stage (ctx :carry (:carry r1)))
               d2 (second @appended)]
           (is (= ["pool-in-scope"] (:asks-about d2))
               "the departing reading carries what the question it holds is about, not only its words")
           (is (= {:held [] :repaired ["pool-in-scope"] :clauses {}} (#'record/asked-scope r2))
               "so the amender it hands on to is held to the asked claim like an ask's own")
           (is (report/validate-event :design-decision d2) "and the ledger takes it")))))))

(deftest a-standing-ask-leaves-the-repaired-line-answered
  ;; Filed under :out-of-reach against the line it had repaired, 'the question still stands' made
  ;; the citation drop the repair from what the amendment answered.
  (let [line    (assoc (check :relation-honest :broken) :claim-ids ["sent-upright"])
        fixed   (restating asked-design "sent-upright" "a sent image is rotated upright")
        [out appended]
        (with-amend {:prev (assoc asked-design :seq 7)
                     :writes (fn [p] (spit p (pr-str {:record fixed
                                                      :standing-ask [{:id "[keyed-on-medium]"
                                                                      :because "the fallback is still the person's"}]})))}
                    (ctx :findings [line] :record (assoc (decision :ask) :asks-about ["keyed-on-medium"])))]
    (is (= [{:id "keyed-on-medium" :because "the fallback is still the person's"}] (:standing-ask out)))
    (is (nil? (:out-of-reach out)))
    (is (nil? (:status out)) "it stops nothing: the decision's own ask is what stops for the person")
    (is (str/includes? appended "answering [relation-honest]")
        "the line it repaired is still cited as answered")))

(deftest the-trajectory-names-what-a-round-left-for-the-person
  (is (= [{:round 1 :found ["relation-honest"] :asked ["goal-served"] :amended true}]
         (record/trajectory [{:findings [(check :relation-honest :broken)]
                              :asked [(check :goal-served :broken)] :amended? true}]))))

(deftest the-amend-stage-passes-the-decision-s-ask-through
  (let [seen (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ k] (when (= :design k) a-design))
                  stages/cited-baseline (fn [_ _] nil)
                  design-check/design-of (constantly nil)
                  record/launch-amender! (fn [_ {:keys [first-message]}] (reset! seen first-message) {})]
      (run record/design-amend-stage
           (ctx :record (assoc (decision :amend :findings [{:cites ["c"] :claim "x"}])
                               :asks "is this worth doing now?")
                :findings [(check :relation-honest :broken)]))
      (is (str/includes? @seen "is this worth doing now?")))))

(deftest a-design-amender-is-shown-the-baseline-properties-its-claims-rest-on
  ;; An amender widened a claim to `every child the run spawns` across a baseline property saying
  ;; one path runs outside the run. The baseline was in the prompt; what was missing was which of
  ;; its properties bear on the claim being rewritten.
  (let [baseline {:format :baseline :strata [] :seq 6
                  :model {:elements [{:id "canvas.order/aggregate" :sort :module}]
                          :claims [{:id "band-runs-outside" :about ["canvas.order/aggregate"]
                                    :statement "a band run takes no lock and keeps no record"
                                    :falsified-by "a band run holding the lock"
                                    :evidence {:by :round}}
                                   {:id "unrelated" :about ["canvas.other/x"]
                                    :statement "something else"
                                    :falsified-by "x" :evidence {:by :round}}]}}
        p (record/design-amend-prompt
           {:design a-model-design :baseline baseline :recommend :amend :reason "r"
            :raised [{:claim-ids ["rounded-once"] :claim "a band run rounds twice"}]
            :findings [{:claim-id "rounded-once" :cites ["[rounded-once]"] :claim "twice"}]
            :out-path "/run/a.edn"})]
    (is (str/includes? p "- [band-runs-outside] (the baseline's, load-bearing) a band run takes no lock"))
    (is (not (str/includes? p "- [unrelated]")))
    (is (str/includes? p "a quantifier you widen must not\ncross a property the baseline holds"))
    (is (str/includes? p "REPAIR THE CLASS, NOT THE INSTANCE"))))

(deftest the-design-amender-holds-its-shape-to-naming-the-claims-it-summarises
  ;; The design's :shape is never offered withdrawal either, so a claim it restates is refuted on
  ;; both, and only the claim's count can ever end it.
  (let [p (record/design-amend-prompt
           {:design a-model-design :recommend :amend :reason "r"
            :findings [{:claim-id "rounded-once" :cites ["[rounded-once]"] :claim "twice"}]
            :out-path "/run/a.edn"})]
    (is (str/includes? p "A SUMMARY NAMES WHAT IT SUMMARISES; IT NEVER RESTATES IT")
        "a design shape citing its claims by id is refuted once, on the claim, instead of twice")
    ;; Seen live: a shape that disagreed with a claim was reworded instead, and the rewording was
    ;; refuted rounds later on a case the claim it paraphrased already handled.
    (is (str/includes? p "repaired by putting\nthat one's id where the paraphrase stood, never by rewording the paraphrase")
        "a shape-vs-claim disagreement is closed by the reference, not by a new paraphrase")))

(deftest a-run-judges-the-ledger-it-pinned-at-start
  ;; Seen live: round 1 appended its decision, the session restarted, and round 2 re-resolved
  ;; the workstream from cwd, found none and ended the run :no-workstream — on a workstream the
  ;; run had just written to.
  (testing "the round is handed the run's ledger, and does not read cwd for it"
    (let [seen (atom nil)]
      (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                    ws/latest-entry            (fn [_ _ _] nil)
                    record/design-decision!    (fn [opts] (reset! seen (:ledger opts))
                                                 {:outcome :no-record :detail "d"})
                    record/append!             (fn [_ _] nil)]
        (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "r1" :ledger [:nido "ws-1"]}))
        (is (= [:nido "ws-1"] @seen)
            "a session restarting under the run must not change which workstream it judges"))))
  (testing "a pinned ledger outlives a cwd that no longer resolves"
    (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                  ws/latest-entry            (fn [_ _ _] nil)]
      (is (= :no-record (:outcome (record/design-decision!
                                   {:cwd "/w" :run-id "r1" :ledger [:nido "ws-1"]})))
          "the round reached the ledger — :no-workstream would claim there was none"))))

(deftest a-ledger-lost-mid-run-is-not-a-missing-workstream
  ;; A run started without a pinned ledger resolves it per round; the round that resolves
  ;; nothing after one that resolved it is owed a re-run, which :no-workstream does not say.
  (let [launched (atom 0)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                  record/design-decision!    (fn [_] (swap! launched inc) {:outcome :no-workstream})
                  record/append!             (fn [_ _] nil)]
      (let [out (run record/design-judge-stage (ctx :carry {:ledger [:nido "ws-1"]}))]
        (is (= :ledger-lost (:status out))
            "a run that had a workstream must not report that it never had one")
        (is (str/includes? (get-in out [:record :detail]) "nido/ws-1")
            "the detail names the ledger the run lost, so a re-run knows where to go")
        (is (zero? @launched) "nothing is judged against a ledger the round cannot write to")))))

(deftest an-ask-overtaken-by-a-relation-move-says-so
  ;; Seen live: the amender's only valid repair moved :extends to :revisit, and the run stopped
  ;; asking a scope question with nothing saying the record's standing had changed underneath it.
  (let [judged   (assoc a-design :seq 4 :baseline {:seq 1 :relation :extends :note "n"})
        moved    (assoc a-design :seq 5 :baseline {:seq 1 :relation :revisit :breaks ["p"] :note "n"})
        final    {:config {:cwd "/w"} :status :asked
                  :record {:format :design-decision :design-seq 4 :recommend :ask :asks "worth it now?"}}
        read     (fn [newest f]
                   (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                 ws/entry-at-seq (fn [_ _ n] (when (= 4 n) judged))
                                 ws/latest-entry (fn [_ _ k] (when (= :design k) newest))]
                     (record/relation-moved-under-ask f)))]
    (is (= {:was {:relation :extends} :now {:relation :revisit :breaks ["p"]} :seq 5} (read moved final))
        "the move is named beside the ask, with what the newest design now breaks")
    (is (nil? (read (assoc-in moved [:baseline :relation] :extends) final))
        "an amendment that left the relation alone changed no standing")
    (is (nil? (read moved (update final :record dissoc :asks)))
        "with no question for a person there is nothing to set the move beside")))

;; ── A question a run left, still waiting ────────────────────────────────────

(deftest a-run-over-an-unanswered-ask-stops-at-entry
  ;; Watched (ws-20261016-b53fd6, -ec91f2): thirteen runs in a row relaunched over an :asked run's
  ;; record, unchanged tree and no person entry, each re-deriving the same question with a judge
  ;; and an amender.
  (let [launched (atom 0)
        ask      {:format :design-decision :seq 26 :design-seq 24 :recommend :ask :run-id "r0"
                  :code-identity "t1" :asks "may the gate narrow?"}
        go       (fn [tree c]
                   (reset! launched 0)
                   (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                 record/unanswered-ask (fn [_] {:seq 26 :of 24 :run-id "r0" :design-seq 25
                                                                :code-identity "t1" :asks (:asks ask)})
                                 settled/code-identity (constantly tree)
                                 ws/entry-at-seq (fn [_ _ n] (when (= 26 n) ask))
                                 record/design-decision! (fn [_] (swap! launched inc) (decision :amend))
                                 record/append! (fn [_ _] nil)]
                     (run record/design-judge-stage c)))]
    (let [out (go "t1" (ctx))]
      (is (zero? @launched) "the question is already waiting for the person; no judge is paid to ask it again")
      (is (= :asked (:status out)))
      (is (= :standing (:asked-by out)) "the status line says the question was standing, not derived")
      (is (= 26 (:asked-seq out)))
      (is (= ask (:record out)) "the run ends on the ask it repeats")
      (is (= 25 (:judged-seq out)) "the record it would have judged"))
    (testing "a moved tree is something the judge has not read"
      (go "t2" (ctx))
      (is (= 1 @launched)))
    (testing "only round 1 stands on it: later rounds judge what the run amended"
      (go "t1" (ctx :iter 2))
      (is (= 1 @launched)))))

;; ── A judge's ask that stands while its run goes on ─────────────────────────

(defn- on-ledger
  "`f` called with the ledger reads and writes a round makes going to `entries`, an atom of entries
   by :seq, every append given the next :seq."
  [entries f]
  (let [of-kind (fn [k] (->> (vals @entries) (filter #(= k (:format %))) (sort-by :seq) vec))
        add!    (fn [content]
                  (let [n (inc (reduce max 0 (keys @entries)))]
                    (swap! entries assoc n (assoc content :seq n))
                    n))]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/entries-of   (fn [_ _ k] (of-kind k))
                  ws/entry-at-seq (fn [_ _ n] (get @entries n))
                  ws/append-entry! (fn [_ _ _ content] (add! (read-string content)))
                  record/append!  (fn [_ record] {:seq (add! record)})]
      (f))))

(defn- blockers [entries] (filterv #(= :blocker (:format %)) (vals @entries)))

(defn- reconciling
  "`f` called with every reconciling read answering the next of `answers` (JSON maps; nil for a read
   that does not answer), every posing judge keeping the words it is shown — or posing an id as
   `restated` has it (`posing/posing`) — and every other round failing. Returns `f`'s value; `reads`
   counts the reconciling reads."
  ([reads answers f] (reconciling reads answers {} f))
  ([reads answers restated f]
   (let [left (atom answers)]
     (with-redefs [record/run-round! (posing/posing
                                      (fn [r]
                                        (if (= :reconcile-asks (:kind r))
                                          (let [a (first @left)]
                                            (swap! left rest)
                                            (swap! reads inc)
                                            (if a {:ok (json/generate-string a)} {:outcome :no-output :detail "x"}))
                                          {:outcome :no-output :detail "not a reconciling read"}))
                                      restated)
                   record/answered (fn [& _] (let [said [{:seq 11 :kind :blocker :why "narrow it"}
                                                         {:seq 26 :kind :note :why "phase it"}]]
                                               {:answered-since said :words said}))]
       (f)))))

(defn- weighed-ask
  "An :ask holding a derivable finding and a person-bound one of `weight`, posing `qs`."
  [weight qs]
  (assoc (decision :ask :checks [(check :goal-served :broken) (check :routing-coherent :broken)]
                   :findings [{:cites ["c"] :claim "the goal is not served" :check :goal-served
                               :claim-id "pool-in-scope" :for-person true :weight weight}
                              {:cites ["c"] :claim "a route is unrouted" :check :routing-coherent
                               :claim-id "routes"}])
         :questions qs))

(def ^:private two-questions [{:id "q1" :text "Is the pool in scope?"} {:id "q2" :text "Phase it?"}])

(deftest a-detail-question-never-interrupts-the-run
  ;; detail-never-interrupts: no blocker is appended while a run runs.
  (let [entries (atom {}) reads (atom 0)]
    (on-ledger entries
               #(reconciling reads []
                  (fn []
                    (with-redefs [record/design-decision! (fn [_] (weighed-ask :detail two-questions))]
                      (let [out (run record/design-judge-stage (ctx))]
                        (is (nil? (:status out)) "the derivable finding goes to the amender")
                        (is (= [:routing-coherent] (mapv :check (:findings out))))
                        (is (empty? (blockers entries)) "nothing reaches the person while the run runs")
                        (is (zero? @reads) "and nothing is reconciled before a stop"))))))))

(deftest an-invalidating-finding-stops-the-run-at-its-round
  ;; invalidating-stops-the-run, one-reconciled-ask.
  (let [entries (atom {}) reads (atom 0)
        go      (fn [answers]
                  (reset! entries {}) (reset! reads 0)
                  (on-ledger entries
                             #(reconciling reads answers
                                (fn []
                                  (with-redefs [record/design-decision! (fn [_] (weighed-ask :invalidating two-questions))]
                                    (run record/design-judge-stage (ctx)))))))]
    (testing "a reconciled set that keeps a question: one blocker of it, and the run ends asking"
      (let [out (go [{:settled [] :ordered [{:id "q2" :answer 26}]
                      :kept [{:questions ["q1"] :claim "pool-in-scope" :text "Is the pool in scope?"}]}])
            [b] (blockers entries)
            d   (get @entries (:appended-seq out))]
        (is (= [:asked :escalate] [(:status out) (:control out)]) "no amender after an invalidating finding")
        (is (= {:run-id "r1" :decision-seq (:appended-seq out) :questions [["q1"]]
                :ordered-questions [{:id "q2" :answer 26 :text "Phase it?"}]}
               (:design-ask b)))
        (is (= "Is the pool in scope?" (:needs b)))
        (is (= (dissoc b :seq) (report/validate-event :blocker (dissoc b :seq))) "the ledger takes the blocker")
        (is (= [{:id "q2" :answer 26 :text "Phase it?"}] (:ordered-questions d))
            "what it ordered and did not amend is recorded on its decision, not asked")
        (is (= [{:id "q1" :text "Is the pool in scope?" :posed true}] (:questions d))
            "recorded before the rule, the question is posed at the stop, and recorded as posed")
        (is (= {"q1" "pool-in-scope"} (:question-claims d)) "each kept question's claim, for its own release")
        (is (= (dissoc d :seq) (report/validate-event :design-decision (dissoc d :seq))))))
    (testing "a set that keeps nothing: no blocker, and the run ends at that round"
      (let [out (go [{:settled [{:id "q1" :settled_by 11 :applied_in 0 :by "narrow it"}]
                      :ordered [{:id "q2" :answer 26}] :kept []}])
            d   (get @entries (:appended-seq out))]
        (is (= :asks-settled (:status out)))
        (is (empty? (blockers entries)))
        (is (:asks-settled d))
        (is (= [{:id "q1" :source :reconciled :settled-by 11 :by "narrow it"}] (:settled-questions d))
            "the settlement names the person's entry")
        (is (= [{:id "q2" :answer 26 :text "Phase it?"}] (:ordered-questions d)))
        (is (= (dissoc d :seq) (report/validate-event :design-decision (dissoc d :seq))))))
    (testing "two reads yielding no set: every question, marked not cleaned up"
      (let [out (go [nil {:settled [] :ordered [] :kept []}])
            [b] (blockers entries)]
        (is (= 2 @reads) "read once more before giving up")
        (is (= :asked (:status out)))
        (is (true? (:unreconciled b)))
        (is (= ["Is the pool in scope?" "Phase it?"] (mapv :question (:questions b))) "one entry per question")
        (is (str/includes? (:summary b) "not checked against what you have already answered"))
        (is (not (str/includes? (:summary b) "r1")) "and says nothing of the run")
        (is (= (dissoc b :seq) (report/validate-event :blocker (dissoc b :seq))))))))

(deftest an-invalidating-stop-amends-what-its-question-does-not-govern
  ;; review-analysis-2bff268b/1.0: the stop asked and repaired nothing, and the seat hand-wrote the
  ;; repairs of claims the question never touched. Once asked, they go to one amender; the run
  ;; still ends asking, over the record it asked.
  (let [entries (atom {}) reads (atom 0) handed (atom nil)
        go      (fn [asking]
                  (reset! entries {24 {:format :design :seq 24}}) (reset! reads 0) (reset! handed nil)
                  (on-ledger entries
                             #(reconciling reads [{:settled [] :ordered []
                                                   :kept [{:questions ["q1"] :claim "pool-in-scope"
                                                           :text "Is the pool in scope?"}]}]
                                (fn []
                                  (with-redefs [record/newest-design (fn [_ _] (get @entries 24))
                                                record/design-decision! (fn [_] asking)
                                                record/amend-design!
                                                (fn [c recommend _]
                                                  (reset! handed {:c c :recommend recommend
                                                                  :blockers (count (blockers entries))})
                                                  (assoc c :amended? true :control :next-round
                                                         :history [{:iter 1 :appended-seq 31}]))]
                                    (run record/design-judge-stage (ctx)))))))]
    (testing "a derivable finding under a claim the question is not about is amended after the ask"
      (let [out (go (weighed-ask :invalidating two-questions))
            {:keys [c recommend blockers]} @handed]
        (is (= 1 blockers) "the question is asked before the amender runs")
        (is (= ["routes"] (mapcat :claim-ids (:findings c))) "only the finding the question does not govern")
        (is (= ["pool-in-scope" "routes"] (mapv :claim-id (get-in c [:record :findings])))
            "the amender sees the person's finding as theirs, and no other derivable filing")
        (is (= :ask recommend))
        (is (= [:asked :escalate] [(:status out) (:control out)]) "the run still ends asking")
        (is (= ["pool-in-scope" "routes"] (sort (mapcat :claim-ids (:findings out))))
            "over the findings it asked over")
        (is (= {:claims ["routes"] :seq 31} (:amended-before-ask out)))))
    (testing "a derivable finding under a claim the question is about waits for the answer"
      (let [out (go (assoc (weighed-ask :invalidating two-questions) :asks-about ["routes#1"]))]
        (is (nil? @handed) "no amender")
        (is (= :asked (:status out)))
        (is (nil? (:amended-before-ask out)))))
    (testing "a detail question's run amends as before, with no stop"
      (let [out (go (weighed-ask :detail two-questions))]
        (is (nil? (:status out)))
        (is (nil? @handed) "the amend stage, not the stop, repairs")))))

(def ^:private pool-branches
  "The branches a judge posed the pool question with, the one its derivation supports marked."
  [{:label "Keep the pool in scope" :summary "The design carries the pool." :recommended? true}
   {:label "Leave the pool out" :summary "The pool is a later change."
    :consequence "Tutors wait a release for it."}])

(def ^:private pool-choice
  "A judge's ask posing the pool question in its parts, and a question with open answers — as
   `parse-design-decision` records what a judge posed."
  [{:id "q1" :text "Is the pool in scope?" :context "The pool is a third of the change."
    :options pool-branches :posed true}
   {:id "q2" :text "Phase it?" :posed true}])

(def ^:private pool-kept
  "The read's kept entry for `pool-choice`'s first question, asked as q1."
  {:questions ["q1"] :claim "pool-in-scope" :asked_as "q1"})

(deftest a-stop-blocker-carries-each-kept-questions-branches
  ;; stop-asks-the-question, stop-summary-is-the-design: a stop over questions a judge posed with
  ;; branches asks each by its own sentence, its branches as options (the recommended one marked)
  ;; and its context under it — one question's beside :needs, several questions' on each entry —
  ;; under the reviewed design's own summary, and shows nothing of the run, round or entries.
  (let [entries (atom {}) reads (atom 0)
        go      (fn [answers]
                  (reset! entries {}) (reset! reads 0)
                  (on-ledger entries
                             #(reconciling reads answers
                                (fn []
                                  (with-redefs [record/design-decision! (fn [_] (weighed-ask :invalidating pool-choice))]
                                    (run record/design-judge-stage (ctx)))))))
        shown   (fn [b] (str/join "\n" (concat [(:summary b) (:needs b)]
                                               (mapcat (juxt :question :context) (:questions b))
                                               (mapcat (juxt :label :summary :consequence)
                                                       (concat (:options b) (mapcat :options (:questions b)))))))]
    (testing "several kept: the branches on their question"
      (go [{:settled [] :ordered []
            :kept [pool-kept {:questions ["q2"] :claim "" :asked_as "q2"}]}])
      (let [[b] (blockers entries)]
        (is (= [{:id "q1" :question "Is the pool in scope?" :context "The pool is a third of the change."
                 :options pool-branches}
                {:id "q2" :question "Phase it?"}]
               (:questions b)))
        (is (not (contains? b :options)) "no branches beside the questions")
        ;; No design on this ledger has a summary to open with, so the posing judge restated it.
        (is (= "What the design commits to." (:summary b)) "the context they share is the design's, restated")
        (is (empty? (report/shown-problems (shown b))) "nothing shown cites the ledger")
        (is (not (str/includes? (shown b) "r1")) "nor names the run")
        (is (= (dissoc b :seq) (report/validate-event :blocker (dissoc b :seq))) "the ledger takes the blocker")))
    (testing "one kept: its branches beside :needs, its context after the design's summary"
      (go [{:settled [] :ordered [{:id "q2" :answer 26}]
            :kept [pool-kept]}])
      (let [[b] (blockers entries)]
        (is (= "Is the pool in scope?" (:needs b)))
        (is (= pool-branches (:options b)))
        (is (= "What the design commits to.\n\nThe pool is a third of the change." (:summary b)))
        (is (not (str/includes? (:summary b) "for what only you can decide")))
        (is (= (dissoc b :seq) (report/validate-event :blocker (dissoc b :seq))))))
    (testing "an unreconciled stop keeps every question's branches"
      (go [nil nil])
      (let [[b] (blockers entries)]
        (is (true? (:unreconciled b)))
        (is (= [pool-branches nil] (mapv :options (:questions b))))
        (is (str/starts-with? (:summary b) "What the design commits to."))
        (is (str/includes? (:summary b) "not checked against what you have already answered"))
        (is (= (dissoc b :seq) (report/validate-event :blocker (dissoc b :seq))))))))

(deftest an-invalidating-finding-stops-the-run-over-a-refuted-premise
  ;; 59ba98e7, invalidating-stops-the-run: premise dispatch went to the amender first.
  (let [entries (atom {}) reads (atom 0)]
    (on-ledger entries
               #(reconciling reads [{:settled [] :ordered []
                                     :kept [{:questions ["q1"] :claim "pool-in-scope" :text "Is the pool in scope?"}]}]
                  (fn []
                    (with-redefs [record/design-decision!
                                  (fn [_] (assoc (weighed-ask :invalidating [{:id "q1" :text "Is the pool in scope?"}])
                                                 :premise-rulings [{:id "agg-sums" :ruling :refuted :reason "x"}]))]
                      (let [out (run record/design-judge-stage (ctx))]
                        (is (= [:asked :escalate] [(:status out) (:control out)])
                            "the run ends asking; no amender is handed the round")
                        (is (= 1 (count (blockers entries)))))))))))

(deftest a-parsed-ask-over-a-refuted-premise-still-stops-on-its-invalidating-finding
  ;; 647970fe: the decision the parser makes of the judge's answer, not a hand-built one. Its :ask
  ;; became :resurvey and lost its weights, so premise dispatch handed the round to the amender.
  (let [entries (atom {}) reads (atom 0)
        parsed  (record/parse-design-decision
                 (json/generate-string
                  {:recommend "ask" :reason "r" :asks "Is the pool in scope?" :asks_about ["pool-in-scope"]
                   :questions [{:id "q1" :text "Is the pool in scope?"}]
                   :checks [{:check "goal_served" :status "broken" :note "n"}]
                   :findings [{:claim-id "pool-in-scope" :claim "the goal is not served" :cites ["c"]
                               :check "goal_served" :for_person true :weight "invalidating"}
                              {:claim-id "agg-sums" :claim "a second summing path" :cites ["src/b.clj:9"]}]
                   :premise_rulings [{:id "agg-sums" :ruling "refuted" :reason "x"}]})
                 4 (into #{} (concat report/derivations report/strata-derivations)) nil nil
                 #{"pool-in-scope" "agg-sums"} ["agg-sums"])]
    (is (= :resurvey (:recommend parsed)))
    (on-ledger entries
               #(reconciling reads [{:settled [] :ordered []
                                     :kept [{:questions ["q1"] :claim "pool-in-scope" :text "Is the pool in scope?"}]}]
                  (fn []
                    (with-redefs [record/design-decision! (fn [_] parsed)]
                      (let [out (run record/design-judge-stage (ctx))]
                        (is (= [:asked :escalate] [(:status out) (:control out)])
                            "no re-survey's amender after an invalidating finding"))))))))

(deftest a-proceed-settling-every-question-without-a-change-is-reconciled
  ;; 1ceb9ba7, one-reconciled-ask: a judge's settlement naming no change carrying it may still
  ;; order an amendment, so a proceed holding one stops to reconcile instead of clearing.
  (let [entries (atom {}) reads (atom 0)
        settling (assoc (decision :proceed :checks [(check :goal-served :held)])
                        :settled-questions [{:id "q2" :source :judge :settled-by 26 :by "phase it"}])]
    (on-ledger entries
               #(reconciling reads [{:settled [] :ordered [{:id "q2" :answer 26}] :kept []}]
                  (fn []
                    (with-redefs [record/design-decision! (fn [_] settling)]
                      (let [out (run record/design-judge-stage (ctx))]
                        (is (= 1 @reads) "the settlement is reconciled before the design clears")
                        (is (nil? (:status out)) "it orders the amender, and the run may go on: back to amend")
                        (is (= :amend (get-in out [:record :recommend])))
                        ;; 56510786: appended as a :proceed, the ledger read as proceeding before the
                        ;; ordered amendment ran.
                        (let [d (get @entries (:appended-seq out))]
                          (is (= :amend (:recommend d)) "the ledger records the amendment the run goes on to")
                          (is (report/validate-event :design-decision (dissoc d :seq))
                              "and takes it: the order is the finding an :amend carries"))
                        (is (empty? (blockers entries))))))))))

(deftest a-stop-that-orders-the-amender-goes-back-to-amend
  ;; one-reconciled-ask: a non-invalidating stop ordering a question while the run may go on.
  (let [entries (atom {4 {:format :design :seq 4}}) reads (atom 0)
        asking  (assoc (decision :ask :checks [(check :goal-served :broken)]
                                 :findings [{:cites ["c"] :claim "phase or not" :claim-id "phases" :check :goal-served
                                             :for-person true :weight :detail}])
                       :questions two-questions)]
    (on-ledger entries
               #(reconciling reads [{:settled [] :ordered [{:id "q2" :answer 26}]
                                     :kept [{:questions ["q1"] :claim "" :text "Is the pool in scope?"}]}]
                  (fn []
                    (with-redefs [record/design-decision! (fn [_] asking)]
                      (let [out (run record/design-judge-stage (ctx))]
                        (is (nil? (:status out)) "back to amend")
                        (is (empty? (blockers entries)) "no blocker")
                        (is (= :amend (get-in out [:record :recommend])))
                        (is (str/includes? (:claim (first (:findings out))) "entry 26")
                            "the amender is handed the change the person's answer orders")
                        (is (= [{:id "q1" :text "Is the pool in scope?"}]
                               (:questions (get @entries (:appended-seq out))))
                            "the kept question stays in the run's chain")
                        (let [d (get @entries (:appended-seq out))]
                          (is (= :amend (:recommend d)) "56510786: the ledger reads :amend, never :ask, before the amender runs")
                          (is (report/validate-event :design-decision (dissoc d :seq)))
                          (is (= [["q2" 26]] (mapv (juxt :id :answer) (:ordered-questions d)))
                              "the order is recorded before any amender applies it")
                          (is (= ["q2"] (mapv :id (:ordered (#'record/ordered-owed [:nido "ws-1"]
                                                                                   {:format :design :seq (:design-seq d)}))))
                              "so an amender that fails, is limited or changes nothing leaves it owed to the next run")))))))
    (testing "at the iteration cap it cannot go back, and asks"
      (reset! entries {})
      (on-ledger entries
                 #(reconciling reads [{:settled [] :ordered [{:id "q2" :answer 26}]
                                       :kept [{:questions ["q1"] :claim "" :text "Is the pool in scope?"}]}]
                    (fn []
                      (with-redefs [record/design-decision! (fn [_] asking)]
                        (let [out (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "r1" :max-iters 1}))]
                          (is (= :asked (:status out)))
                          (is (= 1 (count (blockers entries))))))))))))

(deftest the-next-run-amends-what-was-ordered-first
  ;; one-reconciled-ask: ordered questions are the next run's amender's first step, before any
  ;; standing-ask stop and before a judge.
  (let [launched (atom 0)
        entries  (atom {24 {:format :design :seq 24}
                        30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r0"
                                  :ordered-questions [{:id "q2" :answer 26 :text "Phase it?"}])})]
    (on-ledger entries
               #(with-redefs [record/newest-design (fn [_ _] (get @entries 24))
                              record/design-decision! (fn [_] (swap! launched inc) (decision :amend))]
                  (let [out (run record/design-judge-stage (ctx))]
                    (is (zero? @launched) "no judge before the ordered amendment")
                    (is (nil? (:status out)))
                    (is (= :amend (get-in out [:record :recommend])))
                    (is (= ["q2"] (:ordered-first out)))
                    (is (str/includes? (:claim (first (:findings out))) "answer at entry 26 to the question it settles: Phase it?")
                        "the amender is told the answer to apply"))))))

(deftest an-order-reaches-the-design-a-run-ended-on
  ;; one-reconciled-ask: a detail round amended 32 into 40 and the clock ended the run before a
  ;; judge read 40; the orders its stop recorded on 32's decision are the next run's first step.
  (let [entries (atom {32 {:format :design :seq 32}
                       35 (assoc (decision :amend) :seq 35 :design-seq 32 :run-id "r1")
                       40 {:format :design :seq 40 :supersedes {:seq 32 :why "amended"}}
                       41 (assoc (decision :ask) :seq 41 :design-seq 32 :run-id "r1"
                                 :ordered-questions [{:id "q2" :answer 26 :text "Phase it?"}])})
        owed    #(on-ledger entries (fn [] (mapv :id (:ordered (#'record/ordered-owed [:nido "ws-1"] (get @entries %))))))]
    (is (= ["q2"] (owed 40)))
    (swap! entries assoc 42 {:format :design :seq 42 :supersedes {:seq 40 :why "applied"}})
    (is (= [] (owed 42)) "an amendment after the order is the one that applied it")))

(deftest a-run-withdraws-its-parked-question-once-it-no-longer-asks-it
  ;; Blockers the earlier gate parked mid-run are still withdrawn by the run that parked them.
  (let [legacy  {:format :blocker :summary "s" :needs "Should this design run stop?" :after "a"
                 :options [{:label "Stop the run" :summary "s"} {:label "Let it run" :summary "s"}]
                 :standing-ask {:run-id "r1" :decision-seq 45}}
        parked  #(atom {45 (assoc (decision :ask) :seq 45 :run-id "r1")
                        46 (assoc legacy :seq 46)})
        answers (fn [entries] (filterv #(= :blocker-answered (:format %)) (vals @entries)))]
    (let [entries (parked)]
      (on-ledger entries #(record/settle-run-asks! [:nido "ws-1"] "r1" {:status :cleared}))
      (is (= [{:by :nido :blocker-seq 46}] (mapv #(select-keys % [:by :blocker-seq]) (answers entries)))
          "a run that cleared the design leaves no question standing for the person"))
    (let [entries (parked)]
      (on-ledger entries #(record/settle-run-asks! [:nido "ws-1"] "r1"
                                                   {:status :asked :record {:asks "is this worth doing now?"}}))
      (is (empty? (answers entries)) "the question the run ends asking is the one it hands over"))))

(deftest a-run-its-cap-ends-with-questions-open-asks-at-its-end
  ;; detail-never-interrupts: the budget, wall clock or cap ending a run with questions open is a stop.
  (let [entries (atom {24 {:format :design :seq 24}
                       30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r1" :questions two-questions)})
        reads   (atom 0)]
    (on-ledger entries
               #(reconciling reads [{:settled [{:id "q2" :settled_by 26 :applied_in 0 :by "phase it"}] :ordered []
                                     :kept [{:questions ["q1"] :claim "" :text "Is the pool in scope?"}]}]
                  (fn [] (record/settle-run-asks! [:nido "ws-1"] "r1" {:status :timed-out :config {:cwd "/w"}}))))
    (let [[b] (blockers entries)
          d   (get @entries 31)]
      (is (= {:run-id "r1" :decision-seq 31 :questions [["q1"]]} (:design-ask b))
          "the blocker is parked over the decision as the reconciled set leaves it")
      (is (= "Is the pool in scope?" (:needs b)))
      (testing "the reconciled set is recorded on the ledger: its settlement and the question it keeps"
        (is (= :design-decision (:format d)))
        (is (= [{:id "q2" :source :reconciled :settled-by 26 :by "phase it"}] (:settled-questions d)))
        (is (= [{:id "q1" :text "Is the pool in scope?" :posed true}] (:questions d)))))
    (testing "a set that keeps nothing still records what it settled and ordered, for the next run"
      (let [entries (atom {24 {:format :design :seq 24}
                           30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r4" :questions two-questions)})]
        (on-ledger entries
                   #(reconciling (atom 0) [{:settled [{:id "q1" :settled_by 26 :applied_in 0 :by "pool is in"}]
                                            :ordered [{:id "q2" :answer 26}] :kept []}]
                      (fn [] (record/settle-run-asks! [:nido "ws-1"] "r4" {:status :max-iters :config {:cwd "/w"}}))))
        (let [d (get @entries 31)]
          (is (empty? (blockers entries)) "nothing is kept, so nothing is asked")
          (is (= [["q2" 26]] (mapv (juxt :id :answer) (:ordered-questions d))) "the order is recorded")
          (is (= [["q1" 26]] (mapv (juxt :id :settled-by) (:settled-questions d))) "the settlement is recorded")
          (is (= ["q2"] (on-ledger entries #(mapv :id (:ordered (#'record/ordered-owed [:nido "ws-1"] (get @entries 24))))))
              "and the next run over the design finds what it owes its amender"))))
    (testing "a line the last amend stage could not repair, with no judge left to read it, is asked"
      (let [entries (atom {30 (assoc (decision :amend) :seq 30 :design-seq 24 :run-id "r3")})
            seen    (atom nil)
            posed   (atom nil)]
        (on-ledger entries
                   #(with-redefs [record/run-round! (posing/posing
                                                     (fn [r] (reset! seen (:prompt r))
                                                       {:ok (json/generate-string
                                                             {:settled [] :ordered []
                                                              :kept [{:questions ["q1"] :claim "" :asked_as "q1"}]})})
                                                     {"q1" {:text "Should a sent message stay upright?"
                                                            :context "The amender could not hold it."}})
                                  record/answered (fn [& _] nil)]
                      (reset! posed (record/settle-run-asks! [:nido "ws-1"] "r3"
                                                             {:status :max-iters :config {:cwd "/w"}
                                                              :carry {:amend-questions ["[sent-upright] — held"]}}))))
        (is (str/includes? @seen "[sent-upright] — held") "the reconciling read is handed the line")
        ;; Not a question a blocker may ask as written: a design judge poses it, and it is asked so.
        (is (= "Should a sent message stay upright?" (:needs (first (blockers entries)))))
        (is (not (str/includes? (:summary (first (blockers entries))) "[sent-upright]")))
        (is (= [] (#'report/blocker-part-problems (first (blockers entries)))))
        (is (= {} @posed))))
    (testing "a line no design judge can pose in two answers asks no one, and the run ends naming it"
      (let [entries (atom {30 (assoc (decision :amend) :seq 30 :design-seq 24 :run-id "r3")})
            poses   (atom 0)
            out     (on-ledger entries
                               #(with-redefs [record/run-round! (fn [r]
                                                                  (if (= :pose-questions (:kind r))
                                                                    (do (swap! poses inc) (posing/answer r))
                                                                    {:ok (json/generate-string
                                                                          {:settled [] :ordered []
                                                                           :kept [{:questions ["q1"] :claim "" :asked_as "q1"}]})}))
                                              record/answered (fn [& _] nil)]
                                  (record/settle-run-asks! [:nido "ws-1"] "r3"
                                                           {:status :max-iters :config {:cwd "/w"}
                                                            :carry {:amend-questions ["[sent-upright] — held"]}})))]
        (is (= 2 @poses) "posed twice")
        (is (empty? (blockers entries)) "no blocker")
        (is (= ["[sent-upright] — held"] (get-in out [:unposed :questions])) "the run's end names it")))
    (testing "a run whose stop already ended it unposed is not posed again at its end"
      ;; stop-poses-the-rest: a stop whose posing failed twice writes no blocker; the run's end posed
      ;; again and could park one under a final status of :unposed.
      (let [entries (atom {24 {:format :design :seq 24}
                           30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r3" :questions two-questions)})
            rounds  (atom 0)
            out     (on-ledger entries
                               #(with-redefs [record/run-round! (fn [r]
                                                                  (swap! rounds inc)
                                                                  (if (= :pose-questions (:kind r))
                                                                    (posing/answer r)
                                                                    {:ok (json/generate-string
                                                                          {:settled [] :ordered []
                                                                           :kept [{:questions ["q1"] :claim "" :asked_as "q1"}]})}))
                                              record/answered (fn [& _] nil)]
                                  (record/settle-run-asks! [:nido "ws-1"] "r3"
                                                           {:status :unposed :config {:cwd "/w"}
                                                            :carry {:amend-questions ["[sent-upright] — held"]}})))]
        (is (= 0 @rounds) "no reconciling read and no posing judge is launched")
        (is (empty? (blockers entries)) "no blocker")
        (is (= {} out))))
    (testing "a run whose amender could do nothing, its questions still held, stops for the person"
      ;; The live re-run's follow-on over a copy of ws-20261203-c4f31e (ws-20261204-8bd6c4): rounds
      ;; that would ask but held a repair went on to amend, the last amender declined, and the run
      ;; ended :amend-noop holding four questions no stop had reconciled and no blocker asked.
      (doseq [status [:amend-noop :nothing-to-amend]]
        (let [entries (atom {24 {:format :design :seq 24}
                             30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r5" :questions two-questions)})]
          (on-ledger entries
                     #(reconciling (atom 0) [{:settled [] :ordered []
                                              :kept [{:questions ["q1" "q2"] :claim "" :asked_as "q1"}]}]
                        (fn [] (record/settle-run-asks! [:nido "ws-1"] "r5" {:status status :config {:cwd "/w"}}))))
          (is (= [[["q1" "q2"]]] (mapv #(get-in % [:design-ask :questions]) (blockers entries))) (str status)))))
    (testing "a run whose questions already stand before the person asks nothing more"
      (doseq [[why blocker] [["its own stop asked them" {:run-id "r2" :decision-seq 30 :questions [["q1"]]}]
                             ["an earlier run's unanswered blocker asks them, the standing ask it ended on"
                              {:run-id "r0" :decision-seq 30 :questions [["q1"]]}]]]
        (let [entries (atom {30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r2" :questions two-questions)
                             31 {:format :blocker :seq 31 :needs "Is the pool in scope?" :design-ask blocker}})
              reads   (atom 0)]
          (on-ledger entries #(reconciling reads [] (fn [] (record/settle-run-asks! [:nido "ws-1"] "r2"
                                                                                    {:status :asked :config {:cwd "/w"}}))))
          (is (zero? @reads) why)
          (is (= 1 (count (blockers entries))) why))))
    (testing "two failed reads record the amend stage's line on a decision before its blocker"
      ;; one-reconciled-ask: the :unreconciled blocker asks every question the chain holds; the line an
      ;; amender raised is recorded as asked too, so the next run reads it open and clears nothing.
      (let [entries (atom {24 {:format :design :seq 24}
                           30 (assoc (decision :amend) :seq 30 :design-seq 24 :run-id "r3")})]
        (on-ledger entries
                   #(with-redefs [record/run-round! (posing/posing (fn [_] {:outcome :no-output})
                                                                   {"q1" {:text "Should a sent message stay upright?"}})
                                  record/answered (fn [& _] nil)]
                      (record/settle-run-asks! [:nido "ws-1"] "r3"
                                               {:status :timed-out :config {:cwd "/w"}
                                                :carry {:amend-questions ["[sent-upright] — held"]}})))
        (let [[b] (blockers entries)
              d   (get @entries (get-in b [:design-ask :decision-seq]))]
          (is (true? (:unreconciled b)))
          (is (= :design-decision (:format d)) "the blocker is over a decision")
          (is (not= 30 (:seq d)) "a new one, recording what was asked")
          (is (not (str/blank? (:asks d))) "asking it, as `answered` reads a standing question")
          (is (some #(= "Should a sent message stay upright?" (:text %)) (:questions d))
              "holding the amender's line, as a design judge posed it, as a question put to the person"))))
    (testing "a decision the ledger refuses parks no blocker over one that does not hold its questions"
      ;; one-reconciled-ask: a blocker over a decision that does not hold its questions asks what no
      ;; later run reads back; the run ends :unrecorded, naming them.
      (doseq [[why reads] [["two failed reads" [nil nil]]
                           ["a reconciled set keeping the line"
                            [{:settled [] :ordered [] :kept [{:questions ["q1"] :claim "" :asked_as "q1"}]}]]]]
        (let [entries (atom {24 {:format :design :seq 24}
                             30 (assoc (decision :amend) :seq 30 :design-seq 24 :run-id "r3")})
              out     (on-ledger entries
                                 #(with-redefs [record/append! (fn [_ _] {:refused {:reason :schema}})]
                                    (reconciling (atom 0) reads {"q1" {:text "Should a sent message stay upright?"}}
                                      (fn [] (record/settle-run-asks! [:nido "ws-1"] "r3"
                                                                      {:status :timed-out :config {:cwd "/w"}
                                                                       :carry {:amend-questions ["[sent-upright] — held"]}})))))]
          (is (empty? (blockers entries)) why)
          (is (= {:reason :schema} (get-in out [:unrecorded :refused])) why)
          (is (some #(= % "Should a sent message stay upright?") (get-in out [:unrecorded :questions])) why))))
    (testing "a blocker the person answered in a note no longer stands for the questions"
      ;; answered-never-reposed: a note is their words like any other reply, so the run's end reads it.
      (let [entries (atom {24 {:format :design :seq 24}
                           30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r0" :questions two-questions)
                           31 {:format :blocker :seq 31 :needs "Is the pool in scope?"
                               :design-ask {:run-id "r0" :decision-seq 30 :questions [["q1"] ["q2"]]}}})
            reads   (atom 0)]
        (on-ledger entries
                   #(reconciling reads [{:settled [{:id "q1" :settled_by 32 :applied_in 0 :by "the pool is in"}]
                                         :ordered [] :kept [{:questions ["q2"] :claim "" :text "Phase it?"}]}]
                      (fn [] (with-redefs [record/answered (fn [& _] {:words [{:seq 32 :kind :note :why "the pool is in"}]})]
                               (record/settle-run-asks! [:nido "ws-1"] "r8"
                                                        {:status :timed-out :config {:cwd "/w"}
                                                         :carry {:decision-seq 30}})))))
        (is (pos? @reads) "the run's end reconciles what it holds against the note")
        (is (= [[["q2"]]] (mapv #(get-in % [:design-ask :questions])
                                (filterv #(= "r8" (get-in % [:design-ask :run-id])) (blockers entries))))
            "and asks only what the note left open")))
    (testing "a line this run's amender raised over a decision an earlier run's blocker asks is still asked"
      (let [entries (atom {24 {:format :design :seq 24}
                           30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r0" :questions two-questions)
                           31 {:format :blocker :seq 31 :needs "Is the pool in scope?"
                               :design-ask {:run-id "r0" :decision-seq 30 :questions [["q1"] ["q2"]]}}})
            seen    (atom nil)]
        (on-ledger entries
                   #(with-redefs [record/run-round! (posing/posing (fn [r] (reset! seen (:prompt r))
                                                      {:ok (json/generate-string
                                                            {:settled [] :ordered []
                                                             :kept [{:questions ["q3"] :claim "" :text "Split the pool too?"}]})}))
                                  record/answered (fn [& _] nil)]
                      (record/settle-run-asks! [:nido "ws-1"] "r6"
                                               {:status :timed-out :config {:cwd "/w"}
                                                :carry {:decision-seq 30 :amend-questions ["Split the pool too?"]}})))
        (is (str/includes? (str @seen) "Split the pool too?") "the amender's line is reconciled")
        (is (not (str/includes? (str @seen) "Is the pool in scope?"))
            "the questions the earlier blocker stands over are not asked a second time")
        (let [mine (filterv #(= "r6" (get-in % [:design-ask :run-id])) (blockers entries))]
          (is (= [[["q3"]]] (mapv #(get-in % [:design-ask :questions]) mine)))
          (is (= ["q1" "q2" "q3"]
                 (mapv :id (:questions (get @entries (get-in (first mine) [:design-ask :decision-seq])))))
              "the decision keeps the questions the earlier blocker asks beside the new one"))))
    (testing "a run that converged, or a dry run, asks nothing more"
      (doseq [final [{:status :converged} {:status :dry-run :config {:cwd "/w" :dry-run? true}}]]
        (let [entries (atom {30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r2" :questions two-questions)})
              reads   (atom 0)]
          (on-ledger entries #(reconciling reads [] (fn [] (record/settle-run-asks! [:nido "ws-1"] "r2" final))))
          (is (zero? @reads) (str (:status final)))
          (is (empty? (blockers entries)) (str (:status final))))))))

(deftest a-question-the-last-judge-still-asks-reaches-the-person-at-the-run-s-end
  ;; design-loop-73158d71: its last judge posed q4 over claims it still asked the person about, and
  ;; the reconciling read at the run's end settled q4 by an earlier answer, applied in the design
  ;; that judge had just found the contradiction in — so nobody was asked and the next run derived
  ;; it again.
  (let [asks (assoc (decision :ask :findings [{:cites ["c"] :claim "owned before it exists?" :check :goal-served
                                               :claim-id "owned" :for-person true}
                                              {:cites ["c"] :claim "the pool is unrouted" :check :routing-coherent
                                               :claim-id "routes"}])
                    :seq 30 :design-seq 24 :run-id "r1" :questions two-questions)
        end  (fn [d]
               (let [entries (atom {24 {:format :design :seq 24} 30 d})
                     seen    (atom nil)]
                 (on-ledger entries
                            #(with-redefs [record/run-round! (posing/posing (fn [r] (reset! seen (:prompt r))
                                                               {:ok (json/generate-string
                                                                     {:settled (for [q (:questions d)
                                                                                     :when (str/includes? @seen (:text q))]
                                                                                 {:id (:id q) :settled_by 26 :applied_in 24
                                                                                  :by "settled"})
                                                                      :ordered [] :kept []})}))
                                           record/answered (fn [& _] (let [said [{:seq 26 :kind :note :why "phase it"}]]
                                                                       {:answered-since said :words said}))]
                               (record/settle-run-asks! [:nido "ws-1"] "r1" {:status :timed-out :config {:cwd "/w"}})))
                 {:entries entries :prompt @seen}))]
    (testing "a question about a claim the judgement asks the person about is asked, never settled"
      (let [{:keys [entries prompt]} (end (assoc asks :question-claims {"q1" "owned" "q2" "elsewhere"}))
            [b] (blockers entries)
            d   (get @entries (get-in b [:design-ask :decision-seq]))]
        (is (= [["q1"]] (get-in b [:design-ask :questions])))
        (is (= "Is the pool in scope?" (:needs b)))
        (is (not (str/includes? prompt "Is the pool in scope?")) "the reading is never handed it")
        (is (str/includes? prompt "Phase it?") "what the judgement no longer asks is the reading's to judge")
        (is (not-any? #(= "q1" (:id %)) (:settled-questions d)) "q1 is given no settlement and no :applied-in")
        (is (= ["q2"] (mapv :id (:settled-questions d))))))
    (testing "a question about a claim the judgement refutes is kept too"
      (let [{:keys [entries]} (end (assoc asks :question-claims {"q1" "routes" "q2" "elsewhere"}))]
        (is (= [["q1"]] (get-in (first (blockers entries)) [:design-ask :questions])))))
    (testing "without a claim per question, every question about what :asks-about names is kept"
      (let [{:keys [entries prompt]} (end (assoc asks :asks-about ["owned#1" "pool"]))]
        (is (nil? prompt) "nothing is left for a reading")
        (is (= [["q1"] ["q2"]] (get-in (first (blockers entries)) [:design-ask :questions])))))
    (testing "a question about no claim the judgement finds against is the reading's to settle"
      (let [{:keys [entries]} (end (assoc asks :asks-about ["elsewhere"]))]
        (is (empty? (blockers entries)))
        (is (= #{"q1" "q2"} (into #{} (map :id) (:settled-questions (get @entries 31)))))))))

(deftest every-end-but-convergence-reconciles-what-the-run-holds
  ;; ed5deb74, one-reconciled-ask: an amender killed on its budget ended the run :amend-launch-failed,
  ;; a status no enumerated set of ends held, so its open questions went unreconciled and unasked.
  ;; No set is kept now: the engine's ends, the record pipeline's own, and one added later all stop.
  (doseq [status (concat (disj rloop/engine-statuses :converged)
                         [:amend-launch-failed :usage-limited :amend-noop :nothing-to-amend :amend-invalid
                          :amend-touched-code :tree-switched :worktree-outgrew :goal-superseded :unrecorded
                          :disputed :asks-settled :resurvey-failed :an-end-added-later])]
    (let [entries (atom {24 {:format :design :seq 24}
                         30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r9" :questions two-questions)})]
      (on-ledger entries
                 #(reconciling (atom 0) [{:settled [] :ordered []
                                          :kept [{:questions ["q1" "q2"] :claim "" :asked_as "q1"}]}]
                    (fn [] (record/settle-run-asks! [:nido "ws-1"] "r9" {:status status :config {:cwd "/w"}}))))
      (is (= [[["q1" "q2"]]] (mapv #(get-in % [:design-ask :questions]) (blockers entries))) (str status)))))

(deftest a-run-that-reused-an-earlier-decision-reconciles-it-at-its-end
  ;; 561c049d, one-reconciled-ask: a run whose first step was ordered-first's amendment over r0's
  ;; decision appended no decision of its own; its end looked one up by its own run id, found none,
  ;; and the lines its amender could not repair left the run asked of no one.
  (let [entries (atom {24 {:format :design :seq 24}
                       30 (assoc (decision :ask) :seq 30 :design-seq 24 :run-id "r0"
                                 :questions [{:id "q1" :text "Is the pool in scope?"}]
                                 :ordered-questions [{:id "q2" :answer 26 :text "Phase it?"}])})
        seen    (atom nil)]
    (testing "the round that reuses it carries it as the decision the run operates on"
      (on-ledger entries
                 #(with-redefs [record/newest-design (fn [_ _] (get @entries 24))]
                    (is (= 30 (get-in (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "r7"}))
                                      [:carry :decision-seq]))))))
    (on-ledger entries
               #(with-redefs [record/run-round! (posing/posing (fn [r] (reset! seen (:prompt r))
                                                  {:ok (json/generate-string
                                                        {:settled [] :ordered []
                                                         :kept [{:questions ["q1"] :claim "" :text "Is the pool in scope?"}
                                                                {:questions ["q2"] :claim "" :text "Split the pool too?"}]})}))
                              record/answered (fn [& _] nil)]
                  (record/settle-run-asks! [:nido "ws-1"] "r7"
                                           {:status :amend-noop :config {:cwd "/w"}
                                            :carry {:decision-seq 30 :amend-questions ["Split the pool too?"]}})))
    (is (str/includes? @seen "Split the pool too?") "the amender's line reaches the reconciling read")
    (is (str/includes? @seen "Is the pool in scope?") "with the reused decision's own question")
    (is (= [{:run-id "r7" :decision-seq 31 :questions [["q1"] ["q2"]]}]
           (mapv :design-ask (blockers entries)))
        "one blocker, parked over the reused decision as the set leaves it")))

(deftest a-rebuilt-decision-that-keeps-a-question-is-not-settled
  ;; 6d3592da, one-reconciled-ask: an earlier stop settled every question of the decision; a later
  ;; set over it kept a new one, but the rebuilt record still said :asks-settled, so every reader
  ;; of standing asks dropped the question it was rebuilt to keep.
  (let [settled (assoc (decision :ask) :seq 30 :asks-settled true
                       :asks "Nothing is left to ask: 1 question(s) settled by the person's answers.")
        chain   [{:id "q3" :claim nil :text "Split the pool too?"}]
        rec     (#'record/reconciled-record settled
                 {:kept [{:questions ["q3"] :claim "" :text "Split the pool too?"}] :settled [] :ordered []}
                 chain)]
    (is (not (:asks-settled rec)))
    (is (= [{:id "q3" :text "Split the pool too?"}] (#'record/posed-questions rec)) "the kept question stands")
    (is (= ["q3"] (mapv :id (#'record/chain-questions rec))) "and is in the next run's chain")
    (testing "a set that keeps nothing still settles it"
      (is (:asks-settled (#'record/reconciled-record settled {:kept [] :settled [] :ordered []} chain))))))

;; ── A worktree read in place that outgrows its declaration ─────────────────

(deftest an-in-place-design-amender-is-not-launched-once-code-appears-beside-the-declaration
  ;; The judge read the worktree holding only its declaration; code appeared while it ran. The
  ;; amender launching next would capture that tree as its starting point, so neither the judge
  ;; stage's check nor its own trespass reading would ever see the code.
  (let [prompts (atom [])]
    (with-redefs [tree/reading (constantly {:rev "abc" :overlay ["canvas"] :ahead 3})]
      (let [[out appended] (with-amend {:prompts prompts
                                        :writes (fn [p] (spit p (pr-str {:record (assoc a-design :effort :M)})))}
                                       (ctx :config {:cwd "/w" :run-id "r1" :in-place-design true}
                                            :findings [(check :relation-honest :broken)]
                                            :record (decision :amend)))]
        (is (= :worktree-outgrew (:status out)))
        (is (empty? @prompts) "no amender launched")
        (is (nil? appended))))))

(deftest an-amender-launch-after-the-tree-moved-never-runs
  ;; The gate is at every launch, a re-ask's included.
  (let [launches (atom 0)
        other    (assoc a-design :seq 9)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  record/surveyed-revision (fn [_ _ _] (if (zero? @launches) "aaa1111" "bbb2222"))
                  nido.coordinator.agent/launch! (fn [_] (swap! launches inc) {:num-turns 1})]
      (is (= 1 (do (try (#'record/launch-amender!
                         (ctx :config {:cwd "/w" :run-id "r1" :read-at {:rev "aaa1111"}})
                         {:label "a" :first-message "m" :out-path "/tmp/x.edn" :over other})
                        (catch Exception _ nil))
                   @launches)))
      (is (= :tree-switched
             (try (#'record/launch-amender!
                   (ctx :config {:cwd "/w" :run-id "r1" :read-at {:rev "aaa1111"}})
                   {:label "b" :first-message "m" :out-path "/tmp/x.edn" :over other})
                  nil
                  (catch clojure.lang.ExceptionInfo e (:status (::record/unbound (ex-data e)))))))
      (is (= 1 @launches) "the second launch never ran"))))


(deftest an-in-place-design-reading-ends-the-run-once-code-appears-beside-the-declaration
  ;; The reading is chosen once per run. A run that started on a worktree holding only its
  ;; declaration kept judging that worktree after code was built into it, so later rounds judged
  ;; the design against a half-built draft of itself.
  (let [launched (atom 0)]
    (with-redefs [record/design-decision! (fn [_] (swap! launched inc) (decision :amend))
                  record/append!          (fn [_ _] nil)]
      (testing "code outside the spec dirs ends the round before a judge reads it"
        (with-redefs [tree/reading (fn [kind _ cwd _]
                                     (is (= [:design "/w"] [kind cwd]))
                                     {:rev "abc" :overlay ["canvas"] :ahead 3})]
          (let [out (run record/design-judge-stage
                         (ctx :config {:cwd "/w" :run-id "r1" :in-place-design true}))]
            (is (= [:worktree-outgrew :stop] [(:status out) (:control out)]))
            (is (= {:rev "abc" :overlay ["canvas"] :ahead 3} (:outgrew out))
                "what a run started now would read is on the round")
            (is (zero? @launched)))))
      (testing "a worktree still holding only its declaration is judged"
        (with-redefs [tree/reading (constantly {:dir "/w"})]
          (is (nil? (:status (run record/design-judge-stage
                                  (ctx :config {:cwd "/w" :run-id "r1" :in-place-design true})))))
          (is (= 1 @launched))))
      (testing "jj not saying which paths differ is no evidence the worktree moved"
        (with-redefs [tree/reading (constantly {:rev "abc" :overlay [] :ahead :unknown})]
          (is (not= :worktree-outgrew
                    (:status (run record/design-judge-stage
                                  (ctx :config {:cwd "/w" :run-id "r1" :in-place-design true})))))))
      (testing "a run reading a produced tree, or one it was given, never re-reads its worktree"
        (with-redefs [tree/reading (fn [& _] (throw (ex-info "read" {})))]
          (is (not= :worktree-outgrew (:status (run record/design-judge-stage (ctx))))))))))
;; ── acceptance-on-fixture-ledgers: ws-20261203-c4f31e entry 35, replayed ────────────────────────
;;
;; The round that stopped ws-20261203-c4f31e at entry 35 over its design at entry 32 asked the
;; person four questions. Three of them — (2) the deadline rule counting from phase 2, (3) the
;; services staying out of the queue, (4) the launches inside commands being named — the person's
;; settlements before it already answer (entries 10, 18 and 25). Replayed under the stop rule: the
;; run asks at most (1), records (2)–(4) under :ordered-questions, and the next run's amender is
;; handed (2)–(4) as its first step, with no answer of the person's recorded in between.

(def ^:private c4f-design
  (edn/read-string (slurp "test/fixtures/design-replay/c4f31e-design-32.edn")))

(def ^:private c4f-decision-35
  "Entry 35's recorded decision as its judge answered it: item (4)'s finding — a launcher missing
   from an inventory whose class is unchanged — weighed :detail; the others unweighed, so read
   :invalidating."
  (let [d (edn/read-string (slurp "test/fixtures/design-replay/c4f31e-decision-35.edn"))]
    (-> d
        (select-keys [:format :recommend :design-seq :reason :checks :findings :questions :asks :asks-about])
        (update :findings (fn [fs] (#'record/weighed (update fs 3 assoc :weight :detail)))))))

(def ^:private c4f-restated
  "Entry 35's (1), as a design judge restates it as one question at the stop."
  "May nido keep stopping work it started for its own reasons, while never stopping work to free memory?")

(deftest entry-35-s-round-replayed-asks-at-most-its-first-question
  (let [real-answered (var-get #'record/answered)
        ;; Entry 32 is an amender's record carrying the claims as the person wrote them upstream
        ;; (its :why says "as authored at entry 26"); the design it supersedes stands in for that
        ;; person-written record, so `answered` reads its claims as :authored.
        entries (atom {29 (-> c4f-design (assoc :seq 29) (dissoc :supersedes))
                       32 (assoc c4f-design :seq 32)})
        reads   (atom 0)
        settled [{:seq 10 :kind :note :why "Guarantees start in phase 2 … process-tree deadline cleanup continue."}
                 {:seq 18 :kind :note :why "Leave the services out, count what they launch"}
                 {:seq 25 :kind :note :why "Declare the launchers, gate them by law"}]
        reconciled {:settled [] :kept [{:questions ["q1"] :claim "never-kills-to-make-room"
                                        :text (:text (first (:questions c4f-decision-35)))}]
                    :ordered [{:id "q2" :answer 10} {:id "q3" :answer 18} {:id "q4" :answer 25}]}]
    (is (= [:invalidating :invalidating :invalidating :detail] (mapv :weight (:findings c4f-decision-35)))
        "item (4) is detail; the unweighed rest read invalidating")
    (on-ledger
     entries
     #(with-redefs [record/run-round! (posing/posing (fn [r]
                                        (swap! reads inc)
                                        (is (= :reconcile-asks (:kind r)) "no judge or amender is launched")
                                        {:ok (json/generate-string reconciled)})
                                      {"q1" {:text    c4f-restated
                                             :context (:text (first (:questions c4f-decision-35)))}})
                    record/answered (fn [& _] {:answered-since settled :words settled})
                    record/newest-design (fn [_ _] (get @entries 32))
                    record/design-decision! (fn [_] c4f-decision-35)]
        (let [out  (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "replay-1"}))
              d    (get @entries (:appended-seq out))
              bs   (blockers entries)]
          (testing "the run stops at that round, asking only (1)"
            (is (= [:asked :escalate] [(:status out) (:control out)]))
            (is (= 1 @reads) "one reconciling read")
            (is (= 1 (count bs)))
            (is (= [["q1"]] (get-in (first bs) [:design-ask :questions])))
            ;; Entry 35's (1) is longer than one sentence a blocker may ask, and recorded before the
            ;; rule: a design judge restates it as one question, its words whole as its context.
            (is (= [] (#'report/blocker-part-problems (first bs))) "the ledger's write contract admits the blocker")
            (is (= c4f-restated (:needs (first bs))) "never a wrapper naming the question by id")
            (is (str/starts-with? (:summary (first bs)) (:summary c4f-design)) "the design's own summary first")
            (is (str/includes? (:summary (first bs)) (:text (first (:questions c4f-decision-35)))))
            (is (not-any? (fn [t] (str/includes? (str (:needs (first bs)) (:questions (first bs))) t))
                          (map :text (rest (:questions c4f-decision-35))))
                "none of (2), (3) or (4) is put to the person"))
          (testing "(2), (3) and (4) are recorded for the next run's amender"
            (is (= [["q2" 10] ["q3" 18] ["q4" 25]] (mapv (juxt :id :answer) (:ordered-questions d))))
            (is (= [{:id "q1" :text c4f-restated :context (:text (first (:questions c4f-decision-35))) :posed true}]
                   (:questions d))))
          (testing "the next run over that design amends (2), (3) and (4) first, with no answer between"
            (let [answered? (fn [] (some (comp #{:blocker-answered} :format) (vals @entries)))
                  launched  (atom 0)
                  next-run  (with-redefs [record/design-decision! (fn [_] (swap! launched inc) nil)]
                              (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "replay-2"})))]
              (is (not (answered?)) "the person answered nothing in between")
              (is (zero? @launched) "no judge reads the design before its amender")
              (is (= ["q2" "q3" "q4"] (:ordered-first next-run)))
              (let [prompts (atom [])
                    before  @entries
                    clauses #'record/clauses
                    stated  (into {} (map (juxt :id :statement)) (get-in c4f-design [:model :claims]))
                    ;; Each ordered item, applied as its answer orders: (2) the deadline rule counts
                    ;; from phase 2, (3) the services stay out of the queue, (4) the launches inside
                    ;; commands are named launchers. Each rewrites a clause a grant holds, so each
                    ;; is declared as applying the answer it names.
                    applied {["never-kills-to-make-room" 5 10]
                             "until then, cleanup is today's process-tree kill, and the rule that a deadline ends everything a start began counts from phase 2 too."
                             ["bypass-is-closed" 8 18]
                             "the services' own processes are not counted, and the services stay out of the queue themselves, each launch they make queuing on its own."
                             ["bypass-is-closed" 2 25]
                             (str/replace (nth (clauses (stated "bypass-is-closed")) 1)
                                          "an on-demand JVM included —"
                                          "an on-demand JVM included, and the launches inside commands: nido work's interactive agent, the landing's and test runner's test processes, the memory bench's samples and the design explorer's fukan —")}
                    rewrite (fn [claims]
                              (mapv (fn [{:keys [id statement] :as c}]
                                      (let [cs (reduce (fn [cs [[cid n] text]] (if (= cid id) (assoc cs (dec n) text) cs))
                                                       (clauses statement) applied)]
                                        (assoc c :statement (str/join " " cs))))
                                    claims))
                    amended-design (-> (dissoc c4f-design :seq)
                                       (update-in [:model :claims] rewrite)
                                       (assoc :held-changes (vec (for [[[id n answer]] applied]
                                                                   {:clause (str id "#" n) :as :applies-answer :answer answer}))))
                    ;; The real `answered`, over the ledger the first run left: its :asked-of reads
                    ;; entry 35 and its :authored the claims the person wrote at 32, so the append
                    ;; guards the amendment meets are the ones a live run meets.
                    real-ledger (fn [f] (with-redefs [record/answered      real-answered
                                                      ws/amended-seqs      (constantly #{})
                                                      record/person-notes  (fn [_ _] (mapv (fn [{n :seq w :why}] {:seq n :text w}) settled))]
                                          (f)))
                    real    (real-ledger (fn [] (record/answered :nido "ws-1" (get @entries 32))))
                    _       (is (seq (:asked-of real)) "entry 35's ask is read off the ledger")
                    _       (is (seq (:authored real)) "and the claims the person wrote at 32")
                    _       (is (= ["never-kills-to-make-room"]
                                   (real-ledger (fn [] (#'record/ledger-asked :nido "ws-1" (get @entries 32)))))
                                "only the claim of the question the stop kept is still held for the person")
                    [amended appended]
                    (with-redefs [record/answered      real-answered
                                  ws/amended-seqs      (constantly #{})
                                  record/person-notes  (fn [_ _] (mapv (fn [{n :seq w :why}] {:seq n :text w}) settled))]
                      (with-amend {:prev (assoc c4f-design :seq 32) :prompts prompts
                                   :writes (fn [p] (spit p (pr-str {:record amended-design})))}
                                  (-> next-run
                                      (assoc :config {:cwd "/w" :run-id "replay-2"}))))
                    appended (some-> appended read-string)
                    now      (into {} (map (juxt :id :statement)) (get-in appended [:model :claims]))]
                (is (= 1 (count @prompts)) "the amender is launched")
                (doseq [[n q] [[10 "q2"] [18 "q3"] [25 "q4"]]]
                  (is (str/includes? (first @prompts) (str "answer at entry " n))
                      (str q " reaches the amender as the change entry " n " orders")))
                (is (nil? (:status amended)) "and the run goes on to judge the amendment")
                (testing "the amendment it appends applies (2), (3) and (4), each declared as applying its answer"
                  (is (some? appended) "the amender's design is appended")
                  (doseq [[[id n answer] text] applied]
                    (is (str/includes? (str (now id)) text) (str id "#" n " carries entry " answer "'s answer")))
                  (is (= #{["never-kills-to-make-room#5" 10] ["bypass-is-closed#8" 18] ["bypass-is-closed#2" 25]}
                         (into #{} (map (juxt :clause :answer)) (:held-changes appended)))))
                (testing "no person's entry and no blocker between the two runs"
                  (is (= before @entries) "the ledger holds nothing new between the stop and the amendment")
                  (is (= 1 (count (blockers entries))))
                  (is (not-any? (comp #{:blocker-answered :note :approval} :format) (vals @entries))))))))))))

;; ── the live re-run's shape: a judge's settlement naming no change carrying it ──────────────────
;;
;; Re-run live over a copy of ws-20261203-c4f31e's ledger (ws-20261204-02d5f1), entry 35's judge
;; did not pose (2) and (4): it settled them itself — (2) by entry 10, applied in design 32; (4) by
;; entry 25, naming no design entry carrying the change entry 25 orders. Settled there, (4) never
;; reached the reconciling read, nothing was ordered, and the next run stopped at entry over (1)
;; with the launcher inventory still unamended.

(deftest a-judge-settlement-naming-no-change-is-reconciled-at-the-stop
  (let [;; q1 as the live judge worded it: longer than one sentence a blocker may ask.
        q1      "Apart from deadlines and the core cancelling a turn, may nido keep stopping work it started for its own reasons (closing an idle chat agent, stopping an idle on-demand JVM, a person's Ctrl-C), as long as the rule still never stops work to free memory?"
        q4      "Should the launches inside commands be named launchers?"
        live    (-> c4f-decision-35
                    (assoc :questions [{:id "q1" :text q1}] :asks q1
                           :settled-questions [{:id "q2" :source :judge :settled-by 10 :by "Guarantees start in phase 2" :applied-in 32}
                                               {:id "q4" :source :judge :settled-by 25 :by "Declare the launchers, gate them by law"}]))
        entries (atom {32 (assoc c4f-design :seq 32)})
        words   [{:seq 10 :kind :note :why "Guarantees start in phase 2"}
                 {:seq 25 :kind :note :why "Declare the launchers, gate them by law"}]
        prompts (atom [])]
    (on-ledger
     entries
     #(with-redefs [record/run-round! (posing/posing (fn [r]
                                        (swap! prompts conj (:prompt r))
                                        {:ok (json/generate-string
                                              {:settled [] :ordered [{:id "q4" :answer 25}]
                                               :kept [{:questions ["q1"] :claim "never-kills-to-make-room" :asked_as "q1"}]})})
                                      {"q1" {:text c4f-restated :context q1}})
                    record/answered (fn [& _] {:answered-since words :words words
                                               :asked {:seq 30 :questions [{:id "q1" :text q1} {:id "q2" :text "(2)"} {:id "q4" :text q4}]}})
                    record/newest-design (fn [_ _] (get @entries 32))
                    record/design-decision! (fn [_] live)]
        (let [out (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "live-shape"}))
              d   (get @entries (:appended-seq out))
              bs  (blockers entries)]
          (testing "the reconciling read is shown (4) in its own words, and not (2), which names its change"
            (is (= 1 (count @prompts)))
            (is (str/includes? (first @prompts) (str "q4: " q4)))
            (is (not (str/includes? (first @prompts) "q2"))))
          (testing "the read's order replaces the judge's settlement, and only (1) is asked"
            (is (= [["q4" 25]] (mapv (juxt :id :answer) (:ordered-questions d))))
            (is (= [["q2" :judge]] (mapv (juxt :id :source) (:settled-questions d))))
            (is (= [:asked [["q1"]]] [(:status out) (get-in (first bs) [:design-ask :questions])])))
          (testing "a question longer than a blocker may ask is restated as one, its words whole as its context"
            (is (< 240 (count q1)))
            (is (= [] (#'report/blocker-part-problems (first bs))) "the ledger's write contract admits the blocker")
            (is (= c4f-restated (:needs (first bs))))
            (is (str/includes? (:summary (first bs)) q1)))
          (testing "the next run hands (4) to its amender before any standing-ask stop"
            (let [next-run (with-redefs [record/design-decision! (fn [_] (throw (ex-info "judged first" {})))]
                             (run record/design-judge-stage (ctx :config {:cwd "/w" :run-id "live-shape-2"})))]
              (is (= ["q4"] (:ordered-first next-run))))))))))

;; ── the live re-run's follow-on: an ordered question come back ──────────────────────────────────
;;
;; Over the copy ws-20261204-4a9bba the first run's stop ordered (3) — the services staying out of
;; the queue — by entry 18, and the next run's amender applied it. That run's judge then ruled the
;; applied change one entry 18 never ordered and asked it afresh, and its stop kept it: the person
;; was asked (3) again. A stop's reconciling read is shown what earlier stops ordered, so the
;; question come back is settled by the answer that ordered it.

(deftest a-stop-shows-its-reading-what-earlier-stops-ordered
  (let [services "Should the dashboard and intake host stay out of the queue themselves?"
        entries  (atom {32 (assoc c4f-design :seq 32)
                        34 {:format :design-decision :seq 34 :design-seq 32 :recommend :ask
                            :ordered-questions [{:id "q3" :answer 18 :text services}]}
                        36 (-> c4f-design (assoc :seq 36 :supersedes {:seq 32}))})]
    (on-ledger
     entries
     #(let [orders (#'record/orders-standing [:nido "ws-1"] (get @entries 36))
            prompt (#'record/reconcile-prompt [{:id "q2" :claim "bypass-is-closed" :text "Should nido's long-running services stay out of the admission queue themselves?"}]
                                              {:orders-standing orders
                                               :words [{:seq 18 :kind :note :why "Leave the services out, count what they launch"}]}
                                              36)]
        (testing "an order an earlier stop recorded on the design's lineage stands, with the design that applies it"
          (is (= [{:id "q3" :answer 18 :text services :decision 34 :applied-in 36}] orders)))
        (testing "the reading is shown it, so a question about the same decision is settled by that answer"
          (is (str/includes? prompt "ALREADY ORDERED BY AN EARLIER STOP"))
          (is (str/includes? prompt (str "q3 at entry 34, ordered by entry 18, applied in design entry 36: " services))))
        (testing "an order on a design no later one has applied is shown as not yet applied"
          (is (= [nil] (mapv :applied-in (#'record/orders-standing [:nido "ws-1"] (assoc (get @entries 32) :seq 32))))))))))

(deftest a-judged-decision-records-what-its-round-skipped-as-settled
  (testing "settlement ran and skipped nothing: []"
    (let [appended (atom [])]
      (judging-a-model-design
       (decision :proceed :checks [(check :relation-honest :held)]) appended
       (fn []
         (run record/design-judge-stage (ctx))
         (is (= [] (:settled-skips (first @appended))))))))
  (testing "each skipped subject names the judgement that settled it, and its ledger when another"
    (let [appended (atom [])]
      (with-redefs [settled/settled (constantly {"b" {:ws-id "ws-2" :seq 5} "a" {:ws-id "ws-1" :seq 3}})]
        (judging-a-model-design
         (decision :proceed :checks [(check :relation-honest :held)]) appended
         (fn []
           (run record/design-judge-stage (ctx))
           (is (= [{:id "a" :settled-by 3} {:id "b" :settled-by 5 :ws-id "ws-2"}]
                  (:settled-skips (first @appended)))))))))
  (testing "a malformed skip is refused at write"
    (is (not (m/validate report/DesignDecision
                                  (assoc (decision :amend :checks [(check :relation-honest :held)])
                                         :settled-skips [{:id "a"}]))))))

(deftest only-a-round-whose-judge-ran-records-its-skips
  (let [skips #'record/with-settled-skips
        r     {:format :baseline-review :verdict :sufficient}
        s     {"a" {:ws-id "ws-1" :seq 3}}]
    (is (= [{:id "a" :settled-by 3}] (:settled-skips (skips r true true s "ws-1"))))
    (is (not (contains? (skips r false true s "ws-1") :settled-skips)) "reused or lost: no judge ran")
    (is (not (contains? (skips r true false s "ws-1") :settled-skips)) "settlement did not run")
    (is (not (contains? (skips (assoc r :carried-from 7) true true s "ws-1") :settled-skips))
        "a review carried from an earlier one reached no judge")
    (is (not (contains? (skips {:outcome :no-output} true true s "ws-1") :settled-skips))
        "no record, nothing to carry it")))
