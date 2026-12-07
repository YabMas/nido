(ns nido.review.record-test
  "The pure half of a round over a record: whether a baseline round is worth
   running, what the prompt puts in front of the judge, and what an answer has to
   look like to be recorded. The codex call itself is a seam and is not exercised
   here."
  (:require
   [nido.test.launches :as launches]
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [malli.core :as m]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]
   [nido.coordinator.report.model :as model]
   [nido.review.frontend :as frontend]
   [nido.review.launch :as launch]
   [nido.review.posing :as posing]
   [nido.review.record :as record]
   [nido.review.retreat :as retreat]
   [nido.review.settled :as settled]
   [nido.review.stages :as stages]))

(def ^:private baseline
  {:format       :baseline
   :seq          3
   :area         "order totalling"
   :bounded-by   "everything that reads or writes a money amount on an order"
   :shape        "The aggregate is the only thing that sums lines."
   :modules      [{:id "mod-the-order-aggregate" :module "the order aggregate"
                   :hides "the order in which lines are summed"
                   :interface "an order's total"}
                  {:id "mod-the-invoice-reader" :module "the invoice reader"
                   :hides "the invoice document's layout"
                   :interface "renders a total it is handed"}]
   :composition  "Only the aggregate can see the lines, so only it can sum them;
                  the invoice reader consumes the total it produces."
   :load-bearing [{:id "c1" :property "the aggregate is the only summing path"
                   :falsified-by "a caller outside the aggregate that reads lines and sums them"
                   :readings [{:lens :parnas/dependency :verdict :on-interface
                               :because "callers take the total, never the lines"}]
                   :evidence ["src/order/aggregate.clj:12"]}]
   :health       [{:id "invoice-resums" :axis :design
                   :observation "two summing paths where the design claims one"
                   :evidence ["src/order/invoice.clj:88"]}]
   :read         ["src/order/aggregate.clj"]
   :unknowns     ["whether the CSV importer bypasses the aggregate"]})

(def ^:private design
  {:format     :design
   :seq        4
   :summary    "Rounding moves to a single point on the order total."
   :shape      "One rounding boundary at the order aggregate."
   :invariants ["a total is rounded exactly once"]
   :standing   {:relation :conforms}
   :baseline   {:seq 3 :relation :within}
   :effort     :M})

;; ── Worth running ───────────────────────────────────────────────────────────

(deftest a-baseline-with-checkable-claims-is-worth-verifying
  (is (record/baseline-round-worth-running? baseline))
  (is (record/baseline-round-worth-running?
       (assoc baseline :load-bearing [] :health (:health baseline)))
      "health alone is checkable — every observation carries evidence"))

(deftest a-baseline-with-nothing-checkable-is-not
  (is (not (record/baseline-round-worth-running? nil)))
  (is (not (record/baseline-round-worth-running?
            (dissoc (assoc baseline :load-bearing []) :health)))
      "nothing to refute means a round could only produce prose"))

;; ── What the judge is shown ─────────────────────────────────────────────────

(deftest the-baseline-prompt-asks-about-the-decomposition
  (let [p (record/baseline-prompt {:baseline baseline})]
    (testing "the modules and what each hides"
      (is (str/includes? p "MODULES — the decomposition claimed"))
      (is (str/includes? p "hides:     the order in which lines are summed"))
      (is (str/includes? p "interface: an order's total")))
    (testing "and how they are claimed to produce the behaviour"
      (is (str/includes? p "COMPOSITION — how those are claimed"))
      (is (str/includes? p "Only the aggregate can see the lines")))
    (testing "each claim arrives with what would refute it, and how it was read"
      (is (str/includes? p "the aggregate is the only summing path"))
      (is (re-find #"\[c\d+\] the aggregate" p) "and the claim carries its id")
      (is (str/includes? p "refuted by: a caller outside the aggregate"))
      (is (str/includes? p "read as parnas/dependency = on-interface")))
    (testing "and the perspectives themselves, so both sides read a verdict alike"
      (is (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH"))
      (is (str/includes? p "from Out of the Tar Pit"))
      (is (str/includes? p "A READING IS A CLAIM TOO")))
    (testing "the refs are still handed over, as where to look"
      (is (str/includes? p "src/order/aggregate.clj:12")))
    (is (str/includes? p "SUFFICIENT IS THE EXPECTED OUTCOME"))
    (is (str/includes? p "MUST cite"))
    (is (str/includes? p "INSUFFICIENT"))
    (is (str/includes? p "whether the CSV importer bypasses the aggregate")
        "a declared unknown is honesty already recorded, not a finding to make")))

(deftest the-baseline-judge-states-what-a-narrowing-excludes-not-its-wording
  ;; Watched: a judge's :needs dictated the replacement statement, the amender adopted it verbatim,
  ;; and the next round refuted exactly that statement.
  (let [p (record/baseline-prompt {:baseline baseline})]
    (is (str/includes? p "narrowing must EXCLUDE")
        "wording a judge supplies is written in unread, and is the next reading's finding")
    (is (not (str/includes? p "REFUTED READING AFTER READING"))
        "a record with no refutation run tells the judge nothing about one"))
  (is (str/includes? (get-in (json/parse-string (#'record/baseline-review-schema #{}) true)
                             [:properties :findings :items :properties :needs :description])
                     "never replacement wording")
      "the schema's field description is what the judge reads as it writes :needs")
  (let [p (record/baseline-prompt {:baseline baseline
                                   :running {"c1" 2 "invoice-resums" 3 "mod-the-order-aggregate" 4}})]
    (is (str/includes? p "[c1] refuted 2 readings running"))
    (is (str/includes? p "narrows it to the paths you read")
        "a claim reworded and refuted again is narrowed or withdrawn, never extended")
    (is (str/includes? p "Never ask it to cover more"))
    (is (not (str/includes? p "[invoice-resums] refuted"))
        "an observation is offered no withdrawal, so the judge is not told to propose one")
    (is (not (str/includes? p "[mod-the-order-aggregate] refuted"))
        "an element's enumeration has its own repair, restatement by category"))
  (testing "one refutation is an ordinary reading"
    (is (not (str/includes? (record/baseline-prompt {:baseline baseline :running {"c1" 1}})
                            "REFUTED READING AFTER READING"))))
  (testing "a settled claim is no check, and nothing is asked of its :needs"
    (is (not (str/includes? (record/baseline-prompt {:baseline baseline :running {"c1" 2}
                                                     :settled {"c1" {:seq 4}}})
                            "REFUTED READING AFTER READING")))))

(deftest the-baseline-judge-is-shown-every-counterexample-a-read-subject-was-refuted-with
  ;; Watched: a clause refuted twice in one run was rewritten, confirmed by two judges at the same
  ;; text and tree, and refuted a third time on the very counterexample the amender had been shown.
  (let [refuted {"c1"             [{:seq 5 :claim "billing/totals.clj sums lines itself"
                                    :cites ["src/billing/totals.clj:40"]}
                                   {:seq 7 :claim "the CSV importer sums lines" :cites []}]
                 "invoice-resums" [{:seq 7 :claim "the invoice takes the aggregate's total" :cites []}]}
        p       (record/baseline-prompt {:baseline baseline :refuted-with refuted})]
    (is (str/includes? p "REFUTED BEFORE IN THIS RECORD'S LINEAGE")
        "a judge reading a rewrite cold re-confirms what an earlier judge already refuted")
    (is (str/includes? p "billing/totals.clj sums lines itself")
        "every counterexample, the oldest included: a confirmation since does not make one false")
    (is (str/includes? p "citing: src/billing/totals.clj:40")
        "the citation is what lets the judge go and look rather than take the claim on trust")
    (is (str/includes? p "answers EVERY counterexample listed under it")
        "a confirmation that does not answer a known counterexample is the sample that missed it")
    (testing "a counterexample FOUND AGAINST BEFORE already shows is not shown twice"
      (let [p (record/baseline-prompt {:baseline baseline :refuted-with refuted
                                       :prior {"c1" {:seq 7 :finding {:claim "the CSV importer sums lines"}}}})]
        (is (= 1 (count (re-seq #"the CSV importer sums lines" p))))
        (is (str/includes? p "billing/totals.clj sums lines itself"))))
    (testing "a settled subject is no check, and its refutations are not put to the judge"
      (let [p (record/baseline-prompt {:baseline baseline :refuted-with refuted
                                       :settled {"c1" {:seq 4}}})]
        (is (not (str/includes? p "billing/totals.clj sums lines itself")))
        (is (str/includes? p "the invoice takes the aggregate's total")))))
  (is (not (str/includes? (record/baseline-prompt {:baseline baseline})
                          "REFUTED BEFORE IN THIS RECORD'S LINEAGE"))
      "a lineage that refuted nothing tells the judge nothing"))

(deftest the-baseline-prompt-refuses-the-plane-that-never-converges
  ;; The failure this is aimed at: asked to check a baseline against a large
  ;; subsystem, a judge finds true things about it forever. An implementation
  ;; has no fixed point; a decomposition does.
  (let [p (record/baseline-prompt {:baseline baseline})]
    (is (str/includes? p "not reviewing the code for\ndefects"))
    (is (str/includes? p "belongs to code\nreview"))
    (is (str/includes? p "does that specific counterexample exist"))
    (is (str/includes? p "Neither is a finding that reports a bug in code the baseline"))))

(deftest a-baseline-from-before-the-move-still-makes-a-prompt
  ;; Legacy records are readable, so a round over one has to be too — it simply
  ;; has no decomposition to ask about.
  (let [p (record/baseline-prompt
           {:baseline (dissoc baseline :modules :composition)})]
    (is (not (str/includes? p "MODULES —")))
    (is (not (str/includes? p "COMPOSITION — how those are claimed")))
    (is (str/includes? p "the aggregate is the only summing path"))))

;; ── the shared model, as a judge reads it ────────────────────────────────────

(def ^:private model-baseline
  (-> baseline
      (dissoc :modules :composition :load-bearing)
      (assoc :model {:elements [{:id "canvas.order/aggregate" :sort :module
                                 :hides "the order in which lines are summed"
                                 :interface "an order's total"}]
                     :claims   [{:id "one-summing-path" :about ["canvas.order/aggregate"]
                                 :statement "the aggregate is the only summing path"
                                 :falsified-by "a caller outside the aggregate that reads lines and sums them"
                                 :evidence {:by :test :tests ["order.aggregate-test/one-path"]}
                                 :read-at ["src/order/aggregate.clj:12"]}]})))

(deftest a-model-baseline-shows-its-elements-and-claims-by-id
  (let [p (record/baseline-prompt {:baseline model-baseline})]
    (is (str/includes? p "ELEMENTS —"))
    (is (str/includes? p "[canvas.order/aggregate] (module)"))
    (is (str/includes? p "[one-summing-path] the aggregate is the only summing path"))
    (is (str/includes? p "about:      canvas.order/aggregate")
        "a claim says which elements it is about, by the ids the judge can cite back")
    (is (str/includes? p "checked by: tests order.aggregate-test/one-path"))
    (is (not (str/includes? p "LOAD-BEARING —")) "the survey section has nothing to show for a model")
    (is (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH")
        "a model carries readings as the survey did, so the lenses are shown")))

(deftest a-model-baseline-is-worth-verifying-on-its-claims-alone
  (is (record/baseline-round-worth-running? (dissoc model-baseline :health))))

(deftest a-model-design-is-judged-claim-by-claim
  (let [d (-> design
              (dissoc :invariants)
              (assoc :model {:elements [{:id "canvas.order/aggregate" :sort :module}]
                             :claims   [{:id "rounded-once" :about ["canvas.order/aggregate"]
                                         :statement "a total is rounded exactly once"
                                         :falsified-by "two rounding calls reached for one total"
                                         :evidence {:by :round}}]}))
        p (record/design-prompt {:design d})]
    (is (str/includes? p "[rounded-once] a total is rounded exactly once"))
    (is (not (str/includes? p "Invariants:")))
    (is (str/includes? p "Populate confirmed with the claims you checked"))
    (is (str/includes? p "RULE ON EVERY CLAIM YOU ARE ASKED TO CHECK")
        "a claim left without a ruling is what stops a proceed")))

(def ^:private any-era
  "Every check of either era, for an answer whose era is not what the test is about."
  (into #{} (concat report/derivations report/strata-derivations)))

(deftest a-judge-that-asks-nothing-keeps-its-settlements
  ;; 30f4bac3, answered-never-reposed: a judge settling every standing question asks nothing, and
  ;; its settlements were dropped with the blank asks.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "proceed" :reason "r" :asks ""
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings []
                                  :settled_questions [{:id "q1" :by "they said hide them" :entry 84 :applied_in 90}]})
           4 any-era)]
    (is (= [{:id "q1" :by "they said hide them" :answer 84 :applied-in 90}] (:settled-questions r)))
    (is (= [{:id "q1" :source :judge :settled-by 84 :by "they said hide them" :applied-in 90}]
           (:settled-questions (#'record/questions-carried
                                r {:seq 40 :questions [{:id "q1" :text "Hide them?"}]}
                                {:answered-since [{:seq 84 :kind :design :why "hide them"}]
                                 :words [{:seq 84 :kind :design :why "hide them"}]})))
        "and the question is not carried as unanswered")))

(deftest two-findings-on-one-claim-carry-the-heavier-weight
  ;; 51f72f43, person-findings-weighed: the carried map kept only the last finding's weight. Carried
  ;; by the question each finding puts to the person (f6faf23d).
  (let [weights #(get-in (#'record/second-reading {:iter 1} {:seq 5}
                                                  {:recommend :ask :asks "a?" :findings %})
                         [:carry :quiet :ask :weights])]
    (is (= {"q1" :invalidating}
           (weights [{:claim-id "x" :for-person true :weight :invalidating :question "q1"}
                     {:claim-id "x" :for-person true :weight :detail :question "q1"}])))
    (is (= {"q1" :invalidating}
           (weights [{:claim-id "x" :for-person true :weight :detail :question "q1"}
                     {:claim-id "x" :for-person true :weight :invalidating :question "q1"}])))
    (is (= {"q1" :invalidating "q2" :detail}
           (weights [{:claim-id "x" :for-person true :weight :invalidating :question "q1"}
                     {:claim-id "x" :for-person true :weight :detail :question "q2"}]))
        "two questions on one claim each carry their own weight")))

(deftest a-decision-records-the-claims-its-judge-confirmed
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "proceed" :reason "r" :asks "worth it?"
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings [] :confirmed ["[rounded-once]" "lines-exact" ""]})
           4 any-era)]
    (is (= ["rounded-once" "lines-exact"] (:confirmed r)) "ids, brackets and blanks taken off")
    (is (report/validate-event :design-decision r) "and the ledger takes it")))

(deftest a-commitment-the-code-does-not-meet-yet-is-owed-not-confirmed
  ;; A pre-build round confirms claims as sound commitments, and settlement read them as true of the
  ;; tree the judge read — so a later round at that tree skipped claims the code refutes.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "proceed" :reason "r" :asks "worth it?"
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings [] :unchecked []
                                  :confirmed [{:id "rounded-once" :evidence ["src/a.clj:3"] :at_this_tree "holds"}
                                              {:id "lines-exact" :evidence ["src/a.clj:9"] :at_this_tree "owed"}]})
           4 any-era)]
    (is (= ["rounded-once"] (:confirmed r)))
    (is (= {"rounded-once" ["src/a.clj:3"]} (:checked-at r)))
    (is (= ["lines-exact"] (:owed r)))
    (is (report/validate-event :design-decision r))))

(deftest a-finding-keyed-to-no-claim-is-paired-with-the-one-its-prose-names
  ;; agentic-rag R5: the finding was about retrieval-composition and named no claim id, so the claim
  ;; stayed :unruled and the figures counted the refutation against "the record".
  (let [answer (fn [& findings]
                 (json/generate-string {:recommend "amend" :reason "r" :asks "a"
                                        :checks [{:check "goal_served" :status "held" :note "n"}]
                                        :findings (vec findings)}))
        parse  #(record/parse-design-decision % 4 any-era #{"h1"} nil
                                              #{"retrieval-composition" "window-clips"})
        one    (first (:findings (parse (answer {:claim "the retrieval composition reads one source"
                                                 :cites ["record: retrieval-composition"]}))))]
    (is (= "retrieval-composition" (:claim-id one)))
    (is (true? (:claim-paired one)) "the ledger has to say the judge did not name it")
    (is (report/validate-event :design-decision (parse (answer {:claim "retrieval composition" :cites ["c"]}))))
    (is (nil? (:claim-id (first (:findings (parse (answer {:claim "retrieval composition and window clips"
                                                            :cites ["c"]}))))))
        "which of two claims a finding refutes is the judge's to say")
    (is (= "window-clips" (:claim-id (first (:findings (parse (answer {:claim-id "window-clips"
                                                                       :claim "retrieval composition"
                                                                       :cites ["c"]}))))))
        "a claim the judge named is never re-paired")
    (is (nil? (:claim-id (first (:findings (parse (answer {:claim "retrieval composition" :cites ["h1"]}))))))
        "a route cited beside the claim takes the finding off it, as it does a claim the judge named")))

(deftest a-finding-citing-only-cross-ruled-clauses-is-paired-with-no-claim-its-prose-names
  ;; Watched: a finding citing only a stratum's reading was paired with a claim its prose named in
  ;; passing, so the reading's repair was shown as an unrepaired finding against that claim.
  (let [id (fn [ids & cites]
             (:claim-id (#'record/cite-paired ids {:claim "offsets recipe-independent-anchor takes" :cites cites})))]
    (is (nil? (id ["recipe-independent-anchor"] "across-stratum-pure-construction#1" "across-shape#2")))
    (is (= "recipe-independent-anchor"
           (id ["recipe-independent-anchor"] "across-shape#2" "recipe-independent-anchor#1"))
        "a claim cited beside the clause is what the finding is against")
    (is (= "across-lines" (:claim-id (#'record/cite-paired ["across-lines"] {:claim "c" :cites ["across-lines#1"]})))
        "a claim whose own id opens that way is still a claim")))

;; Watched: a design listing modal-footer under :baseline :breaks, and a judge confirming modal-footer
;; holds at the pre-change tree — which cleared its refutation run and counted it confirmed, while a
;; :breaks id that was no element of the design was dropped.
(deftest a-holds-of-what-the-design-breaks-is-owed-not-confirmed
  (let [result {:confirmed  ["modal-footer" "rounded-once"]
                :checked-at {"modal-footer" ["src/modals.clj:270"] "rounded-once" ["src/a.clj:3"]}}
        checks #{"modal-footer" "rounded-once"}
        r      (#'record/rule result checks checks ["[modal-footer]"])]
    (is (= ["rounded-once"] (:confirmed r))
        "a truth about the code the design says it breaks is not a reading of the design")
    (is (= ["modal-footer"] (:owed r)) "it is still ruled on, so it does not stop the round as :unruled")
    (is (not (contains? (:checked-at r) "modal-footer")))
    (is (= {"modal-footer" 1}
           (record/refuted-running {:model {:claims [{:id "modal-footer"}]} :baseline {:breaks ["[modal-footer]"]}}
                                   [{:findings [{:claim-id "modal-footer"}]} r]))
        "and the subject's refutation run survives it")
    (is (= ["modal-footer" "rounded-once"] (:confirmed (#'record/rule result checks checks)))
        "a round with no :breaks confirms as before")))

(deftest a-round-resolves-a-design-over-the-model-a-fork-would-derive
  ;; A :breaks entry carrying its reason was compared to claim ids as written, so it took nothing
  ;; out; and the round's reading of a design's model is the one a fork and a merge derive.
  (let [c        (fn [id] {:id id :about ["agg"] :statement id :falsified-by "f" :evidence {:by :round}})
        baseline {:model {:elements [{:id "agg" :sort :module :hides "h" :interface "i"}]
                          :claims   [(c "c1") (c "c2")]}}
        design   {:model    {:elements [{:id "agg" :sort :module}] :claims [(c "c3")]}
                  :baseline {:seq 2 :relation :revisit :breaks ["c2 — rounding moves"] :note "n"}}]
    (with-redefs [stages/cited-baseline (fn [_ _] baseline)]
      (is (= ["c1" "c3"] (mapv :id (get-in (#'record/effective-design [:brian "ws"] design) [:model :claims]))))
      (is (= (model/effective (:model baseline) (:model design) ["c2"])
             (:model (#'record/effective-design [:brian "ws"] design)))))))

(deftest an-owed-ruling-keeps-what-the-judge-read
  ;; Owed rulings reversed earlier refutations with file:line evidence in the judge's answer, and the
  ;; ledger kept a bare id list: neither the reversal nor what it rested on could be read back.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "proceed" :reason "r" :asks "worth it?"
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings [] :unchecked []
                                  :confirmed [{:id "lines-exact" :evidence ["src/a.clj:9"] :at_this_tree "owed"}]})
           4 any-era)]
    (is (= {"lines-exact" ["src/a.clj:9"]} (:owed-at r)))
    (is (report/validate-event :design-decision r) "and the ledger takes it"))
  (let [result {:confirmed  ["modal-footer"] :checked-at {"modal-footer" ["src/modals.clj:270"]}}]
    (is (= {"modal-footer" ["src/modals.clj:270"]}
           (:owed-at (#'record/rule result #{"modal-footer"} #{"modal-footer"} ["modal-footer"])))
        "a holds turned owed by :breaks keeps what was read, under the ruling it now is")))

(deftest a-question-the-reading-settled-weighs-nothing-in-the-ask-it-carries
  ;; detail-never-interrupts: the reading before asked an invalidating question about [goal] and a
  ;; detail one about [launchers]; this reading settled the first by the person's entry and keeps the
  ;; second. The settled question's weight must not stamp the pairing :invalidating and stop the run.
  (let [ask    {:seq 40 :asks "Is the goal right?\n\nWhich launchers?"
                :questions [{:id "q1" :text "Is the goal right?"} {:id "q2" :text "Which launchers?"}]
                :weights {"q1" :invalidating "q2" :detail}
                :about ["goal" "launchers"] :asks-about ["goal" "launchers"]}
        record {:format :design-decision :recommend :ask :asks "Which launchers?"
                :questions [{:id "q2" :text "Which launchers?"}]
                :settled-questions [{:id "q1" :source :judge :settled-by 37 :by "the goal stands"}]
                :asks-about ["launchers"]
                :findings [{:claim-id "launchers" :claim "which?" :for-person true :weight :detail
                            :question "q2"}]}
        r      (#'record/with-readings record (constantly true) {:ask ask})]
    (is (some? (:paired-ask r)) "it still pairs with what the reading before holds open")
    (is (not (get-in r [:paired-ask :invalidating])) "but the settled question's weight is not carried")
    (is (not (#'record/invalidating? r)))
    (is (= ["launchers"] (:asks-about r)) "nor the claim it was about")))

(deftest a-quiet-round-carries-no-weight-for-a-question-it-settled
  ;; detail-never-interrupts: a reading that asks again carries the ask on to the next; a question
  ;; of the earlier ask it settled must not ride on in the carried weights.
  (let [subject {:format :design :seq 5}
        ctx     {:iter 2 :carry {:quiet {:seq 5 :ask {:seq 40 :asks "Is the goal right?\n\nWhich launchers?"
                                                     :questions [{:id "q1" :text "Is the goal right?"}
                                                                 {:id "q2" :text "Which launchers?"}]
                                                     :weights {"q1" :invalidating "q2" :detail}
                                                     :about ["goal" "launchers"]}}}}
        record  {:format :design-decision :recommend :ask :asks "Which launchers?"
                 :questions [{:id "q2" :text "Which launchers?"}]
                 :settled-questions [{:id "q1" :source :judge :settled-by 37 :by "the goal stands"}]
                 :asks-about ["launchers"]
                 :findings [{:claim-id "launchers" :claim "which?" :for-person true :weight :detail
                             :question "q2"}]}
        carried (get-in (#'record/second-reading ctx subject record 41) [:carry :quiet :ask])]
    (is (= {"q2" :detail} (:weights carried)))
    (is (= ["launchers"] (:about carried)))))

(deftest a-settled-question-weighs-nothing-whatever-claim-it-shares
  ;; f6faf23d, person-findings-weighed / detail-never-interrupts: the reading before asked an
  ;; invalidating q1 and a detail q2, both about [c]; this reading settles q1 by the person's entry
  ;; and keeps q2. Weights by claim kept q1's on [c], handed it to q2 and stopped the run.
  (let [subject {:format :design :seq 5}
        first   {:format :design-decision :recommend :ask :asks "Is the goal right?\n\nWhich launchers?"
                 :questions [{:id "q1" :text "Is the goal right?"} {:id "q2" :text "Which launchers?"}]
                 :asks-about ["c"]
                 :findings [{:claim-id "c" :claim "goal?" :for-person true :weight :invalidating :question "q1"}
                            {:claim-id "c" :claim "which?" :for-person true :weight :detail :question "q2"}]}
        ctx     (#'record/second-reading {:iter 1} subject first 40)
        ask     (#'record/carried-ask ctx subject)
        record  {:format :design-decision :recommend :ask :asks "Which launchers?"
                 :questions [{:id "q2" :text "Which launchers?"}]
                 :settled-questions [{:id "q1" :source :judge :settled-by 37 :by "the goal stands"}]
                 :asks-about ["c"]
                 :findings [{:claim-id "c" :claim "which?" :for-person true :weight :detail :question "q2"}]}]
    (testing "the pairing"
      (let [r (#'record/with-readings record (constantly true) {:ask ask})]
        (is (some? (:paired-ask r)))
        (is (not (get-in r [:paired-ask :invalidating])))
        (is (= [:detail] (mapv :weight (:findings r))) "q2 keeps the weight its readings gave it")
        (is (not (#'record/invalidating? r)))))
    (testing "the quiet carry"
      (let [carried (get-in (#'record/second-reading (assoc ctx :iter 2) subject record 41)
                            [:carry :quiet :ask])]
        (is (not-any? #{:invalidating} (vals (:weights carried))))))
    (testing "what a settled question was about leaves with it, though the reading holds no claim open"
      (let [split  (-> first
                       (assoc :asks-about [])
                       (assoc-in [:findings 0 :claim-id] "a")
                       (assoc-in [:findings 1 :claim-id] "b"))
            ask    (#'record/carried-ask (#'record/second-reading {:iter 1} subject split 40) subject)
            bare   (assoc record :asks-about [] :findings [])
            r      (#'record/with-readings bare (constantly true) {:ask ask})]
        (is (= ["b"] (:asks-about r)))))
    (testing "q2's own heavier weight still stands across the two readings"
      (let [heavy (#'record/carried-ask (#'record/second-reading {:iter 1} subject
                                                                 (assoc-in first [:findings 1 :weight] :invalidating) 40)
                                        subject)
            r     (#'record/with-readings record (constantly true) {:ask heavy})]
        (is (= [:invalidating] (mapv :weight (:findings r))))))))

(deftest a-finding-carries-the-id-of-the-question-it-numbered
  ;; f6faf23d: the judge numbers the question each person-bound finding is for; nido holds it to
  ;; that question's id, through the standing ask's ids and its own numbering.
  (let [answer (json/generate-string
                {:recommend "ask" :reason "r" :asks "Which launchers?\n\nIs the pool in scope?"
                 :checks [{:check "goal_served" :status "broken" :note "n"}]
                 :questions [{:id "q2" :text "Which launchers?"} {:id "" :text "Is the pool in scope?"}]
                 :findings [{:claim-id "c" :check "goal_served" :cites ["goal"] :claim "launchers" :evidence []
                             :for_person true :weight "detail" :question 1}
                            {:claim-id "c" :check "goal_served" :cites ["goal"] :claim "pool" :evidence []
                             :for_person true :weight "invalidating" :question 2}]})
        d      (#'record/questions-carried (record/parse-design-decision answer 9 #{:goal-served})
                                           {:seq 40 :questions [{:id "q1" :text "Is the goal right?"}
                                                                {:id "q2" :text "Which launchers?"}]}
                                           {})]
    (is (= ["q2" "q3"] (mapv :question (:findings d))) "the kept id, and the fresh one past the chain's")
    (is (= {"q2" :detail "q3" :invalidating} (#'record/carried-weights d)))
    (is (every? #(not (contains? % :asked-as)) (:findings d)))))

(deftest an-owed-ruling-against-an-earlier-finding-is-an-overturn
  (let [r (#'record/with-readings {:format :design-decision :owed ["writers-state-order"]}
                                  (constantly true)
                                  {:prior {"writers-state-order" {:ws-id "ws-1" :seq 55 :restated? false}}
                                   :asked ["writers-state-order"]})]
    (is (= [{:id "writers-state-order" :seq 55 :ws-id "ws-1" :restated? false}] (:overturns r))
        "holding a refuted claim sound reverses the refutation, and the ledger has to say so")
    (is (= ["writers-state-order"] (:read-once r)))))

;; Watched (9e0979): artifact-read-whole was reworded and confirmed, refuted, reworded and confirmed,
;; refuted — four refutations across eight rounds, each confirmation the first reading of new words in
;; a round with findings elsewhere. None was :read-once, since that marks a round that would hold, so
;; each ended the run, the count never passed 1 and the cap ended :max-iters instead of :unfixable.
(deftest a-first-reading-ends-no-refutation-run-whatever-the-verdict
  (let [confirm (#'record/with-readings {:format :baseline-review :confirmed ["artifact-read-whole"]
                                         :checked-at {"artifact-read-whole" ["a.clj:1"]}
                                         :findings [{:claim-id "other" :cites ["b.clj:2"] :claim "no"}]}
                                        (constantly false)
                                        {:asked ["artifact-read-whole" "other"]})
        refute  {:format :baseline-review :findings [{:claim-id "artifact-read-whole" :cites ["c.clj:3"] :claim "no"}]}]
    (is (nil? (:read-once confirm)) "a round that does not hold owes no second reading of itself")
    (is (= ["artifact-read-whole"] (:first-reading confirm))
        "but its confirmation of new words is still one reading of them, and the record has to say so")
    (is (report/validate-event :baseline-review (assoc confirm :verdict :falsified :reason "r" :baseline-seq 1))
        "and the ledger takes it")
    (is (= 2 (get (record/refuted-running nil [refute confirm refute]) "artifact-read-whole"))
        "a claim alternating confirmed and refuted is spent by the refutations, not reset by each first reading")
    (is (nil? (get (record/refuted-running nil [refute confirm (assoc confirm :first-reading [])])
                   "artifact-read-whole"))
        "a second confirmation is the pair, and ends the run")))

(deftest an-overturn-says-whether-the-claim-was-restated-since
  ;; Watched: R1 of a run :overturns'd two claims whose earlier wording an earlier run had refuted
  ;; and a hand amendment had restated — and the figures counted the confirmed repairs as the
  ;; judges reversing themselves, beside eight real reversals of unchanged text.
  (let [r (#'record/with-readings {:format :baseline-review :confirmed ["build-job" "sets"]
                                   :checked-at {"build-job" ["a.clj:1"] "sets" ["a.clj:2"]}}
                                  (constantly false)
                                  {:prior {"build-job" {:ws-id "ws-1" :seq 9 :restated? true}
                                           "sets"      {:ws-id "ws-1" :seq 9 :restated? false
                                                        :answered? true}}})]
    (is (= [{:id "build-job" :seq 9 :ws-id "ws-1" :restated? true}
            {:id "sets" :seq 9 :ws-id "ws-1" :restated? false :answered? true}]
           (:overturns r))
        "a confirmation of new words is a repair confirmed, of the same words a reversal unless answered, and only the row can say which")
    (is (report/validate-event :baseline-review (assoc r :verdict :sufficient :reason "r" :baseline-seq 1))
        "and the ledger takes it")))

(deftest a-clause-ruled-false-after-the-run-held-it-is-a-contradicted-confirmation
  ;; Watched: R1 held phase-1#2, R2 ruled the same promise false; the phase was false both rounds on
  ;; different clauses, so its readings read F,F and nothing showed R1's holding withdrawn.
  (let [held (#'record/held-clauses
              [{:seq 31 :clause-readings {"phase-1#2" {:ruling :held :text "one stored profile."}
                                          "phase-1#3" {:ruling :false :text "no re-read."}
                                          "c#1"       {:ruling :held :text "old words."}}}
               {:seq 33 :clause-readings {"phase-1#3" {:ruling :held :text "no re-read."}}}])
        r    (#'record/with-readings {:format :baseline-review
                                      :clause-readings {"phase-1#2" {:ruling :false :text "one stored profile."}
                                                        "phase-1#3" {:ruling :false :text "no re-read."}
                                                        "c#1"       {:ruling :false :text "new words."}}}
                                     (constantly false)
                                     {:held held})]
    (is (= [{:clause "phase-1#2" :seq 31} {:clause "phase-1#3" :seq 33}] (:contradicts-held-clause r))
        "the holding withdrawn is the run's latest of that clause, named by the entry that held it")
    (is (not-any? #(= "c#1" (:clause %)) (:contradicts-held-clause r))
        "a key is a position: the same key over new words is another clause, and ruling it false denies nothing")
    (is (report/validate-event :baseline-review (assoc r :verdict :sufficient :reason "r" :baseline-seq 1))
        "and the ledger takes it"))
  (is (= {} (#'record/held-clauses [{:seq 1 :clause-readings {"c#1" {:ruling :held :text "x"}}}
                                    {:seq 2 :clause-readings {"c#1" {:ruling :false :text "x"}}}]))
      "a clause the run last ruled false is held by nobody, so ruling it false again withdraws nothing"))

(deftest a-judgement-keeps-what-each-clause-was-ruled-on
  (let [owed {"c" [{:key "c#1" :text "It reads once." :field :statement :search? false}
                   {:key "c#2" :text "Nothing else writes it." :field :statement :search? true}
                   {:key "c#3" :text "It caches." :field :statement :search? false}]}
        r    (#'record/held-to-clauses
              {:findings [{:claim-id "c" :cites ["x"] :claim "no"}]
               :clause-rulings {"c#1" {:ruling :held :evidence ["a.clj:1"] :search ""}
                                "c#2" {:ruling :held :evidence ["a.clj:2"] :search ""}
                                "c#3" {:ruling :false :evidence [] :search ""}}}
              owed)]
    (is (= {"c#1" {:ruling :held :text "It reads once." :field :statement}
            "c#3" {:ruling :false :text "It caches." :field :statement}}
           (:clause-readings r))
        "the words are kept with the ruling, since a later amendment can put other words at the key")
    (is (not (contains? (:clause-readings r) "c#2"))
        "a held whole-tree clause naming no search is no holding, and nothing may later be said to deny it")
    (is (not (contains? r :clause-rulings)) "the answer's own rulings stay in its out.json")))

(def ^:private codex {:reviewer :codex})
(def ^:private claude {:reviewer :claude})

;; Watched (56c59f): the non-PDF scope question came back for_person with claim-id
;; highlight-from-server-page-ranges in R3 and R5, while both rounds' clause rulings held the
;; claim. Figures read it F,O,F,O,F with two :splits — the judge alternating, counted as refutations.
(deftest a-question-keyed-to-a-claim-refutes-nothing
  (let [asked {:claim-id "hl" :cites ["THE RECORD'S OPEN NOTES: non-PDF originals"] :claim "q"
               :for-person true}
        r     (#'record/with-readings {:format :design-decision :findings [asked]
                                       :confirmed ["hl"] :checked-at {"hl" ["a.clj:1"]}}
                                      (constantly false)
                                      {:carried {"hl" {:ruling :holds :judged-by codex}}})]
    (is (nil? (:splits r))
        "a question beside a claim held before is no reading denying it, or the judge's turn-taking reads as variance")
    (is (= [["hl" :confirmed]] (#'record/readings-of r))
        "the claim reads as what the judge ruled on it, not as falsified by the question about it")
    (is (= ["hl"] (:confirmed (#'record/rule {:findings [asked] :confirmed ["hl"] :checked-at {"hl" ["a.clj:1"]}}
                                             #{"hl"} #{"hl"})))
        "a confirmation beside a question stands: nothing refuted the claim")
    (is (= ["hl"] (#'record/awaiting-person {"hl" 2} {} [asked]))
        "the claim is still the one the person is asked about, which a capped run must not hand an amender")))

(deftest a-held-changes-unruled-declaration-survives-the-ruling
  ;; 3aab5a95, held-changes-declared-and-judged: `rule` rebuilt :unruled from the subjects alone.
  (let [r (#'record/rule {:format :design-decision :unruled ["a#2"]
                          :confirmed ["x"] :checked-at {"x" ["a.clj:1"]}}
                         #{"x"} #{"x"})]
    (is (= ["a#2"] (:unruled r)))
    (is (false? (report/proceeds? (assoc r :recommend :proceed :design-seq 1 :reason "r"
                                         :checks [{:check :goal-served :status :held :note "n"}]))))))

(deftest an-ask-in-the-same-words-keeps-the-weight-before-it
  ;; 09512c5b, person-findings-weighed: an identical ask carried no :paired-ask, so the reading
  ;; before's invalidating weight was lost.
  (let [ask {:seq 3 :asks "Is the pool in scope?" :weights {"q1" :invalidating}}
        r   (#'record/with-readings {:format :design-decision :recommend :ask :asks "Is the pool in scope?"}
                                    (constantly true) {:ask ask})]
    (is (true? (#'record/invalidating? r)))
    (is (= "Is the pool in scope?" (:asks r)) "the person reads the one question once")
    (is (true? (get-in r [:paired-ask :agreed])))))

(deftest a-reading-that-settled-the-asks-questions-carries-none-of-them
  ;; answered-never-reposed: pairing carried the reading before's question back over this reading's
  ;; settlement of it, and a proceed took the ask's words as a question again.
  (let [ask {:seq 3 :asks "Hide them?\n\nNotify?" :about ["x"]
             :questions [{:id "q1" :text "Hide them?"} {:id "q2" :text "Notify?"}]}
        read #(#'record/with-readings (merge {:format :design-decision :recommend :proceed} %)
                                      (constantly true) {:ask ask})]
    (let [r (read {:settled-questions [{:id "q1" :source :judge :settled-by 84}
                                       {:id "q2" :source :judge :settled-by 84}]})]
      (is (nil? (:unpaired-recommend r)) "an ask whose every question this reading settled holds nothing")
      (is (nil? (:questions r)))
      (is (str/blank? (str (:asks r)))))
    (let [r (read {:settled-questions [{:id "q1" :source :judge :settled-by 84}]})]
      (is (= [{:id "q2" :text "Notify?"}] (:questions r)))
      (is (= "Notify?" (:asks r)) "only what is still open is carried in its words"))))

(deftest a-clause-ruled-false-on-the-record-alone-is-no-reading
  (let [owed  {"hl" [{:key "hl#1" :text "Rows carry page ranges." :field :statement :search? false}]}
        noted {"hl#1" {:ruling :false :evidence ["THE RECORD'S OPEN NOTES — no PDF form is unresolved"]
                       :search ""}}
        asked {:claim-id "hl" :cites ["x"] :claim "q" :for-person true}]
    (is (nil? (:clause-readings (#'record/held-to-clauses {:findings [asked] :clause-rulings noted} owed)))
        "with only an open note and a question behind it, a false ruling has no counterexample to compare a holding with")
    ;; 1c763c: a clause ruled false citing the very filter it describes, with a scope question as
    ;; its subject's only finding, read as contradicting the clause the run had held.
    (is (nil? (:clause-readings (#'record/held-to-clauses
                                 {:findings [asked]
                                  :clause-rulings (assoc-in noted ["hl#1" :evidence] ["src/files.clj:72"])}
                                 owed)))
        "a false ruling whose subject's only finding is a person's question carries the question, whatever it cites")
    (is (= {"hl#1" {:ruling :false :text "Rows carry page ranges." :field :statement}}
           (:clause-readings (#'record/held-to-clauses
                              {:clause-rulings (assoc-in noted ["hl#1" :evidence] ["src/files.clj:72"])}
                              owed)))
        "a false ruling citing code with no question beside it is a reading")
    (is (= {"hl#1" {:ruling :false :text "Rows carry page ranges." :field :statement}}
           (:clause-readings (#'record/held-to-clauses
                              {:findings [(dissoc asked :for-person)] :clause-rulings noted} owed)))
        "and so is one whose counterexample a refutation of its subject carries")))

;; Watched (da6d82): m-facade, its words unchanged, was confirmed by codex in R1 and by claude in
;; R2, but a sibling's amendment had knocked the R1 confirmation off standing, so R2 recorded it as
;; another :first-reading and its run stayed at 3 — named :unfixable on a claim nobody touched.
(deftest an-independent-confirmation-pairs-with-the-reading-a-knock-on-reopened
  (let [read      (fn [judge knock-on]
                    (#'record/with-readings {:format :baseline-review :code-identity "t"
                                             :confirmed ["m-facade"] :checked-at {"m-facade" ["a.clj:1"]}
                                             :findings [{:claim-id "other" :cites ["b.clj:2"] :claim "no"}]
                                             :judged-by judge}
                                            (constantly false)
                                            {:knock-ons {"m-facade" knock-on}
                                             :asked ["m-facade" "other"]}))
        knocked   {:ws-id "ws-1" :seq 17 :moved ["text-less"] :judged-by codex}
        refute    {:format :baseline-review
                   :findings [{:claim-id "m-facade" :cites ["c.clj:3"] :claim "no"}]}
        paired    (read claude knocked)]
    (is (nil? (:first-reading paired))
        "another judge confirming the same words beside an amended sibling is the second reading")
    (is (nil? (get (record/refuted-running nil [refute refute refute paired]) "m-facade"))
        "so the run on the untouched claim ends")
    (is (nil? (:splits paired)) "a knock-on pairs; it is no reading the confirmation is set against")
    (is (= ["m-facade"] (:first-reading (read codex knocked)))
        "the judge that confirmed it before agreeing with itself is still one sample")
    (is (= ["m-facade"] (:first-reading (read claude (assoc knocked :elements-moved? true))))
        "an element entry the claim is about moved, so the earlier judge read something else")
    (is (= ["m-facade"] (:first-reading (#'record/with-readings
                                          {:format :baseline-review :confirmed ["m-facade"]
                                           :checked-at {"m-facade" ["a.clj:1"]} :judged-by claude}
                                          (constantly false)
                                          {:knock-ons {"m-facade" knocked} :asked ["m-facade"]})))
        "a record that read no single tree pairs with nothing a knock-on names")))

(deftest a-holds-reading-then-an-owed-one-is-kept-as-unpaired
  ;; Watched: no-cutoff held on round 1 and owed on round 2 at one tree; the run kept the owed
  ;; ruling, and neither the report nor the figures showed there had been two.
  (let [r (#'record/with-readings {:format :design-decision :owed ["no-cutoff"] :code-identity "t"
                                   :judged-by codex}
                                  (constantly true)
                                  {:standing {"no-cutoff" {:ws-id "ws-1" :seq 3 :judged-by codex}}
                                   :asked ["no-cutoff"]})]
    (is (= [{:id "no-cutoff" :was :holds :now :owed}] (:unpaired r)))
    (is (= ["no-cutoff"] (:read-once r)) "one judge reading a claim twice is one sample, so it is read again")
    (is (report/validate-event :design-decision (assoc r :reason "r" :asks "a" :recommend :proceed
                                                       :design-seq 4
                                                       :checks [{:check :relation-honest :status :held :note "n"}]))
        "and the ledger takes it"))
  (let [r (#'record/with-readings {:format :design-decision :owed ["no-cutoff"] :code-identity "t"
                                   :judged-by claude}
                                  (constantly true)
                                  {:standing {"no-cutoff" {:ws-id "ws-1" :seq 3 :judged-by codex}}
                                   :asked ["no-cutoff"]})]
    (is (= [{:id "no-cutoff" :was :holds :now :owed}] (:unpaired r)) "the flip is still recorded")
    (is (nil? (:read-once r))
        "watched: a 'carries no X' claim alternated holds and owed for two rounds — from two judges both say sound, and pair")))

(deftest only-a-reading-by-another-judge-pairs
  ;; Watched: three codex readings of one record at one tree agreed and the fourth refuted a claim
  ;; with a race in unchanged code — a pair from one judge is that judge sampled twice.
  (is (= ["no-cutoff"] (:read-once (#'record/with-readings {:format :design-decision :owed ["no-cutoff"]
                                                            :judged-by codex}
                                                           (constantly true)
                                                           {:carried {"no-cutoff" {:ruling :owed :judged-by codex}}
                                                            :asked ["no-cutoff"]})))
      "the same judge agreeing with itself settles nothing")
  (is (nil? (:read-once (#'record/with-readings {:format :design-decision :owed ["no-cutoff"]
                                                 :judged-by claude}
                                                (constantly true)
                                                {:carried {"no-cutoff" {:ruling :owed :judged-by codex}}
                                                 :asked ["no-cutoff"]})))
      "two judges agreeing pair")
  (is (= ["no-cutoff"] (:read-once (#'record/with-readings {:format :design-decision :owed ["no-cutoff"]}
                                                           (constantly true)
                                                           {:carried {"no-cutoff" {:ruling :owed :judged-by codex}}
                                                            :asked ["no-cutoff"]})))
      "a reading naming no judge cannot be told from the first, so it pairs nothing"))

(deftest a-reading-pairs-with-one-comparison
  ;; Watched: an id was reported as completing a ledger pairing and as owing a second reading at
  ;; once, forcing a round the ledger then treated as settled.
  (let [r (#'record/with-readings {:format :design-decision :confirmed ["a"] :checked-at {"a" ["x:1"]}
                                   :code-identity "t" :judged-by claude}
                                  (constantly true)
                                  {:standing {"a" {:ws-id "ws-1" :seq 3 :judged-by codex}}
                                   :single #{"a"}
                                   :carried {"a" {:ruling :owed :judged-by claude}}
                                   :asked ["a"]})]
    (is (= ["a"] (map :id (:paired-with r))))
    (is (nil? (:read-once r)) "an id it pairs is never also read once")))

(deftest a-reading-refuting-what-the-one-before-held-is-a-split
  ;; Watched: enrolment-deleter was confirmed on round 1 and refuted on round 2 at one tree, and the
  ;; ledger kept two entries nothing related.
  (let [found [{:claim-id "enrolment-deleter" :cites ["c"] :claim "x"}
               {:claim-id "settled-one" :cites ["c"] :claim "y"}]
        r     (#'record/with-readings {:format :baseline-review :findings found}
                                      (constantly false)
                                      {:carried {"enrolment-deleter" {:ruling :holds :judged-by codex}
                                                 "settled-one"       {:ruling :holds :judged-by codex}}
                                       :settled {"settled-one" {:ws-id "ws-1" :seq 2}}})]
    (is (= [{:id "enrolment-deleter" :was :holds :held-by "codex"}] (:splits r))
        "the split names the judge that held what this one refuted")
    (is (= ["settled-one"] (map :id (:overrides-settled r)))
        "a settled confirmation refuted is an override, said once and not twice")
    (is (report/validate-event :baseline-review (assoc r :verdict :falsified :reason "r" :baseline-seq 1))
        "and the ledger takes it")))

(deftest a-carried-reading-the-round-left-unchecked-stays-read-once
  (let [r (#'record/with-readings {:format :baseline-review
                                   :unchecked [{:id "structure-not-exposed" :reason "needs response data"}]}
                                  (constantly true)
                                  {:carried {"structure-not-exposed" {:ruling :holds :judged-by codex}}
                                   :asked ["structure-not-exposed"]})]
    (is (= ["structure-not-exposed"] (:read-once r))
        "confirmed once and then not read is one reading, and a run must not stop on it"))
  (let [r (#'record/with-readings {:format :baseline-review
                                   :unchecked [{:id "structure-not-exposed" :reason "sandbox denied the eval"
                                                :tool-failure true}]}
                                  (constantly true)
                                  {:carried {"structure-not-exposed" {:ruling :holds :judged-by codex}}
                                   :asked ["structure-not-exposed"]})]
    (is (nil? (:read-once r))
        "watched: a sandbox-blocked eval forced a second reading that could only fail the same way")))

(deftest a-design-reading-left-unchecked-for-a-reason-pairs-only-with-an-owed-one
  ;; Watched (design-loop-9998c8bd): one reviewer left a claim only the deployed change can show
  ;; unchecked, the other ruled it owed, alternately, and the run stalled with it never paired.
  (let [read  (fn [record before]
                (#'record/with-readings (assoc record :format :design-decision :judged-by claude)
                                        (constantly true)
                                        {:carried {"cutover" (assoc before :judged-by codex)}
                                         :asked   ["cutover"]}))
        shrug {:unchecked [{:id "cutover" :reason "only the deployed service shows it"}]}
        owed  {:owed ["cutover"] :owed-at {"cutover" ["src/a.clj:1"]}}
        holds {:confirmed ["cutover"] :checked-at {"cutover" ["src/a.clj:1"]}}]
    (is (nil? (:read-once (read owed {:ruling :unchecked}))) "an owed ruling pairs with it")
    (is (nil? (:read-once (read shrug {:ruling :owed}))) "and it with an owed ruling")
    (is (nil? (:read-once (read shrug {:ruling :unchecked}))) "and with one like it")
    (is (= ["cutover"] (:read-once (read holds {:ruling :unchecked})))
        "a confirmation does not: the code holding it and the code not showing it are no agreement")
    (is (= ["cutover"] (:read-once (read shrug {:ruling :holds}))))
    (is (= ["cutover"] (:read-once (read {:unchecked [{:id "cutover" :reason "denied" :tool-failure true}]}
                                         {:ruling :owed :first-reading true})))
        "a tool failing is no reading of the claim")
    (is (= ["cutover"] (:read-once (#'record/with-readings
                                    (assoc shrug :format :baseline-review :judged-by claude)
                                    (constantly true)
                                    {:carried {"cutover" {:ruling :owed :judged-by codex}}
                                     :asked   ["cutover"]})))
        "of a survey, unchecked stays what it was")))

(deftest figures-measure-how-far-a-confirmation-can-be-trusted
  ;; Watched: claims confirmed two to five times on identical text at an identical tree were then
  ;; refuted on a fact present all along, and nothing in the figures said so — per-subject totals
  ;; cannot tell a judge disagreeing with itself from an amendment repairing a claim.
  (let [r     (fn [n & {:as more}] (merge {:format :baseline-review :seq n :baseline-seq 1
                                           :code-identity "t" :verdict :sufficient} more))
        found (fn [id] {:claim-id id :cites ["x"] :claim "no"})
        es    [(r 1 :confirmed ["a" "b"])
               (r 2 :confirmed ["a"] :findings [(found "b")] :verdict :falsified)
               (r 3 :findings [(found "a")] :verdict :falsified :unchecked [{:id "c" :reason "r"}])]
        f     (record/run-figures es nil (constantly {"a" [:a-text] "b" [:b-text] "c" [:c-text]}))]
    (is (= {"a" "C,C,F" "b" "C,F" "c" "U"} (:readings f)) "each subject's readings, in order")
    (is (= {"a" [2] "b" [1]} (:refuted-after f))
        "how many sound readings of the same text at the same tree each refutation followed")
    (is (= {"a" 1 "b" 1} (:overturned f)) "a refutation of text the run had confirmed")
    (is (= {"a" 1 "b" 1} (:text-splits f)))
    (is (= {:flips 2 :pairs 3} (:flip-rate f)) "of three readings with one before them, two disagreed")
    (is (nil? (:clause-flip-rate f)) "no clause was ruled, so no clause flipped")
    (is (nil? (:flip-rate (record/run-figures es nil (fn [j] (when (= 1 (:seq j)) {"a" [:a-text]})))))
        "a judgement whose record cannot be read back is compared with nothing")
    (is (nil? (:refuted-after (record/run-figures (mapv #(assoc % :code-identity (str "t" (:seq %))) es)
                                                  nil (constantly {"a" [:a-text] "b" [:b-text]}))))
        "readings at different trees are not the same reading repeated")
    (is (= {"a" 1 "b" 1} (:overturned (record/run-figures (mapv #(assoc % :code-identity (str "t" (:seq %))) es)
                                                          nil (constantly {"a" [:a-text] "b" [:b-text]}))))
        "an overturned confirmation is the text's, whatever the tree")))

(deftest figures-count-refutations-settling-after-two-would-have-skipped
  ;; Watched: claims read C,C,C,F by alternating judges were refuted in the last round, and nothing
  ;; said whether two independent confirmations had already paired them — the evidence settling
  ;; after two readings has to answer to.
  (let [codex  {:reviewer "codex"}
        claude {:reviewer "claude"}
        r      (fn [n judge & {:as more}]
                 (merge {:format :baseline-review :seq n :baseline-seq 1 :code-identity "t"
                         :verdict :sufficient :judged-by judge}
                        more))
        found  (fn [id] {:claim-id id :cites ["x"] :claim "no"})
        at     (fn [& ids] (into {} (map (fn [id] [id ["a.clj:1"]])) ids))
        texts  (constantly {"a" [:a] "b" [:b] "c" [:c] "d" [:d]})
        es     [(r 1 codex  :confirmed ["a" "b" "c" "d"] :checked-at (at "a" "b" "d"))
                (r 2 claude :confirmed ["a" "c"] :owed ["d"] :checked-at (at "a" "c"))
                (r 3 codex  :confirmed ["b" "d"] :checked-at (at "b" "d"))
                (r 4 claude :verdict :falsified :checked-at {}
                   :findings (mapv found ["a" "b" "c" "d"]))]
        f      (record/run-figures es nil texts)]
    (is (= {"a" 1} (:would-settle-refuted f))
        "only a's two checked confirmations by different judges ran unbroken before the refutation:
         b's were one judge twice, c's first cited nothing it read, d's an owed reading ended")
    (is (nil? (:would-settle-refuted
               (record/run-figures (mapv #(assoc % :judged-by codex) es) nil texts)))
        "one judge confirming twice pairs nothing")
    (is (nil? (:would-settle-refuted
               (record/run-figures (mapv #(assoc % :code-identity (str "t" (:seq %))) es) nil texts)))
        "confirmations at different trees are not at one key")))

(deftest figures-count-overturns-of-text-unchanged-since-the-first-reading
  ;; Watched: clauses no amendment touched were confirmed twice and refuted late, which a total of
  ;; overturns cannot tell from a confirmation of an amended claim later refuted.
  (let [r     (fn [n & {:as more}] (merge {:format :baseline-review :seq n :baseline-seq n
                                           :code-identity "t" :verdict :sufficient} more))
        found (fn [id] {:claim-id id :cites ["x"] :claim "no"})
        es    [(r 1 :confirmed ["a" "b"])
               (r 2 :confirmed ["a" "b"])
               (r 3 :findings [(found "a") (found "b")] :verdict :falsified)]
        texts (fn [j] {"a" [:a] "b" (if (= 1 (:seq j)) [:b] [:b-amended])})
        f     (record/run-figures es nil texts)]
    (is (= {"a" 1 "b" 1} (:overturned f)))
    (is (= {"a" 1} (:overturned-unchanged f))
        "b's confirmed words were an amendment's, so its overturn is not of text unchanged")))

(deftest a-tool-failure-is-kept-on-the-unchecked-reading
  (is (= [{:id "a" :reason "sandbox denied the eval" :tool-failure true}
          {:id "b" :reason "production data"}]
         (#'record/parse-unchecked [{:id "a" :reason "sandbox denied the eval" :cause "tool-failure"}
                                    {:id "[b]" :reason "production data" :cause "out-of-code"}]))))

(deftest figures-count-each-claim-held-owed
  ;; A claim judged owed every round was in no figure at all, so an owed->holds flip could only be
  ;; found by reading each round's raw decision output.
  (let [d (fn [n & {:as more}] (merge {:format :design-decision :seq n :design-seq 37 :checks []} more))
        f (record/run-figures [(d 1 :owed ["a" "b"]) (d 2 :owed ["a"] :confirmed ["b"])
                               {:format :baseline-review :seq 3 :baseline-seq 1 :owed ["z"]}])]
    (is (= {"a" 2 "b" 1} (:owed f)) "counted per claim, over the run's decisions — a review holds nothing owed")
    (is (nil? (:owed (record/run-figures [(d 1 :confirmed ["a"])]))))))

(deftest figures-count-holds-and-owed-flips-at-one-tree
  (let [d (fn [n ruled & {:as more}]
            (merge {:format :design-decision :seq n :design-seq 37 :code-identity "e76cd2"
                    :recommend :proceed :checks []}
                   (case ruled
                     :holds {:confirmed ["c"] :checked-at {"c" ["src/a.clj:1"]}}
                     :owed  {:owed ["c"]})
                   more))
        f (record/run-figures [(d 1 :holds) (d 2 :owed) (d 3 :owed) (d 4 :holds)
                               (d 5 :owed :code-identity "other")
                               (d 6 :holds :design-seq 38 :code-identity "other")])]
    (is (= {"c" {:holds->owed 1 :owed->holds 1}} (:reading-flips f))
        "only readings of one record at one tree are compared: a moved tree or a new record is no flip"))
  (is (= {"c" 1} (:splits (record/run-figures [{:format :baseline-review :seq 1 :baseline-seq 1
                                                :splits [{:id "c" :was :holds}]}])))))

;; Watched (a392f7, 4516d6): codex ruled sound at a record seq what claude then refuted, 3 pairs in
;; 4, and the figures counted the splits and the flips without saying which judge was on which side.
(deftest figures-say-which-judge-held-what-the-other-refuted
  (let [d (fn [n by & {:as more}]
            (merge {:format :design-decision :seq n :design-seq 37 :code-identity "t"
                    :recommend :proceed :checks [] :judged-by {:reviewer by}}
                   more))
        no {:claim-id "c" :cites ["x"] :claim "no"}
        iface {"m#1" {:ruling :held :text "exports a, b." :field :interface}}
        f (record/run-figures
           [(d 1 :codex :confirmed ["c"] :checked-at {"c" ["a.clj:1"]} :clause-readings iface)
            (d 2 :claude :findings [no] :splits [{:id "c" :was :holds :held-by "codex"}]
               :clause-readings (assoc-in iface ["m#1" :ruling] :false)
               :contradicts-held-clause [{:clause "m#1" :seq 1}])
            (d 3 :codex :confirmed ["c"] :checked-at {"c" ["a.clj:1"]})
            (d 4 :claude :findings [no] :splits [{:id "c" :was :holds}])]
           nil (constantly {"c" "It holds."}))
        pair {:held-by "codex" :refuted-by "claude"}]
    (is (= {pair {:splits 2 :text-splits 2 :clause-splits 1 :interface-clause-splits 1
                  :contradicted-clauses 1 :interface-contradicted 1}}
           (:overturned-by f))
        "each disagreement is keyed by who held and who refuted; a split recorded without its holder is given the run's last sound reading")
    (is (= {{:first "codex" :then "claude"} {:flips 2 :pairs 2}
            {:first "claude" :then "codex"} {:flips 1 :pairs 1}}
           (:flip-rate-by f))
        "the flip rate per ordered pair, so a split count reads against how often the pair met")
    (is (nil? (:overturned-by (record/run-figures [(d 1 :codex :confirmed ["c"] :checked-at {"c" ["a.clj:1"]})])))
        "a run in which nobody refuted what another held attributes nothing")))

;; Watched: a judge confirmed chat-door with evidence and filed a stratified gap naming it, and the
;; confirmation was discarded — though a gap refutes nothing.
(deftest a-gap-naming-a-claim-leaves-its-confirmation-standing
  (let [result {:confirmed  ["chat-door"] :checked-at {"chat-door" ["src/chat.clj:12"]}
                :findings   [{:blocks :stratified :claim-id "chat-door" :cites ["c"] :claim "x" :needs "y"}]}
        r      (#'record/rule result #{"chat-door"} #{"chat-door"})]
    (is (= ["chat-door"] (:confirmed r)) "what a gap asks for is more record, not a doubt about the claim")
    (is (nil? (:overrides-settled
               (#'record/with-readings (assoc r :format :baseline-review) (constantly false)
                                       {:settled {"chat-door" {:ws-id "ws-1" :seq 3}}})))
        "nor does it override the settlement it sits beside"))
  (is (empty? (:confirmed (#'record/rule {:confirmed ["chat-door"] :checked-at {"chat-door" ["src/chat.clj:12"]}
                                          :findings [{:claim-id "chat-door" :cites ["c"] :claim "x"}]}
                                         #{"chat-door"} #{"chat-door"})))
      "a refutation naming it still wins over the confirmation"))

(deftest a-decision-leaving-a-claim-unruled-does-not-proceed
  (let [d {:format :design-decision :recommend :proceed :design-seq 4 :reason "r" :asks "a"
           :checks [{:check :relation-honest :status :held :note "n"}]}]
    (is (report/proceeds? d))
    (is (not (report/proceeds? (assoc d :unruled ["lines-exact"])))
        "a proceed that never ruled on a claim it was handed has not derived that nothing blocks it")
    (is (report/validate-event :design-decision (assoc d :unruled ["lines-exact"])))))

(deftest the-decision-prompt-carries-the-four-derivations-and-the-answer-key
  (let [p (record/design-prompt
           {:design (assoc design
                           :rejected [{:alternative "round at render time"
                                       :why-not "moves money math into the view"}]
                           :layers [{:claim "extract the aggregate" :mode :judgment}])
            :baseline baseline
            :stance "two registers of data"
            :intent {:goal "stop the checkout being off by a cent"
                     :done-when ["a multi-line order's total equals its invoice"]}})]
    (is (str/includes? p "relation-honest"))
    (is (str/includes? p "goal-served"))
    (is (str/includes? p "decomposable"))
    (is (str/includes? p "routing-coherent"))
    (is (str/includes? p "ALREADY REJECTED")
        "without the answer key the round re-proposes what was already rejected")
    (is (str/includes? p "round at render time"))
    (is (str/includes? p "a claim that adopts an alternative the record")
        "shown the rejected list only to dismiss re-proposals, judges let a claim carrying a
         rejected alternative pass for three rounds")
    (is (not (str/includes? (record/design-prompt {:design design :baseline baseline})
                            "a claim that adopts an alternative the record"))
        "a record that rejected nothing has no list to read its claims against")
    (is (str/includes? p "stop the checkout being off by a cent"))
    (is (str/includes? p "Done when:"))
    (is (str/includes? p "You do not make the decision"))
    (is (str/includes? p "Never answer it yourself"))))

(deftest the-decision-prompt-holds-each-done-when-line-to-the-clause-that-discharges-it
  (let [with-goal (record/design-prompt
                   {:design design
                    :intent {:goal "bound the reclaims"
                             :done-when ["a crash-exhausted job is not returned by any claim"]}})
        no-lines  (record/design-prompt {:design design :intent {:goal "bound the reclaims"}})]
    (is (str/includes? with-goal "GOAL COVERAGE")
        "a judge ruling claim by claim reads each clause against the code, never against the goal,
         and affirmed a clause contradicting a Done-when line word for word as owed")
    (is (str/includes? with-goal "never owed and never holds")
        "owed promises the code will come to agree with the clause; it cannot also agree with a
         goal line the clause denies")
    (is (str/includes? with-goal "for EACH ';'-separated part of the line")
        "a compound line named as discharged by one claim id was ticked off whole by a claim
         serving only one of its parts")
    (is (not (str/includes? with-goal "key or claim id"))
        "a claim id alone names no clause, so it cannot say which part of a line it discharges")
    (is (str/includes? with-goal "is NOT held:\ngoal-served is broken, the finding for_person")
        "on one record and tree one judge held goal-served while listing the scope questions its
         discharge waited on, and another broke it for the person")
    (is (str/includes? with-goal "relax that goal line, or reverse that answer")
        "an answer contradicting a Done-when line was re-asked as a fresh product choice, never
         naming the intent as what must change for the answer to stand")
    (is (not (re-find #"entry [NM]\b" with-goal))
        "the judge was told to pose that choice by quoting both entries, which the decision parse
         refuses in a posed question")
    (is (not (str/includes? no-lines "GOAL COVERAGE"))
        "with no Done-when lines there is nothing to cover, and the pass would ask for a mapping
         from nothing")))

(deftest the-decision-prompt-names-the-intent-entry-the-done-when-lines-come-from
  (is (str/includes? (record/design-prompt {:design (assoc design :intent {:seq 12})
                                            :intent {:goal "bound the reclaims"
                                                     :done-when ["a crash-exhausted job is not returned"]}})
                     "WHAT THE TASK IS FOR — entry 12 — stated before this was designed")
      "an ask posing relax-the-line-or-reverse-the-answer quotes the intent by its entry"))

(deftest the-decision-prompt-reads-a-mixed-claim-as-owed
  (is (str/includes? (record/design-prompt {:design design})
                     "`owed` when ANY clause depends on code not yet built")
      "a claim mixing negative clauses true today with clauses about unbuilt code read owed under
       one judge and holds under the next, at an unchanged tree"))

(deftest the-decision-prompt-shows-a-spin-outs-follow-up-ref
  (let [p (record/design-prompt
           {:design (assoc design :routes [{:health-id "two-content-verdicts" :to :spin-out
                                            :why "revealed, not created" :ref "FU-470"}])})]
    (is (str/includes? p "two-content-verdicts → spin-out (FU-470) — revealed, not created")
        "routing-coherent checks that a spin-out names its follow-up; a judge shown no ref rules
         the routing broken and asks a person for a ref the record already holds")))

(deftest the-decision-prompt-shows-each-seam-and-what-closes-it
  (let [p (record/design-prompt
           {:design (assoc design :seams [{:what "inline and MCP keep two text vocabularies"
                                           :visible-how "both paths still read their own field"
                                           :closed-by :spun-out :ref "FU-470"}
                                          {:what "legacy rows stay unupgraded"
                                           :visible-how "a version column below the recipe's"}])})]
    (is (str/includes? p (str "inline and MCP keep two text vocabularies — visible as: both paths"
                              " still read their own field; spun out as FU-470"))
        "a seam's closing ref is where a spin-out's follow-up is written down; a judge that cannot
         see it rules routing-coherent broken and asks a person for a ref the record already holds")
    (is (str/includes? p "legacy rows stay unupgraded — visible as: a version column below the recipe's\n")
        "a legacy seam names no closure, and saying nothing is more honest than inventing one")))

(deftest the-decision-prompt-asks-a-person-in-their-terms-and-all-at-once
  ;; Each clause answers a run where the person was asked badly: three mechanism-worded questions
  ;; in one, one they said they did not follow; an openly stated deferral left for a second run and
  ;; a second grant; fifteen kept cross-band edges and their cycles granted as "accounted for".
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "ONE question per decision they must make")
        "bundled questions are answered as one, or not at all")
    (is (str/includes? p "never as a claim id or the\nmechanism")
        "a person answers what changes for users or the operator, not the record's vocabulary")
    (is (str/includes? p "Gather EVERY goal or scope gap")
        "a gap left out of this ask is a second interruption on the next run")
    (is (str/includes? p "a deferral\nit states openly included")
        "a deferral the record states is scope the person grants, not settled by being written")
    (is (str/includes? p "names how many dependencies it keeps\nand every cycle they form")
        "a recorded violation is granted at its size, never as \"accounted for\"")
    (is (str/includes? p "offer the\nleast repair their own words allow")
        "a person's loose wording admits a wording-only repair, and an ask offering only
         restructurings makes them pay for the record's reading of what they said")))

(deftest the-decision-prompt-shows-the-baseline-it-derives-against
  ;; The defect this is aimed at: the prompt named the baseline's modules,
  ;; extension points and health observations in its instructions and printed
  ;; none of them. A judge cannot tell "the baseline does not say" from "I was not
  ;; shown it", the only recommendation that fits the first is :resurvey, and
  ;; that is what one workstream got seven times running without ever reaching a
  ;; decision.
  (let [p (record/design-prompt
           {:design (assoc design :routes [{:health-id "invoice-resums" :to :fix-here}]
                           :summary "Rounding moves to a single point, resting on [c1].")
            :baseline (assoc baseline
                             :extension-points
                             [{:at "the aggregate's line reducer"
                               :how "a new line kind registers a contribution"}])})]
    (testing "relation-honest and decomposable read the decomposition"
      (is (str/includes? p "MODULES — the decomposition claimed"))
      (is (str/includes? p "hides:     the order in which lines are summed"))
      (is (not (str/includes? p "Only the aggregate can see the lines"))
          "an older survey's composition is a claim, shown only to a design resting on it or breaking it")
      (is (str/includes? p "SHAPE: The aggregate is the only thing that sums lines.")))
    (testing "the declared relation has its yardstick"
      (is (str/includes? p "EXTENSION POINTS"))
      (is (str/includes? p "a new line kind registers a contribution")))
    (testing "routing-coherent can resolve the ids the design routes by"
      (is (str/includes? p "- invoice-resums [design]"))
      (is (str/includes? p "two summing paths where the design claims one")))
    (testing "a premise keeps what would refute it, put to the judge to check"
      (is (str/includes? p "THE PREMISES — the survey's claims this design rests on"))
      (is (str/includes? p "refuted by: a caller outside the aggregate"))
      (is (str/includes? p "- [c1] the aggregate is the only summing path")))
    (testing "and what the baseline already declared it did not determine"
      (is (str/includes? p "DECLARED NOT DETERMINED"))
      (is (str/includes? p "whether the CSV importer bypasses the aggregate")))))

(deftest a-baseline-from-before-the-move-still-makes-a-decision-prompt
  (let [p (record/design-prompt
           {:design (assoc design :summary "Rounding at one point, resting on [c1].")
            :baseline (dissoc baseline :modules :composition :health
                              :unknowns :extension-points)})]
    (is (not (str/includes? p "MODULES —")))
    (is (not (str/includes? p "EXTENSION POINTS")))
    (is (str/includes? p "the aggregate is the only summing path")
        "a legacy claim the design cites is still shown, as a premise")))

;; ── judge-checks-only-premises ──────────────────────────────────────────────

(def ^:private premise-baseline
  {:format :baseline :seq 3 :area "a" :bounded-by "b" :shape "s" :strata [] :intent {:seq 1}
   :model {:elements [{:id "agg" :sort :module :hides "h" :interface "i"}
                      {:id "inv" :sort :module :hides "h" :interface "i"}]
           :claims [{:id "agg-sums" :about ["agg"] :statement "only the aggregate sums lines"
                     :falsified-by "a second summing path" :evidence {:by :round}}
                    {:id "inv-renders" :about ["inv"] :statement "the invoice renders a handed total"
                     :falsified-by "the invoice sums" :evidence {:by :round}}
                    {:id "agg-rounds" :about ["agg"] :statement "the aggregate rounds per line"
                     :falsified-by "rounding at the total" :evidence {:by :round}}]}})

(def ^:private premise-design
  {:format :design :seq 4 :summary "Round once at the total." :shape "sh" :strata []
   :standing {:relation :conforms} :intent {:seq 1} :effort :S
   :baseline {:seq 3 :relation :revisit :breaks ["agg-rounds"] :note "rounding moves"}
   :model {:elements [{:id "agg" :sort :module :hides "h" :interface "i"}]
           :claims [{:id "rounds-once" :about ["agg"] :statement "a total is rounded once"
                     :falsified-by "two roundings" :evidence {:by :round}}]}})

(deftest the-design-prompt-checks-the-premises-and-shows-no-other-survey-claim
  (let [p (record/design-prompt {:design premise-design :baseline premise-baseline})]
    (is (str/includes? p "THE PREMISES — the survey's claims this design rests on"))
    (is (str/includes? p "- [agg-sums] only the aggregate sums lines")
        "a claim about an element the design names is a premise, put to the judge")
    (is (str/includes? p "CLAIMS THIS DESIGN SAYS IT BREAKS"))
    (is (str/includes? p "- [agg-rounds] the aggregate rounds per line")
        "a broken claim is context")
    (is (not (str/includes? p "the invoice renders a handed total"))
        "a claim about an element the design never names is no premise, and is not shown")
    (is (str/includes? p "premise_rulings"))))

(deftest a-legacy-survey-s-composition-is-a-premise-the-judge-is-shown
  ;; `model/premises` derives `composition` from an older survey whose modules the design names;
  ;; the prompt reads the same claims, so the judge is shown the premise it must rule on.
  (let [legacy {:format :baseline :seq 3 :area "a" :bounded-by "b" :intent {:seq 1}
                :modules [{:id "agg" :module "aggregate" :hides "h" :interface "i"}]
                :composition "the aggregate hands the invoice its total"
                :load-bearing [{:id "lb-other" :property "an unrelated property" :falsified-by "f"}]}
        d      (assoc premise-design :baseline {:seq 3 :relation :within})
        p      (record/design-prompt {:design d :baseline legacy})]
    (is (= ["composition"] (model/premises legacy d)))
    (is (str/includes? p "- [composition] the aggregate hands the invoice its total"))
    (is (not (str/includes? p "THE PREMISES — none")))
    (is (not (str/includes? p "- [lb-other]")) "a claim the design does not rest on is not shown")))

(deftest a-cited-claim-is-a-premise-wherever-the-design-cites-it
  (let [d (assoc premise-design :shape "The invoice still renders what it is handed [inv-renders].")
        p (record/design-prompt {:design d :baseline premise-baseline})]
    (is (str/includes? p "- [inv-renders] the invoice renders a handed total"))))

(deftest a-design-resting-on-nothing-says-so
  (let [d (assoc premise-design :model {:elements [{:id "elsewhere" :sort :module :hides "h" :interface "i"}]
                                      :claims [{:id "x" :about ["elsewhere"] :statement "s"
                                                :falsified-by "f" :evidence {:by :round}}]}
                 :baseline {:seq 3 :relation :within})
        p (record/design-prompt {:design d :baseline premise-baseline})]
    (is (str/includes? p "THE PREMISES — none"))
    (is (not (str/includes? p "only the aggregate sums lines")))))

(deftest the-decision-prompt-survives-a-design-with-no-baseline-or-stance
  (is (string? (record/design-prompt {:design design}))
      "framing is optional everywhere else in this system; it is here too"))

(def ^:private legacy-design
  "A :design from before the baseline event: no :baseline, and still readable."
  {:format :design :summary "s" :shape "sh" :invariants ["i"]
   :standing {:relation :conforms} :effort :M})

(deftest a-judge-round-keeps-the-prompt-it-sent
  ;; document-structure: the decision prompt was not kept, unlike the amend prompt, so what a judge
  ;; was told about grants and earlier asks was re-derived from the ledger by hand.
  (let [tmp  (str (fs/create-temp-dir))
        sent (atom nil)]
    (with-redefs [cstate/run-dir (fn [_] tmp)
                  launch/run-reviewer! (fn [{:keys [prompt out-path log-path]}]
                                        (reset! sent prompt)
                                        (spit out-path "{}")
                                        {:exit 0 :log-path log-path :judged-by {:reviewer :codex}})]
      (#'record/run-round! {:cwd "/w" :run-id "r" :kind :design-decision
                            :label "design-decision-round-2" :prompt "rule on the claims"})
      (is (str/ends-with? @sent "rule on the claims"))
      (is (= @sent (slurp (str (fs/path tmp "design-decision-round-2-prompt.txt"))))
          "the prompt beside the answer, as the judge received it"))))

(deftest a-judge-stopped-with-the-claim-is-not-reported-as-a-budget-kill
  ;; review-analysis-9fe8e81a: a lapse read "codex was killed on its wall-clock budget", and a
  ;; seat re-ran with more :wall-clock, which a lapse does not answer to.
  (let [tmp (str (fs/create-temp-dir))]
    (with-redefs [cstate/run-dir (fn [_] tmp)
                  launch/run-reviewer! (fn [{:keys [log-path]}]
                                        {:exit -1 :log-path log-path :judged-by {:reviewer :codex}
                                         :lapsed true})]
      (let [r (#'record/run-round! {:cwd "/w" :run-id "r" :kind :design-decision
                                    :label "design-decision-round-1" :prompt "p"})]
        (is (= :claim-lapsed (:outcome r)))
        (is (str/includes? (:detail r) "review claim lapsed, not on its budget"))
        (is (not (str/includes? (:detail r) "killed on its wall-clock budget")))))))

(deftest a-legacy-design-does-not-crash-the-prompt
  (let [p (record/design-prompt {:design legacy-design})]
    (is (string? p))
    (is (str/includes? p "Declared against the baseline: NOTHING")
        "the degrade this area takes everywhere else — say the yardstick is
         absent rather than invent one")
    (is (str/includes? p "not itself a finding")))
  ;; The regression this pins: the prompt is built as an ARGUMENT to run-round!,
  ;; so it is evaluated outside that function's catch. A throw here does not
  ;; degrade to "no answer recorded" — it takes the whole task down. :baseline is
  ;; the only field a ledger-legal design can be missing that the prompt calls
  ;; `name` on; :standing is required by both the current and the legacy schema.
  (is (string? (record/design-prompt {:design legacy-design
                                      :baseline nil :stance nil :goals nil}))
      "every other framing input is already optional and stays so"))

;; ── What counts as an answer ────────────────────────────────────────────────

(defn- baseline-json [m] (json/generate-string m))

(deftest a-sufficient-baseline-review-parses-and-needs-no-findings
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "sufficient" :reason "both claims held"
                           :confirmed ["the aggregate is the only summing path"]
                           :findings []})
           3)]
    (is (= :sufficient (:verdict r)))
    (is (= 3 (:baseline-seq r)))
    (is (= ["the aggregate is the only summing path"] (:confirmed r)))
    (is (nil? (:findings r)))
    (is (= r (report/validate-event :baseline-review r))
        "whatever the parser emits has to satisfy the ledger write contract")))

(deftest a-falsified-baseline-review-carries-its-citations
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "falsified" :reason "invoice re-sums"
                           :confirmed []
                           :findings [{:cites ["the aggregate is the only summing path"]
                                       :claim "invoice.clj sums lines directly"
                                       :evidence ["src/order/invoice.clj:88"]}]})
           3)]
    (is (= :falsified (:verdict r)))
    (is (= 1 (count (:findings r))))
    (is (= r (report/validate-event :baseline-review r)))))

(deftest a-finding-that-cites-nothing-is-dropped
  (is (nil? (record/parse-baseline-review
             (baseline-json {:verdict "falsified" :reason "vibes"
                             :findings [{:cites [] :claim "feels shaky"
                                         :evidence []}]})
             3))
      "a non-accurate verdict whose findings all cite nothing is the theatre
       this round exists to prevent — read it as no answer, not as a verdict"))

(deftest an-unknown-verdict-is-a-non-answer
  (is (nil? (record/parse-baseline-review
             (baseline-json {:verdict "looks-fine" :reason "" :findings []}) 3)))
  (is (nil? (record/parse-baseline-review "not json at all" 3))
      "nil is a non-answer; the caller records nothing rather than inventing
       trust it did not earn"))

(deftest a-proceed-decision-parses-with-its-derivations
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "proceed" :reason "nothing derivable blocks it"
             :checks [{:check "relation_honest" :status "held" :note "within holds"}
                      {:check "goal_served" :status "held" :note "no smaller design"}
                      {:check "decomposable" :status "held" :note "two layers state cleanly"}
                      {:check "routing_coherent" :status "held" :note "one story"}]
             :findings []
             :asks "worth doing now, at M, given the invoice work queued behind it?"})
           4 any-era)]
    (is (= :proceed (:recommend r)))
    (is (= 4 (count (:checks r))))
    (is (every? #(= :held (:status %)) (:checks r)))
    (is (str/includes? (:asks r) "worth doing now"))
    (is (= r (report/validate-event :design-decision r)))))

(deftest an-ask-without-a-question-is-refused
  (is (= :asks-blank
         (:refused (record/parse-design-decision
                    (json/generate-string
                     {:recommend "ask" :reason "scope"
                      :checks [{:check "relation_honest" :status "held" :note "ok"}]
                      :findings [] :asks "  "})
                    4 any-era)))
      "an ask stops for a person, and the question is the whole of what it hands them"))

(deftest a-blank-asks-on-anything-but-an-ask-is-nothing-left-for-a-person
  ;; Seen live: sixteen design runs whose grants covered every decision answered asks "" as the
  ;; prompt told them, and every one was discarded whole as :unusable-answer.
  (doseq [[recommend findings] [["proceed" []]
                                ["amend" [{:claim-id "c1" :cites ["a.clj:1"] :claim "c1 misses it"}]]]]
    (let [r (record/parse-design-decision
             (json/generate-string
              {:recommend recommend :reason "the grant covers it"
               :checks [{:check "relation_honest" :status "held" :note "ok"}]
               :findings findings :asks ""})
             4 any-era)]
      (is (= (keyword recommend) (:recommend r)) "a judgement with nothing left to ask is still a judgement")
      (is (not (contains? r :asks))
          "stored blank, it reads to every later round as a question somebody still owes")
      (is (= r (report/validate-event :design-decision r)) "and the ledger takes it"))))

(deftest the-ledger-takes-no-blank-asks
  (let [d {:format :design-decision :recommend :proceed :design-seq 4 :reason "r"
           :checks [{:check :relation-honest :status :held :note "n"}]}]
    (is (report/validate-event :design-decision d))
    (is (thrown? Exception (report/validate-event :design-decision (assoc d :asks " ")))
        "a blank asks is a question nobody can answer, read as one somebody owes")
    (is (thrown? Exception (report/validate-event :design-decision (assoc d :recommend :ask)))
        "an ask with no question stops a person for nothing")))

(deftest a-decision-that-derived-nothing-is-a-non-answer
  (is (= :no-asked-checks
         (:refused (record/parse-design-decision
                    (json/generate-string
                     {:recommend "proceed" :reason "looks good to me"
                      :checks [] :findings [] :asks "ship it?"})
                    4 any-era)))
      "handing a human an unreduced question is the rubber stamp with garnish"))

(deftest a-non-proceed-recommendation-must-carry-findings
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "recut" :reason "feels wrong"
             :checks [{:check "decomposable" :status "broken" :note "cannot state layers"}]
             :findings [] :asks "recut?"})
           4 any-era)]
    (is (= :amend-without-findings (:refused r))
        "saying the design is wrong without citing anything is the same theatre")
    (is (nil? (:format r)) "and nothing in it is a record the ledger could take")))

(deftest a-refusal-names-the-rule-and-keeps-what-was-said
  ;; Seen live: every refusal read "the answer did not satisfy what a round must return", and the
  ;; refused judgement's findings were readable only in the raw answer file.
  (let [parse  #(record/parse-design-decision % 4 any-era)
        result (#'record/judged {:ok (json/generate-string
                                       {:recommend "ask" :reason "scope" :asks ""
                                        :checks [{:check "goal_served" :status "broken" :note "n"}]
                                        :findings [{:claim-id "c1" :cites ["a.clj:1"] :claim "c1 misses it"}]})}
                                parse)]
    (is (= :unusable-answer (:outcome result)))
    (is (= :asks-blank (:refused result)))
    (is (str/includes? (:detail result) "asks-blank") "the report says which rule, not that one was broken")
    (is (= ["c1"] (mapv :claim-id (get-in result [:answer :findings])))
        "a refused judgement's findings are kept for the report, which is the only place they survive")
    (is (= :bad-recommend (:refused (parse (json/generate-string
                                            {:recommend "maybe" :reason "r" :asks "a"
                                             :checks [{:check "goal_served" :status "held" :note "n"}]})))))
    (is (= :parse-error (:refused (#'record/judged {:ok "not json"} parse))))))

(deftest a-design-with-no-cited-intent-says-so-and-asks-for-underivable
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "NO STATED INTENT"))
    (is (str/includes? p "UNDERIVABLE"))
    (is (str/includes? p "do NOT infer the goal from the design")
        "an inferred goal is the one the design serves, so the check could
         never fail")))

(deftest a-host-finding-cites-an-observation-made-on-the-host
  ;; Watched: a judge broke goal-served on `sha256sum` being absent on macOS, cited from a
  ;; Homebrew formula page; `command -v sha256sum` on the host answered /sbin/sha256sum.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "MISSING on this host")
        "a host-environment finding is settled by the host, never by reading about it")
    (is (str/includes? p "the output of running it here")
        "documentation describes some host, so only an observation made here can break a check")))

(deftest only-an-intent-is-a-goal
  ;; The append boundary refuses a design citing anything but an :intent, so a citation that
  ;; resolves to another kind was never written through it and projects no goal.
  (let [cited (fn [entry]
                (with-redefs [ws/entry-at-seq (fn [_ _ _] entry)]
                  (record/discover-intent [:nido "ws-1"] {:intent {:seq 1}})))]
    (is (= {:goal "Checkout off by a cent" :done-when ["one rounding point"]}
           (cited {:format :intent :goal "Checkout off by a cent"
                   :done-when ["one rounding point"]})))
    (is (nil? (cited {:format :triage-report :title "Checkout off by a cent"
                      :summary "Rounding applied per line."}))
        "a triage report is not a goal, whatever it summarises")))

(deftest an-underivable-check-parses-and-is-not-a-failure
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "proceed" :reason "nothing derivable blocks it"
             :checks [{:check "goal_served" :status "underivable"
                       :note "this design cites no intent record"}]
             :findings [] :asks "worth doing without a stated goal?"})
           4 any-era)]
    (is (= :underivable (:status (first (:checks r)))))
    (is (= r (report/validate-event :design-decision r)))))

(deftest a-judge-answering-in-the-old-shape-is-still-answering
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "proceed" :reason "r"
             :checks [{:check "goal_served" :held true :note "n"}]
             :findings [] :asks "a?"})
           4 any-era)]
    (is (= :held (:status (first (:checks r))))
        "the schema moved; an answer in the previous shape is degraded rather
         than discarded")))

;; ── A round that could not run is not a round that found nothing ───────────
;; The one confusion a judgment surface cannot afford. Silence from a judge is
;; evidence; silence from a missing binary is not, and one nil for both invites
;; the second to be read as the first.

(deftest a-round-outside-a-session-says-so
  (let [r (record/baseline-review! {:cwd "/definitely/not/a/session" :run-id "x"})]
    (is (= :no-workstream (:outcome r)))
    (is (string? (:detail r)))
    (is (nil? (:format r)) "an outcome is never mistaken for a record")))

(deftest an-outcome-is-never-appended-as-a-record
  (is (nil? (record/append! "/definitely/not/a/session"
                            {:outcome :codex-failed :detail "exit 127"}))
      "append! writes records, and an outcome is not one — appending it would
       put 'the judge did not run' into the ledger as a judgment"))

(deftest each-remedy-parses-distinctly
  (doseq [[in out] {"amend" :amend "recut" :recut "resurvey" :resurvey}]
    (let [r (record/parse-design-decision
             (json/generate-string
              {:recommend in :reason "…"
               ;; routing-coherent broken too: a recut no decomposition check supports is an amend
               :checks [{:check "goal_served" :status "broken" :note "a smaller design does"}
                        {:check "routing_coherent" :status "broken" :note "two stories"}]
               :findings [{:cites ["a total is rounded exactly once"]
                           :claim "the smaller design already satisfies it"
                           :evidence ["src/order/aggregate.clj:12"]}]
               :asks "which way?"})
             4 any-era)]
      (is (= out (:recommend r))
          "redesign, recut and re-survey are different instructions; collapsing
           them is worse than saying nothing")
      (is (= r (report/validate-event :design-decision r))))))

(deftest a-prompt-never-promises-what-the-record-does-not-carry
  ;; The failure this catches is the one the whole arc is against: a header
  ;; asserting every claim names its counterexample, over claims that name none
  ;; because they were written before the rule existed.
  (let [legacy (-> baseline
                   (dissoc :modules :composition)
                   (update :load-bearing
                           (fn [lb] (mapv #(dissoc % :falsified-by :readings) lb))))
        p (record/baseline-prompt {:baseline legacy})]
    (is (not (str/includes? p "refuted by:"))
        "no empty label where the author committed to nothing")
    (is (str/includes? p "predates the rule"))
    (is (str/includes? p "treat\na claim you cannot see any way to refute as a finding")
        "and the gap becomes something to report rather than something to ignore")
    (is (not (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH"))
        "a vocabulary nothing is read through is noise in the prompt")
    (is (not (str/includes? p "A READING IS A CLAIM TOO")))))

(deftest a-decomposition-with-no-analysis-is-told-to-report-itself
  ;; The gap this closes was watched, not imagined: the first baseline authored in
  ;; this shape carried five modules and zero readings. Gating the vocabulary on
  ;; readings BEING there hid it from exactly the baseline that needed it.
  (let [no-readings (update baseline :load-bearing
                            (fn [lb] (mapv #(dissoc % :readings) lb)))
        p (record/baseline-prompt {:baseline no-readings})]
    (is (str/includes? p "READS NOTHING THROUGH ANY PERSPECTIVE"))
    (is (str/includes? p "Report that as INSUFFICIENT, blocking relation-honest")
        "in a verdict the answer can carry, naming a derivation it blocks")
    (is (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH")
        "the vocabulary is shown, because this record could carry it")
    (is (not (str/includes? p "A READING IS A CLAIM TOO"))
        "and it is not told to check readings it does not have")))

(deftest a-baseline-that-cannot-carry-readings-is-not-nagged-about-them
  (let [legacy (dissoc baseline :modules :composition)
        p (record/baseline-prompt {:baseline legacy})]
    (is (not (str/includes? p "READS NOTHING THROUGH ANY PERSPECTIVE")))
    (is (not (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH")))))

(deftest a-current-baseline-still-gets-the-full-apparatus
  (let [p (record/baseline-prompt {:baseline baseline})]
    (is (str/includes? p "each with the\ncounterexample that would refute it"))
    (is (str/includes? p "refuted by: a caller outside the aggregate"))
    (is (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH"))))

;; ── Insufficiency has to name what it blocks ────────────────────────────────

(deftest an-insufficient-finding-names-the-derivation-and-what-is-missing
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "insufficient" :reason "the cut cannot be stated"
                           :confirmed []
                           :findings [{:blocks "decomposable"
                                       :cites ["the aggregate is the only summing path"]
                                       :claim "the baseline never says where rounding is decided"
                                       :needs "which module owns the rounding decision"
                                       :evidence ["src/order/calc.clj:41"]}]})
           3)]
    (is (= :insufficient (:verdict r)))
    (is (= :decomposable (:blocks (first (:findings r)))))
    (is (= "which module owns the rounding decision" (:needs (first (:findings r)))))
    (is (= r (report/validate-event :baseline-review r)))))

(deftest a-gap-that-blocks-nothing-is-not-a-finding
  ;; The bound, and the whole reason this verdict replaced :underscoped. Measured
  ;; against a real area a judge finds true things to add forever — five rounds
  ;; of exactly that produced twenty-four findings without one repeating. There
  ;; are four derivations, so there are four ways to be insufficient.
  (is (not-any? :blocks (:findings (record/parse-baseline-review
                                     (baseline-json {:verdict "insufficient" :reason "could say more"
                                                     :findings [{:blocks "none" :cites ["a claim"]
                                                                 :claim "the cache is not mentioned"
                                                                 :needs "mention the cache" :evidence []}]})
                                     3)))
      "'none' is what a falsified finding carries; it cannot make a gap")
  (is (nil? (record/parse-baseline-review
             (baseline-json {:verdict "insufficient" :reason "could say more"
                             :findings [{:blocks "thoroughness" :cites ["a claim"]
                                         :claim "x" :needs "y" :evidence []}]})
             3))
      "a derivation nobody derives"))

(deftest each-finding-keeps-its-own-fields-whatever-the-verdict
  ;; Seen in seven runs: a falsified answer lost every :needs and :blocks, so a gap read as a
  ;; refutation and the amender never saw what the judge asked it to say.
  (let [refute {:claim-id "c1" :blocks "none" :cites ["a claim"] :claim "the store opens no transaction"
                :needs "name the callers that open the serializable transaction"
                :evidence ["src/store.clj:12"]}
        gap    {:claim-id "c2" :blocks "relation-honest" :cites ["another"] :claim "the door is unnamed"
                :needs "name the door that owns admission" :evidence []}
        r      (record/parse-baseline-review
                (baseline-json {:verdict "falsified" :reason "r" :confirmed [] :findings [refute gap]}) 3)
        [f g]  (:findings r)]
    (is (= :falsified (:verdict r)))
    (is (= "name the callers that open the serializable transaction" (:needs f))
        "the refutation's repair reaches the amender and the retreat detector")
    (is (nil? (:blocks f)) "'none' makes a refutation, never a gap")
    (is (= [:relation-honest "name the door that owns admission" "c2"]
           ((juxt :blocks :needs :claim-id) g))
        "a gap under a falsified verdict is still a gap: it blocks a derivation and refutes nothing")
    (is (= r (report/validate-event :baseline-review r))
        "a falsified review carrying a gap is one the ledger accepts"))
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "insufficient" :reason "r" :confirmed []
                           :findings [{:claim-id "c1" :blocks "none" :cites ["a claim"]
                                       :claim "x is false" :needs "" :evidence []}
                                      {:claim-id "c2" :blocks "goal-served" :cites ["b"]
                                       :claim "y" :needs "say z" :evidence []}]})
           3)]
    (is (= :falsified (:verdict r))
        "a refutation under an insufficient verdict is kept, and makes the record falsified")
    (is (= 2 (count (:findings r))))
    (is (= r (report/validate-event :baseline-review r))))
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "falsified" :reason "r" :confirmed []
                           :findings [{:claim-id "c2" :blocks "stratified" :cites ["b"]
                                       :claim "y" :needs "say z" :evidence []}]})
           3)]
    (is (= :insufficient (:verdict r))
        "an answer left with only gaps found the record true and short, whatever verdict it named")
    (is (= r (report/validate-event :baseline-review r)))))

(deftest an-insufficient-finding-must-say-what-would-fix-it
  (is (nil? (record/parse-baseline-review
             (baseline-json {:verdict "insufficient" :reason "vague"
                             :findings [{:blocks "goal-served" :cites ["a claim"]
                                         :claim "not enough here" :needs "" :evidence []}]})
             3))
      "'more detail' is not a repair anyone can make"))

(deftest a-round-from-before-sufficiency-still-reads
  (let [old {:format :baseline-review :verdict :accurate :baseline-seq 3
             :reason "held" :confirmed ["a claim"]}]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline-review old))
        "not writable any more")
    (is (= old (report/parse-event :baseline-review old)) "but still readable")))

(deftest a-cited-id-is-normalised-to-the-id-itself
  ;; The prompt renders `[engine-names-no-stage] the engine names no stage`, and
  ;; a judge told to cite the id "exactly as shown" cites the brackets with it.
  ;; An id sometimes bracketed and sometimes not is no identity at all, which is
  ;; the one thing it exists to be.
  (doseq [cited ["[engine-names-no-stage]" "engine-names-no-stage" "  [engine-names-no-stage] "]]
    (let [r (record/parse-baseline-review
             (baseline-json {:verdict "falsified" :reason "r" :confirmed []
                             :findings [{:claim-id cited :blocks "none" :cites ["c"]
                                         :claim "x" :needs "" :evidence []}]})
             3)]
      (is (= "engine-names-no-stage" (:claim-id (first (:findings r))))
          (str "from " (pr-str cited))))))

(deftest a-finding-about-no-single-claim-carries-no-id
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "falsified" :reason "r" :confirmed []
                           :findings [{:claim-id "" :blocks "none" :cites ["c"]
                                       :claim "x" :needs "" :evidence []}]})
           3)]
    (is (nil? (:claim-id (first (:findings r)))))))

(deftest a-confirmation-identifies-a-claim-rather-than-describing-it
  ;; Measured on a live run: five rounds produced 29 DISTINCT confirmation
  ;; strings for a baseline of 13 claims and modules. Each round reworded them, so
  ;; the list carried forward could not be matched to anything and the judge
  ;; re-examined what it had already settled.
  (let [r (record/parse-baseline-review
           (baseline-json {:verdict "falsified" :reason "r"
                           :confirmed ["[engine-names-no-stage]" "judge-never-writes"
                                       "  [loop-engine] " "engine-names-no-stage" ""]
                           :findings [{:claim-id "x" :blocks "none" :cites ["c"]
                                       :claim "y" :needs "" :evidence []}]})
           3)]
    (is (= ["engine-names-no-stage" "judge-never-writes" "loop-engine"] (:confirmed r))
        "normalised, deduplicated, and blanks dropped — so two rounds naming the
         same claim produce the same entry")))

(deftest the-judge-is-asked-for-ids-not-sentences
  (let [p (record/baseline-prompt {:baseline {:format :baseline}})]
    (is (str/includes? p "with the file:line references you read"))
    (is (str/includes? p "cannot be\nmatched to the claim"))
    (is (str/includes? p "CONFIRMED MEANS EVERY SENTENCE HELD")
        "a false clause the counterexample does not name is still a finding, not a note in reason")
    (is (str/includes? p "never\nfor a subject outside this round's checks")
        "the every-caller rule refutes only what the round checks")))

(deftest a-record-judge-rules-every-clause-of-a-compound-subject
  ;; Watched: a judge reported one counterexample to an amended composition claim and missed a
  ;; self-contradiction already in its text; the next round found it on text unchanged since.
  (doseq [[kind p] [[:baseline (record/baseline-prompt {:baseline {:format :baseline}})]
                    [:design (record/design-prompt {:design design})]]]
    (is (str/includes? p "RULED CLAUSE BY CLAUSE")
        (str kind ": a clause the judge read false and did not report costs a round to find again"))
    (is (str/includes? p "naming EVERY clause you found false")
        (str kind ": one finding per subject — a second finding on the same id is the same identity"))
    (is (str/includes? p "one the record itself already\nsatisfies is a contradiction")
        (str kind ": a refuter the record satisfies is a false clause, not a claim"))
    (is (str/includes? p "names the production write that produces it")
        (str kind ": a row only a test fixture writes refuted a claim and cost an amend to withdraw"))))

(deftest a-baseline-judge-does-not-confirm-on-the-records-own-figures
  ;; Watched: two judges called a cost claim unverifiable, a third confirmed it on the baseline's
  ;; own measurements, and a pair then settled it with nothing from the tree behind it.
  (let [p (record/baseline-prompt {:baseline {:format :baseline}})]
    (is (str/includes? p "THE RECORD IS NOT ITS OWN EVIDENCE")
        "a confirmation that repeats the record's number back to it checks nothing, yet settles the claim")
    (is (str/includes? p "unchecked, cause out-of-code, not confirmed")
        "the claim is put where an unverifiable one goes, so it is not settled on its own say-so")))

(deftest a-subject-is-cut-into-the-clauses-a-judge-rules
  (let [record {:model {:claims [{:id "c" :about ["e"] :statement "It sums once. Nothing else sums."
                                  :falsified-by "a caller summing lines, or a second summer"}
                                 {:id "plain" :about ["e"] :statement "It sums."}]}
                :phases [{:claim "p" :habitable "Old readers work. New writers wait."}
                         {:claim "q" :habitable "Done."}]}
        owed   (#'record/clauses-owed record ["c" "plain"])]
    (is (= ["c#1" "c#2" "c#3" "c#4"] (map :key (owed "c")))
        "each sentence and each counterexample is a clause of its own")
    (is (= [false true true true] (map :search? (owed "c")))
        "a counterexample, and an exclusivity, hold only on a search of the whole tree")
    (is (not (contains? owed "plain")) "a subject saying one plain thing is ruled by its id")
    (is (= ["phase-1#1" "phase-1#2"] (map :key (owed "phase-1")))
        "a phase's habitable state is ruled sentence by sentence too")
    (is (= ["phase-2#1"] (map :key (owed "phase-2"))))))

(deftest a-phase-and-an-open-note-are-ruled-against-every-claim
  ;; Watched: a phase admitting a weaker live state than an always-claim, and an open note stating
  ;; the exception a claim covered unconditionally, were each ruled held by two clause-by-clause
  ;; readings of identical text and found false only by a third.
  (let [record {:model {:claims [{:id "c" :about ["e"] :statement "It sums once."}]}
                :open  ["A large page decodes unpermitted. Nothing else is left open."]}
        owed   (#'record/clauses-owed record [])]
    (is (= ["open-1#1" "open-1#2"] (map :key (owed "open-1")))
        "an open note is owed a ruling sentence by sentence, so the exception it states cannot go unread")
    (is (every? false? (map :search? (owed "open-1")))
        "a note is held against the record's claims, not searched for in the tree")
    (let [r (#'record/held-to-clauses {:clause-rulings {"open-1#1" {:ruling :held :evidence [] :search ""}}}
                                      owed)]
      (is (= {"open-1" ["open-1#1" "open-1#2"]} (:incomplete-clauses r))
          "a note held naming no claim it was held against is not ruled")
      (is (empty? (:unruled r)) "a note is no subject, so leaving it open unrules none")))
  (let [d (record/design-prompt {:design (assoc design
                                                :open ["A large page decodes unpermitted."]
                                                :phases [{:claim "p" :habitable "Old readers work."
                                                          :exit {:criterion "x"}}
                                                         {:claim "q" :habitable "Done." :exit {:criterion "y"}}])})]
    (is (str/includes? d "A PHASE, AN OPEN NOTE, THE SHAPE OR AN INTERFACE IS RULED AGAINST THE CLAIMS")
        "the cross ruling is a rule the judge is given, not a reader's chance")
    (is (str/includes? d "NOT marked holds ON\nCOMPLETION")
        "a phase is held against the claims that hold at every boundary, not the on-completion ones")
    (is (str/includes? d "covers unconditionally")
        "an open note is held against every claim covering the path it excepts")
    (is (str/includes? d "open-1#1  open: A large page decodes unpermitted.")
        "each note sentence is listed under the key its ruling names"))
  (is (not (str/includes? (record/design-prompt {:design design}) "RULED AGAINST THE CLAIMS"))
      "a design with no phase and no open note owes no cross ruling"))

(deftest a-shape-and-an-interface-are-ruled-against-every-claim
  ;; Watched: a claim that two projections are separate was ruled held by three readings while
  ;; the shape and an element's interface, settled and never listed, said they were one — a fourth
  ;; reading found the pair, an amend cycle and two judge rounds late.
  (let [record {:shape "One dashboard serves both. It reads the series."
                :model {:elements [{:id "mobile" :sort :module :interface "the dashboard in each entry"}
                                   {:id "bare" :sort :kind}]
                        :claims   [{:id "separate" :about ["mobile"] :statement "Projections are separate."}]}}
        owed   (#'record/clauses-owed record [])]
    (is (= ["across-shape#1" "across-shape#2"] (map :key (owed "across-shape")))
        "the shape is owed a ruling against the claims even when it is not asked, since the claim it contradicts may be")
    (is (= ["across-mobile#1"] (map :key (owed "across-mobile")))
        "an element's interface is owed a ruling against the claims sentence by sentence")
    (is (not (contains? owed "across-bare")) "an element offering nothing has nothing to hold against a claim")
    (is (every? (comp false? :search?) (concat (owed "across-shape") (owed "across-mobile")))
        "held against the record's claims, not the tree — the subject's own listing owes the search")
    (let [r (#'record/held-to-clauses {:clause-rulings {"across-shape#1" {:ruling :held :evidence [] :search ""}}}
                                      owed)]
      (is (= ["across-shape#1" "across-shape#2"] (get-in r [:incomplete-clauses "across-shape"]))
          "a shape held naming no claim it was held against is not ruled")
      (is (empty? (:unruled r)) "a cross listing is no subject, so leaving it open unrules none"))
    (let [asked (#'record/clauses-owed record ["shape"])]
      (is (and (contains? asked "shape") (contains? asked "across-shape"))
          "an asked shape is ruled against the code under its own id and against the claims besides"))
    (is (empty? (#'record/clauses-owed (dissoc record :model) []))
        "a record with no claims has nothing to hold its shape against")
    (let [d (record/design-prompt {:design (merge design record)})]
      (is (str/includes? d "IS RULED AGAINST THE CLAIMS")
          "the cross ruling is a rule the judge is given, not a reader's chance")
      (is (str/includes? d "joins what a claim keeps separate")
          "a shape or interface is false where it joins what a claim keeps apart")
      (is (str/includes? d "across-mobile#1  interface: the dashboard in each entry")
          "each interface sentence is listed under the key its ruling names"))))

(deftest every-judge-prompt-lists-the-clauses-it-owes
  (let [b (record/baseline-prompt {:baseline (assoc baseline :shape "Only the aggregate sums. It hides order.")})
        d (record/design-prompt {:design design})]
    (is (str/includes? b "shape#1  text: Only the aggregate sums.  (search owed)")
        "a clause is shown with the key its ruling names, and whether it owes a search")
    (is (str/includes? b "shape#2  text: It hides order.\n"))
    (doseq [[kind p] [[:baseline b] [:design d]]]
      (is (str/includes? p "THE CLAUSES") (str kind ": the list the clause rulings are drawn from"))
      (is (str/includes? p "A CONFIRMATION MAY NOT DENY WHAT YOUR OWN FINDINGS CITE")
          (str kind ": a confirmation contradicting the round's own finding cost a round")))
    (is (str/includes? d "RULE EVERY SUBJECT AGAINST EVERY CHECK")
        "a decision reported one defect per check per round, so each one already there cost an amendment")
    (is (not (str/includes? b "RULE EVERY SUBJECT AGAINST EVERY CHECK"))
        "a baseline round derives no check per subject")))

(deftest a-round-schema-admits-exactly-the-clauses-owed
  (let [owed {"c" [{:key "c#1"} {:key "c#2"}]}
        bs   (json/parse-string (#'record/baseline-review-schema owed) true)
        ds   (json/parse-string (#'record/design-decision-schema {} [] owed) true)]
    (doseq [s [bs ds]]
      (is (= ["c#1" "c#2"] (get-in s [:properties :clause_rulings :items :properties :clause :enum])))
      (is (= 2 (get-in s [:properties :clause_rulings :minItems]))
          "as many rulings as clauses makes a skipped clause the unlikely answer, not the free one")
      (is (some #{"clause_rulings"} (:required s))))))

;; ── a record that names its strata ───────────────────────────────────────────
;; The era a record was written in is read off :strata, and it picks the yardstick: the stratified
;; check and derivation for a record that names its strata, decomposable as before for one that
;; does not.

(def ^:private a-stratum
  {:id "canvas.order.strata/totals" :sort :stratum
   :interface "an order's total, summed from exact lines"
   :readings [{:lens :stratified/level :verdict :sound :because "one vocabulary"}]})

(def ^:private strata-baseline
  (-> model-baseline
      (update-in [:model :elements] conj a-stratum)
      (assoc :strata ["canvas.order.strata/totals"])))

(def ^:private strata-design
  (-> design
      (dissoc :invariants)
      (assoc :model {:elements [{:id "canvas.order/aggregate" :sort :module}
                                {:id "canvas.order.strata/totals" :sort :stratum}]
                     :claims   [{:id "rounded-once" :about ["canvas.order/aggregate"]
                                 :statement "a total is rounded exactly once"
                                 :falsified-by "two rounding calls reached for one total"
                                 :evidence {:by :round}}]}
             :strata ["canvas.order.strata/totals"])))

(deftest a-baseline-naming-its-strata-is-asked-for-the-stratified-derivation
  (let [p (record/baseline-prompt {:baseline strata-baseline})]
    (is (str/includes? p "  stratified        does each part of the change sit in the level"))
    (is (not (str/includes? p "  decomposable      can its cut be stated")))
    (is (str/includes? p "STRATA — the levels this area declares"))
    (is (str/includes? p "a health observation names that stratum"))
    (is (str/includes? p "reads: a STRATUM (never a module or a claim)")))
  (testing "one written before names the cut it was judged by then"
    (is (str/includes? (record/baseline-prompt {:baseline model-baseline})
                       "  decomposable      can its cut be stated"))))

(deftest the-strata-list-ends-before-the-prose-that-reads-it
  ;; Glued on, the last stratum read as the first word of the next sentence; and "above" pointed a
  ;; judge whose every element was settled into the block it is told not to check.
  (let [p (record/baseline-prompt {:baseline strata-baseline})]
    (is (str/includes? p "- canvas.order.strata/totals\nEach is an element listed in this prompt")
        "the list ends its own line, and the prose names where the elements are without a direction")))

;; ── relation-honest, ruled per baseline id ──────────────────────────────────
;; Watched: one design's :breaks grew six, eight, twelve over three rounds, each round's judge and
;; amender sweeping "each claim and each module" and each finding ids the last had missed — strata
;; among them, which the instruction never named. Enumerated, every id is ruled on in one round.

;; A legacy design is ruled on the survey claims it rests on, as a modelled one is: this one cites
;; the survey's claim, so the claim is a premise and is ruled on beside every module and stratum.
(def ^:private citing-design
  (update design :invariants conj "the total is summed on [one-summing-path]"))

(deftest relation-honest-is-ruled-on-every-baseline-id-by-name
  (let [p (record/design-prompt {:design citing-design :baseline strata-baseline})]
    (is (str/includes? p "PER BASELINE ID, never as one reading of")
        "one judgement over the relation note lets a self-declared move pass on a lenient reading")
    (is (str/includes? p "claims:\n                          [one-summing-path]")
        "the claims are listed by id")
    (is (str/includes? p "modules:\n                          [canvas.order/aggregate]")
        "the modules are listed by id")
    (is (str/includes? p "strata:\n                          [canvas.order.strata/totals]")
        "the strata are listed too — the instruction that named only claims and modules missed them")
    (is (str/includes? p "relation_rulings") "the answer has a field to rule in")))

(deftest a-design-declaring-no-baseline-relation-is-ruled-on-no-ids
  ;; A design from before the baseline event has no :breaks to hold to any list.
  (let [p (record/design-prompt {:design (dissoc design :baseline) :baseline strata-baseline})]
    (is (not (str/includes? p "PER BASELINE ID")))
    (is (str/includes? p "relation_rulings stays empty"))))

(deftest the-legacy-baseline-shape-names-its-ids-too
  (is (= [[:claim "c1"] [:module "mod-the-order-aggregate"] [:module "mod-the-invoice-reader"]]
         (#'record/relation-subjects baseline))
      "a survey-shaped baseline is ruled on by the same ids its review settles")
  (is (= [] (#'record/relation-subjects nil))))

(deftest a-legacy-design-is-ruled-only-on-its-premises-and-breaks
  ;; A design carrying :invariants, not :model, is shown the same claims a modelled one is.
  (let [survey {:model {:elements [{:id "canvas.order/aggregate" :sort :module}]
                        :claims   [{:id "cited" :about ["canvas.order/aggregate"] :statement "s"}
                                   {:id "broken" :about ["canvas.order/aggregate"] :statement "s"}
                                   {:id "other" :about ["canvas.order/aggregate"] :statement "s"}]}}
        legacy {:invariants ["rests on [cited]"]
                :baseline {:seq 3 :relation :revisit :breaks ["broken"]}}
        claims (keep (fn [[k id]] (when (= :claim k) id)) (#'record/relation-yardstick legacy survey))]
    (is (= #{"cited" "broken"} (set claims)))))

(defn- decided
  "A parsed proceed whose relation rulings are `rulings`."
  [rulings]
  (record/parse-design-decision
   (json/generate-string {:recommend "proceed" :reason "r" :asks "worth it?"
                          :checks [{:check "relation_honest" :status "held" :note "n"}]
                          :findings [] :confirmed [] :unchecked []
                          :relation_rulings rulings})
   4 any-era))

(def ^:private ids (#'record/relation-subjects strata-baseline))

(defn- held
  ([decision breaks] (held decision breaks :revisit))
  ([decision breaks declared] (#'record/relation-held decision ids breaks declared)))

(defn- every-id-stands []
  (mapv (fn [[_ id]] {:id id :ruling "stands" :reason "untouched"}) ids))

(deftest a-decision-keeps-its-relation-rulings
  (let [r (decided [{:id "[one-summing-path]" :ruling "breaks" :reason "moves"}
                    {:id "one-summing-path" :ruling "stands" :reason "a second word on it"}
                    {:id "canvas.order/aggregate" :ruling "maybe" :reason "not a ruling"}])]
    (is (= [{:id "one-summing-path" :ruling :breaks :reason "moves"}] (:relation-rulings r))
        "brackets off, one ruling per id, and only the two rulings there are")
    (is (report/validate-event :design-decision r) "and the ledger takes it")))

(deftest rulings-that-match-breaks-leave-the-decision-alone
  (let [r (decided (every-id-stands))]
    (is (= r (held r [])))))

(deftest an-id-left-without-a-ruling-stops-the-proceed
  (let [r (held (decided (rest (every-id-stands))) [])]
    (is (= ["one-summing-path"] (:relation-unruled r))
        "a sweep that skipped an id has not derived the relation, so the decision does not proceed")
    (is (not (report/proceeds? r)))
    (is (report/validate-event :design-decision r) "and the ledger takes it")))

;; Watched: one id listed as both 'Not ruled on' and 'owed', and as both :confirmed and :unruled —
;; confirmed as the design element it also is, unruled as the baseline module it was — with nothing
;; saying which list answered which question.
(deftest an-element-reading-and-a-missing-relation-ruling-stay-apart
  (let [r  (held (assoc (decided (rest (every-id-stands)))
                        :confirmed ["one-summing-path"] :unruled ["rounded-once"])
                 [])
        md (report/report->markdown r)]
    (is (= ["rounded-once"] (:unruled r))
        ":unruled stays the claims the element reading left open, untouched by the relation")
    (is (= ["one-summing-path"] (:confirmed r)) "the element reading still holds what it confirmed")
    (is (= ["one-summing-path"] (:relation-unruled r))
        "the relation question an id is open on has its own key, so it is not read as the element's")
    (is (str/includes? md "## Relation not ruled on — whether this design stops what the baseline records\n- one-summing-path")
        "the render names the question the id is open on")
    (is (not (re-find #"(?s)## Not ruled on[^#]*one-summing-path" md))
        "and does not list it as an element nobody ruled on")))

(deftest an-id-ruled-broken-that-breaks-omits-is-relation-honest-broken
  (let [rulings (assoc (every-id-stands) 2 {:id "canvas.order.strata/totals" :ruling "breaks"
                                            :reason "the level's vocabulary moves"})
        r       (held (decided rulings) [])]
    (is (= :broken (:status (first (filter #(= :relation-honest (:check %)) (:checks r)))))
        "the ruling and the check answer one question; the per-id one is what the check is held to")
    (is (= :amend (:recommend r)) "a proceed over an omitted break would hand the omission to nobody")
    (is (= ["canvas.order.strata/totals"] (:cites (last (:findings r)))))
    (is (= ["canvas.order.strata/totals: the level's vocabulary moves"] (:evidence (last (:findings r))))
        "the amender gets the judge's reason with the id")
    (is (report/validate-event :design-decision r) "and the ledger takes the record it becomes")))

;; Watched: one id ruled breaks and left off :breaks reached the amender as two findings — the
;; judge's own, citing the id, and nido's ":breaks does not match the per-id rulings" beside it.
(deftest an-omitted-break-the-judge-already-cited-is-filed-once
  (let [rulings (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"})
        judge   {:check :relation-honest :cites ["one-summing-path"] :claim "the summing path moves"}
        other   {:check :goal-served :cites ["one-summing-path"] :claim "elsewhere"}
        r       (held (assoc (decided rulings) :findings [other judge]) [])
        [o j]   (:findings r)]
    (is (= 2 (count (:findings r))) "no finding of nido's own beside the judge's on the same id")
    (is (= other o) "a finding under another check is not where the relation mismatch goes")
    (is (str/starts-with? (:claim j) "the summing path moves — nido: :breaks does not match"))
    (is (= ["one-summing-path: moves"] (:evidence j)) "the judge's ruling reason travels with it")
    (is (= :amend (:recommend r)))
    (is (report/validate-event :design-decision r) "and the ledger takes it"))
  (testing "an id no judge finding cites still gets a finding of its own"
    (let [rulings (-> (every-id-stands)
                      (assoc 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"})
                      (assoc 2 {:id "canvas.order.strata/totals" :ruling "breaks" :reason "renamed"}))
          judge   {:check :relation-honest :cites ["one-summing-path"] :claim "moves"}
          r       (held (assoc (decided rulings) :findings [judge]) [])]
      (is (= [["one-summing-path"] ["canvas.order.strata/totals"]] (mapv :cites (:findings r))))
      (is (str/includes? (:claim (last (:findings r))) "absent from :breaks: canvas.order.strata/totals"))
      (is (not (str/includes? (:claim (last (:findings r))) "one-summing-path"))
          "the id folded into the judge's finding is not named again"))))

(deftest a-breaks-naming-an-id-ruled-standing-claims-too-much
  (let [r (held (decided (every-id-stands)) ["one-summing-path"])]
    (is (str/includes? (:note (first (:checks r))) "under :breaks, ruled standing: one-summing-path"))
    (is (= :amend (:recommend r)))))

(deftest a-breaks-entry-carrying-its-reason-still-names-its-id
  ;; Seen live: twelve ids listed as `id — reason` were each reported absent from :breaks, a
  ;; machine line contradicting the judge's own note that :breaks listed them all.
  (let [rulings (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"})
        r       (decided rulings)]
    (is (= r (held r ["one-summing-path — the second summing path is now the cache"]))
        "an entry with its reason attached lists the id, so rulings and :breaks agree")
    (is (= r (held r ["[one-summing-path] the second summing path"]))
        "and so does one written bracketed, as the prompt shows ids")))

(deftest an-omitted-break-under-a-relation-that-admits-none-names-the-move
  ;; Seen live: the judge asked for :breaks under :extends, which the schema forbids, and the
  ;; amender's only valid repair moved the design to :revisit — a change of standing that reached
  ;; the person as a scope question with nothing saying the record's standing had moved.
  (let [rulings (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"})]
    (doseq [declared [:extends :within]]
      (is (str/includes? (:claim (last (:findings (held (decided rulings) [] declared))))
                         (str ":baseline :relation is " declared ", which admits no :breaks"))
          "the finding says the repair is a move to :revisit, not an edit of a list the schema rejects"))
    (is (not (str/includes? (:claim (last (:findings (held (decided rulings) [] :revisit)))) "admits no"))
        "under :revisit listing the id is the whole repair")))

(deftest an-ask-stays-an-ask-over-a-mismatch
  (let [r (held (assoc (decided (every-id-stands)) :recommend :ask) ["one-summing-path"])]
    (is (= :ask (:recommend r)) "the question for a person still stops the run")))

(deftest a-relation-honest-with-no-yardstick-is-not-held-to-rulings
  (let [r (-> (decided [])
              (assoc :checks [{:check :relation-honest :status :underivable :note "no stance"}]))]
    (is (= r (held r ["one-summing-path"]))
        "an underivable check stays underivable, rather than ending the run :unruled")))

;; ── Every listed id ruled on, by construction ───────────────────────────────
;; Watched: told to rule on seventeen ids, a judge returned the six claims and skipped every module
;; and stratum, in five rounds of one run and in two runs running — and an unruled id stops the
;; proceed, so that lineage could never proceed.

(defn- rulings-schema [schema-json]
  (get-in (json/parse-string schema-json true) [:properties :relation_rulings]))

(deftest the-decision-schema-admits-exactly-the-listed-ids
  (let [s (rulings-schema (#'record/design-decision-schema {} ids nil))]
    (is (= (mapv second ids) (get-in s [:items :properties :id :enum]))
        "an id outside the list is no ruling the record can be held to")
    (is (= [(count ids) (count ids)] [(:minItems s) (:maxItems s)])
        "a claims-only answer is not one the schema admits")
    (is (= (set (map name (keys (get-in s [:items :properties])))) (set (get-in s [:items :required])))
        "the provider rejects a schema whose required is not every property"))
  (testing "a design ruled on no ids may rule on none"
    (let [s (rulings-schema (#'record/design-decision-schema {} [] nil))]
      (is (= [0 0] [(:minItems s) (:maxItems s)]))
      (is (nil? (get-in s [:items :properties :id :enum])) "an empty enum is no schema a provider takes"))))

;; ── A ruling is a reading of a record, held to the last one ─────────────────
;; Watched: rulings re-derived cold each round, while relation-held enforced each round's reading
;; against :breaks. One id ruled breaks, stands, breaks across nine rounds on text no amendment
;; touched, and the amender re-added and removed it each time — rounds that undid one another.

(def ^:private breaks-design
  (assoc strata-design :baseline {:seq 3 :relation :revisit :breaks ["one-summing-path"]
                                  :note "the summing path moves"}))

(deftest an-id-the-record-did-not-move-is-unmoved
  (let [prior (#'record/relation-prior [{:id "one-summing-path" :ruling :breaks :reason "moves"}
                                        {:id "canvas.order/aggregate" :ruling :stands :reason "kept"}]
                                       [breaks-design strata-baseline]
                                       [(assoc breaks-design :seq 9 :summary "Reworded, about nothing listed.")
                                        strata-baseline])]
    (is (= {:ruling :breaks :reason "moves" :moved? false} (prior "one-summing-path"))
        "a rewrite naming none of the ids leaves every ruling standing on the same text")
    (is (false? (:moved? (prior "canvas.order/aggregate"))))))

(deftest an-id-moves-with-its-baseline-statement-or-the-design-text-naming-it
  (let [ruled    [{:id "one-summing-path" :ruling :breaks :reason "moves"}
                  {:id "canvas.order/aggregate" :ruling :stands :reason "kept"}]
        reworded (update-in strata-baseline [:model :claims 0] assoc :statement "totals sum in two places")
        renamed  (assoc-in breaks-design [:model :claims 0 :statement] "a total is rounded at most once")]
    (is (:moved? ((#'record/relation-prior ruled [breaks-design strata-baseline] [breaks-design reworded])
                  "one-summing-path"))
        "a re-survey that restates the id is a new thing to rule on")
    (is (:moved? ((#'record/relation-prior ruled [breaks-design strata-baseline] [renamed strata-baseline])
                  "canvas.order/aggregate"))
        "a claim about the module changed, so the module's ruling may change with it")
    (is (not (:moved? ((#'record/relation-prior ruled [breaks-design strata-baseline] [renamed strata-baseline])
                       "one-summing-path")))
        "the same rewrite says nothing new about an id it does not name")))

(deftest breaks-moving-toward-a-ruling-is-no-ground-to-reverse-it
  (let [ruled  [{:id "canvas.order/aggregate" :ruling :breaks :reason "its interface moves"}]
        before (assoc-in breaks-design [:baseline :breaks] [])
        obeyed (assoc-in breaks-design [:baseline :breaks] ["canvas.order/aggregate"])]
    (is (false? (:moved? ((#'record/relation-prior ruled [before strata-baseline] [obeyed strata-baseline])
                          "canvas.order/aggregate")))
        "the amender listing what was ruled broken is the ruling obeyed; counted as a move, every obeyed ruling could be undone next round")
    (is (true? (:moved? ((#'record/relation-prior ruled [obeyed strata-baseline] [before strata-baseline])
                         "canvas.order/aggregate")))
        "a :breaks moved against the ruling — an amender that disputed it — is a move the judge may answer")))

(defn- prior-of [& {:as by-id}]
  (update-vals by-id (fn [[ruling moved?]] {:ruling ruling :reason "last time" :moved? moved?})))

(deftest an-unexplained-reversal-on-an-unmoved-id-is-not-taken
  (let [flipped (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"})
        r       (#'record/held-to-prior (decided flipped) (prior-of "one-summing-path" [:stands false]))]
    (is (= {:id "one-summing-path" :ruling :stands :reason "last time"} (first (:relation-rulings r)))
        "the earlier reading of the same record stands")
    (is (= [{:id "one-summing-path" :ruling :breaks :reason "moves"}] (:relation-reversals r))
        "the reversal is the judge's inconsistency, and a reader of the run is owed it")
    (is (report/proceeds? (held r [])) "judge variance is not turned into an amend round")
    (is (report/validate-event :design-decision (held r [])) "and the ledger takes it")))

(deftest a-reversal-with-a-cause-or-on-a-moved-id-is-taken
  (let [flipped (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"
                                            :cause "the aggregate now sums twice"})
        caused  (#'record/held-to-prior (decided flipped) (prior-of "one-summing-path" [:stands false]))
        moved   (#'record/held-to-prior (decided (update flipped 0 dissoc :cause))
                                        (prior-of "one-summing-path" [:stands true]))]
    (is (= :breaks (:ruling (first (:relation-rulings caused)))) "a stated cause is a reading, not variance")
    (is (= "the aggregate now sums twice" (:cause (first (:relation-rulings caused)))))
    (is (nil? (:relation-reversals caused)))
    (is (= :breaks (:ruling (first (:relation-rulings moved)))) "a moved record is a new thing to read")
    (is (= :amend (:recommend (held caused []))) "and :breaks is held to it as before")))

(deftest the-judge-is-shown-its-last-rulings-and-what-moved
  (let [p (record/design-prompt {:design citing-design :baseline strata-baseline
                                 :relation-prior (prior-of "one-summing-path" [:breaks false]
                                                           "canvas.order/aggregate" [:stands true])})]
    (is (str/includes? p "THE LAST DECISION RULED THEM SO"))
    (is (str/includes? p "[one-summing-path] breaks — (unmoved) last time"))
    (is (str/includes? p "[canvas.order/aggregate] stands — (moved since) last time"))
    (is (str/includes? p "reversal with no cause is not taken")
        "the judge learns what an uncaused reversal costs before it makes one"))
  (is (not (str/includes? (record/design-prompt {:design design :baseline strata-baseline})
                          "THE LAST DECISION RULED"))
      "a first decision has nothing to be held to"))

(deftest a-held-relation-honest-over-mismatched-rulings-is-left-open
  (let [contradicted (decided (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks"
                                                          :reason "moves"}))
        r            (#'record/contradicted-relations-open contradicted ids [])]
    (is (= ["one-summing-path"] (:relation-contradicted r)) "the inconsistency is recorded where it was made")
    (is (= ["one-summing-path"] (:relation-unruled (held r [])))
        "neither reading is taken: the next round's judge rules it")
    (is (not (report/proceeds? (held r []))))
    (is (report/validate-event :design-decision (held r [])) "and the ledger takes it"))
  (testing "a broken relation-honest is no contradiction of a mismatch"
    (let [broken (-> (decided (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "m"}))
                     (assoc :checks [{:check :relation-honest :status :broken :note "n"}]))]
      (is (= broken (#'record/contradicted-relations-open broken ids []))))))

(deftest an-omission-claimed-of-an-id-breaks-already-lists-is-flagged-for-the-amender
  (let [r (-> (decided (assoc (every-id-stands) 0 {:id "one-summing-path" :ruling "breaks" :reason "moves"}))
              (assoc :recommend :amend
                     :checks [{:check :relation-honest :status :broken
                               :note "one-summing-path is absent from :breaks."}]
                     :findings [{:check :relation-honest :cites ["x"] :claim "the omission"}])
              (held ["one-summing-path"]))]
    (is (= ["one-summing-path"] (:relation-misread r)))
    (is (str/includes? (:note (first (:checks r))) ":baseline :breaks already lists one-summing-path")
        "the amender is told the record lists it, so it disputes the line instead of rewording around it")
    (is (= :broken (:status (first (:checks r)))) "what else the judge said stays its own")
    (is (report/validate-event :design-decision r) "and the ledger takes it")))

(deftest figures-count-ruling-flips-and-the-reversals-not-taken
  (let [d (fn [rulings & {:as more}]
            (merge {:format :design-decision :recommend :proceed :checks [] :relation-rulings
                    (mapv (fn [[id r]] {:id id :ruling r :reason ""}) rulings)}
                   more))
        f (record/run-figures [(d {"a" :breaks "b" :stands})
                               (d {"a" :stands "b" :stands})
                               (d {"a" :stands "b" :stands}
                                  :relation-reversals [{:id "b" :ruling :breaks :reason "r"}])])]
    (is (= {"a" {:breaks->stands 1} "b" {:stands->breaks 1}} (:relation-flips f))
        "a reversal not taken is still the judge's variance, and the figure measures the judge")
    (is (= {"b" 1} (:relation-reversals f)))))

(deftest the-design-amender-is-handed-the-same-ids-with-the-judges-rulings
  (let [p (record/design-amend-prompt
           {:design citing-design :baseline strata-baseline :recommend :amend :reason "r"
            :raised [{:check :relation-honest :status :broken :note "n"}]
            :rulings [{:id "canvas.order.strata/totals" :ruling :breaks :reason "the level moves"}]
            :out-path "/run/a.edn"})]
    (is (str/includes? p "THE BASELINE'S IDS, which relation-honest is ruled on one by one, as the judge ruled them"))
    (is (str/includes? p "  [canvas.order.strata/totals] breaks — the level moves"))
    (is (str/includes? p "  [one-summing-path]\n") "an id the judge did not rule is still listed")
    (is (str/includes? p "Go through the whole list")
        "a :breaks repaired one omission at a time takes a round per omission")))

(deftest a-design-claim-no-rewording-settled-is-handed-over-as-spent
  (let [amend (fn [running & {:as more}]
                (record/design-amend-prompt
                 (merge {:design strata-design :baseline strata-baseline :recommend :amend :reason "r"
                         :raised [{:claim-ids ["rounded-once"] :claim "a refund rounds again"}]
                         :refuted-running running :out-path "/run/a.edn"}
                        more)))
        p (amend {"rounded-once" 6})]
    (is (str/includes? p "A CLAIM NO REWORDING HAS SETTLED. [rounded-once] has been refuted 6 readings running")
        "a claim reworded through six counterexamples is reworded again unless the amender is told")
    (is (str/includes? p "Restating it at the same strength is off the\ntable"))
    (doseq [repair ["WEAKEN" "STATE THE RESIDUAL AS ONE CLASS" "ASK"]]
      (is (str/includes? p repair) (str "the spent claim is offered " repair)))
    (is (not (str/includes? p ":withdrawn"))
        "a design has no withdrawal to offer; dropping its claim is a retreat")
    (is (str/includes? p "1. rounded-once — a refund rounds again\n   running: [rounded-once] refuted 6 readings in a row")
        "the numbered line says it is spent, where the amender answers it")
    (testing "one refutation short of withdrawable-after is still the amender's to reword"
      (is (not (str/includes? (amend {"rounded-once" 1}) "NO REWORDING HAS SETTLED"))))
    (testing "a spent claim this round did not refute is not the amender's to touch"
      (is (not (str/includes? (amend {"rounded-once" 4} :raised [{:check :goal-served :status :broken :note "n"}])
                              "NO REWORDING HAS SETTLED"))))
    (testing "a question for a person is not the amender's to answer, spent or not"
      (is (not (str/includes? (amend {"rounded-once" 4}
                                     :raised [{:claim-ids ["rounded-once"] :claim "c" :for-person true}])
                              "NO REWORDING HAS SETTLED"))))))

(deftest a-design-interface-refuted-member-by-member-is-restated-by-category
  ;; The element is restated by id alone; its :interface is the baseline's, and so is the enumeration.
  (let [p (record/design-amend-prompt
           {:design strata-design :baseline model-baseline :recommend :amend :reason "r"
            :raised [{:claim-ids ["canvas.order/aggregate"] :claim "it also publishes a rounding helper"}]
            :refuted-running {"canvas.order/aggregate" 3} :out-path "/run/a.edn"})]
    (is (str/includes? p "AN INTERFACE NO ENUMERATION HAS SETTLED. [canvas.order/aggregate] has been refuted 3 readings running"))
    (is (str/includes? p "Do NOT add the member this round found")
        "each member added is the next round's finding; the enumeration is what is refuted")
    (is (str/includes? p "RESTATE it by the WIDEST kind its members share"))
    (is (not (str/includes? p "A CLAIM NO REWORDING HAS SETTLED"))
        "an interface is not weakened like a claim; it is restated as a kind")
    (is (str/includes? (record/design-amend-prompt
                        {:design strata-design :baseline model-baseline :recommend :amend :reason "r"
                         :raised [{:claim-ids ["canvas.order/aggregate"] :claim "c"}]
                         :refuted-running {"canvas.order/aggregate" 2} :out-path "/run/a.edn" :by-hand 7})
                       "entry 7 was written by hand")
        "a design amender is told, as a baseline's is, that the enumeration it may not extend was a person's")))

(deftest a-design-naming-its-strata-is-judged-on-its-levels-not-its-cut
  (let [p (record/design-prompt {:design strata-design :baseline strata-baseline})]
    (is (str/includes? p "STRATA THIS CHANGE TOUCHES, floor first"))
    (is (str/includes? p "  stratified        — does the change sit where its levels say"))
    (doseq [q ["PLACEMENT" "BARRIER" "FIT"]]
      (is (str/includes? p q) (str "the stratified check asks " q)))
    (is (str/includes? p "This check blocks like the others."))
    (is (not (str/includes? p "AND IT NEVER BLOCKS")) "the cut's advisory rule is not this check's")
    (is (not (str/includes? p "CLAIMED DECOMPOSITION, VERTICAL"))))
  (testing "a design written with a cut is judged by decomposable, as it was"
    (let [layered (assoc design :layers [{:claim "extract the aggregate" :mode :judgment}])
          p       (record/design-prompt {:design layered :baseline baseline})]
      (is (str/includes? p "CLAIMED DECOMPOSITION, VERTICAL"))
      (is (str/includes? p "AND IT NEVER BLOCKS"))
      (is (not (str/includes? p "  stratified        —"))))))

(deftest a-stratified-check-is-read-back-and-holds-a-design
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "amend" :reason "r" :asks "a"
                                  :checks [{:check "stratified" :status "broken" :note "misplaced"}
                                           {:check "goal_served" :status "held" :note "n"}]
                                  :findings [{:cites ["x"] :claim "y" :check "stratified" :claim_id ""}]})
           12 (set report/strata-derivations))]
    (is (= [:stratified :goal-served] (mapv :check (:checks r))))
    (is (= :stratified (:check (first (:findings r)))))
    (is (false? (report/proceeds? r))
        "unlike the cut it replaced, a broken stratified check alone holds the design")))

;; Watched in eight runs: a strata-era judge, shown only `stratified`, answered `decomposable` too
;; because the schema offered it — and once filed a real habitability defect under it, which
;; `proceeds?` then waived as the advisory cut.

(defn- check-enums [schema-json]
  (let [s (json/parse-string schema-json true)]
    [(get-in s [:properties :checks :items :properties :check :enum])
     (get-in s [:properties :findings :items :properties :check :enum])]))

(deftest the-decision-schema-offers-only-the-checks-the-prompt-defines
  (is (= [["relation_honest" "goal_served" "stratified" "routing_coherent" "data_shaped"]
          ["relation_honest" "goal_served" "stratified" "routing_coherent" "data_shaped" ""]]
         (check-enums (#'record/design-decision-schema {:strata ["totals"]} [] nil)))
      "a strata-era judge offered decomposable answers a check its prompt never asked")
  (is (= [["relation_honest" "goal_served" "decomposable" "routing_coherent" "data_shaped"]
          ["relation_honest" "goal_served" "decomposable" "routing_coherent" "data_shaped" ""]]
         (check-enums (#'record/design-decision-schema {} [] nil)))
      "a design from before strata is still judged by decomposable, as its prompt says"))

(deftest the-data-shape-is-a-design-check-that-holds-a-design-like-the-others
  (is (str/includes? (record/design-prompt {:design design}) "data-shaped       — does the data carry")
      "every check the schema offers is one the prompt defines")
  (let [only-data (record/parse-design-decision
                   (json/generate-string
                    {:recommend "amend" :reason "r" :asks ""
                     :checks [{:check "relation_honest" :status "held" :note "n"}
                              {:check "data_shaped" :status "broken" :note "a union stored as nullable columns"}]
                     :findings [{:claim-id "" :check "data_shaped" :cites ["the design's state shape"]
                                 :claim "c" :evidence [] :for_person false}]})
                   4 #{:relation-honest :goal-served :decomposable :routing-coherent :data-shaped})]
    (is (= :broken (some #(when (= :data-shaped (:check %)) (:status %)) (:checks only-data)))
        "its ruling is kept on the ledger, where figures reads what it finds")
    (is (false? (report/proceeds? only-data))
        "a data-shape finding alone holds the design for the amend its judge asked")))

(deftest a-check-the-round-never-asked-is-dropped-and-named
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "recut" :reason "the first landing is not habitable" :asks "a"
             :checks [{:check "decomposable" :status "broken" :note "phase 1 not habitable"}
                      {:check "stratified" :status "held" :note "n"}]
             :findings [{:claim-id "deploy-order" :check "decomposable" :cites ["x"]
                         :claim "old writers run beside the new trigger" :evidence []
                         :for_person false}]})
           12 (set report/strata-derivations))]
    (is (= [:stratified] (mapv :check (:checks r)))
        "a check the prompt never defined is not a ruling the ledger or the figures may count")
    (is (= [:decomposable] (:unasked-checks r)) "the drop is recorded, not silent")
    (is (= [nil] (mapv :check (:findings r)))
        "the defect may be real whatever it was filed under, so the finding stays, check-less")
    (is (false? (report/proceeds? r))
        "a blocking defect filed under a phantom check must not be waived as the advisory cut")
    (is (= r (report/validate-event :design-decision r)) "the ledger takes the note"))
  (testing "a decision whose every check was unasked derived nothing"
    (is (= :no-asked-checks
           (:refused (record/parse-design-decision
                      (json/generate-string {:recommend "proceed" :reason "r" :asks "a"
                                             :checks [{:check "decomposable" :status "held" :note "n"}]
                                             :findings []})
                      12 (set report/strata-derivations)))))))

(deftest the-strata-a-record-names-resolve-against-the-declaration
  (let [listing {:status :listed
                 :elements [{:id "canvas.order/aggregate" :sort :fukan.common.vocab.code.module/Module}
                            {:id "canvas.order.strata/totals" :sort :fukan.common.vocab.code.stratum/Stratum}]}]
    (is (= [] (record/unresolved-subjects strata-design listing)))
    (is (= ["canvas.order.strata/totals"]
           (record/unresolved-subjects strata-design (update listing :elements pop)))
        "a named stratum the declaration does not hold is undeclared, whether or not a claim is about it")))

;; ── Who reads asks, and what is already answered ────────────────────────────

(deftest an-ask-needs-no-finding-and-the-ledger-takes-it
  ;; A doubt the build must not start without is a person's question whether or not it breaks a
  ;; check — the done-when caveat two judges in a row parked in the asks of a self-clearing design.
  (let [r (record/parse-design-decision
           (json/generate-string
            {:recommend "ask" :reason "the intent can be read two ways"
             :checks [{:check "goal_served" :status "held" :note "on one reading"}]
             :findings [] :asks "does a dead session count as working?"})
           4 any-era)]
    (is (= :ask (:recommend r)))
    (is (not (contains? r :findings)))
    (is (= r (report/validate-event :design-decision r)))))

(deftest an-ask-marks-which-of-its-findings-the-question-covers
  ;; The mark is what lets the round repair the rest before asking; on any other recommendation
  ;; there is no question for a finding to belong to, and every finding is the amender's.
  (let [answer (fn [recommend]
                 (record/parse-design-decision
                  (json/generate-string
                   {:recommend recommend :reason "r" :asks "is the pool in scope?"
                    :checks [{:check "goal_served" :status "broken" :note "n"}]
                    :findings [{:claim-id "" :check "goal_served" :cites ["c"] :claim "over-serves"
                                :evidence [] :for_person true}
                               {:claim-id "" :check "" :cites ["c"] :claim "breaks omitted"
                                :evidence [] :for_person false}]})
                  4 any-era))
        ask    (answer "ask")
        amend  (answer "amend")]
    (is (= [true nil] (mapv :for-person (:findings ask))))
    (is (= ask (report/validate-event :design-decision ask)) "the ledger takes the mark")
    (is (not-any? :for-person (:findings amend)))))

(deftest an-ask-marks-the-findings-only-a-person-can-repair-where-the-judge-gave-no-mark
  ;; Twice a judge asked the person a question and handed the amender, as derivable, the finding
  ;; the question was about; once it left unmarked a finding quoting the task's done-when, whose
  ;; only repair was editing the intent. Each cost a round to reach the ask it already held.
  (let [intent {:goal "Merge duplicate courses into one row per content"
                :done-when ["after the migration there are zero groups larger than one"]}
        answer (fn [recommend]
                 (record/parse-design-decision
                  (json/generate-string
                   {:recommend recommend :reason "r" :asks "should quiz import keep its own extractor?"
                    :asks_about ["[tika-arm]"]
                    :checks [{:check "goal_served" :status "broken" :note "n"}]
                    :findings [{:claim-id "tika-arm" :check "goal_served" :cites ["src/q.clj:4"]
                                :claim "quiz import extracts locally" :evidence []}
                               {:claim-id "one-row" :check "goal_served"
                                :cites ["Task done condition: after the migration ... there are zero groups larger than one"]
                                :claim "reconcile runs later" :evidence []}
                               {:claim-id "breaks" :check "" :cites ["src/a.clj:1"]
                                :claim "breaks omitted" :evidence []}]})
                  4 any-era nil intent))
        ask    (answer "ask")]
    (is (= [true true nil] (mapv :for-person (:findings ask)))
        "a claim the asks decides, and a cite quoting the intent, are the person's; the rest is not")
    (is (= ask (report/validate-event :design-decision ask)))
    (is (not-any? :for-person (:findings (answer "amend")))
        "only an ask has a question for a finding to belong to")))

(deftest a-judges-explicit-no-to-the-person-stands-and-is-kept
  ;; A goal-served finding cites the goal by construction: the overlay handed every such finding to
  ;; the person, so a defect the judge called derivable — "the record can independently correct the
  ;; wording" — was asked three rounds running and never amended.
  (let [intent {:goal "block a rejected push before it reaches the remote"}
        ask    (record/parse-design-decision
                (json/generate-string
                 {:recommend "ask" :reason "the push range omission is derivable" :asks "keep Gemini?"
                  :asks_about ["model-choice"]
                  :checks [{:check "goal_served" :status "broken" :note "n"}]
                  :findings [{:claim-id "rejected-push-is-blocked" :check "goal_served"
                              :cites ["The goal requires: block a rejected push before it reaches the remote"]
                              :claim "the push range omits remotes" :evidence [] :for_person false}
                             {:claim-id "other" :check "" :cites ["src/a.clj:1"]
                              :claim "unrelated" :evidence [] :for_person false}]})
                4 any-era nil intent)
        [quoting plain] (:findings ask)]
    (is (nil? (:for-person quoting)) "the judge said derivable, so the amender repairs it")
    (is (false? (:judge-marked quoting))
        "where a goal quote would have taken it, the judge's no is kept on the record")
    (is (not (contains? plain :judge-marked)) "a no nothing disagreed with is not recorded")
    (is (= ask (report/validate-event :design-decision ask)) "the ledger takes the kept mark")
    (is (not-any? #(contains? % :judge-marked)
                  (:findings (record/parse-design-decision
                              (json/generate-string
                               {:recommend "amend" :reason "r"
                                :checks [{:check "goal_served" :status "broken" :note "n"}]
                                :findings [{:claim-id "x" :check "goal_served" :cites ["c"]
                                            :claim "c" :evidence [] :for_person false}]})
                              4 any-era)))
        "off an ask there is no question to disagree about")))

(deftest a-judges-derivable-mark-on-an-asked-claim-stands
  ;; Watched (review-analysis-1bed0b93, design-loop-261f15b6): a finding the judge marked for_person
  ;; false was forced to the person because its claim was the one the ask named whole; the run ended
  ;; asks-only and the derivable repair was deferred into the question. The amender holds the asked
  ;; claim instead (`asked-moves`): changed only beside a :standing-ask, or left for the person.
  (let [ask (fn [marked]
              (record/parse-design-decision
               (json/generate-string
                {:recommend "ask" :reason "r" :asks "which guarantee does the scope keep?"
                 :asks_about ["separation-holds" "split-claim#2"]
                 :checks [{:check "goal_served" :status "broken" :note "n"}]
                 :findings [(cond-> {:claim-id "separation-holds" :check "" :cites ["src/a.clj:1"]
                                     :claim "the counterexample contradicts it" :evidence []}
                              (some? marked) (assoc :for_person marked))
                            {:claim-id "split-claim" :check "" :cites ["src/b.clj:1"]
                             :claim "clause 1 misses a path" :evidence [] :for_person false}]})
               4 any-era))
        r                 (ask false)
        [whole keyed]     (:findings r)]
    (is (nil? (:for-person whole)) "a claim named whole keeps the judge's derivable mark")
    (is (false? (:judge-marked whole)) "and the disagreement with the question is on the record")
    (is (nil? (:for-person keyed)) "a claim named by clause key keeps its other clauses repairable")
    (is (true? (:for-person (first (:findings (ask nil)))))
        "unmarked, a finding on an asked claim waits for the answer")
    (is (= r (report/validate-event :design-decision r)))
    (is (str/includes? (record/design-prompt {:design design})
                       "A finding\n             whose repair depends on how an open question is answered is\n             for_person")
        "a repair that waits on the answer is the person's, so the round asks rather than amends")))

(deftest a-line-citing-an-asked-claims-clause-hands-the-claim-over
  ;; Watched (ws-20261116-8a34ad, review-analysis-5b2252e9): derivable findings cited an asked
  ;; claim's clauses but carried no claim id, so the question froze all of it.
  (let [scope #(#'record/asked-scope {:findings % :record {:asks-about ["shape#3" "kept#1" "whole"]}})]
    (is (= {:held ["kept" "whole"] :repaired ["shape"] :clauses {"kept" #{1} "shape" #{3}}}
           (scope [{:check :goal-served :cites ["refutes shape#5 and other#2"] :claim "c"}]))
        "a cited clause key repairs its claim; the question freezes only the clauses it names")
    (is (= ["kept" "shape" "whole"] (:held (scope [{:cites ["shape#5"] :claim "c" :for-person true}])))
        "a person's finding hands the amender nothing")
    (is (= ["whole"] (:repaired (scope [{:cites ["whole#2"] :claim "c"}])))
        "a claim named whole is handed over whole, held to a :standing-ask")))

(deftest a-persons-finding-no-question-reaches-is-owed
  ;; On an ask about heading priority, a finding that the read code does not yet return the
  ;; committed shape was filed for the person: the figures read the claim as asked at the end, and
  ;; the person was handed a code-owed defect as their question.
  (let [ask (record/parse-design-decision
             (json/generate-string
              {:recommend "ask" :reason "r" :asks "should headings outrank passages?"
               :asks_about ["section-titles-keyword-hits"]
               :checks [{:check "goal_served" :status "broken" :note "n"}]
               :findings [{:claim-id "tools-do-not-overlap" :check "" :cites ["src/read.clj:40"]
                           :claim "the read response still carries scores"
                           :evidence ["src/read.clj:44"] :for_person true}
                          {:claim-id "section-titles-keyword-hits" :check "goal_served" :cites ["c"]
                           :claim "heading priority is undecided" :evidence [] :for_person true}]})
             4 any-era nil {:goal "reading returns passage text and nothing else"})]
    (is (= ["section-titles-keyword-hits"] (mapv :claim-id (:findings ask)))
        "the asked claim stays the person's question")
    (is (= ["tools-do-not-overlap"] (:owed ask)) "a commitment the code does not meet yet is the build's")
    (is (= {"tools-do-not-overlap" ["src/read.clj:44"]} (:owed-at ask)) "with the evidence it was found on")
    (is (= ask (report/validate-event :design-decision ask)))))

(deftest an-ask-keeps-the-claims-its-question-is-about
  ;; The decision kept the asks prose and dropped asks_about once it had marked the findings, so the
  ;; amender run beside the ask could not be told which claims were the person's — and its stale
  ;; sweep restated one, answering the question before the person was asked it.
  (let [answer (fn [recommend]
                 (record/parse-design-decision
                  (json/generate-string
                   {:recommend recommend :reason "r" :asks "accept the 512px fallback?"
                    :asks_about ["[resolution-keyed-on-medium]"]
                    :checks [{:check "goal_served" :status "broken" :note "n"}]
                    :findings [{:claim-id "x" :check "goal_served" :cites ["src/a.clj:1"]
                                :claim "c" :evidence []}]})
                  4 any-era nil nil))
        ask    (answer "ask")]
    (is (= ["resolution-keyed-on-medium"] (:asks-about ask))
        "the claims the question is about outlive the marking, for the amender to be held to")
    (is (= ask (report/validate-event :design-decision ask)) "and the ledger takes them")
    (is (not (contains? (answer "amend") :asks-about)) "off an ask there is no question to be about")))

(deftest an-asks-about-clause-key-marks-findings-as-its-claim-does
  ;; A judge naming the clause its question turns on, so the claim's other clauses stay repairable,
  ;; must not thereby hand the amender the question's findings on that claim.
  (let [ask (record/parse-design-decision
             (json/generate-string
              {:recommend "ask" :reason "r" :asks "accept the 512px fallback?"
               :asks_about ["[keyed-on-medium#2]"]
               :checks [{:check "goal_served" :status "broken" :note "n"}]
               :findings [{:claim-id "keyed-on-medium" :check "goal_served" :cites ["src/a.clj:1"]
                           :claim "c" :evidence []}]})
             4 any-era nil nil)]
    (is (= ["keyed-on-medium#2"] (:asks-about ask)) "the clause key is kept for the amender to be held to")
    (is (true? (:for-person (first (:findings ask))))
        "an unmarked finding on the claim a clause key names is the person's, as with its bare id")))

(deftest a-question-for-a-person-is-no-ruling-on-a-claim
  ;; A for-person question whose cite named a confirmed claim was paired to it, counted as the
  ;; claim refuted after its settlement, and re-asked the judge as a self-contradiction.
  (is (= "" (str (:claim-id (#'record/cite-paired ["settled-rule-unchanged"]
                                                  {:for-person true :claim "q"
                                                   :cites ["The design leaves the settled rule unchanged"]}))))))

(deftest the-amender-is-told-a-line-out-of-reach-stops-nothing
  ;; detail-never-interrupts: an out-of-reach line joins the run's chain and the run goes on.
  (let [p (record/design-amend-prompt {:design design :recommend :amend :reason "r" :out-path "/o"
                                       :raised [{:check :goal-served :status :broken}]})]
    (is (not (str/includes? p "nido stops and asks")))
    (is (str/includes? p "Naming a line out of reach stops nothing"))))

(deftest the-amender-may-apply-a-persons-answer-to-a-claim-they-wrote
  ;; review-analysis-01551dce: the judge ruled a narrowing of a person-written claim ordered by
  ;; their own answer three rounds running, and the amender filed it :out-of-reach each time —
  ;; its prompt offered the :applies-answer declaration only on a claim a grant holds, though the
  ;; guard accepts it on a claim a person wrote (`answer-applied`).
  (let [prompt  #(record/design-amend-prompt {:design design :recommend :amend :reason "r" :out-path "/o"
                                             :raised [{:check :stratified :status :broken}] :held %})
        written (prompt {:authored ["never-kills-to-make-room"]})
        granted (prompt {:granted ["sent-upright"]})
        neither (prompt {})]
    (is (str/includes? written ":as :applies-answer :answer <entry>")
        "a person-written claim may be narrowed when a declared answer of theirs orders it")
    (is (not (str/includes? written ":as :keeps-meaning"))
        "a rewording is declared only on a clause a grant holds")
    (is (str/includes? granted ":as :keeps-meaning"))
    (is (str/includes? granted ":as :applies-answer :answer <entry>"))
    (is (not (str/includes? neither "ONLY DECLARED")) "nothing held, nothing to declare")))

(deftest the-amender-is-told-only-narrowing-a-claim-a-person-wrote-is-theirs
  ;; review-analysis-afc91c03 (design-loop-cd686ff1): the guard refuses only narrowing or dropping
  ;; a claim a person wrote, yet the amender put a strengthening of one under :out-of-reach, read
  ;; from a prompt that said such a clause "may change only declared".
  (let [prompt  #(record/design-amend-prompt {:design design :recommend :amend :reason "r" :out-path "/o"
                                             :raised [{:check :stratified :status :broken}] :held %})
        written (prompt {:authored ["never-kills-to-make-room"]})
        both    (prompt {:authored ["never-kills-to-make-room"] :granted ["sent-upright"]})]
    (is (str/includes? written "reword, or to state more strongly, is yours to repair like any other claim"))
    (is (str/includes? written "A CLAUSE A PERSON WROTE MAY NARROW ONLY DECLARED"))
    (is (not (str/includes? written "MAY CHANGE ONLY DECLARED"))
        "a claim a person wrote is not held at its text")
    (is (str/includes? both "A CLAUSE A GRANT HOLDS MAY CHANGE, AND ONE A PERSON WROTE NARROW, ONLY"))
    (is (not (str/includes? (prompt {:granted ["sent-upright"]}) "state more strongly"))
        "with no claim a person wrote there is nothing to say of one")))

(deftest the-amender-is-shown-every-claim-the-guard-holds-for-a-question
  ;; review-analysis-1458317f (design-loop-3c7dccca): the guard held claims an earlier round's ask
  ;; still holds on the ledger, while the prompt rendered the hold only from the round's own :asks —
  ;; the amender was held to a scope it was never shown.
  (let [ctx    {:config {:ledger ["p" "ws"]}
                :record {:format :design-decision :recommend :amend :reason "r"}
                :findings [{:claim-ids ["mended"] :claim "a derivable defect"}]}
        holds  (with-redefs [record/ledger-asked (fn [& _] ["asked-earlier" "mended"])
                             record/answered     (fn [& _] {:authored #{"never-kills-to-make-room"}})]
                 (#'record/amend-holds ctx design))
        p      (#'record/design-amend-message ctx holds design :amend nil "/o" false "check")]
    (is (= {:held ["asked-earlier"] :repaired ["mended"] :clauses {}} (:scope holds))
        "the scope the guard file and the append hold the amender to includes the ledger's asks")
    (is (str/includes? p "WHAT THE JUDGE LEFT FOR A PERSON"))
    (is (str/includes? p "a question an earlier round asked, still open on the ledger"))
    (is (str/includes? p "It is about [asked-earlier]. Leave each of them"))
    (is (str/includes? p "A numbered line hands you [mended] as well"))
    (is (str/includes? p ":standing-ask [{:id") "the slot to say the question stands is offered")
    (is (str/includes? p "narrows or drops [never-kills-to-make-room], which a person wrote")
        "the authored holds come from the same value")))

(deftest an-asked-refusal-names-the-standing-ask-route-for-a-repaired-claim
  ;; review-analysis-1458317f: a claim a numbered line hands the amender and the question is about
  ;; whole is kept changed beside a :standing-ask (`asked-moves`), yet the refusal offered only
  ;; putting it back, turning a derivable repair into a question for the person.
  (let [said (#'record/asked-refusal [{:id "mended"}] {:held [] :repaired ["mended"]})]
    (is (str/includes? said "[mended]"))
    (is (str/includes? said "only with a :standing-ask on the claim saying how it bears on the question"))))

(deftest the-judge-is-told-when-nobody-will-read-its-ask
  ;; A design clears on a proceed whatever it declares, and a proceed's asks reaches no report,
  ;; gate or view. Said before the judge answers, so a question the build must not start without
  ;; is recommended `ask` instead of parked where nobody looks.
  (let [modest     (record/design-prompt {:design design})
        challenges (record/design-prompt {:design (assoc design :standing {:relation :challenges :note "n"})})]
    (is (str/includes? modest "WHO READS asks: NOBODY, on a proceed"))
    (is (str/includes? challenges "WHO READS asks: NOBODY, on a proceed")
        "a challenge to the stance stops nobody on a proceed either")
    (is (str/includes? modest "  ask      — a question for a person"))
    (is (str/includes? modest "HOW TO WRITE asks")
        "the judge is briefed with the asking guidance every author gets, for the ask a person reads")
    (is (str/includes? modest "# Asking the person a question"))
    (is (str/includes? modest "When a design round asks the person"))))

(deftest the-judge-is-shown-what-is-already-decided
  ;; Shown neither the record's :open nor its grant, the judge re-posed a product decision the
  ;; record stated as made, and asked the worth-executing question a person had already granted.
  (let [p (record/design-prompt
           {:design  (assoc design :open ["The name-order flip is confirmed as a product decision."])
            :answers {:grant {:seq 16 :self? false :note "approved in session"
                              :delta {:added ["drafts-not-scored"] :changed ["pipeline-boundary"]
                                      :dropped []}}
                      :asked {:seq 18 :of 16 :asks "is the compression worth it now?"}}})]
    (is (str/includes? p "- The name-order flip is confirmed as a product decision."))
    (is (str/includes? p "asks does not pose it again"))
    (is (str/includes? p "A person approved entry 16, which this design replaces"))
    (is (str/includes? p "added: drafts-not-scored"))
    (is (str/includes? p "changed: pipeline-boundary"))
    (is (str/includes? p "The grant is not evidence for any structural check")
        "the grant narrows the ask and nothing else; every check is still derived whole")
    (is (str/includes? p "ASKED BEFORE, AND NOT ANSWERED SINCE — at entry 18, of entry 16:\n  is the compression worth it now?"))))

(deftest a-record-saying-a-person-asked-for-a-claim-is-not-a-grant
  ;; A judge held goal-served over two added claims on the design's own word that a person had
  ;; asked for them. The judge is told that word is the author's, and shown what a person did
  ;; write after the grant to check the claims against.
  (let [grant   {:seq 24 :self? false :delta {:added ["figure-box"] :changed [] :dropped []}}
        p       (fn [g] (record/design-prompt {:design design :answers {:grant g}}))
        nothing (p grant)
        written (p (assoc grant :since [{:seq 40 :kind :blocker :why "add the figure box too"}]))]
    (is (str/includes? nothing "A record's own word that a person asked for a claim is not a grant"))
    (is (str/includes? nothing "wrote none after entry 24")
        "with nothing a person wrote since, the judge is told there is nothing")
    (is (str/includes? written "entry 40 (blocker): add the figure box too"))
    ;; Watched (ws-20261018-761fa7): a judge asked about a cap the person had kept in their reply at
    ;; entry 134, and weighed only the grant at 125.
    (is (str/includes? written "quotes what the person wrote\nthere and says why it does not cover the question (SHOWN WORDS).\n"))
    (is (not (str/includes? (p (assoc grant :delta {:added [] :changed [] :dropped ["x"]}))
                            "is not a grant"))
        "a drop adds no claim a person could be said to have asked for")))

(deftest a-proceed-stops-nobody-whatever-the-design-declares
  ;; A proceed clears the design and the build starts, so a question still open is an ask
  ;; whether the design challenges the stance, revisits the baseline, or declares neither.
  (let [asked {:asked {:seq 18 :asks "is the compression worth it now?"}}]
    (doseq [d [design
               (assoc design :standing {:relation :challenges :note "n"})
               (assoc design :baseline {:seq 5 :relation :revisit :breaks ["a"]})]
            :let [p (record/design-prompt {:design d :answers asked})]]
      (is (str/includes? p "WHO READS asks: NOBODY, on a proceed"))
      (is (str/includes? p "if this question\nis still open, recommend ask")
          "an asked question a proceed would wave through is recommend ask")
      (is (not (str/includes? p "If you find nothing, recommend proceed"))))))

(deftest what-is-answered-is-read-off-the-ledger
  (let [claims  (fn [& cs] {:claims (mapv (fn [[id st]] {:id id :statement st :about ["m"]}) cs)})
        granted (assoc design :seq 16 :model (claims ["a" "one"] ["b" "two"]))
        current (assoc design :seq 20 :supersedes {:seq 16 :why "w"}
                       :model (claims ["a" "one"] ["b" "TWO"] ["c" "three"]))
        ledger  (fn [approvals decisions]
                  (with-redefs [ws/amended-seqs (constantly #{20})
                                ws/entry-at-seq (fn [_ _ n] ({16 granted 20 current} n))
                                ws/entries-of (fn [_ _ k] (case k
                                                            :design-approved approvals
                                                            :design-decision decisions
                                                            []))]
                    (record/answered :nido "ws-1" current)))]
    (testing "the nearest grant up the supersedes chain, with the claims changed since it"
      (let [a (ledger [{:seq 17 :design {:seq 16} :at-seq 16 :note "ok"}] [])]
        (is (= {:seq 16 :self? false :note "ok"
                :delta {:added ["c"] :changed ["b"] :dropped []
                        :clauses {"b" {:granted ["two"] :now ["TWO"] :whole "two"}}}}
               (:grant a)))))
    (testing "a question put to a person stays open until a grant is written after it"
      (is (= {:seq 18 :of 16 :asks "worth it?" :moved? true}
             (:asked (ledger [] [{:seq 18 :design-seq 16 :asks "worth it?"}]))))
      (is (nil? (:asked (ledger [{:seq 19 :design {:seq 16} :at-seq 18}]
                                [{:seq 18 :asks "worth it?"}])))))
    (testing "what a person wrote after the grant is listed on it"
      (let [a (with-redefs [ws/amended-seqs (constantly #{})
                            ws/entry-at-seq (fn [_ _ n] ({16 granted 20 current} n))
                            ws/entries-of (fn [_ _ k] (case k
                                                        :design-approved [{:seq 17 :design {:seq 16} :at-seq 16}]
                                                        []))]
                (record/answered :nido "ws-1" current))]
        (is (= [{:seq 20 :kind :design :why "w"}] (get-in a [:grant :since])))))
    (is (= {:authored #{"a"}} (dissoc (ledger [] []) :words :design-entries))
        "nothing granted and nothing asked; only the claim still as the person wrote it at 16 is theirs")
    (is (contains? (#'record/person-entries (ledger [] [])) 16)
        "the original design a person wrote, superseding nothing, is their entry a settlement may name")))

;; ── An answer a person wrote into the record ──────────────────────────────

(defn- answered-over
  "`record/answered` of the entry at `judged` on a ledger holding `entries` by :seq, `amended` the
   seqs the loop's amender wrote."
  [entries judged & {:keys [amended] :or {amended #{}}}]
  (let [of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
    (with-redefs [ws/amended-seqs (constantly amended)
                  ws/entry-at-seq (fn [_ _ n] (get entries n))
                  ws/entries-of   (fn [_ _ k] (of-kind k))]
      (record/answered :nido "ws-1" (get entries judged)))))

(def ^:private asked-ledger
  {24 (assoc design :seq 24)
   26 {:format :design-decision :seq 26 :design-seq 24 :recommend :ask
       :asks "Does the source gate cover only slices this workstream adds?"}
   27 (assoc design :seq 27 :supersedes {:seq 24 :why "the person narrowed the source gate to slices this workstream adds"})})

(deftest a-persons-note-is-read-as-their-reply
  ;; answered-never-reposed: a person's note is read as their words like any other reply.
  (with-redefs [record/person-notes (fn [_ _] [{:seq 28 :text "Pick the narrow gate."}
                                                {:seq 20 :text "a note before any question"}])]
    (let [a (answered-over asked-ledger 24)]
      (is (= [{:seq 28 :kind :note :why "Pick the narrow gate."}] (:answered-since a))
          "a note written after the chain's first question is the reply to it")
      (is (contains? (#'record/person-entries a) 28) "so a judge may settle a question by naming it")
      (is (str/includes? (record/design-prompt {:design (get asked-ledger 24) :answers a})
                         "entry 28 (note): Pick the narrow gate."))
      (testing "a note written before any question is still the person's word on it"
        (is (contains? (#'record/person-entries a) 20)
            "a question it answers is settled by naming it, whenever it was written")
        (is (some #(= 20 (:seq %)) (#'record/person-words a)) "the reconciling read is shown it")
        (is (str/includes? (record/design-prompt {:design (get asked-ledger 24) :answers a})
                           "entry 20 (note): a note before any question")
            "and so is the judge")))
    (testing "with no decision on the chain yet, every note is still the person's word"
      (with-redefs [record/person-notes (fn [_ _] [{:seq 20 :text "a note before any question"}])]
        (is (contains? (#'record/person-entries (answered-over (select-keys asked-ledger [24]) 24)) 20))))))

(deftest every-design-a-person-wrote-on-the-chain-is-their-word
  ;; answered-never-reposed: a design they wrote answers a question whenever it was written, so an
  ;; older one stays among the entries a settlement may name after a newer reply.
  (let [ledger {10 (assoc design :seq 10)
                12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask :asks "Narrow it?"}
                14 (assoc design :seq 14 :supersedes {:seq 10 :why "narrowed to the slices we add"})
                16 {:format :design-decision :seq 16 :design-seq 14 :recommend :ask :asks "Phase it?"}
                18 (assoc design :seq 18 :supersedes {:seq 14 :why "one phase"})}
        a      (answered-over ledger 18)]
    (is (contains? (#'record/person-entries a) 14))
    (is (some #(= 14 (:seq %)) (#'record/person-words a)))))

(deftest the-goal-is-among-the-words-a-question-is-reconciled-against
  ;; A question whether the design or the goal gives way, reconciled without the goal, was settled
  ;; by the very design it conflicts with (design-loop-c673d831, reconcile round 1 q2): the goal is
  ;; the person's word whether or not they rewrote it, and no design settles such a question.
  (let [ledger {2  {:format :intent :seq 2 :goal "Account for every process per Session."
                    :done-when ["a Session's services are one accounted unit"]}
                4  (assoc design :seq 4 :intent {:seq 2})
                6  {:format :design-decision :seq 6 :design-seq 4 :recommend :ask :asks "Reverse it?"}
                8  (assoc design :seq 8 :intent {:seq 2} :supersedes {:seq 4 :why "kept service Jobs"})}
        a      (answered-over ledger 8)
        intent (some #(when (= 2 (:seq %)) %) (#'record/person-words a))
        prompt (#'record/reconcile-prompt [{:id "q1" :text "Should the goal yield, or the design?"}] a 8)]
    (is (contains? (#'record/person-entries a) 2) "a settlement may name the goal")
    (is (= :intent (:kind intent)))
    (is (str/includes? (:text intent) "Account for every process per Session.\nDone when:\n- a Session's"))
    (is (str/includes? prompt "entry 2 (intent): Account for every process per Session.")
        "the reconciling read is shown the goal")
    (is (str/includes? prompt "is never settled or ordered by a design entry")
        "and told a design is one side of a goal-or-design question, never its answer")
    (is (not (str/includes? (record/design-prompt {:design (get ledger 8) :answers a})
                            "entry 2 (intent)"))
        "the judge, shown the goal above, is not shown it again among the person's other words")
    (testing "a rewritten goal reaches the judge by what its rewrite said"
      (let [a (answered-over (assoc-in ledger [2 :supersedes] {:seq 1 :why "per Session, not per Job"}) 8)]
        (is (str/includes? (:text (some #(when (= 2 (:seq %)) %) (#'record/person-words a)))
                           "per Session, not per Job\nAccount for every process"))
        (is (str/includes? (record/design-prompt {:design (get ledger 8) :answers a})
                           "entry 2 (intent): per Session, not per Job\n"))))))

(deftest a-design-a-person-wrote-is-shown-by-the-clauses-it-decided
  ;; answered-never-reposed: a design they wrote is among the entries that settle a question, so
  ;; the clauses it added or changed reach the reconciling read and the judge with its entry, not
  ;; only its :why.
  (let [claims (fn [& ss] {:elements [] :claims (mapv (fn [[id st]] {:id id :about [] :statement st}) ss)})
        ledger {10 (assoc design :seq 10 :model (claims ["gate" "The gate covers every slice."]
                                                        ["keep" "Nothing else moves."]))
                12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask :asks "Narrow it?"}
                14 (assoc design :seq 14 :supersedes {:seq 10 :why "narrowed"}
                          :model (claims ["gate" "The gate covers only the slices this workstream adds."]
                                         ["keep" "Nothing else moves."]))}
        a      (answered-over ledger 14 :amended #{10})
        text   (some #(when (= 14 (:seq %)) (:text %)) (#'record/person-words a))]
    (is (str/includes? text "gate: The gate covers only the slices this workstream adds."))
    (is (not (str/includes? text "Nothing else moves.")) "a clause it only carried is not its word")
    (is (str/includes? (#'record/reconcile-prompt [{:id "q1" :text "Narrow it?"}] a 14)
                       "entry 14 (design): narrowed\n    gate: The gate covers only"))
    (is (str/includes? (record/design-prompt {:design (get ledger 14) :answers a})
                       "entry 14 (design): narrowed\ngate: The gate covers only")
        "and the judge, though it is also shown above by its :why alone")))

(deftest a-settlement-naming-no-change-stays-in-the-chain-until-reconciled
  ;; one-reconciled-ask: a judge's settlement naming no design entry that carries its answer is the
  ;; chain's until a reconciling read accounts for it — a round that goes on to amend does not drop it.
  (with-redefs [record/person-notes (fn [_ _] [{:seq 13 :text "Narrow it to the added slices."}])]
    (let [ledger {10 (assoc design :seq 10)
                  12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask :asks "Narrow it?"
                      :questions [{:id "q1" :text "Narrow it?"}]}
                  14 {:format :design-decision :seq 14 :design-seq 10 :recommend :amend
                      :settled-questions [{:id "q1" :source :judge :settled-by 13 :by "narrow it"}]}}
          a      (answered-over ledger 10)
          next-d (#'record/questions-carried {:recommend :amend} (:asked a) a)]
      (is (= [{:id "q1" :settled-by 13 :by "narrow it" :text "Narrow it?"}] (:pending-settlements a))
          "the next judge's decision is handed what the round before it settled unapplied")
      (is (= [{:id "q1" :source :judge :settled-by 13 :by "narrow it"}] (:settled-questions next-d))
          "and carries it on")
      (is (= [{:id "q1" :claim nil :text "Narrow it?"}] (#'record/chain-questions next-d a))
          "so the stop's reconciling read is given it")
      (testing "a reconciled set accounts for it, and it is carried no further"
        (let [rec (#'record/reconciled-record next-d {:ordered [{:id "q1" :answer 13}]}
                                              (#'record/chain-questions next-d a))
              a2  (answered-over (assoc ledger 16 (assoc rec :format :design-decision :seq 16 :design-seq 10)) 10)]
          (is (nil? (:pending-settlements a2))))))))

(deftest an-applied-in-naming-no-design-entry-is-read-as-none
  ;; answered-never-reposed: :applied-in is the design entry carrying the applied answer. One naming
  ;; any other entry takes no question out of the chain.
  (with-redefs [record/person-notes (fn [_ _] [{:seq 13 :text "Narrow it to the added slices."}])]
    (let [ledger {10 (assoc design :seq 10)
                  12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask :asks "Narrow it?"
                      :questions [{:id "q1" :text "Narrow it?"}]}
                  14 {:format :design-decision :seq 14 :design-seq 10 :recommend :amend
                      :settled-questions [{:id "q1" :source :judge :settled-by 13 :applied-in 13}]}}
          a      (answered-over ledger 10)]
      (is (= ["q1"] (mapv :id (:pending-settlements a))) "a note is no design entry carrying the change")
      (is (= [{:id "q1" :source :judge :settled-by 13 :by "b"}]
             (:settled-questions (#'record/questions-carried
                                  {:recommend :amend :settled-questions [{:id "q1" :answer 13 :by "b" :applied-in 99}]}
                                  {:seq 12 :questions [{:id "q1" :text "Narrow it?"}]} a)))
          "the judge's settlement keeps no :applied-in outside the chain's designs")
      (is (= [{:id "q1" :settled-by 13}]
             (:settled (#'record/parse-reconciled
                        "{\"settled\":[{\"id\":\"q1\",\"settled_by\":13,\"applied_in\":7}],\"ordered\":[],\"kept\":[]}"
                        [{:id "q1" :claim nil :text "Narrow it?"}] #{13} 10 a)))
          "nor does the reconciling read's"))))

(deftest a-reply-written-as-a-superseding-design-answers-the-ask
  ;; Seven analyses watched the judge be told "ASKED BEFORE, AND NO GRANT WRITTEN SINCE" over a
  ;; question the person had answered by rewriting the record, and re-ask it word for word.
  (let [a (answered-over asked-ledger 27)
        p (record/design-prompt {:design (get asked-ledger 27) :answers a})]
    (is (nil? (:asked a)) "a question answered in the record is no longer open")
    (is (= [{:seq 27 :kind :design :why "the person narrowed the source gate to slices this workstream adds"}]
           (:answered-since a))
        "a reply citing no ask is shown on its own words, never under the ask before it")
    (is (str/includes? p "ANSWERED SINCE"))
    (is (str/includes? p "entry 27 (design): the person narrowed the source gate")
        "the judge reads the answer itself, not only that one exists")
    (is (str/includes? p "amend, not ask")
        "a record left inconsistent with the answer is the amender's to repair, not the person's to re-answer")
    (is (not (str/includes? p "ASKED BEFORE")))))

(deftest a-reply-is-paired-with-the-ask-it-cites
  ;; Watched (ws-20261017-cd4fca): entry 84 answered a finding of 82, and was shown as the answer to
  ;; the unrelated question of entry 67, the newest ask before it.
  (let [ledger {60 (assoc design :seq 60)
                67 {:format :design-decision :seq 67 :design-seq 60 :recommend :ask :asks "Reuse summaries?"}
                70 {:format :design-decision :seq 70 :design-seq 60 :recommend :ask :asks "Hide short leaves?"}
                72 {:format :design-decision :seq 72 :design-seq 60 :recommend :ask :asks "Hide them still?"
                    :reasks 70}
                84 (assoc design :seq 84 :supersedes {:seq 60 :why "i agree, hide them" :answers [{:seq 70}]})}
        a      (answered-over ledger 84)
        p      (record/design-prompt {:design (get ledger 84) :answers a})]
    (is (= [{:seq 70 :asks "Hide short leaves?"}] (:to (peek (:answered-since a)))))
    (is (nil? (:asked a)) "naming any entry of a chain answers the question the chain asks")
    (is (str/includes? p "  asked at entry 70: Hide short leaves?\n  entry 84 (design): i agree, hide them"))
    (is (= 72 (get-in (answered-over (assoc-in ledger [84 :supersedes :answers] [{:seq 67}]) 84)
                      [:asked :seq]))
        "an answer to another ask leaves this one open")
    (is (nil? (:to (peek (:answered-since
                          (answered-over (assoc-in ledger [84 :supersedes :answers] [{:seq 60}]) 84)))))
        "an entry that asked nothing pairs the reply with no question")))

(deftest a-record-written-for-a-repair-leaves-the-question-open
  ;; Watched (ws-20261018-5d4084): two designs a session wrote to repair other claims, both saying
  ;; "q1 is the person's", each closed the ask, and the next one opened a chain of its own.
  (let [model  (fn [roster key] {:claims [{:id "roster" :statement roster :about ["m"]}
                                          {:id "key" :statement key :about ["m"]}]})
        ledger {158 (assoc design :seq 158 :model (model "the 80 newest" "k"))
                159 {:format :design-decision :seq 159 :design-seq 158 :recommend :ask :asks "Cap at 80?"
                     :asks-about ["roster#1"] :questions [{:id "q1" :text "Cap at 80?"}]}
                161 (assoc design :seq 161 :model (model "the 80 newest" "K")
                           :supersedes {:seq 158 :why "restates key; q1 is the person's"})}]
    (is (= 159 (get-in (answered-over ledger 161) [:asked :seq])))
    (is (nil? (:moved? (:asked (answered-over ledger 161))))
        "a later record saying the same there has moved nothing the question is about")
    (testing "an ask written before its questions carried ids is read whole by the reply"
      (let [legacy (update ledger 159 dissoc :questions)]
        (is (nil? (:asked (answered-over (assoc-in legacy [161 :model] (model "every entity" "k")) 161)))
            "a design that changes what was asked about answers it")
        (is (nil? (:asked (answered-over (assoc-in legacy [161 :supersedes :answers] [{:seq 159}]) 161)))
            "so does one that says it does, whatever it changed")))
    (testing "an ask whose questions carry ids loses one only to a settlement naming the answer"
      ;; answered-never-reposed: the reply is shown to the judge, which settles q1 naming entry 161.
      (let [a (answered-over (assoc-in ledger [161 :supersedes :answers] [{:seq 159}]) 161)]
        (is (= [{:id "q1" :text "Cap at 80?"}] (get-in a [:asked :questions])))
        (is (= 161 (:seq (peek (:answered-since a)))))))))

(deftest a-note-answering-one-question-leaves-the-rest-standing
  ;; one-reconciled-ask: a note answers what its words say, never the whole ask by arriving — q2 stays
  ;; in the chain until a settlement names the entry that answers it.
  (with-redefs [record/person-notes (fn [_ _] [{:seq 13 :text "Yes, narrow it."}])]
    (let [ledger {10 (assoc design :seq 10)
                  12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask
                      :asks "Narrow it?\n\nPhase it?"
                      :questions [{:id "q1" :text "Narrow it?"} {:id "q2" :text "Phase it?"}]}}
          a      (answered-over ledger 10)]
      (is (= ["q1" "q2"] (mapv :id (get-in a [:asked :questions]))))
      (is (= ["q2"] (mapv :id (:questions (#'record/questions-carried
                                           {:recommend :ask :asks "Phase it?"
                                            :questions [{:id "q2" :text "Phase it?"}]
                                            :settled-questions [{:id "q1" :answer 13 :by "narrow it"}]}
                                           (:asked a) a))))
          "the judge settles q1 by the note and q2 stays"))))

(deftest a-grant-copied-past-a-question-grants-nothing-new
  ;; Watched (ws-20261016-e76725): a design written after an :asked run carried the earlier grant
  ;; word for word, and the next judge read it as the person settling the question asked since.
  (let [ledger {16 (assoc design :seq 16)
                19 (assoc design :seq 19 :supersedes {:seq 16 :why "the spike's scope" :granted "ok, on all"})
                21 {:format :design-decision :seq 21 :design-seq 19 :recommend :ask :asks "which stands?"}
                23 (assoc design :seq 23 :supersedes {:seq 19 :why "dropped open-1" :granted "ok, on all"})}]
    (is (= 19 (get-in (answered-over ledger 23) [:grant :seq]))
        "the copy is the older grant's, given before the question")
    (is (= 23 (get-in (answered-over (assoc-in ledger [23 :supersedes :granted] "ok, canvas/ stands") 23)
                      [:grant :seq]))
        "a note written after the question is the person's answer to it")
    (is (= 23 (get-in (answered-over (dissoc ledger 21) 23) [:grant :seq]))
        "with no question between them, carrying the grant forward keeps it")))

(deftest an-amenders-rewrite-answers-nothing
  ;; An amender handed an asked question settles it by guessing; its rewrite must not close it.
  (is (= "Does the source gate cover only slices this workstream adds?"
         (:asks (:asked (answered-over asked-ledger 27 :amended #{27}))))
      "stamped as the amender's on the index")
  (is (some? (:asked (answered-over (assoc-in asked-ledger [27 :supersedes :why]
                                              "corrected against the code after round 2 of run r")
                                    27)))
      "an amender's record from before the stamp is still known by the :why the loop wrote"))

;; ── A question a run left, still waiting ───────────────────────────────────

(defn- unanswered-over
  "`record/unanswered-ask` on a ledger holding `entries` by :seq, `amended` the seqs the loop's
   amender wrote."
  [entries & {:keys [amended] :or {amended #{}}}]
  (let [of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
    (with-redefs [ws/amended-seqs (constantly amended)
                  ws/entry-at-seq (fn [_ _ n] (get entries n))
                  ws/entries-of   (fn [_ _ k] (of-kind k))
                  ws/latest-entry (fn [_ _ k] (peek (of-kind k)))]
      (record/unanswered-ask [:nido "ws-1"]))))

(def ^:private left-asking
  ;; Run r1 judged 24, appended its amendment 25, then stopped for a person at 26.
  {24 (assoc design :seq 24)
   25 (assoc design :seq 25 :run-id "r1" :supersedes {:seq 24 :why "corrected against the code after round 1 of run r1"})
   26 {:format :design-decision :seq 26 :design-seq 24 :recommend :ask :run-id "r1" :code-identity "t1"
       :asks "may the gate narrow?"}})

(deftest a-question-a-run-left-stands-until-a-person-writes
  ;; Watched across nine runs (ws-20261016-b53fd6, -c79fab, -77b523): each relaunch over an
  ;; amend-stage :asked paid a judge and an amender to re-derive the question already waiting.
  (is (= {:seq 26 :of 24 :run-id "r1" :design-seq 25 :code-identity "t1" :asks "may the gate narrow?"}
         (unanswered-over left-asking :amended #{25}))
      "the asking run's own amendment, appended before it asked, is the record the question is over")
  (is (= 24 (:design-seq (unanswered-over (dissoc left-asking 25))))
      "an ask about the newest design itself stands as well")
  (is (nil? (unanswered-over (assoc left-asking 27 {:format :findings :seq 27 :items ["also check x"]})
                             :amended #{25}))
      "a person's filing after it is something the next run must read")
  (is (nil? (unanswered-over (assoc left-asking 27 {:format :grant :seq 27 :grants [:intent]})
                             :amended #{25}))
      "so is a grant")
  (is (nil? (unanswered-over (assoc left-asking 27 (assoc design :seq 27 :run-id "r2"
                                                          :supersedes {:seq 25 :why "corrected against the code after round 1 of run r2"}))
                             :amended #{25 27}))
      "a design another run appended since is not the one the question was left over")
  (is (nil? (unanswered-over (assoc-in left-asking [26 :read-once] ["c"]) :amended #{25}))
      "a first reading's ask was put to no one")
  (is (nil? (unanswered-over (update left-asking 26 dissoc :run-id) :amended #{25}))
      "an ask no run wrote is not a run's to repeat"))

(deftest a-note-the-person-wrote-after-a-numbered-ask-lets-the-judge-read-it
  ;; answered-never-reposed: a note is the person's words like any other reply. A numbered question
  ;; stays open until a settlement names the note, so `answered` still says :asked — and the run
  ;; must reach a judge that can settle it, not stop at entry on the ask it left.
  (let [ledger (assoc-in left-asking [26 :questions] [{:id "q1" :text "may the gate narrow?"}])]
    (is (some? (unanswered-over ledger :amended #{25})) "with nothing written since, the ask stands")
    (with-redefs [record/person-notes (fn [_ _] [{:seq 27 :text "yes, narrow it to the slices we add"}])]
      (is (nil? (unanswered-over ledger :amended #{25}))
          "a note after it is something the next run must read"))))

(deftest a-reply-written-as-a-superseding-intent-answers-the-ask
  ;; The person's answer went into the goal: intent 96 superseded 77, and the design cites 96.
  (let [ledger {77 {:format :intent :seq 77 :goal "g" :done-when ["d"]}
                90 (assoc design :seq 90 :intent {:seq 77})
                95 {:format :design-decision :seq 95 :design-seq 90 :recommend :ask :asks "shared blobs?"}
                96 {:format :intent :seq 96 :goal "g" :done-when ["views are per content"]
                    :supersedes {:seq 77 :why "States the user's answer on shared content"}}
                97 (assoc design :seq 97 :intent {:seq 96}
                          :supersedes {:seq 90 :why "corrected against the code after round 1 of run r"})}
        a      (answered-over ledger 97 :amended #{97})]
    (is (nil? (:asked a)))
    (is (= [{:seq 96 :kind :intent :why "States the user's answer on shared content"}]
           (:answered-since a)))))

(deftest a-persons-answer-to-a-blocker-answers-the-ask
  ;; The question a round stops on reaches the person as a blocker parked over the decision; their
  ;; answer to it is a reply as a record they rewrote is.
  (let [answer  {:format :blocker-answered :seq 29 :blocker-seq 28
                 :summary "only the slices this workstream adds"}
        ledger  (assoc (dissoc asked-ledger 27)
                       28 {:format :blocker :seq 28}
                       29 answer)
        a       (answered-over ledger 24)
        p       (record/design-prompt {:design (get ledger 24) :answers a})]
    (is (nil? (:asked a)) "a question answered at its blocker is no longer open")
    (is (= [{:seq 29 :kind :blocker :why "only the slices this workstream adds"}]
           (:answered-since a)))
    (testing "shown under the question its blocker put"
      (let [to #(:to (peek (:answered-since (answered-over (assoc ledger 28 %) 24))))]
        (is (= [{:seq 28 :asks "Which slices?"}]
               (to {:format :blocker :seq 28 :summary "s" :needs "Which slices?"})))
        (is (= [{:seq 26 :asks "Does the source gate cover only slices this workstream adds?"}]
               (to {:format :blocker :seq 28 :standing-ask {:run-id "r" :decision-seq 26}}))
            "a run's blocker names the ask it parks")))
    (testing "an answer to a review's parked findings"
      ;; Watched (ws-20261017-c016c3): the answer that dropped scope was shown as answering an
      ;; unrelated ask, and the judge asked for the scope again.
      (let [b (answered-over (assoc ledger 28 {:format :blocker :seq 28 :needs "Is the design wrong?"
                                               :parks ["f1"]}) 24)]
        (is (= 26 (get-in b [:asked :seq])) "answers no design ask")
        (is (= [{:seq 28 :asks "Is the design wrong?"}] (:to (peek (:answered-since b))))
            "and still reaches the judge")
        (is (str/includes? (record/design-prompt {:design (get ledger 24) :answers b})
                           "Scope a blocker answer drops"))))
    (testing "with no ask before it"
      (is (= [29] (map :seq (:answered-since
                             (answered-over (assoc ledger 26 {:format :design-decision :seq 26 :design-seq 24
                                                              :recommend :proceed}) 24))))
          "a person's answer is their word whether or not a round had asked"))
    (testing "given one question at a time"
      (let [b (answered-over (assoc ledger
                                    28 {:format :blocker :seq 28 :summary "s"
                                        :questions [{:id "q1" :question "Which slices?"}
                                                    {:id "q2" :question "When?"}]}
                                    29 (-> answer (dissoc :summary)
                                           (assoc :answers [{:question-id "q1" :summary "the new ones"}
                                                            {:question-id "q2"}])))
                             24)]
        (is (= "Which slices? → the new ones" (:why (peek (:answered-since b)))))))
    (is (str/includes? p "entry 29 (blocker): only the slices this workstream adds")
        "the judge reads the answer in the person's words")
    (testing "an answer that is no person's reply"
      (is (nil? (:answered-since (answered-over (assoc ledger 29 (assoc answer :by :nido)) 24)))
          "nido's own answer to a blocker that no longer stands")
      (is (nil? (:answered-since (answered-over (assoc ledger 29 (assoc answer :act {:seq 30})) 24)))
          "nor an answer nido recorded for an act of the person's")
      (is (= 26 (get-in (answered-over (assoc ledger 29 (assoc answer :summary "  ")) 24) [:asked :seq]))
          "a blank answer says nothing, and the question stays open")
      (is (nil? (:answered-since (answered-over (assoc ledger 29 (assoc answer :blocker-seq 25)) 24)))
          "a blocker parked before any decision on the design was none of its questions"))))

(deftest an-amendment-carries-what-a-person-already-granted
  ;; A grant given in chat had nowhere to live but a :design-approved written after the round
  ;; asked, so every round on a :revisit design re-asked cost and revisit.
  (let [ledger {32 (assoc design :seq 32)
                33 (assoc design :seq 33 :supersedes {:seq 32 :why "keeps :rows on the user's challenge"
                                                      :granted "XL effort is fine; revisit the ingest boundary"})}
        a      (answered-over ledger 33)]
    (is (= {:seq 33 :self? true :note "XL effort is fine; revisit the ingest boundary" :carried? true}
           (:grant a)))
    (is (str/includes? (record/design-prompt {:design (get ledger 33) :answers a})
                       "carrying what they had already granted — \"XL effort is fine"))
    (is (nil? (:grant (answered-over ledger 33 :amended #{33})))
        "an amender may not grant anything, so a :granted it wrote is not read")
    (is (m/validate report/Supersedes (get-in ledger [33 :supersedes]))
        "the ledger takes the carried grant")))

(deftest a-grant-answers-the-scope-question-it-decided
  ;; Told "the grant is not evidence for any check", the judge had to break the rule to answer a
  ;; finding whose whole content was that the person had not chosen this scope.
  (let [p (record/design-prompt {:design design :answers {:grant {:seq 4 :self? true}}})]
    (is (str/includes? p "not evidence for any structural check"))
    (is (str/includes? p "a person has not chosen this scope"))))

(deftest a-finding-is-classified-by-its-repair-not-its-claim
  ;; A judge filed both notes on an asked claim for_person, each carrying a derivable defect it
  ;; said the amender should repair; person-marked kept them the person's, and the run ended asked
  ;; with that repair inside the question.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "Classify a finding by its REPAIR, never by its claim")
        "for_person is a property of what repairs a finding, not of which claim it is about")))

(deftest a-claim-disagreeing-with-its-own-refuted-by-is-the-amenders
  ;; A run ended asked over which of a claim's two readings held — its statement's or its
  ;; :falsified-by's — and the person was handed the record's own inconsistency to settle.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "its statement says one and its own `refuted by` the other, is not\n             the person's")
        "a record disagreeing with itself is repaired by the amender, not decided by a person")
    (is (str/includes? p "Ask the person only what the amended record still leaves\n             open")
        "the person is asked only once the amendment has made the claim say one thing")))

(deftest the-judge-reads-why-a-person-last-rewrote-the-record
  ;; A mid-build amendment said "noticed while building", and the judge, shown none of it, asked
  ;; whether the whole change was worth executing at XL.
  (let [ledger {27 (assoc design :seq 27)
                28 {:format :design-approved :seq 28 :design {:seq 27} :at-seq 27}
                30 (assoc design :seq 30 :supersedes {:seq 27 :why "noticed while building: the cache needs a key"})
                31 (assoc design :seq 31 :supersedes {:seq 30 :why "corrected against the code after round 1 of run r"})}
        a      (answered-over ledger 31 :amended #{31})
        p      (record/design-prompt {:design (get ledger 31) :answers a})]
    (is (= {:seq 30 :why "noticed while building: the cache needs a key" :supersedes 27 :approved? true}
           (:rewritten a))
        "the nearest record a person wrote, past the amender's rewrite of it")
    (is (str/includes? p "noticed while building"))
    (is (str/includes? p "not the worth of the whole change"))))

(deftest what-a-person-asked-for-reaches-the-round
  ;; A user audit filed as :findings widened the scope, and the round read the widening as scope
  ;; creep against the intent.
  (let [ledger {10 {:format :findings :seq 10 :round 1 :items [{:id "old" :summary "s" :severity :tweak}]}
                16 (assoc design :seq 16)
                17 {:format :design-approved :seq 17 :design {:seq 16} :at-seq 16}
                18 {:format :findings :seq 18 :round 2 :note "user audit"
                    :items [{:id "f4" :summary "Supersede with a P2 claim" :severity :blocker}]}
                20 (assoc design :seq 20 :supersedes {:seq 16 :why "corrected against the code after round 1 of run r"})}
        a      (answered-over ledger 20)
        p      (record/design-prompt {:design (get ledger 20) :answers a})]
    (is (= [18] (map :seq (:asked-for a))) "only what was filed after the design they last granted")
    (is (str/includes? p "WHAT A PERSON HAS ASKED FOR SINCE"))
    (is (str/includes? p "- [f4] Supersede with a P2 claim"))))

;; ── What was asked and granted, against the record as it stands ────────────

(deftest an-ask-of-a-superseded-record-is-posed-against-the-current-one
  ;; A proceed copied the previous round's ask word for word, precondition included, over the
  ;; amendment that had met it — and the person answered the same question twice.
  (let [a (answered-over (assoc asked-ledger 27 (assoc design :seq 27 :supersedes {:seq 24 :why "w"}))
                         27 :amended #{27})
        p (record/design-prompt {:design (assoc design :seq 27) :answers a})]
    (is (= {:seq 26 :of 24 :asks "Does the source gate cover only slices this workstream adds?" :moved? true}
           (:asked a))
        "an ask that names no claim is moved by any later record")
    (is (str/includes? p "at entry 26, of entry 24")
        "the ask is labelled with the record it was asked of, so the judge can tell it is not this one")
    (is (str/includes? p "this round judges entry 27, not entry 24"))
    (is (str/includes? p "drop a precondition it already\nmeets and any clause it retracted")
        "an ask over a record that changed under it is re-posed against what is left open, not copied")
    (is (str/includes? p "THE DESIGN — entry 27:")
        "the judged entry is named, so a citation into an older entry reads as one")
    (is (not (str/includes? (record/design-prompt {:design (assoc design :seq 24) :answers a})
                            "The record has changed since"))
        "an ask of the very record being judged still stands as asked")))

(deftest a-proceed-asks-unconditionally-and-corrections-are-findings
  ;; A proceed carried "After the reads are assigned to door calls, do you grant…" over the record
  ;; that had assigned them; a round asked a person to correct a summary the amender then fixed.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "On a proceed it is unconditional"))
    (is (str/includes? p "A correction the record needs is a\nfinding for the amender, never asks"))))

(deftest a-repair-decisions-asks-poses-the-grant-apart-from-the-repair
  ;; Ten decisions re-asked the same scope grant, each behind a new "after correcting…" prefix, so the
  ;; person waited on a record that kept changing for a grant that never did.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "On amend, recut or resurvey, too, asks carries no \"after the corrections…\""))
    (is (str/includes? p "so it stands whatever the repair\nwrites — a person can grant that now"))))

(deftest a-changed-claim-is-shown-clause-by-clause-against-its-grant
  ;; Shown only "changed: <id>", the judge asked a person to re-grant a clause that read the same
  ;; in the granted record, and called a consequential rewording a "revised" commitment.
  (let [claims  (fn [st] {:claims [{:id "doors" :statement st :about ["m"]}]})
        ledger  {37 (assoc design :seq 37 :model (claims "Every read goes through a door. LTI context is in scope."))
                 41 {:format :design-approved :seq 41 :design {:seq 37} :note "supersede to exclude LTI context"}
                 42 (assoc design :seq 42 :supersedes {:seq 37 :why "excludes LTI context, as ordered"}
                           :model (claims "Every read goes through a door. LTI context is excluded."))}
        a       (answered-over ledger 42)
        p       (record/design-prompt {:design (get ledger 42) :answers a})]
    (is (= {"doors" {:granted ["LTI context is in scope."] :now ["LTI context is excluded."]
                     :whole "Every read goes through a door. LTI context is in scope."}}
           (get-in a [:grant :delta :clauses])))
    (is (str/includes? p "granted: LTI context is in scope.\n      now:     LTI context is excluded."))
    (is (not (str/includes? p "granted: Every read goes through a door."))
        "a clause the grant already covered is not put back in front of the judge as new")
    (is (str/includes? p "as granted, whole — Every read goes through a door. LTI context is in scope.")
        "the unchanged clause that bounds the claim's scope is in front of the judge weighing a repair to it")
    (is (not (str/includes? p "is the one your note ordered"))
        "no sentence crediting the person with the change is handed to the judge to repeat")
    (is (str/includes? p "only by quoting the words of the\nnote that order it")
        "a change the note ordered is said to be that only on the note's own words")))

(deftest every-grant-up-the-chain-reaches-the-judge
  ;; A newer, narrower grant hid the older one that settled the scope, and four rounds re-asked the
  ;; question the older grant had answered.
  (let [ledger {70 (assoc design :seq 70)
                72 {:format :design-approved :seq 72 :design {:seq 70} :note "per-enrolment stats are Engagement"}
                95 (assoc design :seq 95 :supersedes {:seq 70 :why "w"})
                97 {:format :design-approved :seq 97 :design {:seq 95} :note "phase 2 only"}
                99 (assoc design :seq 99 :supersedes {:seq 95 :why "w"})}
        a      (answered-over ledger 99 :amended #{99})
        p      (record/design-prompt {:design (get ledger 99) :answers a})]
    (is (= 95 (get-in a [:grant :seq])))
    (is (= [{:seq 70 :note "per-enrolment stats are Engagement"}] (get-in a [:grant :earlier])))
    (is (str/includes? p "entry 70 — \"per-enrolment stats are Engagement\"")
        "the scope an older grant decided is still decided under a newer one that does not mention it")))

;; ── What a grant answered, and against which premise ───────────────────────

(deftest a-grant-carries-the-questions-it-answered
  ;; A grant given with no note left the next run's judge only "approved", and it re-posed the
  ;; re-analysis cost the person had been asked about and had granted.
  (let [ledger {30 (assoc design :seq 30)
                31 {:format :design-decision :seq 31 :design-seq 30 :recommend :proceed
                    :asks "Do you accept a paid re-analysis of each old document?"}
                32 {:format :design-decision :seq 32 :design-seq 30 :recommend :proceed
                    :asks "Do you accept a paid re-analysis of each old document?"}
                33 {:format :design-approved :seq 33 :design {:seq 30} :at-seq 32}
                35 {:format :design-decision :seq 35 :design-seq 30 :recommend :proceed :asks "later"}
                36 (assoc design :seq 36 :supersedes {:seq 30 :why "corrected against the code after round 1 of run r"})}
        a      (answered-over ledger 36 :amended #{36})
        p      (record/design-prompt {:design (get ledger 36) :answers a})]
    (is (= [{:seq 31 :asks "Do you accept a paid re-analysis of each old document?"}]
           (get-in a [:grant :answered]))
        "one entry per question asked before the approval, and nothing asked after it")
    (is (str/includes? p "The grant answered what was asked before it:\n  entry 31: Do you accept a paid re-analysis"))))

(deftest a-grants-delta-names-moved-fields-and-relation
  ;; A supersession changing only :shape and the baseline relation was described to the judge as
  ;; "none of those claims has changed", and the move from :extends to :revisit was never posed.
  (let [granted (assoc design :seq 52 :shape "one path" :baseline {:seq 49 :relation :extends :at "x"})
        current (assoc design :seq 54 :shape "fast model first, frontier retry"
                       :baseline {:seq 49 :relation :revisit :breaks ["pages-are-the-unit"]}
                       :supersedes {:seq 52 :why "corrected against the code after round 1 of run r"})
        ledger  {52 granted
                 53 {:format :design-approved :seq 53 :design {:seq 52} :at-seq 52}
                 54 current}
        a       (answered-over ledger 54 :amended #{54})
        p       (record/design-prompt {:design current :answers a})]
    (is (= [:shape] (get-in a [:grant :delta :fields])))
    (is (= {:granted {:relation :extends :at "x"} :now {:relation :revisit :breaks ["pages-are-the-unit"]}}
           (get-in a [:grant :delta :relation])))
    (is (str/includes? p "fields changed: shape"))
    (is (str/includes? p "relation to the baseline, now:     revisit, breaking pages-are-the-unit"))
    (is (not (str/includes? p "what changed since it: none")))))

(deftest a-grant-does-not-carry-across-a-changed-premise
  ;; A revisit granted for a change against intent 1 and baseline 8 was read as granting the next
  ;; change, against intent 42 and baseline 49, which breaks two properties no grant ever named.
  (let [ledger {30 (assoc design :seq 30 :intent {:seq 1} :baseline {:seq 8 :relation :revisit :breaks ["a"]})
                31 {:format :design-approved :seq 31 :design {:seq 30} :at-seq 30 :note "revisit granted"}
                52 (assoc design :seq 52 :intent {:seq 42} :baseline {:seq 49 :relation :revisit :breaks ["a" "b"]}
                          :supersedes {:seq 30 :why "corrected against the code after round 1 of run r"})}]
    (is (nil? (:grant (answered-over ledger 52 :amended #{52})))
        "a grant decided one change against one premise")
    (is (nil? (:grant (answered-over (assoc-in ledger [52 :intent :seq] 1) 52 :amended #{52})))
        "a changed baseline alone ends the chain")
    (is (= 30 (get-in (answered-over (-> ledger (assoc-in [52 :intent :seq] 1) (assoc-in [52 :baseline :seq] 8))
                                     52 :amended #{52})
                      [:grant :seq]))
        "on the same intent and baseline the grant still reaches the amendment")))

(deftest a-reply-stays-an-answer-under-a-later-decision
  ;; Decision 107's asks read "No further decision remains…", which made it the newest ask and
  ;; emptied ANSWERED SINCE, and three rounds re-asked what the person's rewrite at 106 had chosen.
  (let [ledger (assoc asked-ledger
                      28 {:format :design-decision :seq 28 :design-seq 27 :recommend :proceed
                          :asks "No further decision remains."})
        a      (answered-over ledger 27)]
    (is (= [27] (map :seq (:answered-since a))))
    (is (str/includes? (record/design-prompt {:design (get ledger 27) :answers a})
                       "quotes the words of the answer it\ncontradicts (SHOWN WORDS)"))))

(deftest a-runs-own-first-reading-is-no-standing-ask
  ;; Round 2 was told "ASKED BEFORE, AND NO GRANT WRITTEN SINCE — at entry 34" of the ask its own
  ;; round 1 had appended on a first reading, and cited it as an unanswered question.
  (let [ledger {33 (assoc design :seq 33)
                34 {:format :design-decision :seq 34 :design-seq 33 :recommend :ask :run-id "r1"
                    :read-once ["bars-as-on-main"] :asks "Which ticket?"
                    :findings [{:claim-id "bars-as-on-main" :for-person true}]}}
        over   (fn [ledger run-id]
                 (with-redefs [ws/amended-seqs (constantly #{})
                               ws/entry-at-seq (fn [_ _ n] (get ledger n))
                               ws/entries-of   (fn [_ _ k] (filterv #(= k (:format %)) (vals ledger)))
                               record/lineage-of (fn [& _] [(get ledger 34)])]
                   (record/answered :nido "ws-1" (get ledger 33) run-id)))
        of     (partial over ledger)]
    (is (nil? (:asked (of "r1"))) "the reading under test is not a question put to anyone")
    (is (nil? (:asked-of (of "r1"))))
    (is (= 34 (get-in (of "r2") [:asked :seq])) "another run's ask still stands")
    (is (= [{:id "q1" :text "Which ticket?"}]
           (get-in (over (update ledger 34 assoc :questions [{:id "q1" :text "Which ticket?"}]) "r2")
                   [:asked :questions]))
        "the standing ask's open questions reach the next reading")))

(deftest a-reask-is-known-by-its-questions-id
  ;; Watched: one retention question asked in three rounds of one run, in new words and under other
  ;; claims each time (one round under none), read as three; and entry 102 (ws-20261017-027588)
  ;; asked entry 100's question under another claim from another run, and named no entry.
  (let [q        [{:id "q1" :text "Keep both?"}]
        ledger   {27 {:format :design-decision :seq 27 :design-seq 26 :recommend :ask :asks "Keep both?" :questions q}
                  29 {:format :design-decision :seq 29 :design-seq 26 :recommend :ask :asks "Keep both, now?"
                      :reasks 27 :questions q}
                  30 {:format :design-decision :seq 30 :design-seq 26 :recommend :proceed :asks "Keep?" :questions q}}
        reasked  (fn [n decision]
                   (with-redefs [ws/entry-at-seq (fn [_ _ n] (get ledger n))]
                     (#'record/reasked [:nido "ws-1"] decision {:seq n :questions q})))
        decision {:recommend :ask :asks "Do you want both kept?" :questions [{:id "q1" :text "Both kept?"}]
                  :findings [{:claim-id "other" :for-person true}]}]
    (is (= 27 (reasked 27 decision)) "whatever its words, its claims or its run")
    (is (= 27 (reasked 29 decision)) "a re-ask of a re-ask names the first")
    (is (nil? (reasked 27 (assoc decision :questions [{:id "q2" :text "Keep both?"}])))
        "an ask that keeps none of the standing questions is a new one")
    (is (nil? (reasked 27 (assoc decision :recommend :amend))))
    (is (nil? (reasked 30 decision))
        "a proceed's asks stopped nobody, so an :ask after it is a question put for the first time")
    (is (= "Design decision: ask — as asked at entry 27"
           (report/report-title {:format :design-decision :recommend :ask :reasks 27})))))

(deftest an-asks-questions-are-read-apart-by-id
  (let [answer (fn [m] (json/generate-string (merge {:recommend "ask" :reason "r" :asks "Run alone, or share?"
                                                      :checks [{:check "goal_served" :status "broken" :note "n"}]
                                                      :findings []}
                                                     m)))
        parse  #(record/parse-design-decision (answer %) 9 #{:goal-served})]
    (is (= [{:id "q2" :text "Run alone?" :posed true} {:id "" :text "Or share?" :posed true}]
           (:questions (parse {:questions [{:id "[q2]" :text " Run alone? "} {:id "" :text "Or share?"}
                                           {:id "q9" :text " "}]})))
        "the judge's id is its word for which open question it keeps, and a blank question is none")
    (is (= [{:id "q1" :by "claim x now says y"}]
           (:settled-questions (parse {:settled_questions [{:id "q1" :by "claim x now says y"}
                                                           {:id "q3" :by ""}]})))
        "a settlement that names no change settles nothing")
    (is (= [{:id "q1" :by "hide them" :answer 84} {:id "q2" :by "claim x says y"}]
           (:settled-questions (parse {:settled_questions [{:id "q1" :by "hide them" :entry 84}
                                                           {:id "q2" :by "claim x says y" :entry 0}]})))
        "a settlement by a person's entry names it, and 0 names none")
    (is (not (contains? (parse {:recommend "proceed" :asks "" :questions [{:id "" :text "x"}]}) :questions))
        "a decision that poses no question has no questions")))

(deftest every-finding-routed-to-the-person-is-weighed
  ;; person-findings-weighed.
  (let [finding (fn [m] (merge {:claim-id "a" :check "goal_served" :cites ["goal"] :claim "c" :evidence []
                                :for_person true}
                               m))
        answer  (fn [r fs] (json/generate-string {:recommend r :reason "r" :asks (if (= r "ask") "Which scope?" "")
                                                   :checks [{:check "goal_served" :status "broken" :note "n"}]
                                                   :findings fs}))
        parse   #(:findings (record/parse-design-decision (answer %1 %2) 9 #{:goal-served}))]
    (is (= [:detail :invalidating]
           (mapv :weight (parse "ask" [(finding {:weight "detail"}) (finding {:weight "invalidating" :claim-id "b"})])))
        "the judge's weight is kept")
    (let [[f] (parse "ask" [(finding {:weight ""})])]
      (is (= :invalidating (:weight f)) "an unweighed person-bound finding is read invalidating")
      (is (:weight-missing f) "and marked so"))
    (is (nil? (:weight (first (parse "ask" [(finding {:for_person false :weight "detail"})]))))
        "a derivable finding carries no weight")
    (is (nil? (:weight (first (parse "amend" [(finding {:weight "invalidating"})]))))
        "only an ask routes a finding to the person")
    (testing "two readings of one ask: the heavier weight stands"
      (let [record {:format :design-decision :recommend :ask :asks "Which scope?"
                    :findings [{:claim-id "a" :cites ["x"] :claim "c" :for-person true :weight :detail :question "q1"}]}
            ask    {:seq 7 :asks "Which scope, really?" :weights {"q1" :invalidating}}
            read   (#'record/with-readings record (constantly false) {:ask ask})]
        (is (= :invalidating (:weight (first (:findings read)))))
        (is (#'record/invalidating? read))
        (is (true? (get-in read [:paired-ask :invalidating])))
        (is (#'record/invalidating? (#'record/with-readings (assoc record :recommend :proceed :findings [])
                                                            (constantly true) {:ask ask}))
            "a second reading that would proceed still carries the first reading's invalidating weight")))))

(deftest a-standing-asks-open-questions-are-kept-or-settled
  (let [asked   {:seq 40 :of 30 :asks "q1 text / q2 text"
                 :questions [{:id "q1" :text "May nido miss a takeover when the hook fails?"}
                             {:id "q2" :text "Is crash-time notification wanted?"}]}
        ask     (fn [m] (merge {:recommend :ask :asks "Is crash-time notification wanted?"} m))]
    (testing "by an entry of the person's"
      ;; Watched (ws-20261017-cd4fca): a first pair split between an ask and a grant already given,
      ;; and every later reading was told to keep the question unless the record changed.
      (let [by   (fn [n answers]
                   (#'record/questions-carried
                    (ask {:questions [{:id "q2" :text "Is crash-time notification wanted?"}]
                          :settled-questions [{:id "q1" :by "\"hide them\"" :answer n}]})
                    asked answers))
            said {:answered-since [{:seq 84 :kind :design :why "hide them"}]
                  :words [{:seq 84 :kind :design :why "hide them"}]}]
        (is (= [{:id "q1" :source :judge :settled-by 84 :by "\"hide them\""}] (:settled-questions (by 84 said))))
        (is (nil? (:carried-questions (by 84 said))))
        (is (= ["q1"] (:carried-questions (by 85 said)))
            "an entry the judge was not shown as a person's settles nothing")
        (is (= 84 (-> (by 84 said) (assoc :format :design-decision :design-seq 5 :reason "r"
                                          :checks [{:check :goal-served :status :broken :note "n"}])
                      (->> (report/validate-event :design-decision)) :settled-questions first :settled-by))
            "the ledger takes the citation")))
    (testing "when nothing the standing ask is about has changed"
      ;; Watched (a392f7, R11 -> R13 at one seq): four questions became two, no amendment between.
      (let [d (#'record/questions-carried
               (ask {:questions [{:id "q2" :text "Is crash-time notification wanted?"}]
                     :settled-questions [{:id "q1" :by "the hook clause now says so"}]})
               asked nil)]
        (is (= ["q2" "q1"] (mapv :id (:questions d)))
            "nothing has changed that could settle a question, so a dropped one still reaches the person")
        (is (= ["q1"] (:carried-questions d)))
        (is (nil? (:settled-questions d)))
        (is (str/includes? (:asks d) "May nido miss a takeover when the hook fails?")
            "the person reads the union of what is unsettled, in the asks they are shown")
        (is (str/includes? (:asks d) "entry 40"))
        (is (nil? (:widens d)) "keeping fewer questions is not asking more")))
    (testing "across an amendment"
      ;; Watched (a392f7, R5 -> R6): the takeover question vanished after an amendment that touched
      ;; nothing it asked about.
      (let [settled (#'record/questions-carried
                     (ask {:questions [{:id "q2" :text "Do you want a notice when it crashes?"}]
                           :settled-questions [{:id "q1" :by "takeover now holds at conduct's first decision"}]})
                     (assoc asked :moved? true) nil)
            dropped (#'record/questions-carried
                     (ask {:questions [{:id "q2" :text "Do you want a notice when it crashes?"}]})
                     (assoc asked :moved? true) nil)]
        (is (nil? (:settled-questions settled))
            "a change to the record names no person's entry, so it settles nothing (answered-never-reposed)")
        (is (= ["q1"] (:carried-questions settled)) "the question stays in the chain")
        (is (= {:id "q2" :text "Do you want a notice when it crashes?"} (first (:questions settled)))
            "a kept question keeps its id in the new reading's words")
        (is (= ["q1"] (:carried-questions dropped))
            "a question dropped with no settlement named is carried, whatever changed")))))

(deftest the-next-reading-is-shown-each-open-question-by-id
  (let [asked  {:seq 18 :of 16 :asks "a / b"
                :questions [{:id "q1" :text "Run alone?"} {:id "q2" :text "Or share?"}]}
        prompt (fn [n & [moved?]]
                 (record/design-prompt {:design (assoc design :seq n)
                                        :answers {:asked (cond-> asked moved? (assoc :moved? true))}}))
        still  "Only a person's entry settles one: a change to the\nrecord that no answer of theirs ordered settles nothing"]
    (is (str/includes? (prompt 16) "STILL OPEN — its questions, each by id:\n  q1: Run alone?\n  q2: Or share?\n")
        "a reader not shown the open questions apart can drop one without noticing")
    (is (str/includes? (prompt 16) still)
        "no change can settle one, and the reader is told so before it tries")
    (is (str/includes? (prompt 20) still) "nor on a later record saying the same there")
    (is (str/includes? (prompt 20 true) still) "nor on a record that moved under it")
    (is (not (str/includes? (record/design-prompt {:design design :answers {:asked (dissoc asked :questions)}})
                            "STILL OPEN"))
        "an ask appended before questions had ids has none to show")
    (is (str/includes? (record/design-prompt
                        {:design (assoc design :seq 16)
                         :answers {:asked (assoc-in asked [:questions 0 :options]
                                                    [{:label "Alone" :summary "It runs by itself."
                                                      :consequence "A second process." :recommended? true}
                                                     {:label "Shared" :summary "It shares the host."}])}})
                       "  q1: Run alone?\n      option (recommended): Alone — It runs by itself.\n        consequence: A second process.\n")
        "a judge keeping an open question was shown its sentence alone, and re-posed it without
         the branches, costs and recommendation the earlier judge gave it")))

(deftest an-alternative-outlives-a-repair-that-restates-its-claim
  ;; Watched (b2bbe6, R2 -> R3): 'run alone' was offered for two rounds, then a derivable repair
  ;; restated the claim, and the third ask offered only the two-reclaims limit.
  (let [asked {:seq 12 :of 10 :asks "Run alone, or may another crash end it?"
               :questions [{:id "q1" :text "Should a last-life job run alone on its JVM?"}
                           {:id "q2" :text "Or may it be ended by another job's crash?"}]}
        d     (#'record/questions-carried
               {:recommend :ask :asks "Do you accept a limit of two reclaims?"
                :questions [{:id "q2" :text "Do you accept a limit of two reclaims?"}]}
               asked nil)]
    (is (= ["q2" "q1"] (mapv :id (:questions d))))
    (is (str/includes? (:asks d) "Should a last-life job run alone on its JVM?")
        "an alternative a person was offered stays offered until a change to the record rules it out")))

(deftest a-widened-reask-says-it-grew
  ;; Watched (17cc2c): entry 17 asked a third carve-out the round had just found, and its headline
  ;; read "as asked at entry 14", a repeat.
  (let [asked {:seq 16 :of 13 :asks "a / b"
               :questions [{:id "q1" :text "Tests outside the fixtures?"} {:id "q2" :text "FU-509 JDBC?"}]}
        d     (-> (#'record/questions-carried
                   {:format :design-decision :recommend :ask :design-seq 13 :reason "r"
                    :checks [{:check :goal-served :status :broken :note "n"}]
                    :asks "Three carve-outs: tests, JDBC, statechart jobs?"
                    :questions [{:id "q1" :text "Tests outside the fixtures?"}
                                {:id "" :text "FU-509 JDBC?"}
                                {:id "" :text "Statechart jobs on the pool captured at mount?"}]}
                   asked nil)
                  (assoc :reasks 14))]
    (is (= ["q1" "q2" "q3"] (mapv :id (:questions d)))
        "a question worded as an open one is that one, and a new one takes the next id")
    (is (= ["q3"] (:widens d)))
    (is (nil? (:carried-questions d)))
    (is (= d (report/validate-event :design-decision d)) "the ledger takes the decision")
    (is (= "Design decision: ask — as asked at entry 14, widened" (report/report-title d))
        "a person waiting to answer sees that the question changed")
    (is (str/includes? (report/report->markdown d) "- Statechart jobs on the pool captured at mount?")
        "and reads what was added")
    (is (= "Design decision: ask — as asked at entry 14"
           (report/report-title (dissoc d :widens))))))

(deftest a-first-ask-numbers-its-questions
  (let [d (#'record/questions-carried {:recommend :ask :asks "Keep it?"} nil nil)]
    (is (= [{:id "q1" :text "Keep it?"}] (:questions d))
        "an asks the judge did not split is one question, so the next reading still has it to keep")
    (is (nil? (:widens d)))
    (is (nil? (:widens (#'record/questions-carried {:recommend :ask :asks "Keep it?"}
                                                 {:seq 3 :of 2 :asks "older ask, no ids"} nil)))
        "an ask appended before questions had ids has nothing to widen from")))

(deftest a-question-already-answered-is-named-when-it-is-asked-again
  ;; Watched (ws-20261018-e02a1f): "is this worth doing now?" was answered at entry 50, and entry 57
  ;; put it to the person again as a new question.
  (let [answers {:asked-of {"nav" [{:seq 40 :asks "Worth it?" :questions [{:id "q5" :text "Worth doing now?"}]
                                    :answered {:seq 50 :why "agreed"}}
                                   {:seq 51 :asks "Covered?" :questions [{:id "q1" :text "Covered?"}]}]}}
        p       (record/design-prompt {:design design :answers answers})
        d       (-> (#'record/questions-carried
                     {:format :design-decision :recommend :ask :design-seq 5 :reason "r"
                      :checks [{:check :goal-served :status :broken :note "n"}]
                      :asks "Is it worth executing?"
                      :questions [{:id "40.q5" :text "Is it worth executing?"} {:id "51.q1" :text "Covered?"}]}
                     nil answers))]
    (is (str/includes? p "      40.q5: Worth doing now?\n"))
    (is (str/includes? p "takes its id there\n(<entry>.q<n>)"))
    (is (= [{:id "q2" :text "Covered?"}] (:questions d))
        "only an answered question can be repeated, and a repeat is not asked; an open one is")
    (is (= [{:id "q1" :source :judge :settled-by 50 :by "repeats entry 40's q5"}] (:settled-questions d))
        "the repeat is settled by the entry that answered the question it repeats")
    (is (= d (report/validate-event :design-decision d)))))

(deftest paired-readings-keep-each-others-questions
  (let [with #'record/with-questions-of
        own  {:asks "a" :questions [{:id "q1" :text "kept"} {:id "q3" :text "mine"}] :widens ["q3"]}
        ask  {:asks "b" :questions [{:id "q1" :text "kept, said otherwise"} {:id "q3" :text "theirs"}
                                    {:id "q2" :text "only theirs kept"}]
              :widens ["q3"]}
        d    (with own ask)]
    (is (= [{:id "q1" :text "kept"} {:id "q3" :text "mine"} {:id "q4" :text "theirs"}
            {:id "q2" :text "only theirs kept"}]
           (:questions d))
        "a question either reading asked reaches the next one, under an id of its own")
    (is (= ["q3" "q4"] (:widens d)))
    (is (= (:questions ask) (:questions (with {:recommend :proceed} ask)))
        "a proceed over the ask carries the ask's questions")
    (is (= [{:id "q3" :text "theirs"} {:id "q2" :text "only theirs kept"}]
           (:questions (with {:recommend :proceed :settled-questions [{:id "q1" :source :judge :settled-by 84}]} ask)))
        "answered-never-reposed: a standing question this reading settled is not posed again")))

(deftest a-proceed-on-a-standing-design-parks-nobody
  ;; A design that challenges the stance or revisits the baseline proceeds like any other: its
  ;; status is a clearance, or a clearance still to write, and nothing is written for a person.
  (let [written (atom [])
        status  (fn [d & {:keys [cleared standing] :or {cleared [] standing {:decidable? true :cleared? true}}}]
                  (with-redefs [ws/amended-seqs  (constantly #{})
                                ws/entry-at-seq  (fn [_ _ n] (when (= n (:seq d)) d))
                                ws/entries-of    (fn [_ _ k] (if (= k :design-cleared) cleared []))
                                ws/append-entry! (fn [_ _ _ body] (swap! written conj (read-string body)) "0063.edn")
                                nido.coordinator.record.standing/of-design (constantly standing)]
                    (#'record/proceeding-status [:nido "ws-1"] {:design-seq 61} {:seq 62})))]
    (doseq [d [(assoc design :seq 61 :standing {:relation :challenges :note "n"})
               (assoc design :seq 61 :baseline {:seq 5 :relation :revisit :breaks ["a"]})
               (assoc design :seq 61 :supersedes {:seq 58 :why "narrow depth" :granted "ok"})]]
      (is (= :cleared (status d :cleared [{:seq 63 :design {:seq 61}}])))
      (is (= :premise-unconfirmed (status d :cleared [{:seq 63 :design {:seq 61}}]
                                          :standing {:decidable? true :buildable? true :cleared? false}))
          "a clearance that leaves a premise unconfirmed has not cleared the design")
      (is (= :clearance-contended (status d))
          "a clearance not yet written is the clearance stage's write, never a person's ask"))
    (is (= :clearance-contended (status nil))
        "a design the ledger cannot read back is still a write owed")
    (is (empty? @written) "no grant is written on anyone's behalf")))

(deftest a-proceed-over-a-question-the-reading-before-asked-does-not-proceed
  ;; The question the earlier reading put to a person is still theirs: the decision neither
  ;; proceeds nor clears the design it names.
  (let [d       {:format :design-decision :design-seq 4 :recommend :proceed :reason "r" :asks "a"
                 :checks []}
        unpaired (assoc d :unpaired-recommend {:was :ask :seq 3 :asks "worth it?"})
        cleared (atom [])
        append  (fn [record]
                  (reset! cleared [])
                  (with-redefs-fn {#'record/write-record!     (fn [& _] 7)
                                   #'record/clear-proceeding! (fn [_ _ n] (swap! cleared conj n) nil)}
                    #(record/append! [:nido "ws-1"] record)))]
    (is (report/proceeds? d))
    (is (not (report/proceeds? unpaired)))
    (is (= {:seq 7} (append d)))
    (is (= [4] @cleared) "a decision that proceeds clears its design")
    (is (= {:seq 7} (append unpaired)))
    (is (empty? @cleared) "one carrying an unanswered ask clears nothing")))

;; ── A claim spent across runs ───────────────────────────────────────────────

(deftest a-subject-is-spent-once-a-rewording-was-itself-refuted
  (is (= {"writers-order" 2 "readers" 11}
         (record/spent {"writers-order" 2 "readers" 11 "fresh" 1} (constantly true)))
      "one refutation is a defect to repair; a second after the rewording is the circle")
  (is (= {} (record/spent nil (constantly true)))))

(deftest only-a-subject-an-amender-is-offered-a-repair-for-is-spent
  ;; Watched: runs ended :unfixable on `shape` and on `:goal-served`, and the headline told a person
  ;; to weaken or withdraw them, though no amender had been offered either — a check cannot be
  ;; weakened, and `shape` pools four different repaired defects under one id.
  (is (= {"writers-order" 3}
         (record/spent {"writers-order" 3 "shape" 4 ":goal-served" 2} #{"writers-order"}))
      "a subject outside the offer is never spent, however often it was refuted"))

(deftest a-cap-ends-on-a-spent-subject-only-while-a-repair-is-owed
  (is (= ["writers-order"]
         (record/spent-at-cap {:findings [{:claim-id "writers-order"}]
                               :spent {"writers-order" 3}})))
  (is (nil? (record/spent-at-cap {:findings [] :spent {"writers-order" 3}}))
      "a round owing no amendment has nothing a cap would leave half-done")
  (is (nil? (record/spent-at-cap {:findings [{:claim-id "readers" :for-person true}]
                                  :spent {"readers" 3} :spent-awaiting ["readers"]}))
      "a subject held only as a person's question is owed an answer, not an amendment — the cap
       ends on that as an ask, never as a rewording that failed"))

(deftest the-figures-name-what-the-run-ended-spent
  ;; The figures printed {:broken 1 :alone 0 :at-end true} for a claim refuted for the eleventh
  ;; time, exactly as for a new defect.
  (let [d (fn [n spent] (cond-> {:format :design-decision :seq n :recommend :amend
                                 :checks [{:check :stratified :status :held}]
                                 :findings [{:claim-id "writers-order"}]}
                          spent (assoc :spent spent)))]
    (is (= {"writers-order" 11} (:spent (record/run-figures [(d 40 {"writers-order" 10}) (d 41 {"writers-order" 11})]))))
    (is (nil? (:spent (record/run-figures [(d 40 {"writers-order" 10}) (d 41 nil)])))
        "only the run's END says what is still spent; a claim the last round let go is not")))

(deftest a-claim-already-asked-about-is-shown-with-its-grants
  ;; Three asks on one claim each granted one more exception of the same at-least-once class,
  ;; spending the person three times on one decision.
  (let [current (assoc design :seq 20 :supersedes {:seq 16 :why "w"}
                       :model {:claims [{:id "one-per-content" :statement "s" :about ["m"]}]})
        ask     (fn [n] {:seq n :design-seq 16 :recommend :ask :asks (str "grant case " n "?")
                         :findings [{:claim-id "one-per-content" :for-person true}
                                    {:claim-id "not-carried"}]})
        a       (with-redefs [ws/amended-seqs (constantly #{20})
                              ws/entry-at-seq (fn [_ _ n] ({20 current 16 (assoc design :seq 16)} n))
                              ws/entries-of (fn [_ _ k] (case k
                                                          :design-approved [{:seq 77 :design {:seq 16} :note "lease lapse ok"}]
                                                          :design-decision [(ask 76) (ask 90)]
                                                          []))]
                  (record/answered :nido "ws-1" current))]
    (is (= {"one-per-content" [{:seq 76 :asks "grant case 76?" :granted {:seq 77 :note "lease lapse ok"}}
                               {:seq 90 :asks "grant case 90?"}]}
           (:asked-of a))
        "each earlier ask on a claim the design still carries, with the grant that answered it")
    (let [p (record/design-prompt {:design current :answers a})]
      (is (str/includes? p "[one-per-content] entry 76: grant case 76?"))
      (is (str/includes? p "granted at entry 77 — \"lease lapse ok\""))
      (is (str/includes? p "CLASS level")
          "the next ask on the claim is framed so one answer covers the next instance"))))

;; ── Who judged, and at which revision ───────────────────────────────────────

(def ^:private stand-in {:reviewer :claude :instead-of :codex :because "You've hit your usage limit"})

(deftest a-round-a-stand-in-answered-says-so
  (let [dir (str (fs/create-temp-dir))]
    (try
      (with-redefs [cstate/run-dir       (constantly dir)
                    launch/run-reviewer!  (fn [{:keys [out-path]}]
                                           (spit out-path "{}")
                                           {:exit 0 :log-path "l" :judged-by stand-in})]
        (is (= stand-in (:judged-by (#'record/run-round! {:run-id "r" :kind :baseline-review
                                                          :prompt "p"})))
            "a successful round dropped who answered, so every stand-in's verdict read as codex's"))
      (finally (fs/delete-tree dir)))))

(deftest every-judge-is-told-to-read-jj-without-snapshotting
  (let [dir  (str (fs/create-temp-dir))
        sent (atom nil)]
    (try
      (with-redefs [cstate/run-dir      (constantly dir)
                    launch/run-reviewer! (fn [{:keys [prompt]}]
                                          (reset! sent prompt)
                                          {:exit 1 :log-path "l" :judged-by {:reviewer :codex}})]
        (#'record/run-round! {:run-id "r" :kind :baseline-review :prompt "THE CHECKS"})
        (is (str/includes? @sent "jj --ignore-working-copy")
            "a judge's bare `jj log` is denied the lock write under the read-only sandbox, and the claim it read for goes unchecked")
        (is (str/ends-with? @sent "THE CHECKS")
            "the prompts end on the list the judge's answer is drawn from, and that stays last"))
      (finally (fs/delete-tree dir)))))

(deftest an-amender-is-told-the-jj-spelling-its-shell-admits
  (is (str/includes? @#'record/amender-reading "--ignore-working-copy")
      "the amender's shell admits jj only with the flag, so an amender not told so spends a turn per refused read"))

(deftest a-judge-its-vendor-would-not-run-ends-reviewer-unavailable-quoting-the-vendor
  (let [dir  (str (fs/create-temp-dir))
        line "ERROR: Selected model is at capacity. Please try a different model."]
    (try
      (with-redefs [cstate/run-dir      (constantly dir)
                    launch/run-reviewer! (fn [_] {:exit 1 :log-path "l" :judged-by {:reviewer :codex}
                                                 :unavailable {:signal :capacity :message line}})]
        (let [r (#'record/run-round! {:run-id "r" :kind :baseline-review :prompt "p"})]
          (is (= :reviewer-unavailable (:outcome r))
              ":codex-failed sends a reader to a judge that broke, when the vendor refused to run one")
          (is (str/includes? (:detail r) line)
              "the vendor's line is the only place the wait it calls for is stated")
          (is (not (contains? @#'record/judge-outcomes (name (:outcome r))))
              "the refused judge read nothing, so a run of only such rounds is not analysed")))
      (finally (fs/delete-tree dir)))))

(deftest a-judge-the-account-refused-ends-usage-limited-naming-the-reset
  (let [dir  (str (fs/create-temp-dir))
        text "You've hit your weekly limit · resets Nov 29, 6am (UTC)"]
    (try
      (with-redefs [cstate/run-dir      (constantly dir)
                    launch/run-reviewer! (fn [_] {:exit 1 :log-path "l" :judged-by {:reviewer :claude}
                                                 :unavailable {:signal :usage-limit :message text}
                                                 :usage-limit {:type "seven_day" :resets-at-ms 1795932000000}
                                                 :result-text text})]
        (let [r (#'record/run-round! {:run-id "r" :kind :design-decision :prompt "p"})]
          (is (= :usage-limited (:outcome r))
              "a refused account is a wait for the reset, which neither :codex-failed nor :reviewer-unavailable says")
          (is (= {:agent "judge" :type "seven_day" :resets-at "2026-11-29T06:00:00Z" :message text}
                 (:usage-limit r)))
          (is (str/includes? (:detail r) "resets 2026-11-29T06:00:00Z"))
          (is (not (contains? @#'record/judge-outcomes (name (:outcome r))))
              "the refused judge read nothing, so a run of only such rounds is not analysed")))
      (finally (fs/delete-tree dir)))))

(deftest a-judgement-keeps-who-made-it
  (let [json (baseline-json {:verdict "sufficient" :reason "r" :confirmed [] :findings []})
        r    (#'record/judged {:ok json :judged-by stand-in} #(record/parse-baseline-review % 3))]
    (is (= stand-in (:judged-by r))
        "a stand-in's confirmations settle subjects for later rounds exactly as codex's would")
    (is (= r (report/validate-event :baseline-review r))
        "the ledger refuses a judgement whole, so what is kept must be what it admits"))
  (is (= {:reviewer :claude}
         (:judged-by (#'record/judged {:ok (baseline-json {:verdict "sufficient" :reason "r"
                                                          :confirmed [] :findings []})
                                       :judged-by {:reviewer :claude :because nil}}
                                      #(record/parse-baseline-review % 3))))
      "a field the schema would refuse is left out rather than losing the entry")
  (is (nil? (:judged-by (#'record/judged {:ok (json/generate-string {:verdict "fits" :reason "r"
                                                                    :cites []})
                                         :judged-by stand-in}
                                        #(record/parse-stratum-reading % "s"))))
      "a level reading is evidence inside a decision, not a judgement the ledger holds alone"))

(deftest a-judgement-names-the-revision-its-judge-read
  (let [r (#'record/stamp-run {:format :baseline-review :baseline-seq 3 :reason "r" :verdict :sufficient}
                              {:run-id "baseline-loop-1" :judged-tree {:rev "abc123" :ahead 2}})]
    (is (= {:rev "abc123" :ahead 2} (:tree r))
        "a confirmation made at the base and one made at the tip must be told apart without a transcript")
    (is (= r (report/validate-event :baseline-review r))))
  (is (not (contains? (#'record/stamp-run {:outcome :codex-failed} {:judged-tree {:rev "a"}}) :tree))
      "an outcome is not a judgement and names no tree"))

;; ── A decision that contradicts itself ──────────────────────────────────────
;;
;; Each shape below is one a judge returned: a :recut with only goal-served broken, a finding filed
;; under goal_served beside goal_served held, and a route's defect filed against the claim it runs
;; through while that claim was confirmed.

(defn- decision-json [recommend checks findings]
  (json/generate-string {:recommend recommend :reason "r" :asks "a"
                         :checks (mapv (fn [[c s]] {:check c :status s :note "n"}) checks)
                         :findings findings}))

(def ^:private strata (set report/strata-derivations))

(deftest a-recut-no-decomposition-check-supports-is-an-amend
  (let [r (record/parse-design-decision
           (decision-json "recut" [["goal_served" "broken"] ["stratified" "held"] ["routing_coherent" "held"]]
                          [{:check "goal_served" :cites ["x"] :claim "scores drift after re-chunking"}])
           3 strata)]
    (is (= :amend (:recommend r))
        "an amender told to recut redraws the strata to repair what only the goal got wrong")
    (is (= :recut (:judge-recommended r)) "what the judge said is kept beside what nido read")
    (is (= r (report/validate-event :design-decision r)) "the ledger takes the note"))
  (doseq [c ["stratified" "routing_coherent"]]
    (let [r (record/parse-design-decision
             (decision-json "recut" [["goal_served" "held"] [c "broken"]]
                            [{:check c :cites ["x"] :claim "the cut does not hold"}])
             3 strata)]
      (is (= :recut (:recommend r)) (str "a broken " c " is the decomposition failing, so the recut stands"))
      (is (nil? (:judge-recommended r))))))

(deftest a-fixed-elements-moved-secret-is-a-recut
  ;; Within a generation an element marked as defining it keeps what it hides: a design moving that
  ;; secret is not cleared, and the round says re-cut whatever check broke.
  (let [answer (fn [moved]
                 (json/generate-string {:recommend "amend" :reason "r" :asks "a"
                                        :checks [{:check "goal_served" :status "held" :note "n"}
                                                 {:check "stratified" :status "held" :note "n"}]
                                        :findings [{:check "" :cites ["x"] :claim "agg now hides the tax rule"}]
                                        :secrets_moved moved}))
        r      (record/parse-design-decision (answer [{:id "[agg]" :because "hid the summing order, now the tax rule"}])
                                             3 strata)]
    (is (= :recut (:recommend r)) "no decomposition check broke, and the recut stands")
    (is (= [{:id "agg" :because "hid the summing order, now the tax rule"}] (:secrets-moved r)))
    (is (nil? (:judge-recommended r)))
    (is (= r (report/validate-event :design-decision r)) "the ledger takes it")
    (is (= :amend (:recommend (record/parse-design-decision (answer []) 3 strata)))
        "nothing moved, nothing re-cut")))

(deftest a-design-round-shows-the-marks-and-what-the-fixed-elements-hid
  (let [d (-> design
              (dissoc :invariants)
              (assoc :model {:elements [{:id "agg" :sort :module :hides "the tax rule" :defines-generation true}
                                        {:id "lines" :sort :module :hides "line order"}]
                             :claims   [{:id "one-path" :about ["agg"] :statement "one summing path"
                                         :falsified-by "a second path" :evidence {:by :round}}]}))
        p (record/design-prompt {:design d :fixed {:seq 4 :elements [{:id "agg" :hides "the summing order"}]}})
        q (record/design-prompt {:design (update-in d [:model :elements 0] dissoc :defines-generation)})]
    (is (str/includes? p "- [agg] (module)\n    DEFINES THE GENERATION"))
    (is (not (str/includes? q "DEFINES THE GENERATION")) "an unmarked element reads as before")
    (is (str/includes? p "FIXED IN THIS GENERATION"))
    (is (str/includes? p "(entry 4)"))
    (is (str/includes? p "- [agg] hid: the summing order"))
    (is (str/includes? p "secrets_moved"))
    (is (not (str/includes? q "FIXED IN THIS GENERATION")) "nothing fixed, nothing shown"))
  (testing "what the fixed elements hid is read from the design that fixed them, in the span"
    (let [fixer {:seq 4 :format :design :model {:elements [{:id "agg" :hides "the summing order" :defines-generation true}
                                                           {:id "lines" :hides "line order"}]}}]
      (with-redefs [ws/read-ws                  (fn [_ _] {:entries []})
                    generation/fixing-design    (fn [_] 4)
                    generation/fixed-ids        (fn [_] #{"agg"})
                    ws/entry-at-seq             (fn [_ _ n] (when (= 4 n) fixer))]
        (is (= {:seq 4 :elements [{:id "agg" :hides "the summing order"}]}
               (#'record/generation-fixed :brian "ws-1" {:seq 9})))
        (is (nil? (#'record/generation-fixed :brian "ws-1" {:seq 4})) "the fixing design is held to nothing earlier")))))

(deftest a-finding-under-a-check-ruled-held-is-check-less
  (let [r (record/parse-design-decision
           (decision-json "amend" [["goal_served" "held"] ["relation_honest" "broken"]]
                          [{:claim-id "writers-state-order" :check "goal_served" :cites ["x"]
                            :claim "source answers can share an order"}])
           3 strata)
        [f] (:findings r)]
    (is (nil? (:check f)) "tied to a held check, the report reads goal-served as both held and broken")
    (is (= :goal-served (:filed-under f)) "what it was filed under stays readable")
    (is (= "writers-state-order" (:claim-id f)) "the defect is still a refutation of its claim")
    (is (= r (report/validate-event :design-decision r)))))

(deftest a-finding-citing-a-health-observation-is-routing-s
  (let [health  #{"cleanup-skips-minimal-evaluation"}
        finding {:claim-id "attempt-writes-keep-their-commits" :check ""
                 :cites ["Design claim [attempt-writes-keep-their-commits]"
                         "Health observation [cleanup-skips-minimal-evaluation], marked invisibly incomplete"]
                 :claim "cleanup leaves the branch with its marked observation unrealised"}
        parse   #(record/parse-design-decision
                  (decision-json "amend" [["routing_coherent" %1] ["goal_served" "held"]] [%2])
                  3 strata health)]
    (let [[f] (:findings (parse "broken" finding))]
      (is (= :routing-coherent (:check f)) "a route's defect is a routing defect")
      (is (nil? (:claim-id f))
          "a co-cited claim is not refuted by its route — counted, the figures report it broken at end")
      (is (= "attempt-writes-keep-their-commits" (:routed-claim f))
          "but the claim the route runs through stays named"))
    (let [r   (parse "held" finding)
          [f] (:findings r)]
      (is (and (nil? (:check f)) (nil? (:claim-id f)) (= :routing-coherent (:filed-under f)))
          "with routing ruled held, the finding is the routing defect the judge would not call a break")
      (is (= r (report/validate-event :design-decision r))))
    (let [[f] (:findings (parse "held" (assoc finding :check "goal_served")))]
      (is (= :goal-served (:filed-under f)) "a check the judge named is its answer, not nido's to move")
      (is (= "attempt-writes-keep-their-commits" (:claim-id f))))))

(deftest a-claim-a-routing-finding-runs-through-is-repaired-under-a-standing-ask
  ;; 6240f2 round 6: the route's finding was the only line on the asked claim, so it read :held,
  ;; the amender was told to leave it exactly as it stood, and the run ended :asked unrepaired.
  (let [r   (record/parse-design-decision
             (decision-json "amend" [["routing_coherent" "broken"] ["goal_served" "held"]]
                            [{:claim-id "look-up-is-bounded" :check "routing_coherent"
                              :cites ["Design claim [look-up-is-bounded]" "Health observation [page-unbounded]"]
                              :claim "the route leaves the look-up unbounded"}])
             3 strata #{"page-unbounded"})
        ctx {:findings (:findings r) :record {:asks-about ["look-up-is-bounded" "other-claim"]}}]
    (is (nil? (:claim-id (first (:findings r)))) "the route's finding refutes no claim")
    (is (= {:held ["other-claim"] :repaired ["look-up-is-bounded"] :clauses {}}
           (#'record/asked-scope ctx))
        "the claim it runs through is the amender's to repair, not frozen by the question")
    (is (= r (report/validate-event :design-decision r)) "and the ledger takes it")))

(deftest a-second-reading-names-the-single-confirmation-it-pairs-with
  ;; Watched: a run confirmed six ids that an earlier, dead run had confirmed once, stopped
  ;; sufficient after one round, and nothing on the entry or in the report said why it was allowed
  ;; to — the pairing lived in the earlier entry's :read-once and a docstring.
  (let [r (#'record/with-readings {:format :baseline-review :code-identity "t"
                                   :confirmed ["course-store" "transactions-join" "settled-one"]
                                   :checked-at {"course-store" ["src/a.clj:1"]
                                                "transactions-join" ["src/b.clj:2"]
                                                "settled-one" ["src/c.clj:3"]}
                                   :judged-by claude}
                                  (constantly true)
                                  {:standing {"course-store" {:ws-id "ws-1" :seq 34 :run-id "baseline-loop-dead"
                                                              :judged-by codex}
                                              "transactions-join" {:ws-id "ws-1" :seq 34 :run-id "baseline-loop-dead"
                                                                   :judged-by codex}
                                              "settled-one" {:ws-id "ws-1" :seq 20}}
                                   :single #{"course-store" "transactions-join"}
                                   :settled {"settled-one" {:ws-id "ws-1" :seq 20}}
                                   :asked ["course-store" "transactions-join"]})]
    (is (= [{:id "course-store" :seq 34 :ws-id "ws-1" :run-id "baseline-loop-dead"}
            {:id "transactions-join" :seq 34 :ws-id "ws-1" :run-id "baseline-loop-dead"}]
           (:paired-with r))
        "the second reading is what lets the run stop, so it names the first and the run that made it")
    (is (nil? (:read-once r)) "and a paired id is not read once")
    (is (report/validate-event :baseline-review (assoc r :verdict :sufficient :reason "r" :baseline-seq 1))
        "and the ledger takes it"))
  (is (nil? (:paired-with (#'record/with-readings {:format :baseline-review :confirmed ["c"] :checked-at {"c" ["src/a.clj:1"]}}
                                                  (constantly true)
                                                  {:standing {"c" {:ws-id "ws-1" :seq 3}} :single #{"c"} :asked ["c"]})))
      "a record that read no single tree pairs with nothing on the ledger")
  (is (nil? (:paired-with (#'record/with-readings {:format :baseline-review :code-identity "t" :confirmed ["c"]
                                                   :checked-at {"c" ["src/a.clj:1"]} :judged-by codex}
                                                  (constantly true)
                                                  {:standing {"c" {:ws-id "ws-1" :seq 3 :judged-by codex}}
                                                   :single #{"c"} :asked ["c"]})))
      "the judge that confirmed it once confirming it again completes nothing"))

(deftest a-dead-runs-owed-reading-pairs-with-a-later-runs-agreement
  ;; Watched: two runs' judges held the same eleven claims owed at one tree, and the second run
  ;; launched another round only to pair them.
  (let [row  {:ws-id "ws-1" :seq 75 :run-id "design-loop-dead" :judged-by codex :first-reading true}
        read (fn [record owed]
               (#'record/with-readings (merge {:format :design-decision :code-identity "t" :judged-by claude}
                                              record)
                                       (constantly true) {:owed {"c" owed} :asked ["c"]}))
        pair [{:id "c" :seq 75 :ws-id "ws-1" :run-id "design-loop-dead"}]]
    (doseq [ruling [{:owed ["c"]} {:confirmed ["c"] :checked-at {"c" ["src/a.clj:1"]}}]]
      (let [r (read ruling row)]
        (is (= pair (:paired-with r)) (pr-str ruling))
        (is (nil? (:read-once r)) "a paired id is owed no further reading")
        (is (report/validate-event :design-decision (assoc r :recommend :proceed :reason "r" :design-seq 1
                                                              :checks [{:check :goal-served :status :held :note "n"}])))))
    (testing "what is already paired is read again without being paired twice"
      (let [r (read {:owed ["c"]} (dissoc row :first-reading))]
        (is (nil? (:paired-with r)))
        (is (nil? (:read-once r)))))
    (testing "the same judge, or a round that read no single tree, pairs nothing"
      (doseq [over [{:judged-by codex} {:code-identity nil}]]
        (let [r (read (merge {:owed ["c"]} over) row)]
          (is (nil? (:paired-with r)) (pr-str over))
          (is (= ["c"] (:read-once r)) (pr-str over)))))
    (testing "a refutation of it is a split, and a tool failure still owes its second reading"
      (is (= [{:id "c" :was :owed :held-by "codex"}]
             (:splits (read {:findings [{:claim-id "c" :cites ["x"] :claim "y"}]} row))))
      (is (= ["c"] (:read-once (read {:unchecked [{:id "c" :reason "denied" :tool-failure true}]} row)))))))

(deftest a-refutation-of-a-read-once-id-names-the-confirmation-it-denies
  ;; Watched: #154 confirmed shape on a first reading; #156 refuted it at the same tree and carried
  ;; nothing joining the two — :overturns runs the other way only.
  (let [r (#'record/with-readings {:format :baseline-review :code-identity "t"
                                   :findings [{:claim-id "shape" :cites ["c"] :claim "x"}]}
                                  (constantly false)
                                  {:standing {"shape" {:ws-id "ws-1" :seq 154 :run-id "baseline-loop-first"}
                                              "settled-one" {:ws-id "ws-1" :seq 20}}
                                   :single #{"shape"}
                                   :settled {"settled-one" {:ws-id "ws-1" :seq 20}}})]
    (is (= [{:id "shape" :seq 154 :ws-id "ws-1"}] (:contradicts-read-once r))
        "one reading each way at one tree is the whole meaning of the run, and the entry has to say it")
    (is (= [{:id "shape" :was :holds}] (:splits r)) "beside the split, which names no entry")
    (is (report/validate-event :baseline-review (assoc r :verdict :falsified :reason "r" :baseline-seq 1))
        "and the ledger takes it")))

(deftest a-run-reads-as-the-status-its-report-folds-to-over-its-streams
  ;; Watched: design-loop-0905492d's report folded to `cleared` and runs:show said so, while
  ;; `continues` told the next run it was `running` — its process died before its stream ended.
  (let [status (fn [report stream]
                 (with-redefs [frontend/run-report (fn [_ _] (when report {:status report}))
                               records/loop-of     (fn [_] (when stream {:status stream}))]
                   (#'record/run-status :nido {:run-id "design-loop-x"})))]
    (is (= "cleared" (status "cleared" :running))
        "a finished report on a stream nobody ended is finished")
    (is (= "abandoned" (status "running" :abandoned))
        "a report sealed mid-run by the sweep reads as the end the sweep gave its stream")
    (is (= "running" (status "running" :running)))
    (is (= "running" (status nil :running)) "with no report, the stream answers")
    (is (= "cleared" (status "cleared" nil)) "with no stream, the report answers")
    (is (nil? (status nil nil)) "a run the core holds nothing of has no status")))

(deftest round-1-names-the-runs-whose-judgements-it-read
  ;; Watched: a run restarted 19 s after its predecessor died in amend-round-2 inherited its
  ;; refutation count and its settled readings, and the report named the predecessor nowhere.
  (with-redefs [record/run-status (fn [_ {id :run-id}] ({"baseline-loop-dead" "interrupted"} id))]
    (let [lineage [{:seq 6 :run-id "baseline-loop-dead" :findings [{:claim-id "citation-helpers"}]}
                   {:seq 4 :run-id "baseline-loop-older" :findings [{:claim-id "withdrawn"}]}
                   {:seq 5 :run-id "baseline-loop-me" :findings [{:claim-id "citation-helpers"}]}]
          standing {"course-store" {:ws-id "ws-1" :seq 6 :run-id "baseline-loop-dead"}
                    "by-hand" {:ws-id "ws-1" :seq 2}}]
      (is (= [{:run-id "baseline-loop-dead" :status "interrupted"}]
             (#'record/continues :nido "baseline-loop-me" 1 standing {"citation-helpers" 2} lineage))
          "the run behind a standing confirmation or a counted refutation, with how it ended — never this run, nor one whose refutation no longer counts")
      (is (= [{:run-id "baseline-loop-gone" :status "unknown"}]
             (#'record/continues :nido "me" 1 {"c" {:ws-id "ws-1" :seq 1 :run-id "baseline-loop-gone"}} {} []))
          "a run whose report is gone is still named")
      (is (nil? (#'record/continues :nido "baseline-loop-me" 2 standing {"citation-helpers" 2} lineage))
          "past round 1 the run reads its own amendments, which no earlier run judged")))
  ;; A re-survey inside a design review has no stream of its own: its status is the one its
  ;; :within-run records on the design review's stream fold to.
  (with-redefs [records/loop-records
                (fn [k & _]
                  (when (= k (records/loop-key :nido "design-loop-d"))
                    [{:seq 1 :kind :within-run :run-id "design-loop-d-resurvey-1"
                      :record {:kind :run-started :run-id "design-loop-d-resurvey-1" :cwd "/w" :at "2026-11-30T00:00:00Z"}}
                     {:seq 2 :kind :within-run :run-id "design-loop-d-resurvey-1"
                      :record {:kind :run-finalized :status :max-iters :at "2026-11-30T00:01:00Z"}}]))]
    (is (= [{:run-id "design-loop-d-resurvey-1" :status "max-iters"}]
           (#'record/continues :nido "me" 1 {"c" {:ws-id "ws-1" :seq 1 :run-id "design-loop-d-resurvey-1"
                                                  :within-run "design-loop-d"}} {} []))
        "a re-survey is read off the design review it ran inside, not looked for as a stream of its own")))

(defn- measured-by-hand
  "`record/by-hand` over a ledger holding `entries`, `rows` its index rows and `answers` the seqs of
   what a person answered on it."
  [{:keys [entries rows answers]} kind subject continued lineage]
  (with-redefs [ws/read-ws            (fn [_ _] {:entries rows})
                ws/entry-at-seq       (fn [_ _ n] (some #(when (= n (:seq %)) %) entries))
                record/person-answers (fn [_ _] (vec answers))]
    (#'record/by-hand [:nido "ws-1"] kind (case kind :baseline :baseline-seq :design :design-seq)
                      subject continued lineage)))

(defn- a-baseline
  [n falsified-by & [supersedes]]
  (cond-> {:format :baseline :seq n
           :load-bearing [{:id "c1" :property "a blank text view is never served as content"
                           :falsified-by falsified-by}]}
    supersedes (assoc :supersedes {:seq supersedes :why "w"})))

(def ^:private both "serving a blank text view as content, or a null page")

(deftest a-record-edited-between-runs-is-measured-against-the-entry-it-supersedes
  ;; Seen live (c8bb86, 948901): measured against the entry the continued run judged last, the
  ;; amendments of every run in between read as one hand edit.
  (let [entries [(a-baseline 12 both) (a-baseline 24 "a null page" 12) (a-baseline 96 "a null page" 24)]
        lineage [{:seq 13 :baseline-seq 12 :run-id "old"} {:seq 25 :baseline-seq 24 :run-id "between"}]
        rows    [{:seq 12} {:seq 24 :amended-by "between"} {:seq 96}]
        ledger  {:entries entries :rows rows}
        h       (measured-by-hand ledger :baseline (last entries) [{:run-id "old"}] lineage)]
    (is (= [:hand 96 24 "between"] ((juxt :record-by :seq :after :run-id) h))
        "whatever run judged the superseded entry, continued or not")
    (is (= [] (:retreats h)) "what run `between` gave up at 24 is not the hand edit's")
    (is (= "between" (:record-by (measured-by-hand ledger :baseline (second entries) [{:run-id "old"}] lineage)))
        "a run's own edits are named as that run's")
    (is (nil? (measured-by-hand ledger :baseline (second entries) [{:run-id "between"}] lineage))
        "an entry the continued run's amender wrote was measured by its amend phase")
    (is (nil? (measured-by-hand ledger :baseline (first entries) [] lineage))
        "a record superseding nothing changed nothing")))

(deftest a-finding-of-the-superseded-entrys-judgement-orders-a-hand-edit
  ;; Seen live (332c9e): the run whose finding ordered the edit was not among those continued.
  (let [entries [(a-baseline 37 both) (a-baseline 39 "a null page" 37)]
        measure #(measured-by-hand {:entries entries :rows [{:seq 37} {:seq 39}]}
                                   :baseline (last entries) [] [%])
        finding {:seq 38 :baseline-seq 37 :run-id "r" :findings [{:claim-id "c1" :claim "a blank view is served"}]}]
    (is (every? :ordered (:retreats (measure finding))))
    (is (seq (:retreats (measure finding))))
    (is (not-any? :ordered (:retreats (measure (assoc finding :seq 40))))
        "a judgement made after the edit did not order it")))

(deftest a-hand-edit-dropping-what-readings-confirmed-is-marked-with-them
  ;; Seen live (62c27f): the clause one judge could not reach was dropped after others confirmed it.
  (let [entries [(a-baseline 5 both) (a-baseline 8 "a null page" 5)]
        measure #(:retreats (measured-by-hand {:entries entries :rows [{:seq 5} {:seq 8}]}
                                              :baseline (last entries) [] %))]
    (is (= [[6]] (map :confirmed (measure [{:seq 6 :baseline-seq 5 :confirmed ["c1"]}
                                           {:seq 7 :baseline-seq 5 :unchecked [{:id "c1"}]}]))))
    (is (= [nil] (map :confirmed (measure [{:seq 6 :baseline-seq 5 :confirmed ["c1"]}
                                           {:seq 7 :baseline-seq 5 :findings [{:claim-id "c1" :claim "false"}]}])))
        "a clause a reading refuted was corrected")))

(deftest a-person-answering-a-design-ask-orders-the-edit-that-carries-it-out
  ;; Seen live (fcb9d9): entry 37 carried out the answer to entry 36's question and read as a weakening.
  (let [design  (fn [n s & [sup]]
                  (cond-> {:format :design :seq n
                           :model {:claims [{:id "link" :statement s :falsified-by "x"}]}}
                    sup (assoc :supersedes {:seq sup :why "Clickable once complete"})))
        entries [(design 35 "It is removed or rendered as its link.") (design 37 "It is rendered as its link." 35)]
        ask     {:seq 36 :design-seq 35 :run-id "r" :asks "Either removed while streaming, or a link?"}
        measure (fn [j ledger]
                  (:retreats (measured-by-hand (merge {:entries entries :rows [{:seq 35} {:seq 37}]} ledger)
                                               :design (last entries) [] [j])))
        about   (assoc ask :asks-about ["link#1"])]
    (is (= [:requested] (map retreat/retreat-class (measure about {})))
        "ordered, and the question's `either` is no repair the edit went past")
    (is (= [:unasked] (map retreat/retreat-class (measure ask {}))) "a question about no id governs none")
    (is (= [:unasked] (map retreat/retreat-class
                           (measure about {:rows [{:seq 35} {:seq 37 :amended-by "a-run"}]})))
        "a run's edit carries out no answer nobody gave")
    (is (= [:requested] (map retreat/retreat-class
                             (measure (assoc about :seq 34)
                                      {:rows [{:seq 35} {:seq 37 :amended-by "a-run"}] :answers [36]}))))))

(deftest a-baseline-amender-is-told-what-earlier-entries-gave-up
  ;; Seen live (c8bb86): one run dropped a module as absent; a later one proved it present, removed
  ;; that premise, and nobody restored the module.
  (let [module  (fn [id] {:id id :module (str id " reads the store") :hides "h"})
        entries [{:seq 12 :modules [(module "inspector") (module "store")] :shape "s"}
                 {:seq 19 :modules [(module "store")] :supersedes {:seq 12 :why "w"}}
                 {:seq 96 :modules [(module "store")] :supersedes {:seq 19 :why "w"}}]
        gone    (with-redefs [ws/read-ws      (fn [_ _] {:entries [{:seq 12} {:seq 19 :amended-by "run-78"} {:seq 96}]})
                              ws/entry-at-seq (fn [_ _ n] (some #(when (= n (:seq %)) %) entries))]
                  (#'record/given-up-before :nido "ws-1" (last entries)))
        block   (#'record/given-up-block gone {:after 19 :retreats [{:what :narrowed :id "c1" :detail "claim c1 lost a clause"}
                                                                    {:what :module-dropped :id "inspector" :detail "twice"}]})]
    (is (= {"inspector" {:seq 12 :next 19 :by "run-78" :text "inspector reads the store"}} gone)
        "further back than the entry the record supersedes, with who dropped it")
    (is (str/includes? block "[inspector] last held at entry 12, dropped by run-78 at entry 19: inspector reads the store"))
    (is (str/includes? block "since entry 19: narrowed — claim c1 lost a clause"))
    (is (not (str/includes? block "twice")) "a dropped subject is said once")
    (is (str/includes? (record/amend-prompt {:baseline (last entries) :findings [{:claim-id "store" :claim "x"}]
                                             :out-path "/o" :given-up gone})
                       "WHAT THIS BASELINE GAVE UP BEFORE"))
    (is (str/includes? (#'record/given-up-block (assoc gone :slow-read {:seq 12 :next 19 :by :hand :text "t"})
                                                {:after 19 :retreats [{:what :narrowed :id "c1" :detail "d"}]})
                       "[:slow-read] last held at entry 12, dropped by hand at entry 19: t")
        "an observation's keyword id beside a module's string id")
    (is (= #{"inspector" :slow-read}
           (with-redefs [ws/read-ws      (fn [_ _] {:entries []})
                         ws/entry-at-seq (fn [_ _ n] (when (= 12 n) (assoc (first entries) :health [{:id :slow-read}])))]
             (set (keys (#'record/given-up-before :nido "ws-1" (second entries)))))))
    (is (nil? (#'record/given-up-block {} nil)))))

(deftest a-round-names-the-subjects-it-asks-again-only-for-their-context
  ;; Watched: a claim confirmed and then refuted at one tree on the same words read as a bare
  ;; refutation, with nothing naming the sibling amendment that reopened it.
  (let [knock-ons {"strata-placement" {:ws-id "ws-1" :seq 19 :moved ["parse-artifacts"]}
                   "settled-anyway"   {:ws-id "ws-1" :seq 19 :moved ["parse-artifacts"]}}]
    (is (= [{:id "strata-placement" :seq 19 :ws-id "ws-1" :moved ["parse-artifacts"]}]
           (#'record/knock-on-rows knock-ons #{"strata-placement" "parse-artifacts"}))
        "only what the round asks: a knock-on it did not put to the judge was read by nobody")
    (is (= [] (#'record/knock-on-rows {} #{"strata-placement"})))))

(deftest a-report-says-what-the-run-continued
  (let [report {:rounds [{:round 1 :phases [{:phase "judge"
                                             :paired-with [{:id "a" :seq 34 :ws-id "w"} {:id "b" :seq 34 :ws-id "w"}]
                                             :continues [{:run-id "baseline-loop-dead" :status "interrupted"}]}
                                            {:phase "amend"}]}
                         {:round 2 :phases [{:phase "judge"
                                             :paired-with [{:id "c" :seq 50 :ws-id "w"}]
                                             :contradicts-read-once [{:id "shape" :seq 154 :ws-id "w"}]}]}]}]
    (is (= {:paired {34 ["a" "b"] 50 ["c"]}
            :contradicted [{:id "shape" :seq 154}]
            :continues [{:run-id "baseline-loop-dead" :status "interrupted"}]}
           (record/continued report))
        "read off the report, so a finished run's headline says it as the run did"))
  (is (= {} (record/continued {:rounds [{:round 1 :phases [{:phase "judge"}]}]}))))

(deftest the-subject-at-start-says-what-the-run-was-pointed-at-and-what-stood-beside-it
  ;; Watched: a run named entry 4 while entry 6, from a run interrupted a minute earlier,
  ;; already superseded it; the report's :target held {cwd, base nil, files []}, and the
  ;; forked lineage — 6 left with no review naming it — was readable only from entry mtimes.
  (let [entries {4 {:format :baseline :seq 4}
                 6 {:format :baseline :seq 6 :supersedes {:seq 4 :why "reworded"}}}
        latest  (fn [kind] (fn [_ _ k] (when (= kind k) (get entries 6))))]
    (with-redefs [ws/latest-entry  (latest :baseline)
                  ws/entry-at-seq  (fn [_ _ n] (get entries n))]
      (is (= {:seq 4 :named? true :newest-at-start 6
              :skipped {:seq 6 :supersedes-subject? true}}
             (record/subject-at-start [:nido "ws-1"] :baseline (get entries 4)))
          "a named run pointed past a superseding entry forks the lineage, and the report says so")
      (is (= {:seq 6 :named? false :newest-at-start 6}
             (record/subject-at-start [:nido "ws-1"] :baseline nil))
          "an unnamed run starts on the newest, and skips nothing")))
  (let [entries {4 {:format :baseline :seq 4}
                 6 {:format :baseline :seq 6}}]
    (with-redefs [ws/latest-entry (fn [_ _ k] (when (= :baseline k) (get entries 6)))
                  ws/entry-at-seq (fn [_ _ n] (get entries n))]
      (is (= {:seq 6 :supersedes-subject? false}
             (:skipped (record/subject-at-start [:nido "ws-1"] :baseline (get entries 4))))
          "a newer baseline of another area is a neighbour, not a skipped amendment")))
  (is (nil? (record/subject-at-start nil :baseline nil)) "no ledger, nothing to say")
  (with-redefs [ws/latest-entry (constantly nil)]
    (is (nil? (record/subject-at-start [:nido "ws-1"] :design nil)) "no entry of the kind")))

(deftest the-subject-at-start-says-when-the-standing-design-cites-an-older-baseline
  ;; Watched: design entry 28 cited baseline 21; the run judged 29, which 24, 26 and 29 had
  ;; superseded 21 to reach, and neither the report nor the headline said the premise had moved.
  (let [latest (fn [baseline design] (fn [_ _ k] (case k :baseline baseline :design design nil)))]
    (with-redefs [ws/latest-entry (latest {:format :baseline :seq 29}
                                          {:format :design :seq 28 :baseline {:seq 21 :relation :revisit}})]
      (is (= {:design-seq 28 :cites 21 :moved? true}
             (:premise (record/subject-at-start [:nido "ws-1"] :baseline nil)))
          "the design was decided on a reading this run no longer judges — its re-citation is owed"))
    (with-redefs [ws/latest-entry (latest {:format :baseline :seq 21}
                                          {:format :design :seq 28 :baseline {:seq 21}})]
      (is (= {:design-seq 28 :cites 21}
             (:premise (record/subject-at-start [:nido "ws-1"] :baseline nil)))
          "a design citing the judged baseline has not moved, and says so without a flag"))
    (with-redefs [ws/latest-entry (latest {:format :baseline :seq 29} nil)]
      (is (nil? (:premise (record/subject-at-start [:nido "ws-1"] :baseline nil)))
          "no design stands, so no premise to have moved"))
    (with-redefs [ws/latest-entry (latest {:format :baseline :seq 29}
                                          {:format :design :seq 28 :baseline {:seq 21}})]
      (is (nil? (:premise (record/subject-at-start [:nido "ws-1"] :design nil)))
          "a design run's subject is the design; the premise question is the baseline run's"))))

(deftest a-later-round-that-read-an-identity-is-named
  (let [rep {:rounds [{:round 1 :phases [{:phase "judge" :identity-unreadable "stale"}]}
                      {:round 2 :phases [{:phase "judge" :code-identity "d54d8bc5"}]}]}]
    (is (= 2 (record/readable-from rep)))
    (is (nil? (record/readable-from (update rep :rounds pop))) "none read after it")
    (is (nil? (record/readable-from {:rounds [{:round 1 :phases [{:phase "judge" :code-identity "x"}]}]})))))

(deftest a-dispute-ends-re-reported-unchecked-or-withdrawn
  ;; structure-deadline: the report said a dispute was raised and never how the next round
  ;; settled it — withdrawal was only a finding's absence.
  (let [ended (fn [c] (#'record/dispute-endings :key
                       {:iter 2 :history [{:iter 1 :disputes [{:key "a" :claim "a"} {:key "b" :claim "b"}
                                                               {:key "c" :claim "c"}]}]}
                       c))]
    (is (= [{:claim "a" :ended "re-reported"} {:claim "b" :ended "unchecked"} {:claim "c" :ended "withdrawn"}]
           (ended {:findings [{:key "a"}] :record {:unchecked [{:id "b"}]}})))
    (is (nil? (#'record/dispute-endings :key {:iter 2 :history [{:iter 1 :disputes []}]} {})))))

(deftest a-judge-answers-only-the-disputes-it-can-still-end
  ;; Watched: an R1 dispute on a claim R2 ended, and R3 and R4 then settled, was put to every judge
  ;; through R6, which withdrew it again each time because the claim was no longer its subject.
  (let [d       (fn [k] {:key k :claim (pr-str k) :because "no"})
        history [{:iter 1 :disputes [(d [:claim-id "old"])]}
                 {:iter 2 :disputes [(d [:claim-id "a"]) (d [:claim-id "settled"]) (d [:blocks :goal-served])
                                     (d [:check :decomposable :claims ["a" "settled"]])
                                     (d [:check :goal-served :claims ["settled"]])]}
                 {:iter 2 :disputes [(d [:claim-id "quiet"])] :quiet true}]
        keys-of #(mapv :key (record/disputes-for-judge history 3 %))]
    (is (= [[:claim-id "a"] [:blocks :goal-served] [:check :decomposable :claims ["a" "settled"]]]
           (keys-of #{"a"}))
        "a dispute the round before raised reaches the judge while any claim it names is asked; one
         under no claim always does — an earlier round's was ended already, and one about a claim
         the judge may not rule on is one it can neither withdraw nor re-report")
    (is (= 5 (count (keys-of nil))) "a round that names no subjects retires nothing")
    (is (= [] (record/disputes-for-judge [(first history) {:iter 2 :disputes [] :quiet true}] 3 nil))
        "the round after a quiet one is put none: the quiet round's judge already answered the
         disputes before it, and a quiet round raises none")))

(deftest figures-separate-repairs-from-reversals-and-count-clause-flips
  ;; Watched: a run's flip-rate read 0/23 while R1 held phase-1#2 and R2 ruled it false, and its
  ;; :overturns counted confirmed repairs of restated claims with the judges reversing themselves.
  (let [r  (fn [n & {:as more}] (merge {:format :design-decision :seq n :design-seq 1
                                        :code-identity "t" :recommend :amend} more))
        es [(r 1 :overturns [{:id "a" :seq 9 :ws-id "w" :restated? false}
                             {:id "b" :seq 9 :ws-id "w" :restated? true}
                             {:id "c" :seq 9 :ws-id "w"}]
               :clause-readings {"p#2" {:ruling :held :text "one profile."}
                                 "p#3" {:ruling :false :text "no re-read."}})
            (r 2 :clause-readings {"p#2" {:ruling :false :text "one profile."}
                                   "p#3" {:ruling :false :text "no re-read."}}
               :contradicts-held-clause [{:clause "p#2" :seq 1}])
            (r 3 :clause-readings {"p#2" {:ruling :held :text "two profiles."}})]
        f  (record/run-figures es nil nil {2 #{"b"}})]
    (is (= {"a" 1} (:reversals f)) "only a confirmation of the same words is the judges disagreeing")
    (is (= {"b" 1} (:repairs f)) "a confirmation of words the run restated is a repair confirmed")
    (is (not-any? #(contains? (% f) "c") [:reversals :repairs])
        "a row from before :restated? was carried says neither, and is counted as neither")
    (is (= {"p#2" 1} (:contradicted-clauses f)))
    (is (= {:flips 1 :pairs 2} (:clause-flip-rate f))
        "p#2 held then false flips, p#3 false twice does not, and p#2 over new words pairs with nothing")
    (is (nil? (:clause-flip-rate (record/run-figures (mapv #(assoc % :code-identity (str "t" (:seq %))) es))))
        "rulings at different trees are not the same reading repeated")))

(deftest an-answered-overturn-is-neither-a-reversal-nor-a-repair
  (let [rows [{:id "a" :seq 9 :ws-id "w" :restated? false :answered? true}
              {:id "b" :seq 9 :ws-id "w" :restated? false}]
        r    (fn [n] {:format :design-decision :seq n :design-seq 1 :recommend :amend :overturns rows})
        f    (record/run-figures [(r 1) (r 2)] nil nil {3 #{"a"}})]
    (is (= [{"a" 1} {"b" 1} {"b" 2} nil] ((juxt :answered :reversals :reversal-rounds :repairs) f))
        "each earlier finding answered is counted once, however many rounds report it")))

(deftest only-a-persons-own-word-is-a-persons-answer
  (let [entries {:blocker-answered [{:seq 3 :blocker-seq 2 :summary "yes"}
                                    {:seq 5 :blocker-seq 4 :summary "withdrawn" :by :nido}
                                    {:seq 7 :blocker-seq 6 :summary "done" :act {:seq 6}}]
                 :design-approved  [{:seq 8} {:seq 9 :carried true}]}]
    (with-redefs [ws/entries-of   (fn [_ _ kind] (get entries kind))
                  ws/entry-at-seq (constantly nil)]
      (is (= [3 8] (#'record/person-answers :brian "ws-1"))))))

(deftest figures-count-each-earlier-finding-overturned-once
  ;; Watched: :repairs {highlight-from-server-page-ranges 3} for one earlier-run repair confirmed in
  ;; three rounds (1075e0/1.1); :reversals {membership-from-decisions 5} for one disagreement with
  ;; an earlier run's judge, read five times (e17226/1.2).
  (let [r  (fn [n overturns] {:format :design-decision :seq n :design-seq 1 :code-identity "t"
                              :recommend :amend :overturns overturns})
        es [(r 1 [{:id "a" :seq 20 :restated? true} {:id "m" :seq 44 :restated? false}])
            (r 2 [{:id "a" :seq 20 :restated? true} {:id "m" :seq 44 :restated? false}])
            (r 3 [{:id "a" :seq 20 :restated? true} {:id "m" :seq 44 :restated? false}
                  {:id "m" :seq 50 :restated? false}])]
        f  (record/run-figures es nil nil {9 #{"a"}})]
    (is (= {"a" 1} (:repairs f)) "one earlier finding repaired is one repair, however many rounds confirm it")
    (is (= {"m" 2} (:reversals f)) "each earlier finding reversed once, by its seq")
    (is (= {"m" 4} (:reversal-rounds f)) "the rounds the reversals were held in, said apart")))

(deftest a-restatement-the-run-did-not-make-is-not-its-repair
  ;; Watched: :repairs counted four ids at 4 where the run's only amendment changed
  ;; section-summaries (cd4fca/1.3) — restatements by earlier runs, confirmed here.
  (let [es [{:format :design-decision :seq 1 :design-seq 1 :recommend :proceed
             :overturns [{:id "earlier" :seq 3 :restated? true} {:id "mine" :seq 3 :restated? true}]}]]
    (is (= {"mine" 1} (:repairs (record/run-figures es nil nil {5 #{"mine"}})))
        "only an id the run's own amendment changed")
    (is (nil? (:repairs (record/run-figures es)))
        "a run not known to have amended anything repaired nothing")))

(deftest a-tool-failure-stands-only-on-a-failed-call-in-the-judges-stream
  ;; Watched: a judge marked digest-is-gnu-listing unchecked for a tool failure with no shasum call
  ;; anywhere in its transcript — a refusal it predicted — and the cause took the subject out of
  ;; pairing and away from its amender.
  (let [dir    (fs/create-temp-dir)
        quiet  (str (fs/path dir "quiet.log"))
        failed (str (fs/path dir "failed.log"))
        json   (baseline-json {:verdict "sufficient" :reason "r" :confirmed [] :findings []
                               :unchecked [{:id "digest" :reason "the shell runs only jj and grep"
                                            :cause "tool-failure"}]})
        parse  #(record/parse-baseline-review % 3)]
    (try
      (spit quiet "exec\n/bin/zsh -lc 'rg x' in /t\n succeeded in 0ms:\n")
      (spit failed "exec\n/bin/zsh -lc 'shasum -a 256 f' in /t\n exited 127 in 3ms:\n")
      (is (= [{:id "digest" :reason "the shell runs only jj and grep"}]
             (:unchecked (#'record/judged {:ok json :log-path quiet :judged-by codex} parse)))
          "a failure the stream does not show is the judge's prediction, read as plain unchecked")
      (is (= [{:id "digest" :reason "the shell runs only jj and grep" :tool-failure true}]
             (:unchecked (#'record/judged {:ok json :log-path failed :judged-by codex} parse)))
          "a call the judge made and saw fail is what the cause is for")
      (finally (fs/delete-tree dir)))))

(deftest a-judgement-keeps-the-reads-its-judge-was-refused-whatever-it-ruled
  ;; BR-7085 (brian ws-20261116-325d89, entry 225): claude was refused every read of the second
  ;; repo's worktree, said so only in prose, and the decision was titled a plain proceed.
  (let [dir   (fs/create-temp-dir)
        log   (str (fs/path dir "claude.log"))
        clean (str (fs/path dir "clean.log"))
        path  "/home/me/Code/document-service-br-7085/src/document_service/html_math.clj"
        json  (baseline-json {:verdict "sufficient" :reason "r" :confirmed [] :findings []})
        parse #(record/parse-baseline-review % 3)
        claude {:reviewer :claude}]
    (try
      (spit log (str (json/generate-string
                      {:type "result" :is_error false
                       :permission_denials [{:tool_name "Read" :tool_input {:file_path path}}
                                            {:tool_name "Bash" :tool_input {:command "ls"}}]})
                     "\n"))
      (spit clean (str (json/generate-string {:type "result" :is_error false}) "\n"))
      (is (= [path] (:refused-reads (#'record/judged {:ok json :log-path log :judged-by claude} parse)))
          "kept from the stream although the judge ruled sufficient and named no unchecked")
      (is (not (contains? (#'record/judged {:ok json :log-path clean :judged-by claude} parse)
                          :refused-reads))
          "absent when nothing was refused, so the closed schema sees no empty vector")
      (is (not (contains? (#'record/judged {:ok json :log-path log :judged-by codex} parse)
                          :refused-reads))
          "codex reads the whole disk; a claude-shaped log under its name refuses nothing")
      (finally (fs/delete-tree dir)))))

(deftest a-tool-failure-does-not-clear-a-confirmation-read-once
  ;; Watched: claude confirmed pdfbox-render once; codex, whose sandbox refused clj-nrepl-eval, left
  ;; it unchecked for a tool failure, which cleared the second reading it was owed. Only another
  ;; claim's read-once kept the run going to the round where claude refuted it by grep.
  (let [failed {:format :baseline-review
                :unchecked [{:id "pdfbox-render" :reason "clj-nrepl-eval failed" :tool-failure true}]}]
    (is (= ["pdfbox-render"]
           (:read-once (#'record/with-readings failed (constantly true)
                                               {:carried {"pdfbox-render" {:ruling :holds :judged-by {:reviewer :claude}
                                                                           :first-reading true}}
                                                :asked ["pdfbox-render"]})))
        "a carried first reading is still owed its second: the other judge does not share the tools that failed")
    (is (= ["pdfbox-render"]
           (:read-once (#'record/with-readings (assoc failed :code-identity "t" :judged-by codex)
                                               (constantly true)
                                               {:standing {"pdfbox-render" {:seq 8 :ws-id "w" :judged-by {:reviewer :claude}}}
                                                :single ["pdfbox-render"]
                                                :asked ["pdfbox-render"]})))
        "nor is a confirmation standing on the ledger on one reading")))

(deftest an-unchecked-claim-whose-every-clause-held-is-no-ruling
  ;; Watched: codex marked pdfbox-render unchecked for a tool failure while ruling all three of its
  ;; clauses held, with evidence and searches — and the claim-level word was taken.
  (let [owed {"p" [{:key "p#1" :text "It renders." :field :statement :search? false}
                   {:key "p#2" :text "It crops." :field :statement :search? false}]
              "q" [{:key "q#1" :text "It costs." :field :statement :search? false}
                   {:key "q#2" :text "It scales." :field :statement :search? false}]}
        r    (#'record/held-to-clauses
              {:unchecked [{:id "p" :reason "eval failed" :tool-failure true}
                           {:id "q" :reason "needs a measurement"}]
               :clause-rulings {"p#1" {:ruling :held :evidence ["a.clj:1"] :search ""}
                                "p#2" {:ruling :held :evidence ["a.clj:2"] :search ""}
                                "q#1" {:ruling :held :evidence ["a.clj:3"] :search ""}}}
              owed)]
    (is (= ["p"] (:unruled r)) "read true and unreadable at once is neither, and the round is asked again")
    (is (= ["p"] (:unchecked-over-held r)) "and the reader is told why it is unruled")
    (is (= [{:id "q" :reason "needs a measurement"}] (:unchecked r))
        "a claim with a clause it could not hold is an ordinary unchecked")
    (is (report/validate-event :baseline-review (assoc r :format :baseline-review :verdict :sufficient
                                                       :reason "r" :baseline-seq 1))
        "and the ledger takes it")))

(deftest an-unchecked-claim-out-of-the-codes-reach-stays-unchecked-over-held-clauses
  ;; design-loop-7d596499: codex held every clause of answers-are-the-record and called the claim
  ;; unchecked because its motivating measurement (70 vs 82 entities) is no fact of the tree. Made
  ;; :unruled, it was asked again by each of codex's 13 readings and the run circled for 25 rounds.
  (let [owed {"q" [{:key "q#1" :text "It stores." :field :statement :search? false}
                   {:key "q#2" :text "Twice gave 70 and 82." :field :statement :search? false}]}
        r    (#'record/held-to-clauses
              {:unchecked [{:id "q" :reason "the measurement cannot be verified from this tree"}]
               :clause-rulings {"q#1" {:ruling :held :evidence ["a.clj:1"] :search ""}
                                "q#2" {:ruling :held :evidence ["a.clj:2"] :search ""}}}
              owed)]
    (is (nil? (:unruled r)) "a judge that held what it could read and named the rest out of reach has ruled")
    (is (nil? (:unchecked-over-held r)))
    (is (= ["q"] (map :id (:unchecked r))) "the claim is unchecked, as the judge said")))

(deftest a-claim-out-of-the-codes-reach-over-held-clauses-reaches-its-amender-on-the-second-reading
  ;; baseline-loop-fbd8e50f, -158624a7, -7ac1486f: priority-overloaded held on both of its code
  ;; clauses and called unchecked out-of-code, round after round. Voided to :unruled, it never read
  ;; unchecked, so the amender was never handed it; a person dropped the data sentence after the run.
  (let [owed    {"p" [{:key "p#1" :text "Priority sorts the queue." :field :statement :search? false}
                      {:key "p#2" :text "The Task Database has no Review rank." :field :statement :search? false}]}
        reading (fn [reason]
                  (merge {:format :baseline-review :verdict :sufficient :confirmed [] :findings []}
                         (#'record/held-to-clauses
                          {:unchecked [{:id "p" :reason reason}]
                           :clause-rulings {"p#1" {:ruling :held :evidence ["queue.clj:12"] :search ""}
                                            "p#2" {:ruling :held :evidence ["schema.clj:40"] :search ""}}}
                          owed)))
        once    (reading "the Task Database's properties are data, not code")
        twice   (reading "a Notion schema is no fact of this tree")]
    (is (= [] (record/unsettled-findings once (record/unchecked-running [once])))
        "one reading out of reach is a judge that could not reach it this time")
    (is (= [{:claim-id "p" :unsettled 2
             :reasons ["the Task Database's properties are data, not code"
                       "a Notion schema is no fact of this tree"]}]
           (map #(select-keys % [:claim-id :unsettled :reasons])
                (record/unsettled-findings twice (record/unchecked-running [once twice]))))
        "the second hands it to the amender, which can reword or drop the sentence no tree shows")))

(deftest a-reader-that-cannot-execute-is-marked-when-it-withdraws-an-observation
  ;; Watched: codex observed exit 127 by sourcing ci/lib.sh; claude, whose shell runs only jj and
  ;; grep, later refuted the same clause by reasoning from the record, and only an amender's dispute
  ;; restored it.
  (let [held (#'record/held-clauses
              [{:seq 3 :judged-by {:reviewer :codex :executes? true}
                :clause-readings {"swallowed#2" {:ruling :held :text "errors are swallowed." :observed true}}}
               {:seq 4 :judged-by {:reviewer :claude :executes? false}
                :clause-readings {"lib#1" {:ruling :held :text "it calls sha256sum."}}}])
        read (fn [judge] (#'record/with-readings
                          {:format :baseline-review :judged-by judge
                           :clause-readings {"swallowed#2" {:ruling :false :text "errors are swallowed."}
                                             "lib#1"       {:ruling :false :text "it calls sha256sum."}}}
                          (constantly false) {:held held}))
        r    (read {:reviewer :claude :executes? false})]
    (is (= [{:clause "lib#1" :seq 4} {:clause "swallowed#2" :seq 3 :by-inference true}]
           (:contradicts-held-clause r))
        "an inference against an observation is marked; one against another inference is not")
    (is (not-any? :by-inference (:contradicts-held-clause (read {:reviewer :codex :executes? true})))
        "a reader that can run the command has observed as much as the one it contradicts")
    (is (report/validate-event :baseline-review (assoc r :verdict :sufficient :reason "r" :baseline-seq 1))
        "and the ledger takes it")))

(deftest a-reader-that-cannot-execute-refuting-a-file-read-is-not-marked-as-inference
  ;; Watched (f0c3f2): every round-2 withdrawal was marked :by-inference though each rested on
  ;; file reads on both sides; the mark was the judge's, not the clause's.
  (let [held (#'record/held-clauses
              [{:seq 3 :judged-by {:reviewer :codex :executes? true}
                :clause-readings {"read#1" {:ruling :held :text "it sorts by rank."}
                                  "ran#1"  {:ruling :held :text "it exits 0." :observed true}}}])
        r    (#'record/with-readings
              {:format :baseline-review :judged-by {:reviewer :claude :executes? false}
               :clause-readings {"read#1" {:ruling :false :text "it sorts by rank."}
                                 "ran#1"  {:ruling :false :text "it exits 0."}}}
              (constantly false) {:held held})]
    (is (= [{:clause "ran#1" :seq 3 :by-inference true} {:clause "read#1" :seq 3}]
           (:contradicts-held-clause r))
        "a file read against a file read is two readings; against a command's outcome, an inference")))

(deftest a-clause-held-citing-no-file-line-is-kept-as-observed
  (let [owed {"c" [{:key "c#1" :text "Sourcing exits 127." :field :statement :search? false}
                   {:key "c#2" :text "It reads once." :field :statement :search? false}]}
        r    (#'record/held-to-clauses
              {:clause-rulings {"c#1" {:ruling :held :evidence ["ci/lib.sh:12" "PATH=/usr/bin:/bin sourcing exits 127"] :search ""}
                                "c#2" {:ruling :held :evidence ["a.clj:1"] :search ""}}}
              owed)]
    (is (:observed (get-in r [:clause-readings "c#1"])) "evidence beyond the tree is what a command showed")
    (is (not (contains? (get-in r [:clause-readings "c#2"]) :observed)) "a file:line is a reading")
    (is (not (contains? (get-in (#'record/held-to-clauses
                                 {:findings [{:claim-id "c" :cites ["x"] :claim "no"}]
                                  :clause-rulings {"c#1" {:ruling :false :evidence ["the record's open notes"] :search ""}}}
                                 owed)
                                [:clause-readings "c#1"])
                        :observed))
        "a refutation citing the record is no observation: the judge read it")))

(deftest a-reader-that-cannot-execute-is-handed-what-an-executing-one-observed
  (let [ctx  {:carry {:quiet {:seq 7 :trace "/runs/r/baseline-review-round-3.log"
                              :read {"lib" {:ruling :holds :judged-by {:reviewer :codex :executes? true}
                                            :at ["ci/lib.sh:12" "PATH=/usr/bin:/bin sourcing exits 127"]}
                                     "tag" {:ruling :holds :judged-by {:reviewer :claude :executes? false}
                                            :at ["ci/tag.sh:3"]}}}}}
        got  (#'record/executed-readings ctx {:seq 7} :claude)
        text (#'record/executed-block got)]
    (is (= {:trace "/runs/r/baseline-review-round-3.log"
            :read {"lib" {:ruling :holds :at ["ci/lib.sh:12" "PATH=/usr/bin:/bin sourcing exits 127"]}}}
           got)
        "only what a judge that could run commands read, with the transcript it ran them in")
    (is (nil? (#'record/executed-readings ctx {:seq 7} :codex))
        "a reader that can run commands observes for itself, and stays cold")
    (is (nil? (#'record/executed-readings ctx {:seq 8} :claude))
        "readings of another record are not this one's")
    (is (str/includes? text "/runs/r/baseline-review-round-3.log") "the transcript is named, to be read")
    (is (str/includes? text "- [lib] holds: ci/lib.sh:12; PATH=/usr/bin:/bin sourcing exits 127"))
    (is (nil? (#'record/executed-block nil)))))

(deftest a-second-reading-carries-what-the-first-was-and-where-it-read
  (let [record {:format :baseline-review :judged-by {:reviewer :codex :executes? true}
                :confirmed ["lib"] :checked-at {"lib" ["ci/lib.sh:12"]} :first-reading ["lib"]}
        ctx    (#'record/second-reading {:iter 3 :config {:run-id "run-1"}} {:seq 7} record)
        q      (get-in ctx [:carry :quiet])]
    (is (= {:ruling :holds :judged-by {:reviewer :codex :executes? true}
            :first-reading true :at ["ci/lib.sh:12"]}
           (get-in q [:read "lib"]))
        "the next round needs to know it was a first reading, and a non-executing reader where it was read")
    (is (str/ends-with? (:trace q) "run-1/baseline-review-round-3.log")
        "the transcript is the round's own log")))

;; ── Holding an amendment to what a person granted or wrote ─────────────────

(deftest a-person-written-record-names-its-claims-and-its-why-is-not-amend-authority
  ;; Watched (ws-20261013-9d71b9): on the person's own record the judge read "what changed since it:
  ;; none" and narrowed it as a derivable repair. (0dca52): a carried :why saying "every mobile
  ;; response" was cited as authority to widen a claim the same record scoped to two routes.
  (let [mine   (assoc design :model {:claims [{:id "routes" :statement "Two routes respond."}
                                                  {:id "paired" :statement "The fields are paired."}]})
        ledger {24 (assoc mine :seq 24)
                30 (assoc mine :seq 30 :supersedes {:seq 24 :why "every mobile response"})}
        a      (answered-over ledger 30)
        p      (record/design-prompt {:design (get ledger 30) :answers a})
        ids    ["routes" "paired"]]
    (is (= (set ids) (set (:authored a))) "every claim of a record a person wrote is theirs")
    (is (str/includes? p (str "WRITTEN BY A PERSON: " (str/join ", " (map #(str "[" % "]") (sort ids)))))
        "the judge is told by id which claims narrowing is the person's scope")
    (is (str/includes? p "The disagreement goes to asks, never to amend")
        "a :why disagreeing with its own record's claims is a question, not an order")
    (is (not (str/includes? (record/design-prompt {:design (get ledger 30)}) "WRITTEN BY A PERSON"))
        "with no claim a person wrote, nothing is named")))

(deftest a-claim-a-person-wrote-stays-theirs-through-an-amenders-record
  ;; Watched (ws-20261018-d14cab): a round put a person's claim back on the record it appended, and
  ;; the next amender narrowed it unheld, the guard reading authorship off that record's stamp.
  (let [mine    {:id "versioned" :statement "Every read of the graph is versioned." :read-at ["a.clj:1"]}
        theirs  {:id "cached" :statement "Reads are cached."}
        ledger  {20 {:format :design :seq 20 :model {:claims [mine theirs]}}
                 24 {:format :design :seq 24 :supersedes {:seq 20 :why "the person's scope"}
                     :model {:claims [mine theirs]}}
                 30 {:format :design :seq 30 :supersedes {:seq 24}
                     :model {:claims [(assoc mine :read-at ["a.clj:9"])
                                      (assoc theirs :statement "Reads are cached per session.")]}}}]
    (is (= #{"versioned"} (:authored (answered-over ledger 30 :amended #{30})))
        "a claim committing to what the person wrote is theirs whatever record carries it; one the amender reworded is not")
    (is (nil? (:authored (answered-over ledger 30 :amended #{20 24 30})))
        "with no person in the chain, nothing is theirs")))

(deftest a-repair-widening-an-enumerated-scope-is-the-person-s
  ;; Watched (ws-20261013-607fd9): an either/or repair's wider side broke the intent's named list,
  ;; and the amender took it; four rounds circled on it.
  (let [p (record/design-prompt {:design design})]
    (is (str/includes? p "A repair that widens a scope the intent lists by name"))
    (is (str/includes? p "offer only those inside it"))))

(def ^:private person-design
  {:format :design :seq 48
   :model {:claims [{:id "paired" :statement "Old and new fields ship side by side. On per-course routes and /analytics only."}
                    {:id "keyed" :statement "Every goal is keyed on its course."}]}})

(defn- restated [d id text]
  (update-in d [:model :claims] (fn [cs] (mapv #(if (= id (:id %)) (assoc % :statement text) %) cs))))

(deftest an-amendment-is-held-to-what-a-person-granted-or-wrote
  (let [moves  #(#'record/person-moves %1 %2 person-design %3 nil)
        holds  (fn [& ids] {:grant-holds (into {} (for [{:keys [id statement]} (get-in person-design [:model :claims])
                                                        :when (some #{id} ids)]
                                                    [id (#'record/clauses statement)]))})]
    (testing "a claim a grant holds at its text, changed"
      (let [r (restated person-design "paired" "Old and new fields ship side by side. On per-course routes, /analytics and /progress-goals.")]
        (is (= [{:id "paired" :held :granted}]
               (map #(select-keys % [:id :held]) (moves (holds "paired" "keyed") nil r)))
            "which reader drew the round no longer decides whether the widening is asked")
        (is (nil? (moves (holds "keyed") nil r))
            "a claim the grant does not hold is the amender's to repair")
        (is (nil? (moves (holds "paired" "keyed") nil person-design))
            "nothing moved, nothing held")))
    (testing "a claim changed since the grant is no longer held at the granted text"
      (let [prev (restated person-design "keyed" "A goal is keyed on its course.")
            r    (restated person-design "keyed" "A goal is keyed on its course and its term.")]
        (is (nil? (#'record/person-moves (holds "keyed") nil prev person-design nil))
            "restoring the granted text is no move")
        (is (nil? (#'record/person-moves (holds "keyed") nil prev r nil))
            "repairing text nobody granted is no move")))
    (testing "a claim of a person-written record, narrowed"
      (let [r (restated person-design "keyed" "Every goal is keyed on its course, except a draft goal.")]
        (is (= [{:id "keyed" :held :authored}]
               (map #(select-keys % [:id :held]) (moves {:authored #{"paired" "keyed"}} nil r)))
            "an exception added to what a person wrote is their scope, whoever ordered it")
        (is (nil? (moves {} nil r)) "an amender's record narrowed is a retreat, reported elsewhere")
        (is (nil? (moves {:authored #{"paired"}} nil r)) "a claim an amender wrote, narrowed, is no person's")
        (is (nil? (moves {:authored #{"paired" "keyed"}} nil
                         (assoc r :held-changes [{:clause "keyed#1" :as :applies-answer :answer 11}])))
            "declared as applying a person's answer, it goes to the next judge to rule, not back")))
    (testing "a granted clause a person wrote, reworded and declared as keeping its meaning"
      ;; held-changes-declared-and-judged: a declaration of either kind reaches the next judge; only
      ;; its ruling makes it a question, even where the authorship guard reads a narrowing.
      (let [r   (assoc (restated person-design "keyed" "Goals are keyed on their course.")
                       :held-changes [{:clause "keyed#1" :as :keeps-meaning}])
            who (assoc (holds "keyed") :authored #{"keyed"})]
        (is (seq (moves (assoc who :grant-holds {}) nil r))
            "no grant holds it, so the declaration is dropped and the narrowing stays the person's")
        (is (nil? (moves who nil r)) "the grant holds it, so the next judge rules the declaration")
        (is (= [{:clause "keyed#1" :as :keeps-meaning}]
               (:held-changes (#'record/declared-held-changes (:grant-holds who) person-design r)))
            "and the declaration stays on the amendment for that judge")
        (is (= [{:id "keyed"}] (#'record/asked-moves {} person-design r {:held ["keyed"] :repaired [] :clauses {}} #{}))
            "a question standing over a claim no grant holds is still the person's")
        (is (nil? (#'record/asked-moves (:grant-holds who) person-design r {:held ["keyed"] :repaired [] :clauses {}} #{}))
            "a question over a granted clause declared as keeping its meaning is the judge's to rule")))
    (testing "a scope the intent lists by name, widened"
      (let [intent {:goal "Pair the fields on per-course routes and /analytics."}
            r      (restated person-design "paired" "Old and new fields ship side by side. On per-course routes, /analytics and /progress-goals.")]
        (is (= [{:id "paired" :held :enumerated}]
               (map #(select-keys % [:id :held]) (moves {} intent r))))
        (is (str/includes? (:why (first (moves {} intent r))) "/progress-goals"))
        (is (nil? (moves {} {:goal "Pair the fields."} r))
            "an intent naming nothing lists no scope to widen")))
    (testing "a rewording that names no member the intent leaves out"
      ;; Design runs ended asked on carve-outs and 'whether or not' clauses held as widenings by
      ;; their wording alone, with the derivable repair reverted and handed to the person.
      (let [intent {:goal "Pair the fields on per-course routes and /analytics."}]
        (doseq [text ["Old and new fields ship side by side, whether or not a course has a term. On per-course routes and /analytics only."
                      "Old and new fields ship side by side, except on a draft or archived course. On per-course routes and /analytics only."
                      "Every old and new field ships side by side. On /analytics."]]
          (is (nil? (moves {} intent (restated person-design "paired" text))) text))))))

(deftest a-grant-holds-only-what-it-decided
  ;; ~30 design runs stopped asked on a derivable repair to a claim a session's own record carried
  ;; under its :granted, and the session wrote the refused repair itself within a minute.
  (let [claim  (fn [id text] {:id id :statement text})
        base   {:format :design :model {:claims [(claim "a" "A holds.") (claim "b" "B holds.") (claim "c" "C holds.")]}}
        ledger {10 (assoc base :seq 10)
                12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask
                    :asks "Should [c] cover drafts?" :asks-about ["c"]}
                14 (-> base (assoc :seq 14 :supersedes {:seq 10 :why "answered the scope" :granted "drafts too"})
                       (update-in [:model :claims] assoc 1 (claim "b" "B holds, by hand.")))}
        holds  #(set (keys (:grant-holds (answered-over %1 %2))))]
    (is (= #{"b"} (holds ledger 14))
        "a carried grant holds the claim it changed by hand — not the claim its answered question was about, nor what it only carried")
    (is (= {"b" ["B holds, by hand."]} (:grant-holds (answered-over ledger 14)))
        "and only the clauses it changed")
    (is (= #{"b"} (holds (assoc-in ledger [14 :supersedes :granted] "a stands; drafts too") 14))
        "a note naming a claim it did not change holds nothing more")
    (let [approved (assoc ledger 16 {:format :design-approved :seq 16 :design {:seq 10} :note "fine, but reword b"})
          carried  (assoc approved 18 (assoc (get ledger 14) :seq 18 :supersedes {:seq 10 :why "w" :granted "drafts too"}))]
      (is (= #{"a" "c"} (holds approved 10))
          "an approval holds every claim its note does not order changed")
      (is (= {"a" ["A holds."] "b" ["B holds, by hand."] "c" ["C holds."]}
             (:grant-holds (answered-over carried 18)))
          "a claim the carried grant did not decide is held by the approval above it, at the approved text")
      (is (= #{"c"} (#'record/grant-held (:grant-holds (answered-over approved 10))
                                         (-> (get ledger 10) (update-in [:model :claims] assoc 0 (claim "a" "A holds, since."))
                                             (update-in [:model :claims] assoc 1 (claim "b" "B holds, since.")))))
          "a claim no longer at the text a grant decided is not held")
      (testing "grants merge clause by clause: a narrower rewrite releases nothing an older grant holds"
        (let [two     {:format :design :seq 10 :model {:claims [(claim "x" "A holds. B holds.")]}}
              ledger  {10 two
                       16 {:format :design-approved :seq 16 :design {:seq 10}}
                       18 (assoc two :seq 18 :supersedes {:seq 10 :why "B becomes C" :granted "C, not B"}
                                 :model {:claims [(claim "x" "A holds. C holds.")]})}
              held    (:grant-holds (answered-over ledger 18))]
          (is (= #{"A holds." "C holds."} (set (filter #{"A holds." "C holds."} (get held "x"))))
              "the rewrite holds the clause it wrote, and the approval above it still holds the one it left")
          (is (= [{:id "x" :clauses ["x#1"]}]
                 (map #(select-keys % [:id :clauses])
                      (#'record/grant-covered held (get ledger 18)
                                              (assoc two :model {:claims [(claim "x" "A changed. C holds.")]}))))
              "so an undeclared change to the approved clause is the guard's to refuse")))
      (testing "a held clause stays held when another held clause of its claim changed"
        (let [holds {"x" ["A holds." "B holds."]}
              prev  {:format :design :model {:claims [(claim "x" "A holds. B changed.")]}}
              r     {:format :design :model {:claims [(claim "x" "A changed. B changed.")]}}]
          (is (= #{"x"} (#'record/grant-held holds prev)) "A is still stated as granted")
          (is (= {"x" [{:clause "x#1" :was "A holds."}]} (#'record/held-clause-changes holds prev r)))
          (is (= [{:id "x" :clauses ["x#1"]}] (map #(select-keys % [:id :clauses]) (#'record/grant-covered holds prev r)))
              "an undeclared change to it is refused, not let through"))))))

(def ^:private granted-ledger
  "Design 10 approved at 16 with a note ordering [b] changed: [a] and [c] are held at their text."
  (let [claim (fn [id text] {:id id :statement text})]
    {10 (assoc design :seq 10 :model {:claims [(claim "a" "A holds.") (claim "b" "B holds.") (claim "c" "C holds.")]})
     16 {:format :design-approved :seq 16 :design {:seq 10} :note "fine, but reword b"}}))

(deftest the-judge-is-told-by-id-what-a-grant-holds
  ;; Judges skipped a paragraph saying in the abstract that a grant bounds a repair, filed repairs
  ;; of granted claims for the amender, and the guard refused each one after the launch.
  (let [p (record/design-prompt {:design (get granted-ledger 10) :answers (answered-over granted-ledger 10)})]
    (is (str/includes? p "HELD BY A GRANT, at their text: [a], [c].")
        "the held claims are named, and the one the note orders changed is not")
    (is (not (str/includes? p "A grant also bounds")) "the abstract rule is gone")
    (is (not (str/includes? (record/design-prompt {:design (get granted-ledger 10)}) "HELD BY A GRANT"))
        "with no grant nothing is held")))

(deftest an-answer-ordering-a-held-claim-changed-is-the-amenders-to-apply
  ;; answers-order-amendments: a held claim an answer covers is never routed to the person for the
  ;; change the answer ordered.
  (let [p (record/design-prompt {:design (get granted-ledger 10) :answers (answered-over granted-ledger 10)})]
    (is (str/includes? p "Where an answer a\nperson gave orders a change to one of them, the finding is the amender's,\nfor_person false, citing that answer's entry"))
    (is (str/includes? p "Ask only where the change goes beyond what the answer ordered."))
    (is (not (str/includes? p "No amender may change these.")) "the hold no longer outranks an answer")))

(deftest a-member-missing-from-an-inventory-is-a-derivable-repair
  ;; lists-stated-as-classes: the judge and the amender are both told it, and /design tells authors
  ;; to state the class.
  (let [judge  (record/design-prompt {:design (get granted-ledger 10)})
        amend  (record/design-amend-prompt {:design (get granted-ledger 10) :recommend :amend :raised [] :out-path "/x"})
        skill  (slurp ".claude/skills/design/SKILL.md")]
    (is (re-find #"A member missing from an inventory the DESIGN states[\s\S]*derivable: amend, for_person false, never invalidating" judge))
    (is (re-find #"A MEMBER MISSING FROM AN INVENTORY IS YOURS[\s\S]*restate the\s+inventory as the class it stands for" amend))
    (is (str/includes? skill "**State a class, not its members.**"))))

(deftest a-finding-filed-under-a-granted-claim-reaches-the-amender
  ;; review-analysis-9b2f2455, -32e099ce, -b2b9da38 and six more: findings on grant-held claims
  ;; whose repair edited only canvas/, the :shape or another element were asked of the person as
  ;; "may it change so?" without an amender launched. The grant holds the claim's text; a repair
  ;; that changes it is refused at append (`grant-covered`) and put back.
  (let [held     {:check :goal-served :claim-ids ["a"] :claim "A misses drafts." :cites ["x"]}
        launched (atom nil)
        out      (with-redefs-fn {#'ws/amended-seqs (constantly #{})
                                  #'ws/entry-at-seq (fn [_ _ n] (get granted-ledger n))
                                  #'ws/entries-of   (fn [_ _ k] (->> (vals granted-ledger) (filter #(= k (:format %))) (sort-by :seq) vec))
                                  #'record/amend-design! (fn [ctx & _] (reset! launched ctx) (assoc ctx :amended? true))}
                   #(#'record/run-design-amend-stage
                     {:iter 2 :judged-seq 10 :findings [held]
                      :record {:recommend :amend}
                      :config {:ledger [:nido "ws-1"] :run-id "r"}}))]
    (is (= [held] (:findings @launched)) "the amender is handed the finding")
    (is (nil? (:status out)) "the round does not stop for the person before the amender has run")
    (is (empty? (:asked-findings @launched)) "nothing is held off the amender for the grant's sake")))

(deftest a-narrowing-back-to-the-records-own-rejection-is-not-held
  ;; Watched (ws-20261018-253ace): the judge ordered a person's claim amended back to the record's
  ;; own :rejected, as its prompt says to, and the guard refused the amendment it ordered.
  (let [prev    (assoc person-design
                       :rejected [{:alternative "Keep the rank as an order within each bucket" :why-not "the bucket is the order"}])
        r       (restated prev "keyed" "Every goal is keyed on its course, except a goal ranked within its bucket.")
        finding {:claim-id "keyed" :cites ["rejected"] :claim "[keyed] contradicts the rejected `keep the rank as an order  within each bucket`"}
        moves   #(#'record/person-moves {:authored #{"keyed"}} nil prev r %)]
    (is (some? (moves nil)) "the narrowing is held when nothing ordered it back")
    (is (nil? (moves [finding])) "a finding quoting the record's own rejection orders the person's decision back")
    (is (some? (moves [(assoc finding :for-person true)])) "one the judge left for the person is theirs")
    (is (some? (moves [(assoc finding :claim "[keyed] is too broad")])) "a finding citing no rejection orders nothing back")))

(deftest an-asked-claim-moves-by-what-it-commits-to
  ;; Watched (ws-20261018-244b77): a stale :read-at quote on an asked claim could not be corrected,
  ;; the guard counting the correction as an answer to the person's question.
  (let [c      {:id "registers" :statement "Tabs register, never edit." :read-at ["(= [:dissection] (tabs/registered))"]}
        prev   {:format :design :model {:claims [c]}}
        scope  {:held ["registers"] :repaired [] :clauses {}}
        moved  #(#'record/asked-moves {} prev {:format :design :model {:claims [%]}} scope #{})]
    (is (nil? (moved (assoc c :read-at ["(= [:breakdown] (tabs/registered))"]))) "a corrected citation answers no question")
    (is (= [{:id "registers"}] (moved (assoc c :statement "Tabs register."))) "a changed statement does")
    (is (= [{:id "registers"}] (moved (assoc c :falsified-by "a tab edited"))) "so does a changed falsifier")))

(deftest a-round-leaves-open-what-it-read-once-and-left-unruled
  ;; Each judge's round of design-loop-7d596499 read exactly like the last one that judge ran,
  ;; and that equality is what `nido.review.loop/stalled?` stops on.
  (let [codex  {:judged-seq 337 :record {:unruled ["b" "a"]}}
        claude {:judged-seq 337 :record {:read-once ["a" "b" "c"]}}]
    (is (= (record/round-open codex) (record/round-open (update-in codex [:record :unruled] reverse))))
    (is (not= (record/round-open codex) (record/round-open claude)))
    (is (not= (record/round-open claude) (record/round-open (assoc claude :judged-seq 338)))
        "an amendment moves the judged entry, which is movement")
    (is (nil? (record/round-open {:record {}})) "no judgement, nothing to compare")))

(deftest a-design-round-reads-only-the-current-generations-designs
  ;; A re-cut's first round has nothing to review until its generation holds a design: the design
  ;; the re-cut replaced is not offered in its place.
  (let [rows    (fn [& kinds] {:entries (vec (map-indexed (fn [i k] {:kind k :seq (inc i)}) kinds))})
        newest  (fn [ledger design-seq]
                  (with-redefs [ws/read-ws      (fn [_ _] ledger)
                                ws/latest-entry (fn [_ _ k] (when (= :design k)
                                                              {:format :design :seq design-seq}))]
                    (#'record/newest-design :nido "ws-1")))]
    (is (nil? (newest (rows :intent :design :recut :generation) 2))
        "the re-cut's generation holds no design yet")
    (is (= 5 (:seq (newest (rows :intent :design :recut :generation :design) 5))))
    (is (= 2 (:seq (newest (rows :intent :design) 2)))
        "a ledger that never opened a generation is wholly its first")))

(deftest a-reading-of-an-earlier-generation-settles-and-counts-nothing-in-this-one
  ;; What crosses a re-cut is what its :generation entry carries, and the amendment reading of the
  ;; grants. A decision of the design the re-cut replaced neither settles a claim of this
  ;; generation's design nor counts as one of its readings.
  (let [rows      [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :design-decision}
                   {:seq 4 :kind :recut} {:seq 5 :kind :generation}
                   {:seq 6 :kind :design} {:seq 7 :kind :design-decision}]
        intent    {:seq 1}
        designs   [{:seq 2 :format :design :intent intent}
                   {:seq 6 :format :design :intent intent :supersedes {:seq 2}}]
        decisions [{:seq 3 :format :design-decision :design-seq 2} {:seq 7 :format :design-decision :design-seq 6}]
        by-seq    (into {} (map (juxt :seq identity)) (concat designs decisions))]
    (with-redefs [ws/read-ws      (fn [_ _] {:entries rows})
                  ws/entries-of   (fn [_ _ kind] (case kind :design designs :design-decision decisions []))
                  ws/entry-at-seq (fn [_ _ n] (by-seq n))]
      (is (= [7] (mapv :seq (#'record/lineage-of :brian "ws-1" :design-decision :design-seq (by-seq 6))))
          "the decisions counted for this design are its generation's")
      (let [seen (atom nil)]
        (with-redefs [nido.coordinator.record.fork/lineage (fn [_] nil)
                      settled/settled (fn [ls & _] (reset! seen (first ls)) {})
                      settled/single-readings (fn [& _] #{})
                      settled/knock-ons (fn [& _] {})
                      settled/prior-findings (fn [& _] nil)]
          (#'record/judge-inputs :brian "ws-1" :design (by-seq 6) {} nil "r" nil)
          (is (= [7] (mapv :seq (:decisions @seen))))
          (is (= [6] (mapv :seq (:designs @seen)))))))))

(deftest a-parents-readings-settle-nothing-once-the-child-has-re-cut
  ;; The fork base lies in the child's first generation; after a re-cut, what crosses is what the
  ;; :generation entry carries, so the parent's confirmations and findings reach no judge.
  (let [rows   [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :recut}
                {:seq 4 :kind :generation} {:seq 5 :kind :design}]
        design {:seq 5 :format :design}
        own    (atom rows)
        seen   (atom nil)]
    (with-redefs [ws/read-ws    (fn [_ id] {:id id :entries (if (= "p-1" id) [{:seq 9 :kind :design-decision}] @own)})
                  ws/entries-of (fn [_ id kind]
                                  (case [id kind]
                                    ["ws-1" :design]          (filterv (comp (set (map :seq @own)) :seq) [{:seq 2 :format :design} design])
                                    ["p-1" :design-decision] [{:seq 9 :format :design-decision}]
                                    []))
                  nido.coordinator.record.fork/lineage (fn [w] (when (= "ws-1" (:id w)) {:parent "p-1"}))
                  settled/settled (fn [ls & _] (reset! seen (mapv :ws-id ls)) {})
                  settled/single-readings (fn [& _] #{})
                  settled/knock-ons (fn [& _] {})
                  settled/prior-findings (fn [& _] nil)]
      (#'record/judge-inputs :brian "ws-1" :design design {} nil "r" nil)
      (is (= ["ws-1"] @seen))
      (reset! own (vec (take 2 rows)))
      (#'record/judge-inputs :brian "ws-1" :design {:seq 2 :format :design} {} nil "r" nil)
      (is (= ["ws-1" "p-1"] @seen) "before any re-cut the parent's ledger is read as it was"))))

(deftest an-earlier-generations-question-reaches-the-judge-only-as-a-grant-answered-it
  ;; The amendment reading follows the supersession chain back only to recover what a grant
  ;; answered. A question the generation before put and nobody granted is not this one's.
  (let [claims  {:model {:elements [{:id "agg" :sort :module}]
                         :claims [{:id "c" :about ["agg"] :statement "s" :falsified-by "f"
                                   :evidence {:by :round}}]}}
        rows    [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :design-decision}
                 {:seq 4 :kind :recut} {:seq 5 :kind :generation} {:seq 6 :kind :design}]
        d1      (merge claims {:seq 2 :format :design :intent {:seq 1}})
        d2      (merge claims {:seq 6 :format :design :intent {:seq 1} :supersedes {:seq 2 :why "re-cut"}})
        ask     {:seq 3 :format :design-decision :design-seq 2 :recommend :ask :asks "why c?"
                 :findings [{:claim-id "c"}]}
        by-seq  {2 d1 6 d2 3 ask}]
    (with-redefs [ws/read-ws       (fn [_ _] {:entries rows})
                  ws/amended-seqs  (fn [_ _] #{2 6})
                  ws/entry-at-seq  (fn [_ _ n] (by-seq n))
                  ws/entries-of    (fn [_ _ kind] (case kind :design [d1 d2] :design-decision [ask] []))]
      (let [a (record/answered :brian "ws-1" d2)]
        (is (nil? (:asked-of a)) "the earlier generation's question is not put again")
        (is (nil? (:asked a)) "nor read as one still open")))))

(deftest a-narrowed-resurvey-takes-no-standing-judgement
  ;; A re-survey narrowed to refuted premises is owed a judge of exactly those; an earlier review
  ;; ruled on what it was handed, so its verdict and findings are not this run's.
  (let [subject {:seq 5 :format :baseline}
        j       {:seq 10 :code-identity "t" :verdict :falsified}
        why     (fn [ctx]
                  (with-redefs [ws/entries-of (fn [_ _ _] [])]
                    (#'record/why-judged-again ctx [:nido "ws-1"] subject {:code-identity "t"}
                                               j (constantly true))))]
    (is (nil? (why {:iter 1})) "unnarrowed, the standing review is taken")
    (is (= :narrowed (why {:iter 1 :config {:only #{"agg-sums"}}})))))

(deftest a-judgement-a-person-answered-after-is-judged-again
  ;; A round stopped on a question, and the person answered it as the blocker it was parked on: the
  ;; standing decision is the question, so the next round reads the answer rather than taking it.
  (let [subject {:seq 5 :format :design}
        j       {:seq 10 :code-identity "t" :recommend :ask}
        why     (fn [answers]
                  (with-redefs [ws/entries-of (fn [_ _ k] (if (= k :blocker-answered) answers []))]
                    (#'record/why-judged-again {:iter 1} [:nido "ws-1"] subject {:code-identity "t"}
                                               j (constantly true))))]
    (is (nil? (why [])) "nothing answered since, so the standing judgement is taken")
    (is (= :answered (why [{:seq 12 :blocker-seq 11 :summary "keep both"}])))
    (is (nil? (why [{:seq 12 :blocker-seq 11 :summary "moot" :by :nido}]))
        "nido's own answer is no person's")
    (is (nil? (why [{:seq 9 :blocker-seq 8 :summary "earlier"}]))
        "an answer to a blocker parked before the decision answered an earlier question")))

(deftest a-first-reading-is-still-owed-its-second-when-only-an-unrelated-path-moved
  ;; Watched: main moved by an unrelated landing between two runs, and round 1 asked the judge that
  ;; had given the first reading instead of the one that could pair it.
  (let [ids {"canvas.a/agg" "agg-1"}
        j   {:seq 10 :code-identity "t1" :subject-identities ids :recommend :amend}
        why (fn [j now]
              (with-redefs [ws/entries-of (fn [& _] [])]
                (#'record/why-judged-again {:iter 1} [:nido "ws-1"] {:seq 5 :format :design}
                                           {:code-identity "t2" :subject-identities now}
                                           j (constantly true))))]
    (is (= :read-once (why (assoc j :read-once ["c"]) ids)))
    (is (= :tree-moved (why (assoc j :read-once ["c"]) {"canvas.a/agg" "agg-2"})))
    (is (= :tree-moved (why j ids))
        "a complete judgement is never taken at another tree: its checks read all of it")))

(deftest a-merged-childs-readings-settle-only-within-its-own-generation
  ;; A child that re-cut can still merge while its parent stays in the generation of its fork base.
  ;; Its earlier generations' confirmations are no reading of the design it merges.
  (let [rows   {"ws-1"  [{:seq 1 :kind :intent} {:seq 2 :kind :design}]
                "kid-1" [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :design-decision}
                         {:seq 4 :kind :recut} {:seq 5 :kind :generation} {:seq 6 :kind :design}
                         {:seq 7 :kind :design-decision} {:seq 8 :kind :baseline-review}]}
        design {:seq 2 :format :design :merges {:ws-id "kid-1"}}
        parsed {["ws-1" :design] [design]
                ["kid-1" :design-decision] [{:seq 3} {:seq 7}] ["kid-1" :design] [{:seq 2} {:seq 6}]
                ["kid-1" :baseline-review] [{:seq 8}]}
        seen   (atom nil)]
    (with-redefs [ws/read-ws (fn [_ id] {:id id :entries (rows id)})
                  ws/entries-of (fn [_ id kind] (get parsed [id kind] []))
                  nido.coordinator.record.fork/lineage (fn [_] nil)
                  settled/settled (fn [ls & _] (reset! seen (second ls)) {})
                  settled/single-readings (fn [& _] #{})
                  settled/knock-ons (fn [& _] {})
                  settled/prior-findings (fn [& _] nil)]
      (#'record/judge-inputs :brian "ws-1" :design design {} nil "r" nil)
      (is (= [7] (mapv :seq (:decisions @seen))))
      (is (= [6] (mapv :seq (:designs @seen))))
      (is (= [8] (mapv :seq (:reviews @seen))) "a baseline's review belongs to no generation"))))

;; ── A design amender's canvas edit ──────────────────────────────────────────
;;
;; ws-20261126-da4bc4: the amender added a second (Operation payload …) to a canvas module, the
;; dry-run said `ok`, the amendment was appended, and every later round stopped
;; :declaration-unreadable before its judge — with nothing in the recipe let write canvas/ again.
;; These run the design amend stage over a real worktree on disk, with fukan answering as it does
;; over a canvas that does or does not load.

(def ^:private canvas-module
  "(ns canvas.review.core)\n\n(Module review-analysis\n  (Operation payload \"one\")\n  (Operation enqueue! \"two\"))\n")

(defn- duplicated
  "The module with a second (Operation payload …) — two instances of one name, which will not load."
  [src]
  (str/replace src "(Operation enqueue!" "(Operation payload \"again\")\n  (Operation enqueue!"))

(defn- renamed
  "The module with an added operation that loads."
  [src]
  (str/replace src "(Operation enqueue!" "(Operation payload-of \"added\")\n  (Operation enqueue!"))

(def ^:private dup-check
  "A shell test true when canvas/review/core.clj authors `payload` twice."
  "[ \"$(grep -c '(Operation payload \"' canvas/review/core.clj)\" -gt 1 ]")

(def ^:private fake-fukan
  "fukan's `elements` as it answers: a listing over a canvas that loads, and over one that does not,
   the bystander namespace it names (canvas.claims.amend-refusal) rather than the one that broke."
  ["sh" "-c" (str "if " dup-check "; then"
                  " echo '{:undecidable true :error \"canvas-source: failed to load canvas namespace canvas.claims.amend-refusal\"}';"
                  " exit 2; else echo '{:elements []}'; fi")])

(def ^:private fake-loader
  "Requiring one canvas namespace on its own, as Clojure reports a duplicate instance."
  ["sh" "-c" (str "if " dup-check "; then"
                  " echo 'Syntax error macroexpanding Module at (canvas/review/core.clj:3:1).' >&2;"
                  " echo 'Module review-analysis: authors 2 instances named `payload` — one `def`, so only the last survives and the others are lost. Rename them.' >&2;"
                  " exit 1; fi")
   "loader"])

(defn- tree-of
  "A `working-copy-state` reading of the files on disk under `wt`."
  [wt]
  (let [entries (into {} (for [f (fs/glob wt "**") :when (fs/regular-file? f)]
                           [(str (fs/relativize wt f)) (str (hash (slurp (str f))))]))]
    {:identity (str (hash entries)) :entries entries}))

(defn- canvas-round
  "Run a design amend stage over a temp worktree holding `canvas-module`, the amender being `amend`:
   called with the worktree, the 1-based launch and its prompt, it edits the canvas as it likes and
   answers with the record it returns. Every write it makes under the worktree is named in its
   transcript, as claude's would be. `elements`, when given, stands in for the listing. `person`,
   when given, is called with the worktree and the launch after the amender's writes and before
   its launch returns: an edit someone else makes while the amender runs.

   `produced?` runs the stage as a run reading a produced tree does: `wt` is that tree, and a second
   directory holding the same canvas is the session worktree it was laid over from
   (`record/declaration-home`). `home-edit`, when given, is called with that worktree before the
   stage runs: an edit made there after the run laid the canvas over its tree. `home-on-append`,
   when given, is called with that worktree as the ledger takes the amendment: an edit made there
   after the round's guard read it and before the carry-back writes it.

   Answers {:out ctx :appended [payload] :prompts [..] :canvas <core.clj after> :wt :run-dir},
   plus :home-canvas (the session worktree's core.clj after) when produced?, with :thrown in place
   of :out when the stage throws."
  [{:keys [amend elements append-throws? on-append person produced? home-edit home-on-append]}]
  (let [wt       (str (fs/create-temp-dir))
        home-wt  (when produced? (str (fs/create-temp-dir)))
        root     (str (fs/create-temp-dir))
        core-clj (str (fs/path wt "canvas/review/core.clj"))
        appended (atom [])
        prompts  (atom [])
        prev     (assoc design :seq 4 :intent {:seq 1} :baseline {:seq 3 :relation :within})
        decision {:format :design-decision :design-seq 4 :recommend :amend :reason "r"
                  :checks [{:check :relation-honest :status :broken :note "n"}]}
        config   (fn [_ w] (when (fs/exists? (fs/path w "canvas"))
                             {:src "src" :spec-dirs ["canvas"] :select nil
                              :cmd fake-fukan :load-cmd fake-loader}))]
    (fs/create-dirs (fs/parent core-clj))
    (spit core-clj canvas-module)
    (when home-wt
      (fs/create-dirs (fs/path home-wt "canvas/review"))
      (spit (str (fs/path home-wt "canvas/review/core.clj")) canvas-module))
    (try
      (with-redefs [nido.platform.core/nido-root (constantly root)
                    stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    ws/latest-entry (fn [_ _ _] prev)
                    stages/cited-baseline (fn [_ _] nil)
                    nido.design.check/design-of config
                    nido.design.check/elements (or elements @#'nido.design.check/elements)
                    stages/working-copy-state tree-of
                    ws/append-entry! (fn [_ _ _ payload]
                                       (when on-append (on-append wt (count @prompts)))
                                       (when (and home-on-append home-wt) (home-on-append home-wt))
                                       (when append-throws? (throw (ex-info "schema said no" {})))
                                       (swap! appended conj payload)
                                       5)
                    nido.coordinator.agent/launch!
                    (launches/as-answer (fn [{:keys [first-message out-file]}]
                      (swap! prompts conj first-message)
                      (let [before (slurp core-clj)
                            record (amend wt (count @prompts) first-message)
                            after  (slurp core-clj)
                            wrote? (not= before after)]
                        (spit out-file
                              (if wrote?
                                (json/generate-string
                                 {:type "assistant"
                                  :message {:content [{:type "tool_use" :name "Write" :id "t1"
                                                       :input {:file_path core-clj :content after}}]}})
                                ""))
                        (when person (person wt (count @prompts)))
                        (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                              (pr-str {:record record})))
                      {:num-turns 2 :exit-code 0}))]
        ;; fukan's check runs as a bounded call here: `agent/launch!` above stands in for the
        ;; amender alone, and a check's Job would be handed to it.
        (binding [nido.design.check/*runner* (fn [argv o] (nido.platform.launch/call! argv o))]
        (let [config (if home-wt
                       (let [h (record/declaration-home home-wt wt ["canvas"])]
                         (when home-edit (home-edit home-wt))
                         {:cwd home-wt :code-cwd wt :run-id "r1" :declaration-home h})
                       {:cwd wt :run-id "r1"})
              out (try ((:run record/design-amend-stage)
                        {:config config :iter 1 :control :continue
                         :findings [{:check :relation-honest :status :broken :note "n"}]
                         :record decision})
                       (catch Exception e {::thrown e}))]
          (cond-> {:appended @appended :prompts @prompts :canvas (slurp core-clj)
                   :home-canvas (when home-wt (slurp (str (fs/path home-wt "canvas/review/core.clj"))))
                   :wt wt :run-dir (str (cstate/run-dir "r1"))
                   :kept-core (let [f (fs/path (cstate/run-dir "r1") "design-amend-round-1-canvas"
                                               "canvas/review/core.clj")]
                                (when (fs/exists? f) (slurp (str f))))}
            (::thrown out)       (assoc :thrown (::thrown out))
            (not (::thrown out)) (assoc :out out)))))
      (finally (fs/delete-tree wt) (fs/delete-tree root) (some-> home-wt fs/delete-tree)))))

(def ^:private amended (assoc design :effort :L))

;; ── The revision a baseline names ──────────────────────────────────────────

(deftest a-derived-baseline-names-its-sources-revision
  (let [entries {2 {:seq 2 :format :baseline :surveyed-at "aaa1111"}
                 5 {:seq 5 :format :baseline :supersedes {:seq 2}}
                 7 {:seq 7 :format :baseline :supersedes {:seq 5}}
                 9 {:seq 9 :format :baseline}
                 11 {:seq 11 :format :design :baseline {:seq 7}}}]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] (entries n))
                  ws/latest-entry (fn [_ _ k] (if (= :design k) (entries 11) (entries 7)))
                  stages/cited-baseline (fn [_ d] (entries (get-in d [:baseline :seq])))]
      (is (= "aaa1111" (record/baseline-revision :nido "ws-1" (entries 7)))
          "an amender's baseline carries none and names the survey it supersedes")
      (is (nil? (record/baseline-revision :nido "ws-1" (entries 9))) "a survey from before stamps names none")
      (is (= "aaa1111" (record/surveyed-revision [:nido "ws-1"] :baseline nil)))
      (is (= "aaa1111" (record/surveyed-revision [:nido "ws-1"] :design nil))
          "a design round reads the revision its cited baseline names")
      (is (nil? (record/surveyed-revision [:nido "ws-1"] :baseline (entries 9)))))))

(deftest an-amendment-may-not-switch-the-surveyed-tree
  (let [entries {2 {:seq 2 :format :baseline :surveyed-at "aaa1111"}
                 3 {:seq 3 :format :baseline :surveyed-at "bbb2222"}
                 5 {:seq 5 :format :baseline :supersedes {:seq 2}}
                 11 {:seq 11 :format :design :baseline {:seq 5}}}
        refusal #'record/tree-switch-refusal]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] (entries n))
                  stages/cited-baseline (fn [_ d] (entries (get-in d [:baseline :seq])))]
      (is (nil? (refusal :nido "ws-1" :baseline (entries 5) {:supersedes {:seq 5}})))
      (is (nil? (refusal :nido "ws-1" :baseline (entries 5) {:supersedes {:seq 5} :surveyed-at "bbb2222"}))
          "a :surveyed-at the amender wrote is not appended, so it switches nothing")
      (is (str/includes? (str (refusal :nido "ws-1" :baseline (entries 5) {:supersedes {:seq 3}})) "bbb2222")
          "a deliberate citation of a baseline surveyed elsewhere is refused")
      (is (nil? (refusal :nido "ws-1" :design (entries 11) {:baseline {:seq 2}})))
      (is (some? (refusal :nido "ws-1" :design (entries 11) {:baseline {:seq 3}}))
          "a design re-cited onto a baseline of another tree is refused"))))

(deftest a-record-appended-mid-run-over-another-tree-is-not-judged
  (let [entries {2 {:seq 2 :format :baseline :surveyed-at "aaa1111"}
                 3 {:seq 3 :format :baseline :surveyed-at "bbb2222"}}
        newest  (atom 2)
        switched #'record/switched-reading]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] (entries n))
                  ws/latest-entry (fn [_ _ _] (entries @newest))]
      (let [ctx {:config {:ledger [:nido "ws-1"] :read-at {:rev "aaa1111"}}}]
        (is (nil? (switched ctx :baseline nil)))
        (reset! newest 3)
        (is (= :tree-switched (:status (switched ctx :baseline nil))))
        (is (nil? (switched ctx :baseline (entries 2))) "the record the run repairs still reads its tree")
        (is (nil? (switched (update ctx :config dissoc :read-at) :baseline nil))
            "a run handed its tree reads it as given")))))

;; ── A produced tree's declaration, carried back ────────────────────────────
;;
;; ws-20261126-486e0f: a design run reading a produced tree kept its amender's canvas edit in that
;; tree alone, which was deleted with the run, so every next run's first judge filed the same
;; "canvas still declares X" findings against the worktree's older canvas.

(deftest a-kept-canvas-edit-in-a-produced-tree-reaches-the-worktree
  (let [{:keys [out appended canvas home-canvas]}
        (canvas-round {:produced? true
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (nil? (:status out)))
    (is (= 1 (count appended)))
    (is (= (renamed canvas-module) canvas))
    (is (= (renamed canvas-module) home-canvas)
        "the worktree holds the amendment's declaration, so the next run's overlay carries it")))

(deftest a-worktree-canvas-edited-since-the-run-laid-it-is-not-overwritten
  (let [mine "(ns canvas.review.core)\n;; a person's edit\n"
        {:keys [out appended canvas home-canvas]}
        (canvas-round {:produced? true
                       :home-edit (fn [home] (spit (str (fs/path home "canvas/review/core.clj")) mine))
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (empty? appended) "no amendment whose declaration could not be carried back")
    (is (= :declaration-moved (:status out)))
    (is (str/includes? (:amend-error out) "canvas/review/core.clj"))
    (is (= mine home-canvas) "the person's edit stands")
    (is (= canvas-module canvas) "and the amender's is put back in the run's tree")))

(deftest a-worktree-canvas-edited-during-the-append-is-not-overwritten
  (let [mine "(ns canvas.review.core)\n;; edited while the ledger took the amendment\n"
        {:keys [out appended home-canvas kept-core]}
        (canvas-round {:produced? true
                       :home-on-append (fn [home] (spit (str (fs/path home "canvas/review/core.clj")) mine))
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (= 1 (count appended)))
    (is (= mine home-canvas) "the edit made after the guard stands")
    (is (= :declaration-uncarried (:status out)))
    (is (= ["canvas/review/core.clj"] (:declaration-owed out)))
    (is (= (renamed canvas-module) kept-core) "and what the amendment owed it is kept")))

(deftest a-carry-back-that-throws-keeps-the-appended-amendment
  ;; The amendment is committed before its declaration is written to the worktree: a write that
  ;; throws there is no refusal to re-ask over, and the declaration it owed is kept for recovery.
  (let [{:keys [out appended prompts kept-core]}
        (canvas-round {:produced? true
                       :home-edit (fn [home] (.setWritable (fs/file home "canvas/review/core.clj") false))
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (= 1 (count appended)) "appended once, never again over a re-ask")
    (is (= 1 (count prompts)) "the amender is not re-asked")
    (is (= :declaration-uncarried (:status out)))
    (is (= ["canvas/review/core.clj"] (:declaration-owed out)))
    (is (= (renamed canvas-module) kept-core) "the owed declaration outlives the produced tree")))

(deftest an-owed-declaration-the-produced-tree-will-not-yield-is-still-named
  (let [code (str (fs/create-temp-dir)) home (str (fs/create-temp-dir)) kept (str (fs/create-temp-dir))
        f    (fs/file code "canvas/core.clj")]
    (try
      (fs/create-dirs (fs/parent f))
      (spit f "(ns canvas.core)")
      (.setReadable f false)
      (let [out (#'record/declaration-uncarried-stop {:worktree home} code {"canvas/core.clj" {}}
                                                      (str (fs/path kept "k")) 9 (ex-info "disk full" {}))]
        (is (= :declaration-uncarried (:status out)))
        (is (= 9 (:appended-seq out)))
        (is (= ["canvas/core.clj"] (:declaration-owed out)))
        (is (str/includes? (:amend-error out) "canvas/core.clj could not be kept")))
      (finally (.setReadable f true) (fs/delete-tree code) (fs/delete-tree home) (fs/delete-tree kept)))))

(deftest a-duplicate-operation-is-refused-and-put-back
  ;; The amender breaks the canvas and, re-asked, never repairs it: no amendment is appended, the
  ;; canvas is the one that loaded, and the amender was told which form broke it each time.
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt _ _]
                                (let [f (str (fs/path wt "canvas/review/core.clj"))]
                                  (spit f (duplicated canvas-module)))
                                amended)})]
    (is (empty? appended) "an amendment whose canvas does not load is never the newest design")
    (is (= canvas-module canvas) "the canvas is put back to the one that loaded")
    (is (= :amend-invalid (:status out)))
    (is (= 3 (count prompts)) "the amendment, then two repairs over the load failure")
    (is (str/includes? (second prompts) "no longer loads with your edit"))
    (is (str/includes? (second prompts) "canvas.review.core")
        "the refusal names the namespace that broke, not fukan's bystander")
    (is (str/includes? (second prompts) "authors 2 instances named `payload`"))
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :put-back])))))

(deftest a-load-failure-is-handed-back-and-the-repair-kept
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt n _]
                                (let [f (str (fs/path wt "canvas/review/core.clj"))]
                                  (spit f (if (= 1 n) (duplicated canvas-module) (renamed canvas-module))))
                                amended)})]
    (is (nil? (:status out)) "the round goes on, to be judged")
    (is (= 2 (count prompts)))
    (is (= 1 (count appended)))
    (is (= (renamed canvas-module) canvas) "the repaired canvas is the amendment's, and kept")))

(deftest a-loading-canvas-edit-is-kept
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (nil? (:status out)))
    (is (= 1 (count prompts)) "nothing re-asked")
    (is (= 1 (count appended)))
    (is (= (renamed canvas-module) canvas) "the edit stays exactly as the amender left it")
    (is (nil? (:canvas-put-back out)))))

(deftest the-report-names-what-the-amender-launched-over-by-identity-not-text
  ;; The trespass reading is kept in the run's report; the declaration's text would be most of it.
  (let [{:keys [out]}
        (canvas-round {:amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (= {"canvas/review/core.clj" (hash canvas-module)}
           (get-in out [:amend-tree :launched-over])))))

(deftest a-canvas-only-answer-is-kept-and-judged-as-an-amendment
  ;; review-analysis-8012462d, a6ad56a7, f140ad31: an amender whose whole repair was in canvas/
  ;; answered with no :record, and the round put its edit back and ended :amend-noop as though it
  ;; had declined.
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                nil)})]
    (is (nil? (:status out)) "the round goes on, to be judged")
    (is (:amended? out))
    (is (empty? appended) "the record stands as it is: nothing is appended")
    (is (= 1 (count prompts)))
    (is (= (renamed canvas-module) canvas) "the canvas edit is the answer, and kept")
    (is (nil? (:canvas-put-back out)))
    (is (nil? (:appended-seq (last (:history out)))) "no entry names an amendment the ledger never took")))

(deftest a-canvas-only-answer-is-held-to-the-declaration-gate
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt n _]
                                (spit (str (fs/path wt "canvas/review/core.clj"))
                                      (if (= 1 n) (duplicated canvas-module) (renamed canvas-module)))
                                nil)})]
    (is (nil? (:status out)) "the repaired declaration goes on to be judged")
    (is (= 2 (count prompts)) "a canvas that does not load is handed back")
    (is (str/includes? (second prompts) "repaired the declaration alone"))
    (is (empty? appended))
    (is (= (renamed canvas-module) canvas))))

(deftest a-canvas-only-answer-that-never-loads-is-put-back
  (let [{:keys [out appended canvas]}
        (canvas-round {:amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (duplicated canvas-module))
                                nil)})]
    (is (= :amend-invalid (:status out)))
    (is (empty? appended))
    (is (= canvas-module canvas))
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :put-back])))))

(deftest an-answer-that-moved-nothing-and-objected-to-nothing-is-a-noop
  (let [{:keys [out appended canvas]} (canvas-round {:amend (fn [_ _ _] nil)})]
    (is (= :amend-noop (:status out)))
    (is (empty? appended))
    (is (= canvas-module canvas))))

(deftest a-timed-out-listing-is-refused-and-put-back
  (let [calls  (atom 0)
        listed (fn [_ _ & _]
                 (if (= 1 (swap! calls inc))
                   {:status :listed :elements []}
                   {:status :undecidable :cause :timeout :limit-ms 180000
                    :error "the element listing did not finish within 180s"}))
        {:keys [out appended prompts canvas run-dir]}
        (canvas-round {:elements listed
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (empty? appended) "an unverified canvas edit is never kept, even one that would load")
    (is (= canvas-module canvas))
    (is (= :canvas-unverified (:status out)))
    (is (= 1 (count prompts)) "no re-ask: no repair by the amender makes fukan finish")
    (is (= 2 @calls) "the listing before the amender, then the one after — a timeout is not asked again")
    (is (str/includes? (:amend-error out) "did not finish within 180s"))
    (is (= :timeout (get-in out [:canvas-check :cause])))
    (is (= 180000 (get-in out [:canvas-check :limit-ms])))
    (is (str/starts-with? (get-in out [:canvas-check :kept]) run-dir)
        "the amender's canvas is kept in the run dir, the case to list again against fukan")))

(deftest a-timed-out-listing-is-not-overruled-by-a-later-answer
  ;; A listing that would have answered :listed had it been asked again still timed out: the edit
  ;; is not verified, so it is put back and nothing is appended.
  (let [calls  (atom 0)
        listed (fn [_ _ & _]
                 (if (= 2 (swap! calls inc))
                   {:status :undecidable :cause :timeout :limit-ms 180000 :error "did not finish"}
                   {:status :listed :elements []}))
        {:keys [out appended canvas]}
        (canvas-round {:elements listed
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (empty? appended))
    (is (= canvas-module canvas))
    (is (= :canvas-unverified (:status out)))
    (is (= :timeout (get-in out [:canvas-check :cause])))))

(deftest a-persons-edit-while-the-amender-runs-is-not-put-back
  ;; What the amender left is what its own writes made the file, not what the disk holds when it
  ;; exits: an edit a person makes meanwhile is theirs, and outlives the refused amendment.
  (let [theirs (str (renamed canvas-module) ";; the person's\n")
        {:keys [out appended canvas]}
        (canvas-round {:append-throws? true
                       :amend  (fn [wt n _]
                                 (when (= 1 n)
                                   (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module)))
                                 amended)
                       :person (fn [wt n]
                                 (when (= 1 n) (spit (str (fs/path wt "canvas/review/core.clj")) theirs)))})]
    (is (empty? appended))
    (is (= theirs canvas) "the person's edit is not overwritten by the pre-launch canvas")
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :changed-since])))))

(deftest a-persons-edit-between-launches-is-not-put-back
  ;; The amender writes, a person edits the same file before the re-ask, and the re-asked amender
  ;; writes it again: putting it back to the round's start would undo the person's edit.
  (let [theirs (str (renamed canvas-module) ";; the person's\n")
        {:keys [out appended canvas]}
        (canvas-round {:append-throws? true
                       :amend  (fn [wt n _]
                                 (let [f (str (fs/path wt "canvas/review/core.clj"))]
                                   (spit f (str (slurp f) ";; amender " n "\n")))
                                 amended)
                       :person (fn [wt n]
                                 (when (= 1 n) (spit (str (fs/path wt "canvas/review/core.clj")) theirs)))})]
    (is (empty? appended))
    (is (str/starts-with? canvas theirs) "the person's edit survives the refused amendment")
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :changed-since])))))

(deftest a-timed-out-listing-keeps-the-amenders-canvas-a-person-changed-since
  ;; The person's edit is not put back, but what the amender wrote there is still the case to list
  ;; again against fukan, and the run dir the report names holds it.
  (let [theirs (str (renamed canvas-module) ";; the person's\n")
        calls  (atom 0)
        listed (fn [_ _ & _]
                 (if (= 1 (swap! calls inc))
                   {:status :listed :elements []}
                   {:status :undecidable :cause :timeout :limit-ms 180000 :error "did not finish"}))
        {:keys [out canvas kept-core]}
        (canvas-round {:elements listed
                       :amend  (fn [wt _ _]
                                 (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                 amended)
                       :person (fn [wt _] (spit (str (fs/path wt "canvas/review/core.clj")) theirs))})]
    (is (= :canvas-unverified (:status out)))
    (is (= theirs canvas) "the person's edit is left alone")
    (is (some? (get-in out [:canvas-check :kept])))
    (is (= (renamed canvas-module) kept-core) "the run dir keeps the canvas as the amender left it")))

(deftest a-timed-out-listing-keeps-a-re-asks-write-over-a-persons-edit
  ;; A person edits between launches, so the path is not the amender's to put back — but the
  ;; re-ask's full Write is known, and a timed-out round's run dir keeps it.
  (let [theirs (str (renamed canvas-module) ";; the person's\n")
        second (str (renamed canvas-module) ";; the re-ask's\n")
        calls  (atom 0)
        listed (fn [_ _ & _]
                 (if (< (swap! calls inc) 3)
                   {:status :listed :elements []}
                   {:status :undecidable :cause :timeout :limit-ms 180000 :error "did not finish"}))
        {:keys [out kept-core]}
        (canvas-round {:elements listed :append-throws? true
                       :amend  (fn [wt n _]
                                 (spit (str (fs/path wt "canvas/review/core.clj"))
                                       (if (= 1 n) (renamed canvas-module) second))
                                 amended)
                       :person (fn [wt n]
                                 (when (= 1 n) (spit (str (fs/path wt "canvas/review/core.clj")) theirs)))})]
    (is (= :canvas-unverified (:status out)))
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :changed-since])))
    (is (= second kept-core) "the run dir keeps the canvas as the amender left it")))

(deftest the-amend-dry-run-command-hands-each-path-over-whole
  (with-redefs [nido.platform.core/nido-source-dir (constantly "/src dir/it's")]
    (let [cmd (#'record/amend-check-cmd :nido "ws 1" :design "/run dir/it's/a.edn")
          {:keys [out]} (shell/sh "sh" "-c" (str "set -- " (subs cmd 3) "; printf '%s\\n' \"$@\""))]
      (is (= ["--config" "/src dir/it's/bb.edn" "nido:review:amend:check" ":project" "nido"
              ":ws-id" "ws 1" ":kind" "design" ":file" "/run dir/it's/a.edn"]
             (str/split-lines out))))))

(deftest a-throw-after-the-amender-still-puts-its-canvas-back
  ;; A stage that throws past the amender's launch appends nothing, so its canvas edit goes back.
  (let [calls  (atom 0)
        listed (fn [_ _ & _]
                 (if (= 1 (swap! calls inc))
                   {:status :listed :elements []}
                   (throw (ex-info "the load tracer would not start" {}))))
        {:keys [thrown appended canvas kept-core]}
        (canvas-round {:elements listed
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (duplicated canvas-module))
                                amended)})]
    (is (some? thrown) "the throw is not swallowed")
    (is (empty? appended))
    (is (= canvas-module canvas) "the canvas is put back to what it held before the amender")
    (is (= (duplicated canvas-module) kept-core) "the run dir keeps what was put back")))

(deftest a-loading-canvas-edit-is-put-back-when-its-amendment-is-refused
  (let [{:keys [out appended canvas]}
        (canvas-round {:append-throws? true
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (= :amend-invalid (:status out)))
    (is (empty? appended))
    (is (= canvas-module canvas) "the canvas edit stands or falls with the amendment")))

(deftest a-canvas-broken-before-the-amender-is-not-its-load-failure
  (let [{:keys [out appended prompts canvas]}
        (canvas-round {:amend (fn [wt n _]
                                (let [f (str (fs/path wt "canvas/review/core.clj"))]
                                  (when (= 1 n) (spit f (duplicated (duplicated canvas-module)))))
                                amended)
                       ;; broken before the amender started: the listing before it fails too
                       :elements (let [real @#'nido.design.check/elements
                                       first? (atom true)]
                                   (fn [p w & more]
                                     (if (compare-and-set! first? true false)
                                       {:status :undecidable :cause :load-failure :error "broken before"}
                                       (apply real p w more))))})]
    (is (nil? (:status out)) "the load gate neither refuses nor re-asks over it")
    (is (= 1 (count prompts)))
    (is (= 1 (count appended)))
    (is (str/includes? canvas "again") "its appended amendment keeps its canvas edit")))

(deftest a-person-edit-after-the-amender-is-not-put-back
  ;; The round puts back only what still holds what the amender left: a person editing the same
  ;; file after it is not overwritten with the snapshot.
  (let [person "(ns canvas.review.core)\n;; a person's edit\n"
        {:keys [out canvas]}
        (canvas-round {:append-throws? true
                       :on-append (fn [wt n]
                                    (when (= 3 n)
                                      (spit (str (fs/path wt "canvas/review/core.clj")) person)))
                       :amend (fn [wt _ _]
                                (spit (str (fs/path wt "canvas/review/core.clj")) (renamed canvas-module))
                                amended)})]
    (is (= :amend-invalid (:status out)))
    (is (= person canvas) "what a person wrote meanwhile is left as they wrote it")
    (is (= ["canvas/review/core.clj"] (get-in out [:canvas-put-back :changed-since])))))

(deftest a-pick-about-the-run-answers-nothing-about-the-design
  ;; Stop and Let it run are choices about the run that parked the question, not its answer.
  (let [ledger (assoc (dissoc asked-ledger 27)
                      28 {:format :blocker :seq 28 :standing-ask {:run-id "r1" :decision-seq 26}})]
    (is (= 26 (get-in (answered-over (assoc ledger 29 {:format :blocker-answered :seq 29 :blocker-seq 28
                                                       :summary "Let it run"}) 24)
                      [:asked :seq]))
        "the question stays open")
    (is (= [{:seq 29 :kind :blocker :why "only the new slices"
             :to [{:seq 26 :asks "Does the source gate cover only slices this workstream adds?"}]}]
           (:answered-since (answered-over (assoc ledger 29 {:format :blocker-answered :seq 29 :blocker-seq 28
                                                             :summary "only the new slices"}) 24)))
        "words are the person's answer")))

;; Watched (ws-20261018-e02a1f): one five-question ask filed under three claims was copied into the
;; judge's prompt three times, once per claim.
(deftest an-ask-filed-under-several-claims-is-shown-the-judge-once
  (let [ask  {:seq 40 :asks "which form stands?" :answered {:seq 41 :why "the first"}}
        text (#'record/answered-block 50 nil nil {:asked-of {"admitted" [ask] "one-address" [ask]
                                                          "points"   [{:seq 44 :asks "and points?"}]}})]
    (is (= 1 (count (re-seq #"which form stands\?" text))) "one question, put once")
    (is (str/includes? text "  [admitted, one-address] entry 40: which form stands?\n      answered at entry 41"))
    (is (str/includes? text "  [points] entry 44: and points?\n      not answered since"))
    (is (< (str/index-of text "entry 40") (str/index-of text "entry 44")) "oldest ask first")
    (is (not (re-find #"(?i)cite the entries" text))
        "a judge told to cite these entries in asks posed a question the decision parse refuses")
    (is (str/includes? text "in its own words (SHOWN WORDS)"))))

;; ── refuted-premise-narrows-resurvey ────────────────────────────────────────

(defn- premise-answer [recommend rulings & findings]
  (json/generate-string {:recommend recommend :reason "r" :asks ""
                         :checks [{:check "relation_honest" :status "held" :note "n"}]
                         :findings (vec findings) :premise_rulings rulings}))

(deftest a-premise-a-finding-names-turns-the-round-into-a-resurvey
  (doseq [said ["proceed" "amend"]]
    (let [r (record/parse-design-decision
             (premise-answer said [{:id "agg-sums" :ruling "confirmed" :reason "r" :evidence ["src/a.clj:3"]}]
                             {:claim-id "agg-sums" :claim "a second summing path" :cites ["src/b.clj:9"]})
             4 any-era nil nil nil ["agg-sums"])]
      (is (= :resurvey (:recommend r)) (str "the judge said " said))
      (is (= (keyword said) (:judge-recommended r)) "and what it said is kept")
      (is (= [{:id "agg-sums" :ruling :refuted :reason "r"}] (:premise-rulings r))
          "a finding outranks the ruling beside it")
      (is (report/validate-event :design-decision r)))))

(deftest a-refuted-premise-is-re-surveyed-before-an-ask-or-a-re-cut
  ;; The judge's ask, and a secret it says moved, rest on the survey as it stood: the re-survey
  ;; comes first, and the design is judged again over the corrected survey.
  (let [finding {:claim-id "agg-sums" :claim "a second summing path" :cites ["src/b.clj:9"]}
        rulings  [{:id "agg-sums" :ruling "refuted" :reason "r"}]
        parse    #(record/parse-design-decision (json/generate-string %) 4 any-era nil nil nil ["agg-sums"])
        base     {:reason "r" :checks [{:check "relation_honest" :status "held" :note "n"}]
                  :findings [finding] :premise_rulings rulings}]
    (testing "an ask"
      (let [r (parse (assoc base :recommend "ask" :asks "Should the CSV importer sum?"))]
        (is (= :resurvey (:recommend r)))
        (is (= :ask (:judge-recommended r)) "and what it said is kept")
        (is (report/validate-event :design-decision r))))
    (testing "a secret moved"
      (let [r (parse (assoc base :recommend "amend" :asks ""
                            :secrets_moved [{:id "agg" :because "rounding leaves it"}]))]
        (is (= :resurvey (:recommend r)))
        (is (= [{:id "agg" :because "rounding leaves it"}] (:secrets-moved r))
            "the moved secret is still recorded, for the round after the re-survey")
        (is (report/validate-event :design-decision r))))
    (testing "with no premise refuted, a moved secret is still a re-cut"
      (let [r (parse (assoc base :recommend "amend" :asks "" :premise_rulings []
                            :findings [{:claim "rounding leaves the aggregate" :cites ["src/c.clj:4"]}]
                            :secrets_moved [{:id "agg" :because "rounding leaves it"}]))]
        (is (= :recut (:recommend r)))))))

(deftest a-premise-a-finding-for-a-person-names-is-refuted-too
  ;; Whatever repair a finding is filed for, it names the premise: the survey is repaired before
  ;; the person is asked over it.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "ask" :reason "r" :asks "Should the CSV importer sum?"
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings [{:claim-id "agg-sums" :claim "a second summing path"
                                              :cites ["src/b.clj:9"] :for_person true}]
                                  :premise_rulings [{:id "agg-sums" :ruling "confirmed" :reason "r"
                                                     :evidence ["src/a.clj:3"]}]})
           4 any-era nil nil nil ["agg-sums"])]
    (is (= :refuted (:ruling (first (:premise-rulings r)))))
    (is (= :resurvey (:recommend r)))
    (is (report/validate-event :design-decision r))))

(deftest a-premise-a-route-finding-names-is-refuted-too
  ;; Citing a health observation files the finding under routing-coherent and takes its claim-id
  ;; off; the judge still named the premise, so it is refuted all the same.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "proceed" :reason "r" :asks ""
                                  :checks [{:check "relation_honest" :status "held" :note "n"}]
                                  :findings [{:claim-id "agg-sums" :claim "a second summing path"
                                              :cites ["invoice-resums" "src/b.clj:9"]}]
                                  :premise_rulings [{:id "agg-sums" :ruling "confirmed" :reason "r"
                                                     :evidence ["src/a.clj:3"]}]})
           4 any-era ["invoice-resums"] nil nil ["agg-sums"])]
    (is (= :refuted (:ruling (first (:premise-rulings r)))))
    (is (= :resurvey (:recommend r)))))

(deftest a-premise-a-relation-honest-finding-names-is-not-refuted
  ;; Watched (design-loop 6646ff4a, 86b3eb36, 58d92254): a finding that the design breaks a baseline
  ;; id :breaks omits names that id, and the judge's :amend became a re-survey of a premise it had
  ;; confirmed.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "amend" :reason "r" :asks ""
                                  :checks [{:check "relation_honest" :status "broken" :note "n"}]
                                  :findings [{:claim-id "agg-sums" :check "relation_honest"
                                              :claim ":breaks omits agg-sums" :cites ["src/b.clj:9"]}]
                                  :premise_rulings [{:id "agg-sums" :ruling "confirmed" :reason "r"
                                                     :evidence ["src/a.clj:3"]}]})
           4 any-era nil nil nil ["agg-sums"])]
    (is (= :confirmed (:ruling (first (:premise-rulings r)))) "the judge's ruling stands")
    (is (= :amend (:recommend r)) "the round amends the design")
    (is (report/validate-event :design-decision r))))

(deftest a-decision-that-ruled-no-premise-is-judged-again
  ;; A decision from before premises were ruled says nothing a re-survey could be narrowed to.
  (let [citing (assoc design :seq 5 :invariants ["the total is summed on [c1]"])
        why    (fn [subject j]
                 (with-redefs [ws/entries-of   (fn [_ _ _] [])
                               ws/entry-at-seq (fn [_ _ n] (when (= 3 n) baseline))]
                   (#'record/why-judged-again {:iter 1} [:nido "ws-1"] subject {:code-identity "t"}
                                              j (constantly true))))
        legacy {:seq 10 :code-identity "t" :recommend :resurvey}]
    (is (= :premises-unruled (why citing legacy)))
    (is (= :answered (with-redefs [record/person-notes (fn [_ _] [{:seq 12 :text "phase it"}])]
                       (why (assoc design :seq 5) legacy)))
        "a note written after it is the person's words, read afresh like a blocker answer")
    (is (nil? (why citing (assoc legacy :premise-rulings [{:id "c1" :ruling :refuted :reason "r"}]))))
    (is (nil? (why (assoc design :seq 5) legacy)) "a design resting on no premise needs no ruling")))

(deftest a-legacy-composition-reaches-the-judge-only-as-a-selected-claim
  (let [shown? #(str/includes? (record/design-prompt {:design % :baseline baseline})
                               "Only the aggregate can see the lines")]
    (is (not (shown? design)) "a design neither citing nor breaking it is not shown it")
    (is (shown? (update design :invariants conj "summed as [composition] says"))
        "one citing it is shown it as a premise")))

(deftest the-design-judges-last-word-keeps-the-premises-its-own
  ;; The reminder ending every design prompt told the judge the baseline was another round's to
  ;; check, after the prompt asked it to check the premises.
  (let [p    (record/design-prompt {:design citing-design :baseline baseline})
        tail (subs p (str/last-index-of p "\n---\n"))]
    (is (str/includes? tail "THE PREMISES it rests on"))
    (is (not (str/includes? tail "and not whether the baseline is")))))

(deftest a-round-rules-every-premise-it-was-shown
  (let [r (record/parse-design-decision
           (premise-answer "proceed" [{:id "agg-sums" :ruling "confirmed" :reason "read" :evidence ["src/a.clj:3"]}
                                      {:id "inv-renders" :ruling "confirmed" :reason "trust me"}])
           4 any-era nil nil nil ["agg-sums" "inv-renders" "agg-third"])]
    (is (= :proceed (:recommend r)) "nothing refuted, nothing re-surveyed")
    (is (= [:confirmed :unchecked :unchecked] (mapv :ruling (:premise-rulings r)))
        "a confirmation citing nothing it read, and a premise left unruled, are unchecked")
    (is (= ["src/a.clj:3"] (:checked-at (first (:premise-rulings r)))))))

(deftest a-premise-the-judge-rules-unchecked-with-a-reason-is-out-of-the-code-s-reach
  ;; store-read-cost, graph-replaced-whole, drain-holds-no-design: unchecked in 22 runs for a
  ;; measurement, a past revision, a production ledger — what no later round can read either.
  (let [r (record/parse-design-decision
           (premise-answer "proceed" [{:id "agg-sums" :ruling "unchecked" :reason "a host measurement"}
                                      {:id "inv-renders" :ruling "unchecked" :reason ""}])
           4 any-era nil nil nil ["agg-sums" "inv-renders" "agg-third"])]
    (is (= [{:id "agg-sums" :ruling :unchecked :reason "a host measurement" :out-of-reach true}
            {:id "inv-renders" :ruling :unchecked :reason "the judge gave no reason"}
            {:id "agg-third" :ruling :unchecked :reason "left without a ruling"}]
           (:premise-rulings r))
        "only the judge's own reasoned unchecked is out of reach; the rest are asked again")))

(deftest a-nested-resurvey-judges-only-the-refuted-premises
  (let [narrowed #'record/narrowed-to
        subject  {:model {:elements [{:id "m" :sort :module}]
                          :claims [{:id "a" :about ["m"] :statement "s" :evidence {:by :round}}
                                   {:id "b" :about ["m"] :statement "s" :evidence {:by :round}}]}}
        inputs   {:settled {"a" {:ws-id "ws-1" :seq 3}}}
        out      (narrowed inputs #{"a"} subject)]
    (is (= inputs (narrowed inputs #{} subject)) "no narrowing asked, nothing changes")
    (is (not (contains? (:settled out) "a")) "a refuted premise is checked even when it was settled")
    (is (contains? (:excluded out) "b") "every other claim is held outside the round")
    (is (not (contains? (:settled out) "b"))
        "as an exclusion, never a settlement: nothing confirmed it")))

(deftest an-excluded-subject-a-reading-refutes-is-no-overridden-settlement
  ;; A narrowed re-survey's judge may still report a claim outside its scope false. Read as a
  ;; settlement, that was an :overrides-settled with no :seq, which the ledger refuses — losing the
  ;; whole review.
  (let [subject {:format :baseline :seq 3
                 :model {:elements [{:id "m" :sort :module}]
                         :claims [{:id "a" :about ["m"] :statement "s" :evidence {:by :round}}
                                  {:id "b" :about ["m"] :statement "s" :evidence {:by :round}}]}}
        {:keys [settled excluded]} (#'record/narrowed-to {:settled {}} #{"a"} subject)
        review  {:format :baseline-review :baseline-seq 3 :verdict :falsified :reason "r"
                 :findings [{:claim-id "b" :claim "b is false" :cites ["src/b.clj:1"]}]}
        out     (#'record/with-readings review report/review-holds?
                                        {:settled settled :asked (#'record/owed-rulings subject
                                                                  (#'record/outside-checks settled excluded))})]
    (is (= #{"m" "b"} (set excluded)))
    (is (nil? (:overrides-settled out)))))

;; ── What an unrefuted :resurvey hands the nested baseline round ─────────────
;;
;; unrefuted-resurvey-narrows-to-named-subjects: a :resurvey whose round refuted no premise narrows
;; the nested round to exactly the survey subjects its findings name — claims and elements, by claim
;; id or quoted [id] in cites. One that names none narrows nothing.

(def ^:private named-subjects-survey
  {:format :baseline :seq 11
   :model {:elements [{:id "m" :sort :module :hides "how totals round"}
                      {:id "other" :sort :module :hides "how lines load"}
                      {:id "bare" :sort :operation}]
           :claims [{:id "c1" :about ["m"] :statement "s" :evidence {:by :round}}
                    {:id "c2" :about ["other"] :statement "s" :evidence {:by :round}}]}})

(defn- unrefuted-resurvey-ids [findings]
  (set (keys (#'record/resurvey-refutations
              {:appended-seq 14
               :record {:format :design-decision :recommend :resurvey
                        :premise-rulings [{:id "c2" :ruling :confirmed}]
                        :findings findings}}
              "ws-1" named-subjects-survey {:format :design}))))

(deftest an-unrefuted-resurvey-narrows-to-the-subjects-its-findings-name
  (testing "an element named by claim id, and a claim quoted [id] in cites — and no other subject"
    (is (= #{"m" "c1"}
           (unrefuted-resurvey-ids [{:claim-id "m" :claim "it hides nothing" :evidence ["src/m.clj:3"]}
                                    {:claim-id "design-own" :claim "x" :cites ["Baseline [c1] s"]}]))))
  (testing "a claim named by :claim-ids"
    (is (= #{"c2"} (unrefuted-resurvey-ids [{:claim-ids ["c2"] :claim "x"}]))))
  (testing "a confirmed premise the findings do not name is not re-checked"
    (is (not (contains? (unrefuted-resurvey-ids [{:claim-id "m" :claim "x"}]) "c2"))))
  (testing "findings that name no survey subject narrow nothing"
    (is (empty? (unrefuted-resurvey-ids [{:claim-id "design-own" :claim "x" :cites ["src/x.clj:1"]}])))
    (is (empty? (unrefuted-resurvey-ids []))))
  (testing "a subject no judge can rule on is not one the round can be narrowed to"
    (is (empty? (unrefuted-resurvey-ids [{:claim-id "bare" :claim "it is not there"}])))))

(deftest a-refuted-premise-still-narrows-the-resurvey-to-itself
  ;; refuted-premise-narrows-resurvey is unchanged: with a premise refuted, the findings' other
  ;; named subjects are not handed on.
  (let [design {:format :design :summary "rounding sits where [c1] puts it"}
        out    (#'record/resurvey-refutations
                {:appended-seq 14
                 :record {:format :design-decision :recommend :resurvey
                          :premise-rulings [{:id "c1" :ruling :refuted :reason "r"}]
                          :findings [{:claim-ids ["c1"] :claim "false" :evidence ["src/x.clj:9"]}
                                     {:claim-id "m" :claim "it hides nothing"}]}}
                "ws-1" named-subjects-survey design)]
    (is (= #{"c1"} (set (keys out))))
    (is (= {:ws-id "ws-1" :seq 14} (select-keys (get out "c1") [:ws-id :seq])))))

(deftest a-stops-questions-are-reconciled-as-one-set
  ;; one-reconciled-ask / answered-never-reposed: the reconciling read settles, orders or keeps each
  ;; question, by the person's entry, and merges kept questions about one decision.
  (let [qs      [{:id "q1" :claim "a" :text "Narrow the gate?"} {:id "q2" :claim "b" :text "Phase it?"}
                 {:id "q3" :claim "c" :text "Drop the launcher?"} {:id "q4" :claim "c" :text "Keep the launcher?"}]
        answers {:answered-since [{:seq 11 :kind :blocker :why "narrow it"} {:seq 26 :kind :note :why "phase it"}]
                 :words [{:seq 11 :kind :blocker :why "narrow it"} {:seq 26 :kind :note :why "phase it"}]}
        asked   (atom [])
        read    (fn [answer]
                  (with-redefs [record/run-round! (fn [r] (swap! asked conj r) {:ok (json/generate-string answer)})]
                    (binding [record/*reconcile-round* {:cwd "/w" :run-id "r" :label "reconcile-1"}]
                      (record/reconcile-asks qs answers 32))))
        good    {:settled [{:id "q1" :settled_by 11 :applied_in 32 :by "narrow it"}]
                 :ordered [{:id "q2" :answer 26}]
                 :kept    [{:questions ["q3" "q4"] :claim "c" :asked_as "q3"}]}]
    (is (= {:outcome :reconciled :kept [] :settled [] :ordered []} (record/reconcile-asks [] answers 32))
        "no question, nothing to read")
    (is (= :unreconciled (:outcome (record/reconcile-asks qs answers 32))) "no read launched is no set")
    (is (= {:outcome :reconciled
            :settled [{:id "q1" :settled-by 11 :applied-in 32 :by "narrow it"}]
            :ordered [{:id "q2" :answer 26}]
            :kept    [{:questions ["q3" "q4"] :claim "c" :text "Drop the launcher?"}]}
           (read good))
        "a merged entry is asked in the words of the one id the read names, never joined")
    (is (= :reconcile-asks (:kind (last @asked))))
    (is (str/includes? (:prompt (last @asked)) "entry 26 (note): phase it") "the person's words, notes included")
    (is (str/includes? (:prompt (last @asked)) "q4 [c]: Keep the launcher?"))
    (testing "a read that is not one reconciled set"
      (is (= :unreconciled (:outcome (read (assoc good :kept [])))) "a question unaccounted for")
      (is (= :unreconciled (:outcome (read (assoc good :settled [{:id "q1" :settled_by 30 :applied_in 0 :by "x"}]))))
          "a settlement by an entry that is not the person's")
      (is (= :unreconciled (:outcome (read (assoc good :ordered [{:id "q2" :answer 99}])))))
      (is (= :unreconciled (:outcome (with-redefs [record/run-round! (constantly {:outcome :timed-out :detail "slow"})]
                                       (binding [record/*reconcile-round* {:cwd "/w" :run-id "r"}]
                                         (record/reconcile-asks qs answers 32)))))
          "a read that never answered"))))

(deftest a-kept-decision-is-asked-in-the-judges-own-words
  ;; reconcile-keeps-judge-words: the read names, per kept entry, the one id whose question, context
  ;; and branches are asked, and writes and joins no words. The fixture's words are the judge's in
  ;; design-loop-e70feffc, whose rewritten ask dropped the cost a branch states — posed now as the
  ;; question's branches, not as ids of their own.
  (let [branches [{:label "Replace only a matching wait"
                   :summary "A new wait for the session coming up takes over and sends one notification in the new words."
                   :consequence "A later retry would put nido's wait back beside theirs and notify twice."
                   :recommended? true}
                  {:label "Always keep both" :summary "Both explanations stay, and each wait sends its own notification."}]
        q1      {:id "q1" :claim "a" :posed true
                 :text "If someone adds their own wait for a unit's session coming up, should theirs replace nido's?"
                 :context "After a retry, nido waits for a unit's work session to come up."
                 :options branches}
        q2      {:id "q2" :claim "a" :posed true :text "Should a user's own wait replace nido's?"}
        q3      {:id "q3" :claim "b" :posed true :text "Phase it?"}
        qs      [q1 q2 q3]
        answers {:answered-since [] :words []}
        asked   (atom [])
        read    (fn [kept]
                  (with-redefs [record/run-round! (fn [r] (swap! asked conj r)
                                                    {:ok (json/generate-string {:settled [] :ordered [] :kept kept})})]
                    (binding [record/*reconcile-round* {:cwd "/w" :run-id "r" :label "reconcile-1"}]
                      (record/reconcile-asks qs answers 32))))]
    (let [r (read [{:questions ["q1" "q2"] :claim "a" :asked_as "q1"}
                   {:questions ["q3"] :claim "b" :asked_as "q3"}])]
      (is (= :reconciled (:outcome r)))
      (is (= [{:questions ["q1" "q2"] :claim "a" :posed true :text (:text q1) :context (:context q1) :options branches}
              {:questions ["q3"] :claim "b" :posed true :text "Phase it?"}]
             (:kept r))
          "the merged entry asked as q1 — its question, context and branches whole, the cost included"))
    (is (= (:text q2) (:text (first (:kept (read [{:questions ["q1" "q2"] :claim "a" :asked_as "q2"}
                                                  {:questions ["q3"] :claim "b" :asked_as ""}])))))
        "asked as the id the read names, and an entry of one id as that one")
    (let [prompt (:prompt (last @asked))]
      (is (str/includes? prompt "You write none of your own words, and join\n            none") "the read is told it writes none")
      (is (str/includes? prompt "context: After a retry") "and shown each question's context")
      (is (str/includes? prompt "option (recommended): Replace only a matching wait — A new wait")
          "and its branches, the recommended one marked")
      (is (not (str/includes? prompt "list those ids under options")) "never asked to name an answer by id"))
    (testing "a kept entry naming no id it merges is no set"
      (is (= :unreconciled (:outcome (read [{:questions ["q1" "q2"] :claim "a" :asked_as "q3"}
                                            {:questions ["q3"] :claim "b" :asked_as "q3"}]))))
      (is (= :unreconciled (:outcome (read [{:questions ["q1" "q2"] :claim "a" :asked_as ""}
                                            {:questions ["q3"] :claim "b" :asked_as "q3"}])))))))

;; ── stop-ask-shown: what a design run's stop shows the person ─────────────────────────────────

(def ^:private posed-pool
  "Two questions a design judge posed under the decision parse: the first with its branches, the
   one its derivation supports marked, and its context; the second with open answers."
  [{:id "q1" :claim "pool-in-scope" :posed true
    :text "Should the connection pool be part of this change?"
    :context "The pool is a third of the change, and tutors wait on it."
    :options [{:label "Keep the pool in" :summary "The change carries the pool." :recommended? true}
              {:label "Leave the pool out" :summary "The pool lands later."
               :consequence "Tutors wait a release for it."}]}
   {:id "q2" :claim nil :posed true :text "Should it land in two steps?"}])

(def ^:private pool-design
  {:format :design :seq 24 :summary "The connection pool moves into the order service."})

(defn- shown-text
  "Every word a blocker shows the person: its summary, its question(s) and their context, and its
   branches — what nothing may cite the ledger in."
  [b]
  (str/join "\n" (remove nil? (concat [(:summary b) (:needs b)]
                                      (mapcat (juxt :question :context) (:questions b))
                                      (mapcat (juxt :label :summary :consequence)
                                              (concat (:options b) (mapcat :options (:questions b))))))))

(defn- reconciled
  "`reconcile-asks` over `posed-pool`, its read answering `kept`."
  [kept]
  (with-redefs [record/run-round! (constantly {:ok (json/generate-string {:settled [] :ordered [] :kept kept})})]
    (binding [record/*reconcile-round* {:cwd "/w" :run-id "design-loop-3fc0550d" :label "reconcile-1"}]
      (record/reconcile-asks posed-pool {:answered-since [] :words []} 24))))

(defn- stop
  "The blocker a stop of run design-loop-3fc0550d appends over decision entry 31 from `kept`, after
   its posing pass (`pose-the-rest`) over `design`."
  [design kept unreconciled?]
  (let [p (#'record/pose-the-rest design kept)]
    (is (nil? (:unposed p)) "words a judge posed need no posing judge")
    (#'record/stop-blocker {:format :design-decision} 31 "design-loop-3fc0550d" (:summary p) (:kept p) [] unreconciled?)))

(deftest a-reconciled-stop-asks-the-judges-questions-with-their-branches
  ;; stop-ask-shown, stop-asks-the-question, stop-summary-is-the-design, reconcile-keeps-judge-words.
  (testing "one question kept: its sentence the question, its branches beside it, its context after the design's summary"
    (let [r (reconciled [{:questions ["q1" "q2"] :claim "pool-in-scope" :asked_as "q1"}])
          b (stop pool-design (:kept r) false)]
      (is (= :reconciled (:outcome r)))
      (is (= b (report/validate-event :blocker b)) "it validates on write")
      (is (= "Should the connection pool be part of this change?" (:needs b)))
      (is (= [["Keep the pool in" true] ["Leave the pool out" nil]] (mapv (juxt :label :recommended?) (:options b)))
          "the branches as options, the recommended one marked")
      (is (= (str (:summary pool-design) "\n\nThe pool is a third of the change, and tutors wait on it.") (:summary b)))
      (is (empty? (report/shown-problems (shown-text b))) "it names no run, round, entry or question id")
      (is (not (str/includes? (shown-text b) "design-loop")))
      (is (not (re-find #"(?i)how do you answer|worded in full|only you can decide" (shown-text b))))
      (is (= {:run-id "design-loop-3fc0550d" :decision-seq 31 :questions [["q1" "q2"]]} (:design-ask b))
          "the run's identity stays on :design-ask")))
  (testing "two questions kept: each on its own entry, its branches with it"
    (let [r (reconciled [{:questions ["q1"] :claim "pool-in-scope" :asked_as "q1"}
                         {:questions ["q2"] :claim "" :asked_as "q2"}])
          b (stop pool-design (:kept r) false)]
      (is (= b (report/validate-event :blocker b)))
      (is (= ["Should the connection pool be part of this change?" "Should it land in two steps?"]
             (mapv :question (:questions b))))
      (is (= [(:options (first posed-pool)) nil] (mapv :options (:questions b))))
      (is (= "The pool is a third of the change, and tutors wait on it." (:context (first (:questions b)))))
      (is (not (contains? b :options)) "no branches beside :needs when several are asked")
      (is (= (:summary pool-design) (:summary b)))
      (is (empty? (report/shown-problems (shown-text b)))))))

(deftest an-unreconciled-stop-asks-the-judges-questions-with-their-branches
  ;; stop-ask-shown: two reads yielding no set put every question as its judge posed it, branches kept.
  (let [r (with-redefs [record/run-round! (constantly {:outcome :timed-out :detail "slow"})]
            (#'record/reconcile-twice posed-pool {:answered-since [] :words []} 24
                                      {:cwd "/w" :run-id "design-loop-3fc0550d" :label "reconcile"}))
        kept (:kept (#'record/all-kept posed-pool))
        b    (stop pool-design kept true)]
    (is (= :unreconciled (:outcome r)))
    (is (= b (report/validate-event :blocker b)) "it validates on write")
    (is (true? (:unreconciled b)))
    (is (= ["Should the connection pool be part of this change?" "Should it land in two steps?"]
           (mapv :question (:questions b))))
    (is (= [(:options (first posed-pool)) nil] (mapv :options (:questions b))) "its branches are not dropped")
    (is (str/starts-with? (:summary b) (:summary pool-design)))
    (is (str/includes? (:summary b) "not checked against what you have already answered"))
    (is (empty? (report/shown-problems (shown-text b))) "it names no run, round, entry or question id")))

(deftest a-stop-poses-what-no-judge-posed-and-asks-no-one-when-it-cannot
  ;; stop-poses-the-rest: an amend stage's line and a summary citing the ledger are posed by a design
  ;; judge under the parse's rule; two answers that break it write no blocker.
  (let [line   {:questions ["q3"] :claim nil :text "[pool-in-scope] — the amender could not hold it"}
        design (assoc pool-design :summary "Entry 23's design, amended in round 2.")
        rounds (atom [])
        pose   (fn [restated summary]
                 (with-redefs [record/run-round! (fn [r] (swap! rounds conj r) (posing/answer r restated summary))]
                   (binding [record/*pose-round* {:cwd "/w" :run-id "design-loop-3fc0550d" :label "pose"}]
                     (#'record/pose-the-rest design [line]))))]
    (let [p (pose {"q3" {:text "Should the pool stay in scope?"
                         :options [{:label "Keep it" :summary "s" :consequence "" :recommended true}
                                   {:label "Drop it" :summary "t" :consequence "" :recommended false}]}}
                  "The connection pool moves into the order service.")
          b (#'record/stop-blocker {} 31 "design-loop-3fc0550d" (:summary p) (:kept p) [] false)]
      (is (= :pose-questions (:kind (first @rounds))))
      (is (str/includes? (:prompt (first @rounds)) "[pool-in-scope] — the amender could not hold it"))
      (is (str/includes? (:prompt (first @rounds)) "restate it under") "a summary citing the ledger is restated")
      (is (= "Should the pool stay in scope?" (:needs b)))
      (is (= [["Keep it" true] ["Drop it" nil]] (mapv (juxt :label :recommended?) (:options b))))
      (is (= "The connection pool moves into the order service." (:summary b)))
      (is (= b (report/validate-event :blocker b))))
    (reset! rounds [])
    (let [p (pose {"q3" {:text "As entry 23 asked in round 2, keep q1?"}} "Entry 23's design.")]
      (is (= 2 (count @rounds)) "turned back once, asked once more")
      (is (str/includes? (:prompt (second @rounds)) "TURNED BACK") "the second is told what was wrong")
      (is (= ["[pool-in-scope] — the amender could not hold it"] (get-in p [:unposed :questions]))
          "no blocker: the run ends naming them")
      (is (nil? (:kept p))))
    (is (some? (:unposed (#'record/pose-the-rest design [line]))) "no posing judge launched is no posing")))

(deftest a-judges-question-citing-the-ledger-is-turned-back-for-it-to-rewrite
  ;; judge-poses-branches: the decision parse refuses a posed question a blocker would refuse, branches
  ;; outside 2..cap, and any part citing the ledger by coordinate; the round asks the judge again.
  (let [answer (fn [q] (json/generate-string {:recommend "ask" :reason "r" :asks "Keep the pool?"
                                              :checks [{:check "goal_served" :status "broken" :note "n"}]
                                              :findings [] :questions [q]}))
        parse  #(record/parse-design-decision (answer %) 9 #{:goal-served})
        good   {:id "q1" :text "Keep the pool in this change?" :context "It is a third of the change."
                :options [{:label "Keep it" :summary "The change carries it." :consequence "" :recommended true}
                          {:label "Drop it" :summary "It lands later." :consequence "Tutors wait." :recommended false}]}]
    (is (= [{:id "q1" :text "Keep the pool in this change?" :context "It is a third of the change." :posed true
             :options [{:label "Keep it" :summary "The change carries it." :recommended? true}
                       {:label "Drop it" :summary "It lands later." :consequence "Tutors wait."}]}]
           (:questions (parse good)))
        "posed in its parts, the recommended branch marked")
    (is (report/validate-event :design-decision (parse good)) "and the ledger takes it")
    (doseq [[why q] [["a question citing an entry"  (assoc good :text "Keep the pool entry 23 asked about?")]
                     ["context naming a round"      (assoc good :context "Round 3 found it.")]
                     ["a branch naming a question id" (assoc-in good [:options 1 :summary] "As q2 says.")]
                     ["a run id"                    (assoc good :context "design-loop-3fc0550d asked it.")]
                     ["not one question"            (assoc good :text "Keep the pool. It is big.")]
                     ["one branch"                  (update good :options (comp vec butlast))]]]
      (is (= :question-unposed (:refused (parse q))) why))
    (testing "the round asks the judge once more, saying what was wrong"
      (let [prompts (atom [])
            answers (atom [(answer (assoc good :context "Round 3 found it.")) (answer good)])
            r       (with-redefs [record/run-round! (fn [r] (swap! prompts conj (:prompt r))
                                                      (let [a (first @answers)] (swap! answers rest) {:ok a}))]
                      (#'record/judged-again {:kind :design-decision :label "judge"} "THE PROMPT"
                                             #(record/parse-design-decision % 9 #{:goal-served})))]
        (is (= :ask (:recommend r)) "the rewritten question is the round's")
        (is (= 2 (count @prompts)))
        (is (str/includes? (second @prompts) "a round (\"Round 3\")") "told what cited the ledger")))))

;; ── held-changes-declared-and-judged ─────────────────────────────────────────

(def ^:private declaring-design
  (assoc design :seq 12
   :model {:claims [{:id "a" :statement "A holds. It holds for drafts."}
                    {:id "b" :statement "B is the rest."}]}
   :held-changes [{:clause "a#2" :as :applies-answer :answer 11}
                  {:clause "b#1" :as :keeps-meaning}]))

(deftest a-declaration-the-judge-left-unruled-is-carried-until-it-is-ruled
  ;; ace26ed6, held-changes-declared-and-judged: the next amendment, touching only b, dropped a#2's
  ;; declaration, and the change was never judged.
  (let [next-design (assoc declaring-design :seq 13 :held-changes []
                           :model {:claims [{:id "a" :statement "A holds. It holds for drafts."}
                                            {:id "b" :statement "B is the rest, repaired."}]})
        carried     #(mapv :clause (:held-changes (#'record/declared-held-changes {} declaring-design next-design %)))]
    (is (= ["a#2" "b#1"] (carried {:design-seq 12 :held-change-rulings []}))
        "neither was ruled: both still owe a ruling")
    (is (= ["b#1"] (carried {:design-seq 12 :held-change-rulings [{:clause "a#2" :ruling :holds :why "w"}]}))
        "a ruled declaration is not carried")
    (is (= ["a#2" "b#1"] (carried {:design-seq 9 :held-change-rulings [{:clause "a#2" :ruling :holds :why "w"}]}))
        "a ruling over another design rules none of this one's")))

(deftest a-person-bound-finding-keeps-its-weight-through-a-resurvey
  ;; 647970fe, person-findings-weighed: an :ask over a refuted premise became :resurvey, and the
  ;; parser stripped every finding's :for-person and :weight, so the invalidating stop never fired.
  (let [r (record/parse-design-decision
           (json/generate-string {:recommend "ask" :reason "r" :asks "Is the goal still this one?"
                                  :asks_about ["goal"]
                                  :checks [{:check "goal_served" :status "broken" :note "n"}]
                                  :findings [{:claim-id "goal" :claim "the goal moved" :cites ["c"] :check "goal_served"
                                              :for_person true :weight "invalidating"}
                                             {:claim-id "agg-sums" :claim "a second summing path"
                                              :cites ["src/b.clj:9"]}]
                                  :premise_rulings [{:id "agg-sums" :ruling "refuted" :reason "r"}]})
           4 any-era nil nil #{"goal" "agg-sums"} ["agg-sums"])]
    (is (= :resurvey (:recommend r)))
    (is (true? (#'record/invalidating? r)) "the judge's weight stands through the re-route")
    (is (report/validate-event :design-decision r) "and the ledger takes it")))

(deftest the-judge-is-shown-each-declared-held-change-to-rule
  (let [p (record/design-prompt {:design declaring-design
                                 :answers {:grant-holds {"a" ["A holds." "It holds for published ones."]}}})]
    (is (str/includes? p "HELD CHANGES THIS AMENDMENT DECLARED"))
    (is (str/includes? p "  a#2 — declared applies-answer, applying entry 11\n      granted: A holds.\n      granted: It holds for published ones.\n      now:     A holds. It holds for drafts.\n"))
    (is (str/includes? p "  b#1 — declared keeps-meaning"))
    (is (not (str/includes? (record/design-prompt {:design (dissoc declaring-design :held-changes)})
                            "HELD CHANGES THIS AMENDMENT DECLARED"))
        "nothing declared, nothing to rule")))

(deftest a-declared-held-change-is-ruled-and-only-an-altered-grant-is-asked
  (let [rule (fn [d] (#'record/with-held-rulings d declaring-design))
        base {:format :design-decision :recommend :proceed :design-seq 12 :reason "r"
              :checks [{:check :goal-served :status :held :note "n"}]}]
    (testing "every declaration held: the proceed stands"
      (let [d (rule (assoc base :held-change-rulings [{:clause "a#2" :ruling :holds :why "as entry 11 says"}
                                                      {:clause "b#1" :ruling :holds :why "same meaning"}]))]
        (is (= :proceed (:recommend d)))
        (is (nil? (:unruled d)))
        (is (= 2 (count (:held-change-rulings d))))))
    (testing "a declaration with no ruling is unruled, which stops a proceed"
      (let [d (rule (assoc base :held-change-rulings [{:clause "a#2" :ruling :holds :why "w"}
                                                      {:clause "z#1" :ruling :holds :why "no such declaration"}]))]
        (is (= ["b#1"] (:unruled d)))
        (is (= ["a#2"] (mapv :clause (:held-change-rulings d))) "a ruling on no declaration is dropped")
        (is (false? (report/proceeds? d)))))
    (testing "a refuted declaration is the amender's: the clause goes back, nobody is asked"
      (let [d (rule (assoc base :held-change-rulings [{:clause "a#2" :ruling :holds :why "w"}
                                                      {:clause "b#1" :ruling :refuted :why "it narrows B"}]))
            [f] (:findings d)]
        (is (= :amend (:recommend d)))
        (is (= "b" (:claim-id f)))
        (is (not (:for-person f)))
        (is (str/includes? (:claim f) "Put the clause back as the person granted it."))
        (is (str/blank? (str (:asks d))))))
    (testing "only a ruling that the change alters the grant is the person's, weighed"
      (let [d (rule (assoc base :held-change-rulings [{:clause "a#2" :ruling :alters-grant :why "drafts were never granted"
                                                       :weight :detail}
                                                      {:clause "b#1" :ruling :holds :why "w"}]))
            [f] (:findings d)]
        (is (= :ask (:recommend d)))
        (is (= {:claim-id "a" :for-person true :weight :detail} (select-keys f [:claim-id :for-person :weight])))
        (is (str/includes? (:asks d) "May [a#2] change as the amendment has it? drafts were never granted"))
        (is (= d (report/validate-event :design-decision d)) "the ledger takes it"))
      (let [d (rule (assoc base :recommend :ask :asks "Is B in scope?"
                           :questions [{:id "q1" :text "Is B in scope?"}]
                           :held-change-rulings [{:clause "a#2" :ruling :alters-grant :why "w"}
                                                 {:clause "b#1" :ruling :holds :why "w"}]))]
        (is (= ["q1" "q2"] (mapv :id (:questions d))) "joined to the questions it already poses")
        (is (= :invalidating (:weight (first (:findings d)))) "unweighed is invalidating")
        (is (true? (:weight-missing (first (:findings d)))) "and marked as the judge leaving it unweighed")
        (is (= d (report/validate-event :design-decision d)) "the ledger takes it")))))

(deftest a-clause-ruled-twice-as-altering-the-grant-is-weighed-the-heavier
  ;; person-findings-weighed: the first ruling per clause was kept, dropping a heavier second.
  (let [weigh (fn [& ws]
                (-> (#'record/with-held-rulings
                     {:format :design-decision :recommend :proceed :design-seq 12 :reason "r"
                      :checks [{:check :goal-served :status :held :note "n"}]
                      :held-change-rulings (vec (for [w ws] (cond-> {:clause "a#2" :ruling :alters-grant :why "w"}
                                                              w (assoc :weight w))))}
                     declaring-design)
                    :findings first (select-keys [:weight :weight-missing])))]
    (is (= {:weight :invalidating} (weigh :detail :invalidating)))
    (is (= {:weight :invalidating} (weigh :invalidating :detail)))
    (is (= {:weight :detail} (weigh :detail :detail)))
    (is (= {:weight :invalidating :weight-missing true} (weigh :detail nil)) "an unweighed one is read invalidating")))

(deftest each-altered-grant-is-a-question-of-its-own
  ;; one-reconciled-ask: a stop settles, orders or keeps each question apart, so two altered
  ;; clauses on a decision that asked nothing else are two questions, not one q1.
  (let [d (#'record/with-held-rulings
           {:format :design-decision :recommend :proceed :design-seq 12 :reason "r"
            :checks [{:check :goal-served :status :held :note "n"}]
            :held-change-rulings [{:clause "a#2" :ruling :alters-grant :why "drafts were never granted"}
                                  {:clause "b#1" :ruling :alters-grant :why "B narrowed"}]}
           declaring-design)]
    (is (= ["q1" "q2"] (mapv :id (:questions d))))
    (is (str/includes? (:text (second (:questions d))) "[b#1]"))
    (is (= d (report/validate-event :design-decision d)) "the ledger takes it")))

(deftest a-question-a-stop-ordered-or-settled-holds-nothing-back
  ;; one-reconciled-ask, answered-never-reposed: read off a real :asked-of, an ask whose reconciled
  ;; set ordered a question to the amender, or settled it, no longer holds its claims; only what it
  ;; kept does.
  (let [claim  (fn [id text] {:id id :statement text})
        d32    {:format :design :seq 32 :model {:claims [(claim "x" "X holds.") (claim "y" "Y holds. It is phased.")]}}
        ask    {:format :design-decision :seq 35 :design-seq 32 :recommend :ask :run-id "r1"
                :asks "Is X in scope?"
                :findings [{:claim-id "x" :for-person true :claim "x?"} {:claim-id "y" :for-person true :claim "y?"}]}
        ledger (fn [d] {10 {:format :note :seq 10} 32 d32 35 d})
        held   (fn [d] (with-redefs [record/person-notes (fn [_ _] [{:seq 10 :text "phase y from 2"}])]
                         (let [entries (ledger d)
                               of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
                           (with-redefs [ws/amended-seqs (constantly #{})
                                         ws/entry-at-seq (fn [_ _ n] (get entries n))
                                         ws/entries-of   (fn [_ _ k] (of-kind k))]
                             (#'record/ledger-asked :nido "ws-1" d32)))))]
    (is (= ["x" "y"] (held ask)) "an ask nobody reconciled holds every claim it filed for the person")
    (is (= ["x"] (held (assoc ask :questions [{:id "q1" :text "Is X in scope?"}] :kept-claims ["x"]
                              :ordered-questions [{:id "q2" :answer 10}])))
        "the ordered question's claim is released; the kept one's still holds")
    (is (= [] (held (assoc ask :asks-settled true :asks "Nothing is left to ask."
                           :settled-questions [{:id "q1" :source :reconciled :settled-by 10}]
                           :ordered-questions [{:id "q2" :answer 10}])))
        "a set that kept nothing holds nothing")
    (testing "a later decision settling every question by a person's entry releases the ask"
      (let [later {:format :design-decision :seq 40 :design-seq 32 :recommend :amend :run-id "r2"
                   :settled-questions [{:id "q1" :source :judge :settled-by 10 :by "phase y"}]}
            ask   (assoc ask :questions [{:id "q1" :text "Is X in scope?"}])
            go    (fn [extra] (with-redefs [record/person-notes (fn [_ _] [{:seq 10 :text "phase y from 2"}])]
                                (let [entries (assoc (ledger ask) 40 extra)
                                      of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
                                  (with-redefs [ws/amended-seqs (constantly #{})
                                                ws/entry-at-seq (fn [_ _ n] (get entries n))
                                                ws/entries-of   (fn [_ _ k] (of-kind k))]
                                    (#'record/ledger-asked :nido "ws-1" d32)))))]
        (is (= [] (go later)) "whichever run recorded the settlement")
        (is (= ["y"] (go (assoc later :recommend :ask :asks "Should the notice be quiet?"
                             :questions [{:id "q2" :text "Should the notice be quiet?"}]
                             :findings [{:claim-id "y" :for-person true :weight :detail :claim "y?"}])))
            "a later decision carrying an unrelated question still releases the settled one: only its own claim is held")
        (is (= ["x" "y"] (go (assoc-in later [:settled-questions 0 :settled-by] 99)))
            "a settlement naming no entry of the person's settles nothing")))
    (testing "a reconciled stop keeping a question is released once a later decision settles it"
      ;; 3ce7f087: the set's :kept-claims held the claim even after a person's entry answered it.
      (let [ask   (assoc ask :questions [{:id "q1" :text "Is X in scope?"}] :kept-claims ["x"]
                         :ordered-questions [{:id "q2" :answer 10}])
            later {:format :design-decision :seq 40 :design-seq 32 :recommend :ask :run-id "r2"
                   :asks "Should the notice be quiet?"
                   :questions [{:id "q3" :text "Should the notice be quiet?"}]
                   :findings [{:claim-id "y" :for-person true :weight :detail :claim "y?"}]
                   :settled-questions [{:id "q1" :source :judge :settled-by 10 :by "phase y"}]}
            go    (fn [extra] (with-redefs [record/person-notes (fn [_ _] [{:seq 10 :text "phase y from 2"}])]
                                (let [entries (assoc (ledger ask) 40 extra)
                                      of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
                                  (with-redefs [ws/amended-seqs (constantly #{})
                                                ws/entry-at-seq (fn [_ _ n] (get entries n))
                                                ws/entries-of   (fn [_ _ k] (of-kind k))]
                                    (#'record/ledger-asked :nido "ws-1" d32)))))]
        (is (not (some #{"x"} (go later))) "x's question was answered by entry 10")
        (is (some #{"x"} (go (assoc-in later [:settled-questions 0 :settled-by] 99)))
            "a settlement naming no entry of the person's releases nothing")))
    (testing "a set keeping two questions releases the claim of the one settled later"
      ;; 3ce7f087: release went by every kept question, so a partly settled set held both claims.
      (let [ask   (assoc ask :questions [{:id "q1" :text "Is X in scope?"} {:id "q2" :text "Is Y phased?"}]
                         :kept-claims ["x" "y"] :question-claims {"q1" "x" "q2" "y"})
            later {:format :design-decision :seq 40 :design-seq 32 :recommend :amend :run-id "r2"
                   :settled-questions [{:id "q1" :source :judge :settled-by 10 :by "phase y"}]}
            go    (fn [extra] (with-redefs [record/person-notes (fn [_ _] [{:seq 10 :text "phase y from 2"}])]
                                (let [entries (assoc (ledger ask) 40 extra)
                                      of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
                                  (with-redefs [ws/amended-seqs (constantly #{})
                                                ws/entry-at-seq (fn [_ _ n] (get entries n))
                                                ws/entries-of   (fn [_ _ k] (of-kind k))]
                                    (#'record/ledger-asked :nido "ws-1" d32)))))]
        (is (= ["y"] (go later)) "x's question is answered; y's still holds")
        (is (= ["x" "y"] (go (assoc-in later [:settled-questions 0 :settled-by] 99))))))
    (testing "a change declared as applying a person's answer is no move on a claim still asked"
      (let [r     (assoc d32 :model {:claims [(claim "x" "X holds.") (claim "y" "Y holds. It is phased from phase 2.")]})
            scope {:held ["y"] :repaired [] :clauses {}}]
        (is (= [{:id "y"}] (#'record/asked-moves {} d32 r scope #{})) "undeclared, it is the person's question")
        (is (nil? (#'record/asked-moves {} d32 (assoc r :held-changes [{:clause "y#2" :as :applies-answer :answer 10}])
                                        scope #{})))
        (is (= [{:clause "y#2" :as :applies-answer :answer 10}]
               (:held-changes (#'record/declared-held-changes {} d32 (assoc r :held-changes [{:clause "y#2" :as :applies-answer :answer 10}]))))
            "and the declaration stays on the amendment for the next judge to rule")))))

(deftest an-approval-is-cited-at-its-own-entry
  ;; answered-never-reposed: a settlement names the person's entry — an approval's is the approval,
  ;; never the design it approved, which an amender may have written.
  (let [entries {10 (assoc design :seq 10)
                 16 {:format :design-approved :seq 16 :design {:seq 10} :note "fine"}}
        a       (answered-over entries 10 :amended #{10})]
    (is (contains? (#'record/person-entries a) 16))
    (is (not (contains? (#'record/person-entries a) 10)) "the approved design is the amender's, not theirs")
    (is (= [{:seq 16 :kind :approval :text "fine"}] (#'record/person-words a)))))

(deftest a-held-change-ruling-is-parsed-from-the-judge
  (let [d (#'record/parse-design-decision
           (json/generate-string
            {:recommend "proceed" :reason "r" :checks [{:check "goal-served" :status "held" :note "n"}]
             :findings [] :confirmed [] :unchecked [] :relation_rulings [] :asks "" :asks_about []
             :clause_rulings [] :questions [] :settled_questions [] :step_back [] :secrets_moved []
             :premise_rulings []
             :held_change_rulings [{:clause "a#2" :ruling "alters_grant" :why "w" :weight "detail"}
                                   {:clause "a" :ruling "holds" :why "not a clause" :weight ""}
                                   {:clause "b#1" :ruling "maybe" :why "not a ruling" :weight ""}]})
           12 #{:goal-served} #{} nil #{"a" "b"} nil)]
    (is (= [{:clause "a#2" :ruling :alters-grant :why "w" :weight :detail}] (:held-change-rulings d)))))

(deftest a-posed-question-is-held-to-every-rule-a-blockers-question-is
  ;; judge-poses-branches: the parse refuses what the blocker contract would refuse. A choice
  ;; enumerated in prose with no branches passed the parse and was refused only by the blocker's
  ;; write, which the stop catches — the run then ended :asked parking nothing.
  (let [prose {:text "Should we choose Option A or Option B?" :posed true}]
    (is (thrown? Exception (report/validate-event :blocker {:format :blocker :summary "The pool."
                                                             :needs (:text prose) :after "The run reads it."}))
        "the blocker contract refuses it")
    (is (seq (report/posed-question-problems prose)) "and so does the parse")
    (is (empty? (report/posed-question-problems
                 (assoc prose :options [{:label "Option A" :summary "Keep the pool."}
                                        {:label "Option B" :summary "Drop the pool."}])))
        "its branches put in options, it is asked as posed")))

(deftest a-judge-posing-or-reconciling-reads-each-branch-whole
  ;; reconcile-keeps-judge-words, stop-poses-the-rest: a branch reached the posing judge as its label
  ;; and summary alone, and the judge's answer replaced it, losing its cost and its recommendation.
  (let [q   {:id "q1" :text "keep the pool" :context "ctx"
             :options [{:label "Keep" :summary "The pool stays." :consequence "Costs a migration."
                        :recommended? true}
                       {:label "Drop" :summary "The pool goes."}]}
        pose (#'record/pose-prompt {:summary "The design."} [q] false nil)
        rec  (#'record/reconcile-prompt [q] {:answered-since [] :words []} 24)]
    (doseq [[what p] [["posing" pose] ["reconciling" rec]]]
      (is (str/includes? p "option (recommended): Keep — The pool stays.") (str what ": the recommendation"))
      (is (str/includes? p "consequence: Costs a migration.") (str what ": the cost")))))

(deftest a-settlement-naming-no-change-keeps-the-question-as-its-judge-posed-it
  ;; reconcile-keeps-judge-words: a judge's unapplied settlement carried the question to the stop as
  ;; its sentence alone, so its context and branches were lost, and the stop's posing judge re-posed
  ;; it from the sentence.
  (with-redefs [record/person-notes (fn [_ _] [{:seq 13 :text "Narrow it to the added slices."}])]
    (let [q      {:id "q1" :text "Should the gate cover only the added slices?" :context "It covers all of them now."
                  :options [{:label "Only the added" :summary "The gate narrows." :consequence "Older slices go unchecked."
                             :recommended? true}
                            {:label "All of them" :summary "The gate stays as it is."}]
                  :posed true}
          ledger {10 (assoc design :seq 10)
                  12 {:format :design-decision :seq 12 :design-seq 10 :recommend :ask :asks (:text q)
                      :questions [q]}
                  14 {:format :design-decision :seq 14 :design-seq 10 :recommend :amend
                      :settled-questions [{:id "q1" :source :judge :settled-by 13 :by "narrow it"}]}}
          a      (answered-over ledger 10)
          next-d (#'record/questions-carried {:recommend :amend} (:asked a) a)
          words  (select-keys q [:text :context :options :posed])]
      (is (= [(merge {:id "q1" :settled-by 13 :by "narrow it"} words)] (:pending-settlements a))
          "the pending settlement holds the question whole")
      (is (= [(merge {:id "q1" :claim nil} words)] (#'record/chain-questions next-d a))
          "and the stop's reconciling read is given it whole"))))

;; Watched (ws-20261206-fea9aa): three rounds of one review each found another hand-written prompt
;; sentence telling a judge to name an entry — "names that entry" in the grant follow-up the last —
;; which the decision parse then turned back. Every builder that tells a judge how to word what a
;; person is shown says it in `report/shown-words-rule`'s words, and in none of its own.
(deftest every-wording-instruction-is-the-one-shown-words-rule
  (let [rule      report/shown-words-rule
        divergent #"(?i)entry number|names that entry|cite the ledger|by coordinate|question id|no entry,"
        ;; The asking guide every author of a question for a person is briefed with
        ;; (resources/asking/) rides in the decision prompt whole. It is asker-wide and stricter than
        ;; the parse — no "the seat", no "done-when 2" either — so it asks for nothing the parse
        ;; refuses, and is not a builder's own wording.
        guide     (ask/guidance :design-question)
        own-words (fn [text] (-> text (str/replace guide "") (str/replace rule "")))
        answers   {:grant          {:seq 24 :self? false :delta {:added ["figure-box"] :changed [] :dropped []}
                                    :since [{:seq 40 :kind :blocker :why "add the figure box too"}]}
                   :answered-since [{:seq 27 :kind :blocker :why "only the new slices"
                                     :to [{:seq 26 :asks "Which slices does it cover?"}]}]
                   :asked-of       {"admitted" [{:seq 40 :asks "Which form stands?"
                                                 :questions [{:id "q1" :text "Which form stands?"}]
                                                 :answered {:seq 41 :why "the first"}}]}}
        decision  (record/design-prompt {:design  design :answers answers
                                         :intent  {:goal "bound the reclaims"
                                                   :done-when ["a crash-exhausted job is not returned"]}})
        pose      (#'record/pose-prompt pool-design [{:id "q1" :text "Should it ship now?"}] true nil)
        described (fn [k] (->> (json/parse-string (get @#'record/schemas k))
                               (tree-seq coll? seq)
                               (keep #(when (and (map-entry? %) (= "description" (key %))) (val %)))))]
    (is (empty? (report/shown-problems rule)) "the rule asks for nothing the checker refuses")
    (testing "every branch of the decision prompt that words an ask is reached"
      (doseq [s ["GOAL COVERAGE" "quotes what the person wrote" "ANSWERED SINCE"
                 "in its own words (SHOWN WORDS)" "(<entry>.q<n>) as its id"]]
        (is (str/includes? decision s) s)))
    (doseq [[what text] [["the decision prompt" decision] ["the posing prompt" pose]]]
      (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote rule)) text)))
          (str what " states the rule once, verbatim"))
      (is (nil? (re-find divergent (own-words text)))
          (str what " words no coordinate instruction of its own")))
    (doseq [k [:design-decision :pose-questions]
            :let [ds (described k)]]
      (is (not-any? #(str/includes? % "{{shown-words-rule}}") ds) (str k " is filled in on load"))
      (is (some #(str/includes? % rule) ds) (str k " carries the rule"))
      (is (not-any? #(re-find divergent (own-words %)) ds)
          (str k " words no coordinate instruction of its own")))))
