;; test/nido/review/stages_test.clj
(ns nido.review.stages-test
  (:require
   [nido.test.old-records :as old-records]
   [nido.test.launches :as launches]
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.core :as core]
   [nido.review.cache :as cache]
   [nido.review.pass :as pass]
   [nido.review.conformance :as conformance]
   [nido.review.layers :as layers]
   [nido.review.prompts :as prompts]
   [nido.review.loop :as rloop]
   [nido.review.stages :as stages]
   [nido.review.verdict :as verdict]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state]
   [nido.platform.process]
   [nido.platform.project]
   [nido.platform.jj :as jj]))

(use-fixtures :each old-records/writes-old-records)

(deftest parse-warden-decision-reads-per-finding-rulings
  (let [txt (str "Here is my call.\n\n```json\n"
                 "{\"decision\":\"continue\",\"reason\":\"2 real bugs\","
                 "\"findings\":[{\"id\":\"aa11\",\"owner_layer\":\"drop-legacy\","
                 "\"disposition\":\"fix\",\"because\":\"real\"}]}\n"
                 "```\n")
        d   (stages/parse-warden-decision txt)]
    (is (= :continue (:decision d)))
    (is (= [{:id "aa11" :same-as nil :sibling-of nil :owner-layer "drop-legacy" :disposition :fix
             :authority nil :of nil :duplicate-of nil :sweep false
             :introduced-by-round nil :repair-files nil :because "real"}]
           (:rulings d))
        "sweep defaults false — a ruling that does not claim a class is not one")))

(deftest a-ruling-attributes-a-defect-to-a-round-only-by-its-number
  ;; The attribution splits the settled count, so what is not a round number
  ;; must be no attribution at all: a string or a zero read as one would count a
  ;; defect the branch arrived with as one the loop made.
  (let [rule (fn [v] (-> (str "```json\n{\"decision\":\"continue\",\"findings\":"
                              "[{\"id\":\"aa11\",\"disposition\":\"fix\","
                              "\"introduced_by_round\":" v "}]}\n```")
                         stages/parse-warden-decision :rulings first :introduced-by-round))]
    (is (= 2 (rule "2")))
    (doseq [v ["null" "0" "-1" "\"2\""]]
      (is (nil? (rule v)) (str v " names no round, so it attributes nothing")))))

(deftest an-attribution-rides-onto-the-ruled-finding
  ;; The fold reads rulings off the FINDINGS, so a field the merge drops is a
  ;; field no settled count ever sees.
  (let [[f] (stages/apply-rulings [{:id "aa11" :title "t"}]
                                  [{:id "aa11" :disposition :fix :introduced-by-round 1}]
                                  {})]
    (is (= 1 (:introduced-by-round f)))))

(deftest an-out-of-scope-close-stands-only-on-an-out-of-scope-its-layer-declares
  ;; Two closes were accepted on "a prior run's account" of a brief the warden
  ;; could not read: the owner's row carried no Out of scope.
  (let [toc   [{:label "lower" :out-of-scope "the export path — the layer above"}
               {:label "upper" :out-of-scope nil}]
        close (fn [owner] {:id "aa11" :owner-layer owner :disposition :closed
                           :authority "out-of-scope" :because "the layer above owns it"})
        [kept demoted unowned other]
        (#'stages/out-of-scope-unread
         toc [(close "lower") (close "upper") (close nil)
              {:id "bb22" :owner-layer "upper" :disposition :closed
               :authority "false-positive" :because "the reviewer misread it"}])]
    (is (= (close "lower") kept) "a declared Out of scope is one the warden could read")
    (is (= :fix (:disposition demoted)))
    (is (nil? (:authority demoted)) "no ground the loop refused is carried on")
    (is (str/includes? (:because demoted) "layer upper declares no Out of scope"))
    (is (str/ends-with? (:because demoted) "it said: the layer above owns it"))
    (is (= :fix (:disposition unowned)) "a close owned by no layer has no Out of scope behind it")
    (is (= :closed (:disposition other)) "another authority is not this check's to judge")
    (is (= :fix (:disposition (first (#'stages/out-of-scope-unread [] [(close nil)]))))
        "a branch with no layers shows the warden no Out of scope at all")))

(deftest parse-warden-decision-reads-an-unknown-disposition-as-fix
  ;; The fail-safe direction: an unrecognised ruling is worked on, never dropped.
  (let [txt (str "```json\n{\"decision\":\"continue\",\"findings\":"
                 "[{\"id\":\"aa11\",\"disposition\":\"whatever\"}]}\n```")]
    (is (= :fix (:disposition (first (:rulings (stages/parse-warden-decision txt))))))))

(deftest parse-warden-decision-stop-without-rulings
  (let [txt "```json\n{\"decision\":\"stop\",\"reason\":\"clean\"}\n```"]
    (is (= {:decision :stop :reason "clean" :rulings [] :promote [] :standing []}
           (stages/parse-warden-decision txt))
        "an answer that promotes nothing and leaves nothing standing says so
         with empty lists, rather than with nil — the absence of a key and a
         warden's claim that there is nothing are different answers")))

(deftest a-standing-item-naming-nothing-is-not-carried-and-neither-is-a-repeat
  ;; The warden is asked to state its whole list every round rather than the
  ;; difference, because nothing in the loop can retract an item — so a repeat
  ;; within one answer is what that instruction produces, and it costs a reader
  ;; a line that says what the line above it said.
  (let [txt (str "```json\n{\"decision\":\"stop\",\"reason\":\"done\","
                 "\"standing\":["
                 "{\"what\":\"   \",\"why_no_finding\":\"nothing\"},"
                 "{\"what\":\"babel is pinned to an unmerged branch tip\","
                 "\"why_no_finding\":\"outside this change\"},"
                 "{\"what\":\"babel is pinned to an unmerged branch tip\","
                 "\"why_no_finding\":\"outside this change\"}]}\n```")]
    (is (= [{:what "babel is pinned to an unmerged branch tip"
             :why-no-finding "outside this change"}]
           (:standing (stages/parse-warden-decision txt))))))

(deftest a-standing-item-with-no-ground-is-still-carried
  ;; `why_no_finding` is what makes an item decidable rather than a worry, but
  ;; an item stated without one still reaches a human who had nothing before —
  ;; so the missing field is dropped, never the item.
  (let [txt (str "```json\n{\"decision\":\"stop\","
                 "\"standing\":[{\"what\":\"bb format is red on seven blocks\"}]}"
                 "\n```")]
    (is (= [{:what "bb format is red on seven blocks"}]
           (:standing (stages/parse-warden-decision txt))))))

(deftest parse-warden-decision-malformed-is-indeterminate
  (is (= :indeterminate (:decision (stages/parse-warden-decision "no json here"))))
  (is (= :indeterminate (:decision (stages/parse-warden-decision nil)))))

(deftest a-warden-that-never-ran-says-so-rather-than-blaming-the-json
  ;; Observed: a run hit `You've hit your session limit` (HTTP 429), the agent
  ;; produced one error turn, and the report recorded `no json decision block` —
  ;; a complaint about a block that was never going to exist, with the only
  ;; trace of the 429 in agent.log.
  (let [parsed (stages/parse-warden-decision "You've hit your session limit · resets 1:50pm")]
    (is (= {:cause :launch-failed
            :reason "You've hit your session limit · resets 1:50pm"}
           (stages/warden-failure {:num-turns 1 :tool-calls [{:op :read}] :result-error? true
                                   :result-text "You've hit your session limit · resets 1:50pm"}
                                  parsed)))
    (is (= :no-answer
           (:cause (stages/warden-failure {:num-turns 0 :result-error? false} parsed)))
        "and a silent agent is a third thing again")
    (is (= {:cause :unusable-answer :reason "no json decision block"}
           (stages/warden-failure {:num-turns 3 :tool-calls [{:op :read}] :result-error? false} parsed))
        "only an answer that came back and would not parse blames the json")))

(deftest a-warden-killed-on-its-budget-is-not-a-warden-that-said-nothing
  ;; The kill destroys the process before claude emits its `result` event, so
  ;; `num-turns` is nil for a warden that spent its whole budget adjudicating
  ;; and for one that never started. Read off the count alone, a run that spent
  ;; thirty minutes on the findings was reported as one where "the agent ran no
  ;; turns — nothing was asked of the findings", which is the same false
  ;; statement this function's own docstring warns about for the 429.
  (let [parsed (stages/parse-warden-decision nil)]
    (is (= :budget-spent
           (:cause (stages/warden-failure
                    {:num-turns nil :result-error? false :timed-out? true}
                    parsed))))
    (is (= :no-answer
           (:cause (stages/warden-failure
                    {:num-turns nil :result-error? false :timed-out? false}
                    parsed)))
        "and a launch that produced nothing at all still says so")))

(deftest review-stage-sets-findings
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base (fn [& _] "BASEREV")
                pass/review! (fn [_] {:status nil :findings [{:title "x"}]
                                       :overall-correctness "incorrect"})]
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
      (is (= [{:title "x" :from-layer "stack"}] (:findings ctx))
          "an unstacked branch is one whole-stack target")
      (is (= "incorrect" (:overall-correctness ctx)))
      (is (nil? (:control ctx))))))

(deftest review-stage-merges-the-mechanical-design-reviewer-into-the-round
  (testing "a design violation is an ordinary finding from the fan-out on: it gets a handle, an
            owner layer, a disposition and a fixer, and the convergence machinery can then see a
            violation the loop is failing to shift"
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status nil :findings [{:title "x"}]})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache (fn [& _] {})
                  conformance/reading (fn [& _] {:findings [{:title "design: no undeclared edge" :id "d1"}]})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
        (is (= #{"x" "design: no undeclared edge"} (set (map :title (:findings ctx)))))
        (is (= "design" (:from-layer (first (filter #(= "d1" (:id %)) (:findings ctx)))))))))

  (testing "and a broken design alone keeps the round going — a clean diff over a tree that no
            longer obeys its own design is not a clean round"
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status :clean :findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache (fn [& _] {})
                  conformance/reading (fn [& _] {:findings [{:title "design: no undeclared edge" :id "d1"}]})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
        (is (nil? (:control ctx)))
        (is (= 1 (count (:findings ctx)))))))

  (testing "a project declaring no design leaves the round exactly as it was"
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status :clean :findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache (fn [& _] {})
                  cache/write! (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})]
      ;; Second round: a quiet round is a sample, so clean is earned by being
      ;; quiet twice over the same content — see
      ;; a-flat-branch-earns-clean-by-being-quiet-twice.
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
                  :carry {:quiet-reads #{"h"}}})]
        (is (= :stop (:control ctx)))
        (is (= :clean (:status ctx))))))

  (testing "a design check that could not decide is no finding — nothing in the branch is shown
            wrong and no fixer can repair the checker — but a quiet round over it is not clean"
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status :clean :findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache (fn [& _] {})
                  cache/write! (fn [& _] true)
                  conformance/reading (fn [& _] {:findings [] :undecided "one law over its budget"})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
                  :carry {:quiet-reads #{"h"}}})]
        (is (empty? (:findings ctx)) "nothing is handed to a warden or a fixer")
        (is (= :stop (:control ctx)))
        (is (= :unresolved (:status ctx)))
        (is (str/includes? (:what (:design-undecided ctx)) "one law over its budget")
            "the checker's own words are what the report shows")))))

(deftest the-design-check-runs-while-the-reviewers-do
  (testing "the check reads the worktree, which no reviewer writes, so it starts beside the
            reviewers: a reviewer that waits on the check finishes only if both run at once"
    (let [check-started (promise)]
      (with-redefs [layers/patch-hash (fn [& _] "h")
                    pass/merge-base (fn [& _] "BASEREV")
                    pass/review! (fn [_]
                                   (when (= ::timed-out (deref check-started 5000 ::timed-out))
                                     (throw (ex-info "the check had not started" {})))
                                   {:status :clean :findings []})
                    stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    stages/layer-briefs (fn [_ _] [])
                    cache/read-cache (fn [& _] {})
                    cache/write! (fn [& _] true)
                    conformance/reading (fn [& _]
                                          (deliver check-started true)
                                          {:findings [] :status :satisfied})]
        (let [ctx ((:run stages/review-stage)
                   {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
                    :carry {:quiet-reads #{"h"}}})]
          (is (= :clean (:status ctx)))
          (testing "and a satisfied check, which raises no finding, still leaves its status and
                    its duration on the round"
            (is (= "satisfied" (get-in ctx [:design-check :status])))
            (is (nat-int? (get-in ctx [:design-check :ms]))))))))

  (testing "a check that throws throws from the round as itself"
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status nil :findings [{:title "x"}]})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache (fn [& _] {})
                  conformance/reading (fn [& _] (throw (ex-info "checker gone" {:reason :gone})))]
      (is (= :gone (try ((:run stages/review-stage)
                         {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})
                        nil
                        (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))

  (testing "a round outside any project runs no check and records none"
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [_] {:status nil :findings [{:title "x"}]})
                  conformance/reading (fn [& _] (throw (ex-info "asked" {})))]
      (is (nil? (:design-check ((:run stages/review-stage)
                                {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})))))))

(deftest a-stack-that-arrives-conflicted-costs-no-reviewer
  ;; Four consecutive runs on one branch fanned out six agents, ruled on what
  ;; they found, and aborted at the first landing when jj refused it — reaching
  ;; by twenty minutes an answer the same revset call gives in a second.
  (let [launched (atom 0)]
    (with-redefs [layers/conflicted (fn [_ _] ["xlortuwzrtlu" "spxkmpurtnms"])
                  pass/merge-base  (fn [& _] "BASEREV")
                  pass/review!     (fn [_] (swap! launched inc) {:findings []})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
        (is (= :stack-conflicted (:status ctx)))
        (is (= :stop (:control ctx)))
        (is (= ["xlortuwzrtlu" "spxkmpurtnms"] (:conflicted ctx))
            "the change ids, because the conflict is mid-stack and `jj resolve
             --list` reports the branch clean")
        (is (zero? @launched)
            "not one reviewer launched — the saving is the whole claim")))))

(defn- briefs
  "A `layers/commit-briefs` stub answering `rows` for the session the preflight resolves."
  [rows]
  (fn [_ session _] (assert (= "s" session)) rows))

(def ^:private in-session
  "A `lifecycle/session-from-cwd` stub standing in session `s`."
  (fn [_] {:project "nido" :session "s"}))

(deftest a-layer-naming-a-stratum-the-design-does-not-declare-costs-no-reviewer
  ;; A seat's layer is written in its stratum; one naming a stratum the governing design never
  ;; declared is work that design did not decide, and judging it against that design would hold it
  ;; to a yardstick it was not built to.
  (let [launched (atom 0)]
    (with-redefs [layers/conflicted (fn [_ _] [])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [_ _] {:seq 9 :strata ["record" "lane"]})
                  lifecycle/session-from-cwd in-session
                  layers/commit-briefs (briefs [{:label "l1" :brief {:stratum "record"}}
                                                {:label "l2" :brief {:stratum "lane, view"}}
                                                {:label "l3" :brief nil}])
                  pass/review!     (fn [_] (swap! launched inc) {:findings []})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
        (is (= :stratum-undeclared (:status ctx)))
        (is (= :stop (:control ctx)))
        (is (= [{:layer "l2" :strata ["view"]}] (:stratum-undeclared ctx))
            "only the stratum the design lacks, and a layer naming none is not a row")
        (is (zero? @launched))))))

(deftest a-single-layer-naming-an-undeclared-stratum-is-refused-too
  ;; One layer composes nothing, so the review reads no layer brief for composing it; the
  ;; preflight reads the briefs itself.
  (let [launched (atom 0)]
    (with-redefs [layers/conflicted (fn [_ _] [])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [_ _] {:seq 9 :strata ["record"]})
                  lifecycle/session-from-cwd in-session
                  layers/commit-briefs (briefs [{:label "only" :brief {:stratum "unknown"}}])
                  pass/merge-base  (fn [& _] "BASEREV")
                  pass/review!     (fn [_] (swap! launched inc) {:findings []})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
        (is (= :stratum-undeclared (:status ctx)))
        (is (= [{:layer "only" :strata ["unknown"]}] (:stratum-undeclared ctx)))
        (is (= 9 (:seq (:design ctx))) "the stop cites the design, so its entry reaches the ledger")
        (is (zero? @launched))))))

(deftest a-stratum-refusal-under-a-delivered-design-cites-it
  ;; The stratum check reads the governing design delivered or not, so its stop cites that same
  ;; design — a stop citing none on a workstream holding one never reaches the ledger.
  (with-redefs [layers/conflicted (fn [_ _] [])
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                standing/governing-design (fn [_ _] {:seq 9 :strata ["record"]})
                phase/delivered? (constantly true)
                lifecycle/session-from-cwd in-session
                layers/commit-briefs (briefs [{:label "only" :brief {:stratum "unknown"}}])
                pass/review!     (fn [_] (throw (ex-info "must not" {})))]
    (let [ctx ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
      (is (= :stratum-undeclared (:status ctx)))
      (is (= 9 (:seq (:design ctx)))))))

(deftest a-design-declaring-no-strata-declares-none-a-layer-may-name
  ;; The refusal is of a stratum the governing design does not name, so a design naming none —
  ;; or no design at all — refuses every stratum a layer names, and never a layer naming none.
  (let [targets [{:label "l1" :brief {:stratum "x"}} {:label "l2" :brief {}}]]
    (is (= [{:layer "l1" :strata ["x"]}] (#'stages/undeclared-strata {:seq 1 :strata []} targets)))
    (is (= [{:layer "l1" :strata ["x"]}] (#'stages/undeclared-strata nil targets)))
    (is (= [] (#'stages/undeclared-strata nil [{:label "l2" :brief {}}]))))
  (testing "outside a workstream there is no design to ask, and the stack is not read for it"
    (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                  layers/commit-briefs (fn [& _] (throw (ex-info "must not be read" {})))]
      (is (nil? (#'stages/layers-off-strata "/w" "main" nil))))))

(deftest a-branch-no-layer-owns-has-its-brief-checked
  ;; A plain branch carries no `<session>--<slug>` bookmark and is reviewed whole; a `Stratum:`
  ;; its commit names is checked all the same, under the whole-branch label.
  (with-redefs [lifecycle/session-from-cwd in-session
                layers/commit-briefs (briefs [{:label nil :brief {:stratum "unknown"}}])]
    (is (= [{:layer "stack" :strata ["unknown"]}]
           (#'stages/layers-off-strata "/w" "main" {:ws [:nido "ws-1"] :design {:strata []}})))))

(deftest every-commit-the-round-reviews-has-its-brief-read-once-from-jj
  ;; Read through jj itself, so the reading under test is the one the round makes. A plain branch
  ;; no layer owns, and a layer whose message jj fails to give on the first asking, are each
  ;; what the check used to wave through.
  (let [pre  {:ws [:nido "ws-1"] :design {:strata []}}
        row  (fn [c bm] (str c "\tch-" c "\t" bm "\t\n"))
        jj!  (fn [rows messages]
               (let [asked (atom {})]
                 (fn [_dir & args]
                   (if (some #{"description"} args)
                     (let [c (nth args 2) n (get (swap! asked update c (fnil inc 0)) c)]
                       (if-let [m (get-in messages [c (dec n)])]
                         {:exit 0 :out m :err ""}
                         {:exit 1 :out "" :err "transient"}))
                     {:exit 0 :out (apply str rows) :err ""}))))]
    (testing "a branch with no layer bookmark"
      (with-redefs [lifecycle/session-from-cwd in-session
                    jj/jj! (jj! [(row "c1" "")] {"c1" ["plain\n\nStratum: unknown\n"]})]
        (is (= [{:layer "stack" :strata ["unknown"]}]
               (#'stages/layers-off-strata "/w" "main" pre)))))
    (testing "a message jj gives only on the second asking"
      (with-redefs [lifecycle/session-from-cwd in-session
                    jj/jj! (jj! [(row "c1" "s--a")] {"c1" [nil "a\n\nStratum: unknown\n"]})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"strata"
                              (#'stages/layers-off-strata "/w" "main" pre)))))))

(deftest a-stratum-check-that-cannot-read-stops-before-any-reviewer
  ;; A layer whose stratum went unchecked would reach a reviewer under a design that may not name
  ;; it, so an unreadable ledger or brief ends the round rather than waving the stack through.
  (let [launched (atom 0)]
    (with-redefs [layers/conflicted (fn [_ _] [])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [_ _] (throw (ex-info "ledger unreadable" {})))
                  lifecycle/session-from-cwd in-session
                  layers/commit-briefs (briefs [{:label "only" :brief {:stratum "record"}}])
                  pass/review!     (fn [_] (swap! launched inc) {:findings []})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ledger could not be read"
                            ((:run stages/review-stage)
                             {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})))
      (is (zero? @launched))))
  (testing "a brief that cannot be read stops it too"
    (with-redefs [lifecycle/session-from-cwd in-session
                  layers/commit-briefs (fn [& _] (throw (ex-info "jj failed" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"briefs could not be read"
                            (#'stages/layers-off-strata "/w" "main"
                             {:ws [:nido "ws-1"] :design {:strata []}}))))))

(deftest a-stratum-check-that-cannot-read-ends-the-run-it-is-in
  ;; Ended by the loop on the round it was in, rather than crashing the run out from under its
  ;; report: a crashed run is read as orphaned, with no status and no account of the round.
  (with-redefs [layers/conflicted (fn [_ _] [])
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                standing/governing-design (fn [_ _] (throw (ex-info "core not running" {})))
                lifecycle/session-from-cwd in-session
                layers/commit-briefs (briefs [{:label "only" :brief {:stratum "record"}}])
                pass/review! (fn [_] (throw (ex-info "no reviewer may run" {})))]
    (let [out (rloop/run-loop {:cwd "/w" :base "main" :run-id "r1"
                               :pipeline [stages/review-stage]
                               :finding-key stages/default-finding-key
                               :terminal-reasons stages/terminal-reasons})]
      (is (= :review-failed (:status out)))
      (is (re-find #"ledger could not be read" (:error out))))))

(deftest a-read-answering-as-if-empty-stops-the-stratum-check-too
  ;; `project+ws-from-cwd` and `standing/governing-design` each answer a failed read as an empty
  ;; one, and an empty one is what the check passes; `layers/commit-briefs` throws its own.
  (let [ws  [:nido "ws-1"]
        pre {:ws ws :design {:strata []}}]
    (testing "a session that could not be resolved"
      (with-redefs [lifecycle/session-from-cwd (fn [_] nil)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"session could not be resolved"
                              (#'stages/layers-off-strata "/w" "main" pre)))))
    (testing "a governing design the ledger names and cannot give"
      (with-redefs [stages/project+ws-from-cwd   (fn [_] ws)
                    standing/governing-design    (fn [_ _] nil)
                    ws/read-ws                   (fn [_ _] {:entries []})
                    generation/current-design    (fn [_] 7)]
        (is (re-find #"entry 7 cannot be read"
                     (ex-message (:unread (#'stages/preflight-design "/w")))))))
    (testing "a workstream that could not be resolved"
      (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                    lifecycle/session-from-cwd (fn [_] (throw (ex-info "registry unreadable" {})))]
        (is (:unread (#'stages/preflight-design "/w")))))))

(deftest the-conflict-preflight-answers-on-a-clean-stack-too
  ;; [] and never-asked are different answers, and only the first one can settle
  ;; whether a recurring conflict was standing before a run or created by it.
  (let [emitted (atom [])]
    (with-redefs [layers/conflicted (fn [_ _] [])
                  layers/patch-hash (fn [& _] nil)
                  pass/merge-base  (fn [& _] "BASEREV")
                  pass/review!     (fn [_] {:status nil :findings []})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"
                           :emit #(swap! emitted conj %)}
                  :iter 1})]
        (is (= :clean (:status ctx))
            "a clean stack is reviewed exactly as before — and with no patch
             hash there is nothing to pair two readings on, so the round ends
             on the one it got")
        (is (= [[]] (mapv :conflicted
                          (filter #(= :stack-conflicts (:event %)) @emitted)))
            "the empty answer is published, so the report can record it")))))

(deftest a-workspace-that-cannot-be-asked-still-reviews
  ;; A guard that cannot run must not become a failure of the thing it guards:
  ;; a review outside a jj workspace ran before this preflight existed and runs
  ;; the same way now, with the report recording no answer rather than a clean
  ;; bill it never got.
  (let [emitted (atom [])]
    (with-redefs [layers/conflicted (fn [_ _] (throw (ex-info "no workspace" {})))
                  layers/patch-hash (fn [& _] nil)
                  pass/merge-base  (fn [& _] "BASEREV")
                  pass/review!     (fn [_] {:status nil :findings [{:title "x"}]})]
      (let [ctx ((:run stages/review-stage)
                 {:config {:cwd "/w" :base "main" :run-id "r1"
                           :emit #(swap! emitted conj %)}
                  :iter 1})]
        (is (= [{:title "x" :from-layer "stack"}] (:findings ctx)))
        (is (empty? (filter #(= :stack-conflicts (:event %)) @emitted))
            "and nothing is published, so an absent key means unanswered")))))

(deftest review-stage-clean-diff-stops
  (with-redefs [layers/patch-hash (fn [& _] "h")
                pass/merge-base (fn [& _] "BASEREV")
                pass/review! (fn [_] {:status :clean :findings []})]
    ;; Second quiet round: one pass over a range is a sample, not a verdict.
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
                :carry {:quiet-reads #{"h"}}})]
      (is (= :stop (:control ctx)))
      (is (= :clean (:status ctx))))))

(deftest warden-stage-continue
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"fix\"}]}\n```"}))
                stages/discover-design-record (fn [_] nil)
                stages/project+ws-from-cwd (fn [_] nil)]
    (let [ctx ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 1
                :findings [{:id "aa11" :title "x"}]})]
      (is (= :continue (:control ctx)))
      (is (= :fix (-> ctx :findings first :disposition))))))

(deftest the-warden-prompt-is-kept-in-the-run-dir
  ;; workflow-orchestrator, rag-vission-support: agent.log held the warden's answers and never
  ;; what it was shown about prior answers and parks.
  (let [tmp  (str (fs/create-temp-dir))
        sent (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! sent first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  cstate/run-dir (fn [_] tmp)
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage) {:config {:cwd "/w" :run-id "r1"} :iter 3
                                   :findings [{:id "aa11" :title "x"}]})
      (is (= @sent (slurp (str (fs/path tmp "warden-round-3-prompt.txt"))))))))

(deftest a-quiet-reading-that-pairs-with-an-earlier-run-names-it
  ;; document-structure: two layers converged on one reading by pairing with review-19f13b4e's,
  ;; found only by scanning other runs' reports for matching patch hashes.
  (let [ctx {:config {:run-id "r2"}
             :reviews [{:target {:label "layout-read" :patch-hash "h1"}}
                       {:target {:label "section-tree" :patch-hash "h2"}}
                       {:target {:label "mine" :patch-hash "h3"}}]
             :cache {"h1" {:status :read-once :run-id "review-19f13b4e" :round 2 :at "t"}
                     "h2" {:status :read-once :round 1}
                     "h3" {:status :read-once :run-id "r2" :round 1}}}]
    (is (= [{:label "layout-read" :run-id "review-19f13b4e" :round 2 :at "t"}
            {:label "section-tree" :round 1}]
           (#'stages/paired-with-earlier ctx #{"h1" "h2" "h3"}))
        "an entry this run wrote is its own first reading, not a pairing with another")
    (is (= [] (#'stages/paired-with-earlier ctx #{})) "only a reading that left nothing owed pairs")))

(deftest the-stack-is-read-against-an-entry-from-before-entries-kept-layers
  ;; explore/identity: `Stack since entry 60: that entry kept no layers`, while entry 60's report
  ;; still held its eight layer rows — and the base had moved, which nothing said.
  (let [sealed {:rounds [{:phases [{:phase "review"
                                     :layers [{:label "a" :index 0 :patch-hash "p1"}
                                              {:label "stack" :stack? true :patch-hash "s"}]}]}]}]
    (with-redefs [ws/latest-entry (fn [_ _ _] {:seq 60 :base "main"
                                               :report-path "/home/x/.nido/runs/review-60/report.json"})
                  records/sealed-report (fn [p id] (when (= [:brian "review-60"] [p id]) sealed))]
      (let [prev (stages/stack-since-last-review :brian "ws-1" {} [{:label "a" :index 0 :patch-hash "p2"}]
                                                 "explore/identity--doors")]
        (is (= [{:label "a" :patch-hash "p1"}] (:layers prev)))
        (is (true? (:from-report prev)))
        (is (= "main" (:base-was prev)))
        (is (= "changed a (p1→p2) · base was main" (:line prev)))))))

(deftest the-run-s-own-stack-movement-is-its-first-reading-against-its-last
  ;; ws-20261018-59fd9f: the headline named only the movement before the run (against a dry
  ;; run's entry) and none of the run's end state.
  (let [round (fn [& layers] {:phases [{:phase "review" :layers (vec layers)}
                                       {:phase "fix"}]})
        report {:rounds [(round {:label "extraction" :index 0 :patch-hash "7e876ac8aa"}
                                {:label "tab" :index 1 :patch-hash "ef796d3caa"}
                                {:label "stack" :stack? true :patch-hash "s1"})
                         (round {:label "extraction" :index 0 :patch-hash "9e4ccc2710"}
                                {:label "tab" :index 1 :patch-hash "1ebf8a08eb"}
                                {:label "stack" :stack? true :patch-hash "s2"})]}]
    (is (= {:line "changed extraction (7e876ac8→9e4ccc27), tab (ef796d3c→1ebf8a08)"}
           (stages/stack-across-run report)))
    (is (= {:line "unchanged"} (stages/stack-across-run {:rounds [(first (:rounds report))]}))
        "a one-round run read one stack")
    (is (nil? (stages/stack-across-run {:rounds [{:phases [{:phase "fix"}]}]}))
        "a run whose rounds named no layer says nothing about the stack")))

(deftest warden-prompt-uses-the-design-record-as-its-yardstick
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record
                  (fn [_] {:shape "one rounding boundary at the aggregate"
                           :invariants ["a total is rounded exactly once"]
                           :rejected [{:alternative "round at render time"
                                       :why-not "money math in the view"}]
                           :standing {:relation :conforms}})
                  stages/project+ws-from-cwd (fn [_] [:brian "ws-1"])
                  stages/read-stance (fn [_] "the shape of the data is the design")]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings [{:title "x"}]})
      (let [p @captured]
        (is (str/includes? p "a total is rounded exactly once"))
        (is (str/includes? p "round at render time") "rejected alternatives reach the warden")
        (is (str/includes? p "ANSWERED, not new"))
        (is (str/includes? p "the shape of the data is the design"))
        (is (str/includes? p "never cite it against a specific finding"))))))

(deftest the-warden-is-shown-the-set-asides-of-its-own-round
  ;; The carry holds every round's set-asides for the verdict; an earlier
  ;; round's was already in front of that round's warden, while a fixer ran.
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record
                  (fn [_] {:shape "two named projections" :invariants ["the route reads a projection"]
                           :standing {:relation :conforms}})
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 2 :findings [{:title "x"}]
        :carry {:set-aside [{:layer "a" :round 1 :observation "read in round one" :why "w"}
                            {:layer "a" :round 2 :observation "read in round two" :why "w"}]}})
      (is (str/includes? @captured "read in round two"))
      (is (not (str/includes? @captured "read in round one"))))))

(deftest warden-without-a-design-record-is-told-not-to-escalate
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings [{:title "x"}]})
      (is (str/includes? @captured "do NOT park anything")
          "with no stated invariant there is nothing for a finding to contradict"))))

(deftest the-warden-launch-cannot-reach-any-mcp-server
  ;; The warden is report-only: everything it rules on is inlined in its
  ;; prompt. An MCP server leaked from cwd handed it partial code access (and
  ;; incident writes) that its ruling then leaned on.
  (let [opts (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [o] (reset! opts o)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings [{:title "x"}]})
      ;; What :none withholds — every built-in tool and every MCP server discovered from cwd —
      ;; is the adapter's to enforce, and its tests pin it.
      (is (= :none (:tools @opts)) "no tool at all"))))

(def ^:private stop-answer
  "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```")

(defn- warden-launches
  "Run the warden stage against `answers`, one launch result per launch, and
   return [ctx launch-opts]."
  [answers]
  (let [launches (atom [])
        queue    (atom answers)]
    (with-redefs [agent/launch! (launches/as-answer (fn [o] (swap! launches conj o)
                                  (let [a (first @queue)] (swap! queue rest) a)))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      [((:run stages/warden-stage)
        {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings [{:id "aa11" :title "x"}]})
       @launches])))

(deftest a-tool-call-written-as-text-makes-the-answer-unusable
  ;; Observed: a warden wrote `<invoke name="Grep">`, invented its output, and
  ;; filed the invention in `standing` as fact. The json after it parsed fine,
  ;; which is exactly why parsing it is the wrong thing to do.
  (let [txt (str "<invoke name=\"Grep\">course_tab.clj</invoke>\n"
                 "<function_results>12: [brian.x :as y]</function_results>\n"
                 stop-answer)]
    (is (stages/wrote-tool-calls? txt))
    (is (= :indeterminate (:decision (stages/parse-warden-decision txt)))
        "rulings that may rest on invented output are not rulings"))
  (is (not (stages/wrote-tool-calls?
            "```json\n{\"decision\":\"stop\",\"reason\":\"quotes `<invoke` from the diff\"}\n```"))
      "a ruling may quote the markup when the code under review is about it")
  (is (not (stages/wrote-tool-calls? nil))))

(deftest a-warden-the-round-cannot-use-is-asked-once-more
  ;; Six runs lost a round or the whole run to one malformed warden answer,
  ;; after a reviewer fan-out costing minutes; the retry costs seconds.
  (testing "an unusable answer is retried with the contract restated, and the retry rules"
    (let [[ctx launches] (warden-launches
                          [{:num-turns 1 :tool-calls [{:op :read}] :result-error? false :result-text "{\"no\": \"fence\"}"}
                           {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                            :result-text "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"fix\"}]}\n```"}])]
      (is (= 2 (count launches)))
      (is (str/starts-with? (:first-message (second launches))
                            "YOUR LAST ANSWER TO THIS COULD NOT BE USED: no json decision block")
          "the second asking leads with why the first could not be used")
      (is (= :continue (:control ctx)) "the round goes on with the retry's rulings")
      (is (= :unusable-answer (get-in ctx [:warden :relaunched :cause]))
          "and the report can still say the first answer failed")))
  (testing "a run that kept writing malformed tool calls is retried; a second failure stops the run, keeping the answer"
    (let [long-text (apply str "<invoke name=\"Bash\">sed</invoke>" (repeat 5000 "x"))
          dead {:num-turns 2 :tool-calls [{:op :read}] :result-error? true :cause :malformed-tool-use
                :result-text long-text}
          [ctx launches] (warden-launches [dead dead])]
      (is (= 2 (count launches)) "once, not until it works")
      (is (= :warden-indeterminate (:status ctx)))
      (is (<= (count (get-in ctx [:warden :result-text])) 4000)
          "the answer is kept for a reader, cut short of a degenerate one's size")
      (is (str/starts-with? (get-in ctx [:warden :result-text]) "<invoke"))))
  (testing "a warden killed on its budget is not asked again"
    (let [[ctx launches] (warden-launches [{:num-turns nil :result-error? false :timed-out? true}
                                           {:num-turns 1 :tool-calls [{:op :read}] :result-error? false :result-text stop-answer}])]
      (is (= 1 (count launches)) "it already had the whole wall clock")
      (is (= :budget-spent (get-in ctx [:warden :cause]))))))

(def ^:private weekly-limit
  "The launch a seven-day usage limit refuses: one error turn, the limit's own
   sentence, and the rejected rate-limit event `agent/launch!` reads it from."
  {:num-turns 1 :tool-calls [{:op :read}] :result-error? true :exit-code 1
   :result-text "You've hit your weekly limit · resets Oct 11 at 8am"
   :usage-limit {:type "seven_day" :resets-at-ms 1791698400000}})

(deftest a-usage-limit-is-read-as-the-account-not-the-run
  (is (= {:agent "warden" :type "seven_day" :resets-at "2026-10-11T06:00:00Z"
          :message "You've hit your weekly limit · resets Oct 11 at 8am"}
         (stages/usage-limited "warden" weekly-limit))
      "which agent met it, which limit, and when a re-run can next be answered")
  (is (nil? (stages/usage-limited "warden" (dissoc weekly-limit :usage-limit)))
      "an error the account did not cause is not one")
  (is (= :usage-limited
         (:cause (stages/warden-failure weekly-limit (stages/parse-warden-decision nil))))
      "ahead of :launch-failed, which a 429 used to be filed under and relaunched as"))

(deftest a-warden-refused-by-the-usage-limit-ends-the-run-without-asking-again
  ;; Two runs relaunched the warden into the identical weekly-limit sentence and
  ;; then ran the verdict pass into it too, ending `warden-indeterminate` — a
  ;; status that tells a reader to re-run now, when now is the one time it fails.
  (let [[ctx launches] (warden-launches [weekly-limit
                                         {:num-turns 1 :tool-calls [{:op :read}] :result-error? false :result-text stop-answer}])]
    (is (= 1 (count launches)) "a second launch meets the same account")
    (is (= :usage-limited (:status ctx)))
    (is (= :stop (:control ctx)))
    (is (= "2026-10-11T06:00:00Z" (get-in ctx [:usage-limit :resets-at]))
        "the reset is the whole of what a reader can do about it")
    (is (nil? (get-in ctx [:warden :relaunched])))))

(deftest the-warden-runs-outside-the-reviewed-worktree
  ;; Started in the worktree, claude gave the warden that directory's git status
  ;; — the PARENT repo's, in a jj workspace — and two wardens reported the branch
  ;; as sitting at main.
  (let [[_ [opts]] (warden-launches [{:num-turns 1 :tool-calls [{:op :read}] :result-error? false :result-text stop-answer}])]
    (is (= (str (cstate/run-dir "r1")) (:cwd opts)))))

(deftest the-warden-is-told-it-holds-no-tools
  (let [[_ [opts]] (warden-launches [{:num-turns 1 :tool-calls [{:op :read}] :result-error? false :result-text stop-answer}])
        p (:first-message opts)]
    (is (str/includes? p "YOU HOLD NO TOOLS")
        "a model is never told its tool list is empty except by being refused")
    (is (str/includes? p "unverifiable")
        "and it has a sanctioned move for a fact it cannot settle")))

(deftest warden-stage-noop-is-indeterminate
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 0 :result-error? false :result-text ""}))
                stages/discover-design-record (fn [_] nil)
                stages/project+ws-from-cwd (fn [_] nil)]
    (let [ctx ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings []})]
      (is (= :stop (:control ctx)))
      (is (= :warden-indeterminate (:status ctx))))))

(deftest fix-subject-names-the-run-that-landed-it
  ;; Two runs over one branch both land an `iter 1` fix; the subject is what
  ;; tells a later reader of the log which run's round each commit was.
  (is (= "review-loop 1e160c1b: iter 1 fixes (entity-graph-extraction)"
         (#'stages/fix-subject "review-1e160c1b-45cc-4ed3-94bd-3dda45b4ed92" 1
                             "entity-graph-extraction")))
  (is (not= (#'stages/fix-subject "review-1e160c1b-45cc-4ed3-94bd-3dda45b4ed92" 1 "x")
            (#'stages/fix-subject "review-7f5c6bf8-0000-0000-0000-000000000000" 1 "x")))
  (is (= "review-loop r1: iter 2 fixes" (#'stages/fix-subject "r1" 2 nil))))

(deftest fix-stage-commits-when-changed
  (let [commits (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (fn [_dir & args] (swap! commits conj (vec args))
                           {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})]
        (is (= 1 (count (:history ctx))))
        (is (some #(= "commit" (first %)) @commits))
        (is (some #(= ["commit" "-m" "review-loop r1: iter 2 fixes"] %) @commits))
        (is (nil? (:control ctx)))))))

(deftest fix-stage-tells-the-report-what-it-is-doing-as-it-goes
  ;; A run killed mid-fix used to leave a phase with no account at all, so its
  ;; landed repairs published as none and nothing named the fixer it died under.
  (let [events (atom [])
        seen   (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] (reset! seen (last @events))
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (fn [_dir & _] {:exit 0 :out "" :err ""})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :emit #(swap! events conj %)} :iter 2
        :findings [{:id "aa11" :handle "h1" :title "x" :disposition :fix}]})
      (is (= :fix-progress (:event @seen)))
      (is (= ["h1"] (get-in @seen [:fixing :handed]))
          "the fixer is named before it launches — a stop inside the launch is the
           one moment nothing else says what was running")
      (is (contains? (:fixing @seen) :op) "with the operation that undoes it")
      (is (empty? (get-in @seen [:ctx :unattempted]))
          "the layer being repaired is not one never attempted — a stop now is a
           repair interrupted, and summarising it as untried hides a fixer that
           may have edited")
      (is (some #(seq (get-in % [:ctx :fixes])) (filter #(= :fix-progress (:event %)) @events))
          "and the repair is reported the moment it lands, not when the phase ends"))))

(defn- jj-with-conflicts
  "A jj stub whose `conflicts()` revset names `ids` on every call, and whose
   operation log is empty — so `restore-op!` has no point to roll back to and
   the conflict stands. Everything else succeeds silently, which is what every
   other fix-stage test already assumes."
  [ids]
  (fn [_dir & args]
    (if (some #(str/includes? (str %) "conflicts()") args)
      {:exit 0 :out (str/join "\n" ids) :err ""}
      {:exit 0 :out "" :err ""})))

(defn- jj-scripted
  "A jj stub that answers the `conflicts()` revset from `answers` in order, one
   entry per call, and [] once they run out. `op log` answers with an id so the
   rollback has somewhere to restore to; everything else succeeds silently.

   Scripted rather than fixed because the fix stage now asks the revset twice
   per landing — once for the rebase, once to confirm the rollback took — and a
   stub that gives one answer to both cannot tell those two apart."
  [answers]
  (let [remaining (atom (vec answers))]
    (fn [_dir & args]
      (cond
        (some #(str/includes? (str %) "conflicts()") args)
        (let [ids (first @remaining)]
          (swap! remaining #(if (seq %) (subvec % 1) %))
          {:exit 0 :out (str/join "\n" ids) :err ""})

        (= "op" (first args)) {:exit 0 :out "0a1b2c3d" :err ""}
        :else                 {:exit 0 :out "" :err ""}))))

(def ^:private two-layer-stack
  [{:bookmark "s--lower" :slug "lower" :tip "t1" :change "c1"}
   {:bookmark "s--upper" :slug "upper" :tip "t2" :change "c2"}])

(defn- fixers-run
  "The layer labels a fixer was launched for, in order, read off the per-layer
   error log each launch names."
  [launches]
  (mapv #(second (re-find #"fix-(.+)-round-\d+\.err\.log$" (str (:err-file %))))
        launches))

(deftest a-conflicting-fix-is-rolled-back-and-the-rest-of-the-plan-still-runs
  ;; A conflict used to `reduced` the whole remainder: across four runs on one
  ;; branch, 16 :fix rulings reached 4 fixers, and the layer owning 13 of them
  ;; was never handed to one. The conflict is a fact about the layer that just
  ;; landed, not about the repairs the round has not attempted yet.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  ;; lower lands and conflicts; the rollback clears it; upper
                  ;; then lands clean.
                  jj/jj! (jj-scripted [["xuspsuww"] [] []])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})]
        (is (= ["lower" "upper"] (fixers-run @launches))
            "a conflict on the first layer must not cost the second its fixer")
        (is (= [{:layer "lower" :handed ["aa11"] :conflicted ["xuspsuww"]
                 :account "done"}]
               (:rolled-back ctx))
            "the repair that was undone is on the record, the fixer's reading of
             it included; nothing else holds either — the commit is out of the
             stack and the fixer's own log says it succeeded")
        (is (= ["upper"] (mapv :layer (:fixes ctx)))
            "only the fix that survived counts as landed")
        (is (nil? (:control ctx)) "the stack is clean, so the round goes on")
        (is (nil? (:conflicted ctx))
            ":conflicted means the branch is holding markers right now, which is
             what sends a human to resolve them")))))

(deftest a-fixer-refused-by-the-usage-limit-is-the-last-one-launched
  ;; After a fixer met a seven-day limit the loop launched the next agent into
  ;; it anyway; every launch after the first on an exhausted account is one more
  ;; error turn with the identical sentence.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m) weekly-limit))
                  stages/working-copy-dirty? (fn [_] false)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  jj/jj! (jj-scripted [[] []])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})]
        (is (= ["lower"] (fixers-run @launches)) "the upper fixer would meet the same account")
        (is (= :usage-limited (:status ctx)))
        (is (= {:agent "fixer" :type "seven_day"}
               (select-keys (:usage-limit ctx) [:agent :type])))
        (is (= [{:layer "upper" :handed ["bb22"]}] (:unattempted ctx))
            "the layer the stop never reached is owed, not forgotten")))))

(deftest a-read-only-layer-is-owed-with-jjs-reason-while-the-others-are-fixed
  ;; jj refusing to rewrite one immutable layer was thrown as :stack-unmovable
  ;; for the whole fix phase, so a mutable layer's findings went unattempted
  ;; beside it.
  (let [launches (atom [])
        why      "Commit e848548925a5 is immutable"]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  layers/read-only (fn [& _] {"lower" why})
                  layers/position-for-fix! (fn [_ layer]
                                             (when (= "lower" (:slug layer))
                                               (throw (ex-info why {:reason :stack-unmovable}))))
                  jj/jj! (jj-scripted [[] []])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})]
        (is (= ["upper"] (fixers-run @launches)) "no fixer is positioned on the read-only layer")
        (is (= ["upper"] (mapv :layer (:fixes ctx))))
        (is (= [{:layer "lower" :handed ["aa11"] :reason why}] (:unattempted ctx)))
        (is (nil? (:control ctx)) "the round goes on")))))

(deftest a-round-owed-only-on-read-only-layers-stops-stack-unmovable
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m) {:num-turns 1 :tool-calls [{:op :read}]}))
                  stages/session-stack (fn [_ _] two-layer-stack)
                  layers/read-only (fn [& _] {"lower" "Commit e848 is immutable"})
                  jj/jj! (jj-scripted [])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 3
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]})]
        (is (empty? @launches))
        (is (= [:stop :stack-unmovable] [(:control ctx) (:status ctx)])
            "returned, not thrown: the rulings stand and the round is over")
        (is (= [{:layer "lower" :handed ["aa11"] :reason "Commit e848 is immutable"}]
               (:unattempted ctx)))))))

(deftest every-fixer-is-launched-knowing-the-session-services-are-up
  ;; A fixer's cwd is the WORKTREE, so the only nido guidance it can discover
  ;; is whatever the project ships at that root — and `agent-guidance/write!`
  ;; correctly declines to overwrite a project's own CLAUDE.md. Measured over
  ;; nineteen review runs, the fixers of a project whose CLAUDE.md opens its
  ;; testing section with a cold `clojure -M:test` went to a cold JVM 250 times
  ;; and to the live nREPL zero, spending 222 minutes of tool time where a
  ;; project naming its running nREPL spent 22. The nREPL was up both times and
  ;; its port was in nido's registry both times.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  lifecycle/session-from-cwd (fn [_] {:instance-id "p--s" :worktree "/w"})
                  launcher/live-services-prompt (fn [id wt] (str "LIVE:" id ":" wt))
                  jj/jj! (jj-scripted [[] []])]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                   {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})
      (is (= ["LIVE:p--s:/w" "LIVE:p--s:/w"] (mapv :system-prompt @launches))
          "every fixer of the round, not just the first — they stand in one
           worktree and the answer cannot differ between them"))))

(deftest a-fixer-outside-a-nido-session-still-launches
  ;; The block is an addition to what a fixer knows, never a precondition for
  ;; running one: a review run outside a nido worktree resolves to no session,
  ;; and a session with no services renders nothing.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  lifecycle/session-from-cwd (fn [_] (throw (ex-info "no registry" {})))
                  jj/jj! (jj-scripted [[] []])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})]
        (is (every? #(str/starts-with? % "NO SESSION REPL: the session registry could not be read")
                    (mapv :system-prompt @launches))
            "no session, no services block — the run's `none` instead, and no throw out of the stage")
        (is (= ["lower" "upper"] (mapv :layer (:fixes ctx)))
            "both fixers still ran and both repairs still landed")))))

(deftest a-run-resolves-its-session-nrepl-from-the-registry
  ;; Fixers and the verdict judge are told this one answer, so neither goes looking for a REPL
  ;; in a worktree that has no .nrepl-port, nor trusts one serving another checkout.
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] {:context {:repl {:port 4242}}})
                nido.platform.process/tcp-open? (fn [p] (= 4242 p))]
    (is (= {:port 4242} (stages/session-repl "/w")) "a live session's port"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] {:context {:repl {:port 4242}}})
                nido.platform.process/tcp-open? (fn [_] false)]
    (is (re-find #"down" (:none (stages/session-repl "/w")))
        "a recorded port nothing answers on is a session that is down"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] nil)]
    (is (contains? (stages/session-repl "/w") :none) "a session with no runtime record"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] nil)]
    (is (= {:none "this worktree is no live nido session's"} (stages/session-repl "/w")))))

(deftest a-run-without-a-repl-names-the-shell-command-that-runs-the-tests
  ;; With no nREPL a judge was told no unit test could run, and handed every test-settled
  ;; invariant to a person — while the same run's fixer ran `bb nido:test :namespaces […]`.
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "nido" :instance-id "nido--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] {:context {:repl {:port 4242}}})
                nido.platform.process/tcp-open? (fn [_] false)]
    (is (= "bb nido:test :namespaces [<ns> …]" (:tests (stages/session-repl "/w")))
        "nido's own narrowed suite runs from its worktree"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "p" :instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] nil)
                nido.platform.project/test-command (fn [_] ["bb" "test"])]
    (is (= "bb test" (:tests (stages/session-repl "/w"))) "a project's declared argv"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "p" :instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] nil)
                nido.platform.project/test-command (fn [_] {:project-command :test})]
    (is (not (contains? (stages/session-repl "/w") :tests))
        "a project-command runs through the session's services, which are down"))
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "p" :instance-id "p--s" :worktree "/w"})
                nido.session.state/read-session (fn [_] nil)
                nido.platform.project/test-command (fn [_] nil)]
    (is (= {:none "the session provisions no nREPL, or is down"} (stages/session-repl "/w"))
        "a project that declares none keeps the plain none"))
  (is (str/includes? (stages/no-repl-line {:none "down" :tests "bb test"}) "`bb test`")
      "a fixer is told the same command"))

(deftest a-fixer-is-told-the-runs-repl-answer
  ;; Resolved once per run and carried on the config, so every fixer reads what the verdict
  ;; judge reads.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  stages/session-repl (fn [_] (throw (ex-info "resolved again" {})))
                  lifecycle/session-from-cwd (fn [_] nil)
                  jj/jj! (jj-scripted [[] []])]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :base "main" :repl {:none "the session is down"}} :iter 2
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]})
      (is (str/includes? (:system-prompt (first @launches)) "NO SESSION REPL: the session is down")))))

(deftest each-fixer-writes-its-transcript-to-a-log-named-for-its-layer
  ;; A fixer's stdout used to go to the run's shared agent.log, beside the
  ;; warden's and beside every other fixer of the round. Nothing in the run dir
  ;; maps a claude session id back to the layer it was launched for — the id is
  ;; derived from the impl session, which the dir does not record — so on a
  ;; layered branch the merged lines were not tedious to attribute but
  ;; impossible.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  jj/jj! (jj-scripted [[] []])]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                   {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})
      (is (= ["fix-lower-round-2.log" "fix-upper-round-2.log"]
             (mapv #(fs/file-name (str (:out-file %))) @launches))
          "the file name is the only record of which fixer wrote it, so it must
           carry both the layer and the round")
      (is (= (mapv #(str (:out-file %)) @launches)
             (mapv #(str/replace (str (:err-file %)) #"\.err\.log$" ".log") @launches))
          "stdout lands beside the stderr file the stage already named — one
           name finds a fixer's whole output"))))

(deftest a-rollback-that-does-not-take-still-stops-the-round-and-names-it
  ;; `restore-op!` is best-effort by design, so whether it took is asked rather
  ;; than assumed. When it did not, the markers are on the stack: the next round
  ;; would read them as source and spend its reviewers repairing them.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (jj-with-conflicts ["xuspsuww" "b4927669"])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (= :stop (:control ctx)))
      (is (= :fix-conflicted (:status ctx)))
      (is (= ["xuspsuww" "b4927669"] (:conflicted ctx))
          "the change ids, because the conflict is mid-stack and `jj resolve
           --list` reports the branch clean")
      (is (= 1 (count (:history ctx)))
          "the fix that landed is still recorded — it is a rebase a human
           resolves, not a round to throw away"))))

(deftest an-abort-names-the-layers-its-plan-never-reached
  ;; Stopping forfeits every fixer above the conflict, and a forfeited repair is
  ;; still owed. Recorded as nothing, it is indistinguishable from a finding a
  ;; fixer read and let stand — one run dropped three that way, and the only
  ;; trace was a fix-<layer>-round-1.err.log that did not exist.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] true)
                stages/session-stack (fn [_ _] two-layer-stack)
                jj/jj! (jj-with-conflicts ["xuspsuww"])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                           {:handle "bb22" :id "b2" :title "y" :disposition :fix
                            :owner-layer "upper"}]})]
      (is (= :fix-conflicted (:status ctx)))
      (is (= [{:layer "upper" :handed ["bb22"]}] (:unattempted ctx))
          "the layer the abort skipped, with the findings it was owed — by the
           same :handed key a landed fix carries, so the two join")))
  (testing "an abort on the last layer of the plan forfeits nothing"
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  jj/jj! (jj-with-conflicts ["xuspsuww"])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "upper"}]})]
        (is (= [] (:unattempted ctx))
            "[] is the stage saying it forfeited nothing; an absent key would be
             a round that never got as far as asking")))))

(deftest a-round-whose-every-repair-was-rolled-back-is-not-a-round-of-declines
  ;; Both leave the tree as the reviewers read it, and they ask a human for
  ;; different things: a decline is a fixer arguing the finding, a rollback is
  ;; the stack refusing an edit the fixer stood behind.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (jj-scripted [["xuspsuww"] []])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (= :stop (:control ctx)) "nothing changed, so another round reads the same code")
      (is (= :fix-rolled-back (:status ctx)))
      (is (empty? (:fixes ctx)))
      (is (= ["xuspsuww"] (:conflicted (first (:rolled-back ctx))))))))

(deftest a-clean-rebase-after-a-fix-does-not-stop-the-round
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (jj-with-conflicts [])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (nil? (:control ctx)))
      (is (nil? (:conflicted ctx))))))

(deftest a-fixer-that-read-the-finding-and-refused-says-why
  ;; It ran, it decided, and its reason was the only account of why the round
  ;; did nothing. Discarded, the run ended on "no changes" with the explanation
  ;; stated on no channel at all.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "the seam spans two layers; no minimal edit here is right"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})
          [d] (:declined ctx)]
      (is (= :stop (:control ctx)))
      (is (= :fix-declined (:status ctx)))
      (is (empty? (:launch-failed ctx)) "it ran, so it is no launch failure")
      (is (str/includes? (:reason d) "spans two layers")))))

;; ── A refusal that disputes nothing is not a decline ───────────────────────

(deftest a-fixers-unrepaired-lines-are-read-by-kind
  (let [text (str "I looked at both.\n\n"
                  "- UNREPAIRED `aa11` absent `src/chat/message.clj:212` — reads file-id already\n"
                  "UNREPAIRED bb22 belongs-in src/org/domain.clj — normalise the grouping key\n"
                  "UNREPAIRED cc33 absent it was fixed somewhere\n"
                  "UNREPAIRED dd44 disputes the reviewer misread the guard\n")
        a    (stages/fixer-answers text ["aa11" "bb22" "cc33" "dd44" "ee55"])]
    (is (= {:kind :absent :where "src/chat/message.clj:212"}
           (select-keys (a "aa11") [:kind :where]))
        "a bullet and code spans around the line are still an answer")
    (is (= {:kind :belongs-in :file "src/org/domain.clj"}
           (select-keys (a "bb22") [:kind :file])))
    (is (= :disputes (:kind (a "cc33")))
        "an absent claim with no line to check is an assertion, and it goes to a person")
    (is (= :disputes (:kind (a "dd44"))))
    (is (= :disputes (:kind (a "ee55")))
        "silence is the refusal :fix-declined was always for; it must settle or move nothing")))

(deftest a-fixer-answers-what-it-left-whether-or-not-it-landed-anything
  (let [text (str "UNREPAIRED aa11 refuted src/a.clj:12 — the guard is there\n"
                  "UNREPAIRED bb22 partial — compared stored labels, not the live layout\n"
                  "UNREPAIRED cc33 residual — the build job is still missing\n"
                  "UNREPAIRED dd44 refuted it never happens\n"
                  "UNREPAIRED ff66 residual\n")
        a    (stages/fixer-answers text ["aa11" "bb22" "cc33" "dd44" "ee55" "ff66"] :repaired)]
    (is (= {:kind :refuted :where "src/a.clj:12"} (select-keys (a "aa11") [:kind :where])))
    (is (= :partial (:kind (a "bb22"))))
    (is (str/includes? (:evidence (a "bb22")) "stored labels")
        "the refused part and why is what the next warden rules on")
    (is (= :residual (:kind (a "cc33"))))
    (is (= :disputes (:kind (a "dd44")))
        "a refutation nobody can check at a line is an assertion, for a person")
    (is (= :disputes (:kind (a "ff66")))
        "a residual that names nothing left hands the warden nothing to rule on")
    (is (= :repaired (:kind (a "ee55")))
        "beside a landed edit, silence is the one answer the edit itself shows")))

(deftest beside-a-landed-edit-silence-is-done-only-in-an-account-that-answered
  ;; A fixer described a narrower remedy in prose and wrote no UNREPAIRED line;
  ;; the finding was counted repaired and came back two rounds later.
  (let [ids ["aa11" "bb22"]
        answers (fn [text timed-out?]
                  (stages/fixer-answers text ids (stages/landed-silence text timed-out?)))]
    (is (= {"aa11" {:kind :repaired} "bb22" {:kind :repaired}}
           (answers "Fixed both.\nUNREPAIRED none\nVERIFIED ran — tests" false))
        "`UNREPAIRED none` is how a fixer says it finished")
    (is (= [:residual :repaired]
           (mapv (comp :kind (answers "UNREPAIRED aa11 residual — the build job\n" false)) ids))
        "an account that answered one id answered the question; the rest it left done")
    (is (= [:residual :residual]
           (mapv (comp :kind (answers "**Limit.** code spans still lose the scheme." false)) ids))
        "an account with no UNREPAIRED line never said anything was finished")
    (is (= [:residual :residual]
           (mapv (comp :kind (answers "UNREPAIRED none" true)) ids))
        "a kill lands the tree mid-repair; nobody has said what it repairs")))

(deftest a-fixers-also-fixed-lines-say-who-made-the-defect
  (is (= [{:where "src/groups.clj:88" :made-by-repair? true
           :evidence "memberships dropped when the search hid every group"}
          {:where "src/a.clj:3" :made-by-repair? false :evidence "a stale docstring"}]
         (stages/fixer-also-fixed
          (str "Done.\n"
               "- ALSO-FIXED `src/groups.clj:88` repair — memberships dropped when the search hid every group\n"
               "ALSO-FIXED src/a.clj:3 branch — a stale docstring\n"
               "UNREPAIRED none\n")))))

(deftest a-fixers-siblings-and-verification-are-read-as-data
  (let [text (str "Fixed it.\n"
                  "- SIBLING `src/login_codes.clj:190` — same unscoped read, auth layer's\n"
                  "SIBLING src/dialogue.clj:470 — same class\n"
                  "VERIFIED ran — bb test :only chat.message-test, 14 tests; new test failed first\n")]
    (is (= [{:where "src/login_codes.clj:190" :evidence "same unscoped read, auth layer's"}
            {:where "src/dialogue.clj:470" :evidence "same class"}]
           (stages/fixer-siblings text))
        "named siblings are parsed whole, so no excerpt can cut them")
    (is (= {:ran? true :what "bb test :only chat.message-test, 14 tests; new test failed first"}
           (stages/fixer-verified text)))
    (is (= false (:ran? (stages/fixer-verified "VERIFIED nothing — no REPL here"))))
    (is (= {:ran? false :stated? false} (stages/fixer-verified "I did not run the tests."))
        "a repair with no VERIFIED line is unverified, not unknown")))

(deftest any-verified-line-but-nothing-is-a-run
  (is (= {:ran? true :what "red on pre-repair copies, green after"}
         (stages/fixer-verified "Done.\nVERIFIED red on pre-repair copies, green after\n"))
      "a stated verification is not misread as silence for want of a keyword")
  (is (= {:ran? true :what "all five regression tests pass"}
         (stages/fixer-verified "- `VERIFIED`: all five regression tests pass")))
  (is (= {:ran? false :what "no REPL"} (stages/fixer-verified "VERIFIED `nothing` — no REPL")))
  (is (= {:ran? false :stated? false} (stages/fixer-verified "Fixed it; nothing VERIFIED here."))))

(deftest a-sibling-of-the-fixers-own-repair-is-that-findings-residual
  ;; A fixer filed a contract-unchanged regression its repair made, in a file
  ;; it had edited, as a SIBLING; nothing held the finding open, and the next
  ;; round's reviewer had to find the regression again.
  (let [design   {:model {:elements [{:id "doc/convert" :sort :module}]
                          :claims   [{:id "contract-unchanged" :about ["doc/convert"]
                                      :statement "a converter's callers see the contract they saw before"
                                      :evidence {:by :round}}]}}
        findings [{:id "aa11" :contradicts "contract-unchanged"}
                  {:id "bb22" :because "breaks \"a converter's callers see the contract they saw before\""}
                  {:id "cc33" :because "no invariant here"}]
        sib      (fn [where evidence] {:where where :evidence evidence})
        own      (fn [answers siblings]
                   (stages/own-regressions answers siblings ["src/convert.clj"] findings design))
        silent   {"aa11" {:kind :repaired} "bb22" {:kind :repaired} "cc33" {:kind :repaired}}]
    (let [a (own silent [(sib "src/convert.clj:155" "a missing binary now throws — breaks contract-unchanged")])]
      (is (= :residual (:kind (a "aa11")))
          "a sibling in an edited file citing the handed claim's id is the repair's own")
      (is (str/includes? (:evidence (a "aa11")) "src/convert.clj:155"))
      (is (= :repaired (:kind (a "bb22"))) "one sibling holds one finding open"))
    (is (= :residual
           (:kind ((own (dissoc silent "aa11")
                        [(sib "src/convert.clj:155"
                              "breaks \"callers see the contract they saw before\"")])
                   "bb22")))
        "a quoted clause of the claim the warden's because cited is a citation of it")
    (is (= silent (own silent [(sib "src/other.clj:9" "breaks contract-unchanged")]))
        "a sibling in a file the fixer did not edit is somebody else's")
    (is (= silent (own silent [(sib "src/convert.clj:9" "same class, the auth layer's")]))
        "a sibling that names no handed invariant is not read as the fixer's")
    (let [answered (assoc silent "aa11" {:kind :partial :evidence "kept the old signature"})]
      (is (= {:kind :partial :evidence "kept the old signature"}
             ((own answered [(sib "src/convert.clj:155" "breaks contract-unchanged")]) "aa11"))
          "an answer the fixer wrote is its word on that finding"))))

(deftest a-fix-round-keeps-open-the-finding-whose-repair-made-a-sibling
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 6 :tool-calls [{:op :read}] :result-error? false
                                       :result-text
                                       (str "Repaired aa11.\n"
                                            "SIBLING src/convert.clj:155 — a missing binary now throws; breaks contract-unchanged\n"
                                            "VERIFIED ran — convert-test, green")}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (fn [dir & args]
                         (if (some #{"--name-only"} args)
                           {:exit 0 :out "src/convert.clj\n" :err ""}
                           (apply (jj-with-conflicts []) dir args)))]
    (let [design {:model {:elements [{:id "doc/convert" :sort :module}]
                          :claims   [{:id "contract-unchanged" :about ["doc/convert"]
                                      :statement "a converter's callers see the contract they saw before"
                                      :evidence {:by :round}}]}}
          ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2 :design design
                :findings [{:id "aa11" :title "aa11" :disposition :fix
                            :contradicts "contract-unchanged"}]})
          [fix] (:fixes ctx)]
      (is (= [] (:repaired fix)) "a repair that broke the claim it kept is not counted done")
      (is (= ["aa11"] (mapv :id (:residual fix))))
      (is (= :residual (get-in ctx [:carry :fixer-declines nil :findings 0 :answer]))
          "the next warden is handed it, not left for a reviewer to find again"))))

(deftest a-fixer-that-landed-an-edit-is-credited-only-with-what-it-repaired
  ;; review runs counted `(count findings)` on every landed fix: an admitted
  ;; residual, a refuted finding the fixer hardened anyway and an absent one
  ;; all published as repairs, and the residual came back a round later only
  ;; because a reviewer happened to re-find it.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 6 :tool-calls [{:op :read}] :result-error? false
                                       :result-text
                                       (str "Repaired aa11.\n"
                                            "UNREPAIRED bb22 absent src/b.clj:3 — already reads file-id\n"
                                            "UNREPAIRED cc33 residual — the build job is still missing\n"
                                            "UNREPAIRED dd44 refuted src/d.clj:9 — every row has the key; hardened anyway\n"
                                            "SIBLING src/e.clj:40 — same class, outside this change\n"
                                            "VERIFIED nothing — the covering tests are integration-only here")}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (jj-with-conflicts [])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings (mapv (fn [id] {:id id :title id :disposition :fix})
                                ["aa11" "bb22" "cc33" "dd44"])})
          [fix] (:fixes ctx)
          by-id (into {} (map (juxt :id identity)) (:findings ctx))]
      (is (= ["aa11" "bb22" "cc33" "dd44"] (:handed fix)) ":handed still says what was dispatched")
      (is (= ["aa11"] (:repaired fix)))
      (is (= 1 (:fixed-count fix)) "only the remedy that landed is a repair")
      (is (= [[:closed "absent-at-head"] [:closed "refuted-at-head"]]
             (mapv (juxt :disposition :authority) [(by-id "bb22") (by-id "dd44")]))
          "absent and refuted settle on the fixer's evidence, as on an unchanged tree")
      (is (= :fix (:disposition (by-id "cc33"))) "a residual keeps its finding owed")
      (is (= [{:id "cc33" :evidence "the build job is still missing"}] (:residual fix)))
      (is (= [{:where "src/e.clj:40" :evidence "same class, outside this change"}] (:siblings fix)))
      (is (= [{:layer nil :where "src/e.clj:40" :evidence "same class, outside this change"}]
             (stages/unshown-siblings (get-in ctx [:carry :fixer-siblings])))
          "the sibling is owed to the next warden, whether or not the next round finds anything")
      (is (= false (get-in fix [:verified :ran?])))
      (let [carried (get-in ctx [:carry :fixer-declines nil])]
        (is (= [{:id "cc33" :title "cc33" :answer :residual
                 :evidence "the build job is still missing"}]
               (:findings carried))
            "the residual is handed to the next warden as a ruling it owes, so the layer
             stays owed rather than waiting for a reviewer to happen on it")
        (is (some? (:commit carried)) "beside the edit that landed, not as a fixer that wrote nothing"))
      (is (= #{"aa11"} (#'verdict/repairs-aimed-at (:fixes ctx)))
          "the run's settled-by-fixing count reads the same set"))))

(deftest a-fixer-that-ended-on-an-error-landed-no-repair
  ;; A fixer the API cut off five turns in, its last test run failing, was
  ;; landed as a complete repair of its finding.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 5 :tool-calls [{:op :read}] :result-error? true
                                       :result-text "API Error: overloaded"}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (jj-with-conflicts [])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})
          [fix] (:fixes ctx)]
      (is (some? (:commit fix)) "what it wrote is landed, as a kill's is")
      (is (= [0 [] true] [(:fixed-count fix) (:repaired fix) (:result-error? fix)])
          "and none of it counts as a repair: the finding stays owed")
      (is (= :fix (:disposition (first (:findings ctx)))))
      (is (nil? (get-in ctx [:carry :fixer-declines]))
          "an error message is not an argument for a warden to answer"))))

(deftest a-rerouted-finding-joins-the-plan-above-the-layer-that-named-it
  (let [stack [{:slug "a"} {:slug "b"} {:slug "c"}]
        plan  [{:label "a" :findings [{:id "1"}]} {:label "c" :findings [{:id "3"}]}]]
    (is (= [["a" ["1"]] ["b" ["x"]] ["c" ["3"]]]
           (mapv (juxt :label #(mapv :id (:findings %)))
                 (stages/plan-with-rerouted plan stack 0 "b" [{:id "x"}])))
        "a layer the plan did not hold is inserted at its place in the stack, so the
         stage still runs bottom→top")
    (is (= [["a" ["1"]] ["c" ["3" "x"]]]
           (mapv (juxt :label #(mapv :id (:findings %)))
                 (stages/plan-with-rerouted plan stack 0 "c" [{:id "x"}])))
        "a layer already owed a launch this stage takes the finding with the rest")))

(deftest a-round-whose-fixer-found-its-finding-already-absent-goes-on
  ;; review-d28d73aa: the fixer said both findings were already fixed in the
  ;; tree, :fixes was empty, and the run stopped :fix-declined — a decision a
  ;; person reads — over a tip that was right.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "UNREPAIRED aa11 absent chat/message.clj:212 — reads file-id"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2 :control :continue
                :findings [{:id "aa11" :title "x" :disposition :fix}]})
          [f] (:findings ctx)]
      (is (nil? (:status ctx)) "nobody declined anything, so the run is not over")
      (is (= :continue (:control ctx)) "the next round is the one that confirms the evidence")
      (is (= [:closed "absent-at-head"] [(:disposition f) (:authority f)]))
      (is (str/includes? (:because f) "chat/message.clj:212")
          "the fixer's evidence is the authority, so it is what the ruling says")
      (is (= 1 (count (:history ctx)))
          "the round enters the history, or the next round's findings replace it and
           the close is never folded")
      (is (nil? (get-in ctx [:carry :fixer-declines]))
          "a settled finding is not an argument for the next warden to answer"))))

(deftest an-absent-answer-a-reviewer-raised-again-is-a-dispute
  ;; The confirming round read the code after the fixer's evidence and raised the
  ;; finding anyway. Settling it on the fixer's word a second time would end that
  ;; disagreement for it.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "UNREPAIRED aa11 absent chat/message.clj:212 — gone"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 3
                :history [{:iter 2 :fixes []
                           :findings [{:id "aa11" :disposition :closed
                                       :authority "absent-at-head"}]}]
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (= :fix-declined (:status ctx)))
      (is (= ["aa11"] (:disputed (first (:declined ctx))))))))

(deftest a-repair-named-in-a-higher-layers-file-is-handed-to-that-layer-this-stage
  ;; review-8d83f60d: the only fixer of the round named the file and the SQL
  ;; change, as its prompt told it to, and the run ended :fix-declined before
  ;; anything could reach the layer that owns the file.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m]
                                  (swap! launches conj m)
                                  (if (str/includes? (str (:err-file m)) "fix-lower-")
                                    {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                     :result-text "UNREPAIRED aa11 belongs-in b.clj — group on the normalised key"}
                                    {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"})))
                  stages/working-copy-dirty? (let [n (atom 0)] (fn [_] (> (swap! n inc) 1)))
                  stages/session-stack (fn [_ _] two-layer-stack)
                  jj/jj! (jj-with-conflicts [])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 1
                  :toc [{:label "lower" :files ["a.clj"]} {:label "upper" :files ["b.clj"]}]
                  :findings [{:id "aa11" :title "x" :file "/w/a.clj"
                              :disposition :fix :owner-layer "lower"}]})
            [f] (:findings ctx)]
        (is (= ["lower" "upper"] (fixers-run @launches))
            "the upper layer had nothing of its own and is launched for this finding")
        (is (str/includes? (:first-message (second @launches)) "group on the normalised key")
            "the lower fixer's words are what the upper one is working from")
        (is (nil? (:status ctx)) "a repair landed; the round goes on as any other")
        (is (= [{:id "aa11" :to "upper"}] (:rerouted (first (:declined ctx)))))
        (is (= ["aa11"] (:handed (first (:fixes ctx)))))
        (is (= ["upper" "b.clj"] [(:owner-layer f) (:belongs-in f)])
            "the round's copy owes it of the layer that may repair it, and keeps the
             file an owed row is carried past one hop on")))))

(deftest an-absent-answer-on-a-finding-from-below-is-a-broken-intermediate
  ;; review-24817830: c9c01ea0, reported from the lower layer and owned above,
  ;; was closed absent-at-head on the upper fixer's word; the lower layer's next
  ;; reviewer raised it again, as its tip still held it, and a second warden
  ;; ruling had to call it a deviation. Run 6754f509 lost 10 of 13 dispatches so.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text (str "UNREPAIRED aa11 absent b.clj:4 — rewritten here\n"
                                                         "UNREPAIRED bb22 absent b.clj:9 — already guarded")}))
                stages/working-copy-dirty? (fn [_] false)
                stages/session-stack (fn [_ _] two-layer-stack)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx   ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2 :control :continue
                  :toc [{:label "lower" :files ["a.clj" "b.clj"] :claim "rows keep their key"}
                        {:label "upper" :files ["b.clj"]}]
                  :findings [{:id "aa11" :title "x" :file "/w/b.clj" :disposition :fix
                              :from-layer "lower" :owner-layer "upper"}
                             {:id "bb22" :title "y" :file "/w/b.clj" :disposition :fix
                              :from-layer "upper" :owner-layer "upper"}]})
          by-id (into {} (map (juxt :id identity)) (:findings ctx))
          a     (by-id "aa11")]
      (is (= [:deviation :broken-intermediate "upper" "rows keep their key"]
             ((juxt :disposition :kind :owner-layer :of) a))
          "the lower tip keeps it by the stack's cut, the upper head is where it is gone")
      (is (nil? (:authority a)) "no fixer-close authority, so a re-raise below is no dispute")
      (is (stages/settled? a))
      (is (str/includes? (:because a) "rewritten here"))
      (is (= [:closed "absent-at-head"] ((juxt :disposition :authority) (by-id "bb22")))
          "a finding from the fixer's own layer that is gone there is still closed")
      (is (nil? (:status ctx)))
      (testing "a later fix on that file sent up from below is still not dispatched"
        (let [[g] (#'stages/already-rewritten-above
                   "/w" [{:label "lower"} {:label "upper"}] [[a]]
                   [{:id "cc33" :file "/w/b.clj" :disposition :fix
                     :from-layer "lower" :owner-layer "upper"}])]
          (is (= :deviation (:disposition g))))))))

(deftest a-warden-can-settle-a-refused-finding-no-reviewer-raised-again
  ;; review-d28d73aa: the round-4 warden wrote 'I accept the round-3 refusal' and
  ;; the ledger still listed both findings :open :fix, because acceptance in a
  ;; reason is not a ruling.
  (let [declines {"lower" {:findings [{:id "h1" :title "x"}]}}
        rounds   [[{:id "r3" :handle "h1" :title "x" :file "/w/a.clj"
                    :disposition :fix :owner-layer "lower"}]]
        ruled    (#'stages/ruled-carried
                  declines {}
                  [{:id "h1" :disposition :closed :authority "false-positive"
                    :because "the fixer showed the guard is present"}]
                  {} rounds [])]
    (is (= [["h1" :closed "/w/a.clj"]] (mapv (juxt :id :disposition :file) ruled))
        "the ruling lands on the finding as the run last held it")
    (is (empty? (#'stages/ruled-carried declines {} [] {} rounds []))
        "no ruling, no finding: silence leaves the refusal where it was")
    (is (empty? (#'stages/ruled-carried declines {} [{:id "h1" :disposition :closed}]
                                        {} rounds [{:id "h1"}]))
        "a finding raised again this round is ruled as itself")))

(def ^:private stale-err
  "jj 0.45's refusal of a working copy another operation rewrote, verbatim."
  (str "Error: The working copy is stale (not updated since operation 87994e892b2b).\n"
       "Hint: Run `jj workspace update-stale` to update it."))

(deftest working-copy-dirty-refuses-to-answer-for-a-copy-jj-refused
  ;; `jj!` never throws, and an unread exit left an empty `:out` answering "the
  ;; fixer wrote nothing" — the guard disarmed by the very failure it exists for.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err stale-err})]
    (let [e (is (thrown? clojure.lang.ExceptionInfo (stages/working-copy-dirty? "/w")))]
      (is (str/includes? (ex-message e) "jj workspace update-stale")))))

(deftest a-fixer-whose-work-jj-cannot-read-is-never-filed-as-a-decline
  ;; review-1e4b6342: a fixer returned after 52 turns reporting both findings
  ;; fixed and 1763 tests green, `jj diff` was refusing a stale working copy, and
  ;; the round recorded a fixer that read the findings and let them stand.
  (let [declined (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 52 :tool-calls [{:op :read}] :result-error? false
                                         :result-text "Both findings fixed; suite green"}))
                  jj/jj! (fn [_dir & args]
                           (if (= ["diff" "--git"] (vec args))
                             {:exit 1 :out "" :err stale-err}
                             {:exit 0 :out "" :err ""}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not read what the fixer wrote"
                            (reset! declined
                                    (:declined ((:run stages/fix-stage)
                                                {:config {:cwd "/w" :run-id "r1"} :iter 1
                                                 :findings [{:id "aa11" :title "x"
                                                             :disposition :fix}]}))))))
    (is (nil? @declined) "no decline row exists for a repair nobody could read")))

;; ── What a throw out of the fix plan carries ───────────────────────────────

(def ^:private three-layer-stack
  [{:bookmark "s--lower" :slug "lower" :tip "t1" :change "c1"}
   {:bookmark "s--middle" :slug "middle" :tip "t2" :change "c2"}
   {:bookmark "s--upper" :slug "upper" :tip "t3" :change "c3"}])

(defn- one-finding-per-layer [labels]
  (mapv (fn [l] {:handle (str "h-" l) :title l :disposition :fix :owner-layer l}) labels))

(defn- carried
  "What a fix stage's throw carried out of it — its ex-data, with the round it
   got to under `:ctx` — or nil when it did not throw."
  [ctx]
  (try ((:run stages/fix-stage) ctx) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- refused [what]
  (layers/refusal what {:exit 1 :out "" :err stale-err} {:cwd "/w"}))

(deftest a-plan-that-throws-carries-the-round-it-got-to
  ;; review-1e4b6342: a repair landed, a fixer's 52 turns that jj then refused to
  ;; read, and a layer holding three of the round's seven rulings that never got
  ;; a fixer — and the throw that ended the round carried none of it, so the run
  ;; was published as `fix-attempts 0` with the unreached layer named nowhere.
  (let [dirty (atom [true :refused])]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-text "done"}))
                  stages/working-copy-dirty? (fn [_]
                                               (let [a (first @dirty)]
                                                 (swap! dirty rest)
                                                 (if (= :refused a)
                                                   (throw (refused "could not read what the fixer wrote"))
                                                   a)))
                  stages/session-stack (fn [_ _] three-layer-stack)
                  jj/jj! (jj-scripted [[] []])]
      (let [data (carried {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 1
                           :findings (one-finding-per-layer ["lower" "middle" "upper"])})
            left (:ctx data)]
        (is (= :stack-unmovable (:reason data)))
        (is (= ["lower"] (mapv :layer (:fixes left)))
            "the repair that landed before the throw is on its layer, and says so")
        (is (= [{:layer "middle" :handed ["h-middle"] :account "done"}] (:stranded left))
            "the fixer that ran and was never settled is neither landed nor declined:
             what it wrote is on no layer, and it was still a repair this run asked for")
        (is (= [{:layer "upper" :handed ["h-upper"]}] (:unattempted left))
            "the layer the plan never reached is owed, by the same key a fix row
             names its findings under")
        (is (= [1] (mapv :iter (:history left)))
            "a round that landed a fix enters the history however it ended, so the
             run's readers count the repair it made")
        (is (= #{"lower" "middle"} (set (keys (get-in left [:carry :fixer-launches]))))
            "and both sessions it opened are on the launch record")))))

(deftest a-throw-reports-the-last-outcome-its-layer-reached
  ;; The account is only what the stage KNEW when jj refused. Each point a
  ;; layer's outcome changes class moves it; a throw between two of them reports
  ;; the one before.
  (let [finding (one-finding-per-layer ["lower"])
        ctx     {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 1 :findings finding}
        restore-refused (fn [& _] (throw (refused "could not return the working copy to the top of the stack")))]
    (testing "refused before its fixer was launched: still owed, and no session opened"
      (with-redefs [agent/launch! (launches/as-answer (fn [_] (throw (ex-info "never launched" {}))))
                    layers/position-for-fix! (fn [& _] (throw (refused "could not position")))
                    stages/session-stack (fn [_ _] two-layer-stack)
                    jj/jj! (jj-scripted [])]
        (let [left (:ctx (carried ctx))]
          (is (= [{:layer "lower" :handed ["h-lower"]}] (:unattempted left)))
          (is (empty? (get-in left [:carry :fixer-launches]))))))
    (testing "landed, then the restore after it refused: a landed repair, not a stranded one"
      (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-text "done"}))
                    stages/working-copy-dirty? (fn [_] true)
                    layers/restore-top! restore-refused
                    stages/session-stack (fn [_ _] two-layer-stack)
                    jj/jj! (jj-scripted [])]
        (let [left (:ctx (carried ctx))]
          (is (= ["lower"] (mapv :layer (:fixes left))))
          (is (empty? (:stranded left))
              "its commit is on the layer; calling it stranded would send a reader
               to a patch for an edit the branch already holds"))))
    (testing "landed onto a conflict, then the re-read after the rollback refused"
      (let [asked (atom 0)]
        (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-text "done"}))
                      stages/working-copy-dirty? (fn [_] true)
                      stages/session-stack (fn [_ _] two-layer-stack)
                      jj/jj! (fn [_dir & args]
                               (cond
                                 (some #(str/includes? (str %) "conflicts()") args)
                                 (if (= 1 (swap! asked inc))
                                   {:exit 0 :out "xuspsuww" :err ""}
                                   {:exit 1 :out "" :err stale-err})
                                 (= "op" (first args)) {:exit 0 :out "0a1b2c3d" :err ""}
                                 :else {:exit 0 :out "" :err ""}))]
          (let [left (:ctx (carried ctx))]
            (is (= ["xuspsuww"] (:conflicted left))
                "whether the rollback took is exactly what jj would not say, so the
                 conflict it last reported is what a person is sent to look at")))))
    (testing "declined, then the restore refused: a decline, with its argument"
      (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-text "the seam spans two layers"}))
                    stages/working-copy-dirty? (fn [_] false)
                    layers/restore-top! restore-refused
                    stages/session-stack (fn [_ _] two-layer-stack)
                    jj/jj! (jj-scripted [])]
        (let [left (:ctx (carried ctx))]
          (is (= ["the seam spans two layers"] (mapv :reason (:declined left))))
          (is (empty? (:stranded left)) "it wrote nothing, so there is nothing to strand")
          (is (= "the seam spans two layers"
                 (get-in left [:carry :fixer-declines "lower" :reason]))
              "and the next warden is still told the case it made"))))
    (testing "never started, then the restore refused: a launch failure"
      (with-redefs [agent/launch! (launches/as-answer (fn [_] {:exit-code 1 :num-turns nil}))
                    layers/restore-top! restore-refused
                    stages/session-stack (fn [_ _] two-layer-stack)
                    jj/jj! (jj-scripted [])]
        (let [left (:ctx (carried ctx))]
          (is (= [{:layer "lower" :handed ["h-lower"] :exit-code 1}] (:launch-failed left))))))))

(deftest a-launch-that-never-started-is-its-own-outcome-and-keeps-its-exit
  ;; Filed under :declined, the vocabulary's word for a fixer that read the
  ;; finding and refused, a launch claude killed at the door — `Session ID …
  ;; is already in use`, a 74-byte err.log, a 0-byte transcript — read as a
  ;; refusal with no reason given, and the exit code that said otherwise was
  ;; discarded on the way in.
  (testing "claude refused the launch outright"
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:exit-code 1 :num-turns nil :result-error? false
                                         :result-text nil :timed-out? false}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2
                  :findings [{:id "aa11" :handle "h1" :title "x" :disposition :fix}]})]
        (is (= [{:layer nil :handed ["h1"] :exit-code 1}] (:launch-failed ctx))
            "the layer, what it was handed, and the exit — the one fact the run
             dir keeps about why beside a 74-byte err.log")
        (is (empty? (:declined ctx)) "nothing refused anything")
        (is (empty? (get-in ctx [:carry :fixer-declines]))
            "and nothing argued, so the next warden is not told a case was made")
        (is (= :fix-launch-failed (:status ctx))
            "a round that landed nothing because its fixer never started ends on
             the machinery, not on a refusal"))))
  (testing "claude answered having taken no turn"
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:exit-code 0 :num-turns 0 :result-error? false
                                         :result-text ""}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})]
        (is (= [{:layer nil :handed ["aa11"] :exit-code 0}] (:launch-failed ctx))
            "no fixer ran either way, and a clean exit is still the exit")
        (is (= :fix-launch-failed (:status ctx)))))))

(deftest a-fixer-killed-on-its-budget-lands-what-it-wrote
  ;; The budget timer destroys the process before claude emits its `result`
  ;; event, so a fixer that made 32 edits comes back with `num-turns` nil — the
  ;; same value one claude rejected at the door comes back with. Asked the count
  ;; first, the stage never looked at the tree: one completed repair, green on
  ;; the fixer's own last lap, was recorded as a fixer that never started and
  ;; left on the working copy, where `restore-top!` stranded it mid-stack as an
  ;; undescribed, unbookmarked commit inside the layer above's range.
  (let [commits (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns nil :tool-calls [{:op :edit}] :result-error? false
                                         :result-text nil :timed-out? true}))
                  stages/working-copy-dirty? (fn [_] true)
                  layers/conflicted (fn [& _] [])
                  jj/jj! (fn [_dir & args] (swap! commits conj (vec args))
                           {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})
            [f] (:fixes ctx)]
        (is (some #(= ["commit" "-m" "review-loop r1: iter 2 fixes"] %) @commits)
            "the repair is on the branch under a description, which is the whole
             difference between a fix and an orphan commit")
        (is (= ["aa11"] (:handed f)))
        (is (true? (:timed-out? f))
            "and the row says the account is missing because the process was
             destroyed, not because the fixer landed its work in silence")
        (is (nil? (:control ctx)) "the round goes on — a repair landed")))))

(deftest a-fixer-killed-with-nothing-written-is-not-a-fixer-that-refused
  ;; Same empty tree as a decline and a different fact about the run: a decline
  ;; is an argument a human reads, a kill decided nothing. Recorded as a
  ;; decline, one 30-minute fixer was published as `fix-declined`, whose own
  ;; comment glosses the status as fixers reading the findings and saying no.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns nil :tool-calls [{:op :read}] :result-error? false
                                       :result-text nil :timed-out? true}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})
          [d] (:declined ctx)]
      (is (= :fix-timed-out (:status ctx)))
      (is (empty? (:launch-failed ctx))
          "it ran — for the whole of its budget — so it is no launch failure")
      (is (true? (:timed-out? d)))
      (is (nil? (:reason d))
          "and it argued nothing: the account was still in the process when the
           budget destroyed it, and inventing one would put words in its mouth"))))

(deftest a-fixer-killed-from-outside-after-working-is-a-fixer-that-ran
  ;; A signal from outside the stage kills a fixer as the budget does — no
  ;; `result` event, so no turn count and no account — but sets no
  ;; `:timed-out?`. Asked how the launch ended, one fixer that had made 44 tool
  ;; calls, edits among them, was filed as never having started, and
  ;; `restore-top!` moved `@` off its repair. Its own transcript says it ran.
  (let [commits (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:exit-code 134 :num-turns nil :result-error? false
                                         :result-text nil :timed-out? false
                                         :tool-calls [{:op :read} {:op :edit :path "src/a.clj"}]}))
                  stages/working-copy-dirty? (fn [_] true)
                  layers/conflicted (fn [& _] [])
                  jj/jj! (fn [_dir & args] (swap! commits conj (vec args))
                           {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})]
        (is (empty? (:launch-failed ctx)) "it worked, so it is no launch failure")
        (is (= ["aa11"] (:handed (first (:fixes ctx))))
            "and what it wrote lands on its layer")
        (is (some #(= ["commit" "-m" "review-loop r1: iter 2 fixes"] %) @commits))
        (is (= [{:round 2 :handed ["aa11"] :ran? true}]
               (get-in ctx [:carry :fixer-launches nil]))
            "the session it opened is recorded as opened, so the next launch on
             the layer resumes it instead of being refused the id")))))

(deftest a-tree-the-launch-moved-says-the-fixer-ran
  ;; The tree is the other witness: a launch whose transcript holds no tool call
  ;; but whose working copy differs from where it started wrote something.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:exit-code 134 :num-turns nil :result-error? false
                                       :result-text nil :timed-out? false}))
                layers/working-copy-patch (fn [_ _] "diff --git a/x b/x\n")
                stages/working-copy-dirty? (fn [_] true)
                layers/conflicted (fn [& _] [])
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (empty? (:launch-failed ctx)))
      (is (= ["aa11"] (:handed (first (:fixes ctx))))))))

(deftest a-launch-that-did-nothing-took-no-turn-however-it-ended
  ;; Killed on its budget or not, a launch with no tool call and an unmoved tree
  ;; did nothing, so anything the working copy holds was there before it — a
  ;; human's uncommitted work on an unstacked branch — and is not landed.
  (let [commits (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns nil :result-error? false
                                         :result-text nil :timed-out? true}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (fn [_dir & args] (swap! commits conj (vec args))
                           {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})]
        (is (= :fix-launch-failed (:status ctx)))
        (is (empty? (:fixes ctx)))
        (is (not-any? #(= "commit" (first %)) @commits)
            "nothing it did not write is committed under its name")))))

(defn- fixer-wall
  "The wall clock the fix stage hands one fixer, for a loop `budget` and `n`
   findings all owed to the same layer.

   Read off the launch rather than off `fix-budget`, so a scale that is right and
   never reaches the agent still fails."
  [budget n]
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts]
                                  (reset! seen (:budget opts))
                                  {:num-turns 0 :result-error? false :result-text ""}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :budget budget} :iter 1
        :findings (mapv (fn [i] {:id (str "aa" i) :title "x" :disposition :fix})
                        (range n))}))
    @seen))

(deftest a-fixer-buys-its-verification-lap-once-and-its-repairs-per-finding
  ;; The loop's budget is one wall for every agent it launches and it is
  ;; calibrated on the cheapest: on the run this is measured from, the warden
  ;; answered in 34s and the design verdict in 5m, while the fixer — the only
  ;; agent that edits AND verifies — was killed at exactly 30m mid-`kaocha`, on
  ;; its final lap, with both its repairs already written.
  (is (= "20m" (fixer-wall "10m" 1))
      "the lap a fixer ends on is paid once whatever it was asked to do, so the
       floor under a one-finding repair is the loop's budget twice over")
  (is (= "30m" (fixer-wall "10m" 2))
      "and the repair, its sweep and its account are per finding")
  (is (= "40m" (fixer-wall "10m" 3)))
  (is (= "90m" (fixer-wall "30m" 2))
      "at the loop's own default, the two-finding repair that the 30m wall was
       measured to be short for now has three times it"))

(deftest a-fixer-handed-a-batch-is-still-bounded
  ;; The scale is per finding and the rounds above it are uncapped, so without a
  ;; ceiling one launch of one round can spend the 8h a driven review stage has
  ;; for all of them.
  (is (= "90m" (fixer-wall "30m" 9))
      "nine findings buy no more than three: a fixer this far past the measured
       range has hung, which is the failure a wall clock exists for"))

(deftest the-ceiling-never-cuts-below-the-wall-the-caller-named
  ;; A caller naming a longer budget — a project whose CI lap is slow — is asking
  ;; for more everywhere. Capping the fixer under it would hand the one agent
  ;; that edits and verifies less than the reviewers that only read, which is
  ;; this defect upside down.
  (is (= "120m" (fixer-wall "2h" 9))))

(deftest a-sub-minute-budget-never-rounds-down-to-none
  ;; `0m` is not a short budget: it parses, arms the kill timer at zero, and
  ;; destroys the agent before it has read anything. Only a harness names a wall
  ;; this short, and it must still get one the agent can run under.
  (is (= "90s" (fixer-wall "45s" 1)))
  (is (= "2s" (fixer-wall "1s" 1))))

(deftest an-unreadable-budget-is-refused-by-the-launch-not-by-the-scale
  ;; `agent/parse-budget-ms` refuses an undeclared or unreadable budget at the
  ;; point of launch, under a message that names the caller and says what to
  ;; declare. Scaling would move that refusal into a frame that knows neither.
  (is (= "1w" (fixer-wall "1w" 1)))
  (is (nil? (fixer-wall nil 1))))

(deftest a-kill-says-which-wall-it-was-killed-on
  ;; The wall varies per launch now, so `killed on budget` no longer carries the
  ;; number by implication — and the number is the whole of what a reader does
  ;; about the kill: raise it, or stop reading the fixer as merely slow.
  (let [run (fn [dirty?]
              (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns nil :tool-calls [{:op :edit}] :result-error? false
                                                   :result-text nil :timed-out? true}))
                            stages/working-copy-dirty? (fn [_] dirty?)
                            layers/conflicted (fn [& _] [])
                            jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
                ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main" :budget "30m"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})))]
    (is (= "60m" (:budget (first (:fixes (run true)))))
        "on the row for a repair the kill landed half-done")
    (is (= "60m" (:budget (first (:declined (run false)))))
        "and on the row for a kill that landed nothing, which is the one a
         reader reaches for the number about")))

(deftest a-fixer-that-never-started-does-not-land-a-tree-it-never-touched
  ;; The concession the kill buys is bounded by evidence that a fixer ran. A
  ;; launch claude rejected reports zero turns in a `result` event it did emit,
  ;; so whatever the working copy holds was already there — and on an unstacked
  ;; branch `position-for-fix!` is a no-op, which makes that a human's own
  ;; uncommitted work about to be committed under a fixer's name.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 0 :result-error? false
                                       :result-text "" :timed-out? false}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (fn [_dir & args]
                         (when (= "commit" (first args))
                           (throw (ex-info "nothing may be committed here" {})))
                         {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})
          [d] (:launch-failed ctx)]
      (is (= :fix-launch-failed (:status ctx)))
      (is (= ["aa11"] (:handed d))
          "filed as the launch that never started, not as a repair"))))

(deftest nothing-routed-to-a-fixable-layer-is-its-own-status
  ;; No finding was owed to any layer, so no fixer was launched. Distinct from a
  ;; fixer declining: this one is a routing question, not a refusal.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :park}]})]
      (is (= :stop (:control ctx)))
      (is (= :fix-unrouted (:status ctx))))))

(deftest fix-stage-dry-run-skips-fix
  (let [launched (atom false)]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] (reset! launched true) {:num-turns 5 :tool-calls [{:op :read}] :result-error? false :result-text "x"}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :dry-run? true} :iter 1
                  :findings [{:id "aa11" :title "x" :disposition :fix}]})]
        (is (= :stop (:control ctx)))
        (is (= :dry-run (:status ctx)))
        (is (false? @launched))))))

(defn- ruling-json
  "A one-finding warden answer, given the fields of the ruling."
  [ruling]
  (str "```json\n"
       (json/generate-string {:decision "continue"
                              :findings [(merge {:id "aa11"} ruling)]})
       "\n```"))

(defn- sole-ruling [ruling] (first (:rulings (stages/parse-warden-decision (ruling-json ruling)))))

(defn- satisfying
  "The fields that discharge a vocabulary entry's requirements: `:requires`,
   as the first permitted value where it is enumerated and prose where it is
   not, plus whatever that value goes on to require."
  [{:keys [requires one-of and-requires]}]
  (let [v (or (first one-of) "because I say so")]
    (cond-> {requires v}
      (get and-requires v) (assoc (get and-requires v) "bb22"))))

(deftest every-disposition-the-warden-is-offered-is-one-the-parser-accepts
  ;; The accepted half of the contract. A word offered to the warden that the
  ;; parser silently rewrites to :fix is a destination nobody can reach — so
  ;; each is offered WITH the field the vocabulary says it cannot decide
  ;; without, which is the only form of it that is a decision at all.
  (doseq [{:keys [disposition requires] :as entry} prompts/disposition-vocabulary]
    (let [r (cond-> {:disposition (name disposition)}
              requires (merge (satisfying entry)))]
      (is (= disposition (:disposition (sole-ruling r)))
          (str (name disposition) " survives the parser")))))

(deftest a-ruling-missing-what-its-disposition-requires-is-not-a-decision
  ;; A close on no authority ENDS a finding: it is settled, the answered cache
  ;; hands it back to the next reviewer as decided, and nobody is owed
  ;; anything. Demotion to :fix is the same fail-safe an unknown disposition
  ;; takes, and it is what keeps "settled" meaning someone actually decided.
  (doseq [{:keys [disposition requires]} (filter :requires prompts/disposition-vocabulary)]
    (let [r (sole-ruling {:disposition (name disposition)})]
      (is (= :fix (:disposition r))
          (str (name disposition) " with no " (name requires) " is demoted"))
      (is (str/includes? (:because r) (str "no `" (name requires) "`"))
          "and the report names the field that was missing")))
  (is (str/includes? (:because (sole-ruling {:disposition "closed"
                                             :because "same defect as aa11"}))
                     "same defect as aa11")
      "a demotion keeps what the warden did say — the fixer is the next reader of it"))

(deftest a-close-on-an-authority-outside-the-vocabulary-is-not-a-decision
  ;; Observed: a warden returned `"authority": true`. It landed on a :fix that
  ;; round and did no harm; the same value on a :closed would end the finding
  ;; on no grounds and carry `closed (true)` into the next round as an answer
  ;; the reviewer is told not to re-argue.
  (doseq [bad [true "whatever" "" nil]]
    (let [r (sole-ruling {:disposition "closed" :authority bad})]
      (is (= :fix (:disposition r))
          (str "authority " (pr-str bad) " is no authority"))
      (is (nil? (:authority r))
          "and the rejected ground is dropped, not carried into the report")))
  (is (= :closed (:disposition (sole-ruling {:disposition "closed" :authority "spun-out"})))
      "a named authority still closes — this refuses the shrug, not the close"))

(deftest a-duplicate-close-that-names-no-finding-is-not-a-decision
  ;; `duplicate` is the one authority whose meaning is another finding, and the
  ;; close is only as settled as that finding is. Unnamed, nothing can ask — one
  ;; run closed a P1 as the duplicate of a recut the reshape then refused, and
  ;; its layer converged over it and was skipped for fifteen rounds.
  (doseq [bad [nil "" "  " true]]
    (let [r (sole-ruling {:disposition "closed" :authority "duplicate"
                          :duplicate_of bad
                          :because "same one-frame-two-terminals defect as 457d7bc2"})]
      (is (= :fix (:disposition r))
          (str "duplicate_of " (pr-str bad) " names no finding, so the close is a shrug"))
      (is (nil? (:authority r))
          "the refused ground is dropped with it, so no reader renders `closed (duplicate)`")
      (is (nil? (:duplicate-of r)))
      (is (str/includes? (:because r) "`duplicate_of`")
          "the fixer is told which field was missing")
      (is (str/includes? (:because r) "457d7bc2")
          "and still reads what the warden said, which is where it named the finding")))
  (let [r (sole-ruling {:disposition "closed" :authority "duplicate" :duplicate_of "457d7bc2"})]
    (is (= [:closed "457d7bc2"] [(:disposition r) (:duplicate-of r)])
        "a named original closes, and the ruling carries the pointer `owed-by` follows")))

(deftest a-pointer-beside-any-other-ground-is-not-carried
  ;; The answer shape offers `duplicate_of` on every ruling, and a warden fills
  ;; in a template. A pointer on a false-positive would hold its layer open for
  ;; as long as some unrelated finding is owed.
  (doseq [[d a] [["closed" "false-positive"] ["fix" nil] ["declined" nil]]]
    (let [r (sole-ruling (cond-> {:disposition d :duplicate_of "bb22" :because "x"}
                           a (assoc :authority a)))]
      (is (= (keyword d) (:disposition r)) (str d " is untouched by the stray field"))
      (is (nil? (:duplicate-of r)) (str "and carries no pointer on " d)))))

(def ^:private positional-attribution
  "The invariant a warden restated in a weaker form, verbatim from the design
   record it was shown (ws-20260908-9a9ec0, seq 45)."
  (str "positional attribution never invents an edge that crosses a namespace "
       "boundary: every cross-namespace :calls edge traces to a var with an "
       "enclosing definition, or to a call inside a method's own form"))

(def ^:private one-invariant-design
  {:shape "..." :invariants [positional-attribution]})

(defn- ruling-against
  "The sole ruling of a one-finding warden answer, parsed against `design`."
  [design r]
  (first (:rulings (stages/parse-warden-decision (ruling-json r) design))))

(deftest a-because-that-restates-an-invariant-is-refused-before-the-fixer-reads-it
  ;; The `because` is the only sentence the loop carries from the warden to the
  ;; fixer, and `fix-prompt` renders it as the reviewer of the whole stack
  ;; speaking. A round-1 warden turned "a call inside a method's own form" into
  ;; file-locality there, the fixer took the licence explicitly, and the
  ;; post-loop verdict found the repair broke the invariant the ruling had
  ;; claimed to satisfy. Nothing checked the sentence against the text it was
  ;; restating — which sat in the warden's own prompt.
  (let [r (ruling-against one-invariant-design
                          {:disposition "fix"
                           :because (str "a marker-bounded repair stays within the invariant "
                                         "against invented cross-namespace edges because every "
                                         "candidate call is in the file that writes the method")})]
    (is (str/includes? (:because r) "without quoting one the record contains")
        "the fixer is told the invariant ground was never established")
    (is (str/includes? (:because r) "every candidate call is in the file")
        "and still reads what the warden argued — the refusal is of the ground, not the sentence")))

(deftest quoting-the-clause-verbatim-is-what-discharges-the-appeal
  (let [quoted (ruling-against one-invariant-design
                               {:disposition "fix"
                                :because (str "this repair keeps the invariant that an edge traces "
                                              "\"to a call inside a method's own form\"")})]
    (is (= (:because (ruling-against one-invariant-design
                                     {:disposition "fix" :because "the guard is off by one"}))
           "the guard is off by one")
        "a because that appeals to nothing is untouched — the word is the trigger")
    (is (not (str/includes? (:because quoted) "without quoting"))
        "a verbatim clause from the record is a citation, and the loop says nothing"))

  (testing "the quote is compared the way a model copies one, not byte for byte"
    (doseq [[what because]
            {"case and wrapping"
             (str "held: \"To A Call Inside\n  A Method's Own Form\" is what this repair stays within, "
                  "so the invariant holds")
             "curly quotes around a curly apostrophe"
             "the invariant “to a call inside a method’s own form” still holds here"
             "backticks, for a warden that would rather not escape a quote"
             "the invariant `to a call inside a method's own form` still holds here"}]
      (is (not (str/includes? (:because (ruling-against one-invariant-design
                                                        {:disposition "fix" :because because}))
                              "without quoting"))
          what)))

  (testing "a span too short to be a clause is not a citation"
    ;; Every invariant contains the words a warden uses to talk about one, so a
    ;; threshold is what keeps `the invariant \"own form\" holds` from passing.
    (is (str/includes? (:because (ruling-against one-invariant-design
                                                 {:disposition "fix"
                                                  :because "the invariant `own form` holds"}))
                       "without quoting one the record contains"))))

(deftest a-file-named-for-an-invariant-is-no-appeal-to-one
  ;; A warden pointed at a test file by its path, the cue matched inside the
  ;; file name, and the ledger's Still-open list carried "leaned on a design
  ;; invariant" for a ruling that leaned on none (ws-20261018-346cf0/1.2).
  (doseq [because ["the assertion at src/test/brian/database/course_freshness_invariant_test.clj:480 is off by one"
                   "see `course_freshness_invariant_test.clj` line 480"
                   "the guard is invariantly off by one"]]
    (is (= because (:because (ruling-against one-invariant-design
                                             {:disposition "fix" :because because})))
        because))
  (doseq [because ["the repair breaks the namespace invariant"
                   "both design invariants still hold"]]
    (is (str/includes? (:because (ruling-against one-invariant-design
                                                 {:disposition "fix" :because because}))
                       "without quoting one the record contains")
        (str "the word in prose still triggers: " because))))

(def ^:private one-claim-design
  "The clause `one-invariant-design` states, as a claim in the shared model."
  {:shape "..."
   :model {:elements [{:id "fukan.extract/calls" :sort :operation}]
           :claims   [{:id "positional-edges" :about ["fukan.extract/calls"]
                       :statement positional-attribution :evidence {:by :round}}]}})

(deftest a-claim-is-quoted-by-its-id
  ;; The warden is told to quote a shared-model claim by its id, and an id is
  ;; shorter than any clause — the threshold that refuses `own form` would refuse
  ;; `positional-edges` too, and fail the warden for obeying its prompt.
  (is (not (str/includes? (:because (ruling-against one-claim-design
                                                    {:disposition "fix"
                                                     :because "this repair keeps the invariant `positional-edges`"}))
                          "without quoting"))
      "the whole id cites the claim it names")
  (is (not (str/includes? (:because (ruling-against one-claim-design
                                                    {:disposition "fix"
                                                     :because "the invariant \"to a call inside a method's own form\" holds"}))
                          "without quoting"))
      "wording copied out of a claim cites that claim — refusing a correct quote
       puts 'not a licence' on a sound ground, in front of the fixer and the person")
  (is (str/includes? (:because (ruling-against one-claim-design
                                                {:disposition "fix"
                                                 :because "the invariant \"to a call in the method's file\" holds"}))
                     "without quoting one the record contains")
      "a restatement is still refused, whatever the design's shape")
  (is (str/includes? (:because (ruling-against one-claim-design
                                                {:disposition "fix"
                                                 :because "the invariant `positional` holds"}))
                     "without quoting one the record contains")
      "a short span that is only part of an id cites nothing"))

(deftest a-refused-citation-does-not-move-the-ruling
  ;; Demotion is the fail-safe for a missing FIELD, and it is the wrong one
  ;; here: a park is how a finding that contradicts an invariant reaches a
  ;; human, and demoting it to `fix` would hand a design question to a fixer —
  ;; the one move the warden is told never to make about one.
  (doseq [d ["park" "fix"]]
    (is (= (keyword d)
           (:disposition (ruling-against one-invariant-design
                                         {:disposition d
                                          :because "it contradicts the namespace-boundary invariant"})))
        (str d " keeps its disposition; it is the ground that was refused"))))

(deftest an-appeal-to-an-invariant-on-a-workstream-that-records-none-is-refused
  ;; The warden is told in as many words that with no record there is nothing
  ;; for a finding to contradict. A sentence that appeals to one anyway is
  ;; appealing to nothing, and the fixer is the reader who needs to know.
  (doseq [design [nil {:shape "..." :invariants []}]]
    (is (str/includes? (:because (ruling-against design
                                                 {:disposition "fix"
                                                  :because "this respects the layering invariant"}))
                       "this workstream records none")
        (str "design " (pr-str design)))))

(deftest a-refused-citation-and-a-missing-field-are-both-reported
  ;; Two independent refusals of one ruling. Reporting only the first would tell
  ;; the fixer the close lacked an authority and leave it believing the
  ;; invariant argument stood.
  (let [r (ruling-against one-invariant-design
                          {:disposition "closed"
                           :because "closed: the design invariant puts this behind a boundary"})]
    (is (= :fix (:disposition r)) "the missing authority still demotes")
    (is (str/includes? (:because r) "no `authority`"))
    (is (str/includes? (:because r) "without quoting one the record contains"))))

(deftest a-packaging-finding-cannot-be-handed-work-that-outlives-the-review
  ;; The two packaging kinds were ruled `fix` 2 times in 49 and accounted for 42
  ;; of the corpus's 46 parks — and a park standing four rounds stops the whole
  ;; run while other findings are still fixable. Their defect is erased when the
  ;; stack is collapsed, and their only remedy is rearranging layers, so every
  ;; disposition that spends a round on one spends it on nothing.
  (doseq [k [:misplaced-cut :order-dependence]
          d [:fix :recut :park]]
    (let [[out] (stages/apply-rulings
                 [{:id "aa11" :title "t" :kind k}]
                 [{:id "aa11" :disposition d :because "the cut is wrong"}]
                 {})]
      (is (= :declined (:disposition out)) (str k " ruled " d))
      (is (= d (:advisory-of out)) "what it would have been is kept")
      (is (str/includes? (:because out) "the cut is wrong")
          "the reviewer's own reason survives")))

  (testing "a settling ruling is left exactly as the warden gave it"
    (doseq [d [:declined :closed :deviation]]
      (let [[out] (stages/apply-rulings
                   [{:id "aa11" :title "t" :kind :misplaced-cut}]
                   [{:id "aa11" :disposition d :because "b"}]
                   {})]
        (is (= d (:disposition out)))
        (is (nil? (:advisory-of out)))
        (is (= "b" (:because out))))))

  (testing "a kind whose defect reaches the merged tree is untouched"
    ;; aggregate is the plain case: a cost added once per layer is a sum that
    ;; lands whole, so a fixer has something to do about it.
    (doseq [k [:aggregate :duplicated-across-layers :claim-falsified
               :broken-intermediate :orphaned-by-scope]]
      (let [[out] (stages/apply-rulings
                   [{:id "aa11" :title "t" :kind k}]
                   [{:id "aa11" :disposition :fix :because "b"}]
                   {})]
        (is (= :fix (:disposition out)) (str k " keeps its fix")))))

  (testing "and an ordinary finding with no kind is untouched"
    (let [[out] (stages/apply-rulings
                 [{:id "aa11" :title "t"}]
                 [{:id "aa11" :disposition :fix :because "b"}] {})]
      (is (= :fix (:disposition out))))))

(deftest a-design-less-run-parks-the-structural-finding-a-fixer-would-patch
  ;; With no design the warden's ground (a) cannot fire, so a finding the reviewer marked
  ;; structural — "the design does not settle this" — would reach a fixer as an ordinary
  ;; defect. A design-less run is a person's choice, so the question goes back to them.
  (let [f {:id "aa11" :title "t" :reach :structural :disposition :fix :because "b"}
        out (@#'stages/designless-ruling nil f)]
    (is (= :park (:disposition out)))
    (is (= :fix (:designless-of out)) "what the warden ruled is kept")
    (is (str/includes? (:because out) "b") "and so is its reason"))
  (testing "under a design the warden's ruling stands"
    (is (= :fix (:disposition (@#'stages/designless-ruling
                               {:seq 3} {:reach :structural :disposition :fix})))))
  (testing "only a structural fix is moved"
    (doseq [f [{:reach :local :disposition :fix}
               {:reach :unclear :disposition :fix}
               {:reach :structural :disposition :declined}
               {:reach :structural :disposition :recut :kind :misplaced-cut}
               ;; A composition finding has its own route — RECUT, NO MOVE, advisory.
               {:reach :structural :disposition :fix :kind :aggregate}]]
      (is (= f (@#'stages/designless-ruling nil f)) (pr-str f)))))

(deftest a-parked-round-aimed-no-repair-anywhere
  ;; What the give-up counter in `nido.review.loop` asks: how many repairs were
  ;; tried and failed. A park launches no fixer and orders no reshape, so the
  ;; round it was ruled in is not one of the defect's attempts — counted as one,
  ;; it stopped a run at four rounds on a defect the loop had tried exactly once.
  (is (false? (stages/repair-attempted? {:disposition :park})))
  (is (true?  (stages/repair-attempted? {:disposition :fix})))
  (is (true?  (stages/repair-attempted? {:disposition :recut}))
      "a recut is work the loop performs itself, and the next round judges it")
  (is (true?  (stages/repair-attempted? {:disposition :declined})))
  (is (true?  (stages/repair-attempted? {}))
      "an unruled finding is worked on, so nothing about it stops counting"))

(deftest a-park-about-the-cut-stops-blocking-but-keeps-standing
  ;; 42 of the corpus's 46 parks were layering findings, and a park standing
  ;; four rounds ended the whole run :unfixable while other findings were still
  ;; fixable. The boundary it asks about is collapsed before the branch lands.
  (testing "which parks the branch is really waiting on"
    (is (true?  (@#'stages/park-blocks? {:kind :aggregate})))
    (is (true?  (@#'stages/park-blocks? {:kind :orphaned-by-scope})))
    (is (true?  (@#'stages/park-blocks? {:kind :duplicated-across-layers})))
    (is (false? (@#'stages/park-blocks? {:kind :claim-falsified})))
    (is (false? (@#'stages/park-blocks? {:kind :broken-intermediate})))
    (is (false? (@#'stages/park-blocks? {:kind :misplaced-cut}))))
  (testing "an ordinary park still blocks — it names a decision, not a boundary"
    ;; A finding contradicting a design invariant, or one two fixes did not
    ;; settle, carries no kind and is exactly what a park is for.
    (is (true? (@#'stages/park-blocks? {})))
    (is (true? (@#'stages/park-blocks? {:kind nil}))))
  (testing "a string kind reads the same as a keyword one"
    ;; report.json round-trips a kind as a string, so a park rebuilt from a
    ;; carry must not silently start blocking.
    (is (true?  (@#'stages/park-blocks? {:kind "aggregate"})))
    (is (false? (@#'stages/park-blocks? {:kind "claim-falsified"}))))
  (testing "and it does not hold a target out of convergence either"
    ;; Both reads had to move together: converged-targets counts a standing park
    ;; as owed, so a park that stopped halting and kept blocking convergence
    ;; would trade an :unfixable stop for a run to max-iters.
    (let [reviews [{:target {:label "a" :patch-hash "ha"}}
                   {:target {:label "stack" :stack? true :patch-hash "hs"}}]]
      (is (= ["a" "stack"]
             (mapv :label (stages/converged-targets
                           reviews [] [{:owner-layer "a" :kind :misplaced-cut}])))
          "a cut park blocks neither its layer nor the composition")
      (is (= [] (mapv :label (stages/converged-targets
                              reviews [] [{:owner-layer "a" :kind :aggregate}])))
          "a park whose defect lands still holds both"))))

(deftest apply-rulings-defaults-an-unruled-finding-to-fix
  ;; "Nothing is dropped" has to survive a malformed answer: a finding the
  ;; warden forgot is worked on, not silently discarded.
  (let [out (stages/apply-rulings [{:id "aa11" :title "t"} {:id "bb22" :title "u"}]
                                  [{:id "aa11" :disposition :closed :authority "duplicate"}]
                                  {})]
    (is (= :closed (:disposition (first out))))
    (is (= :fix (:disposition (second out))))
    (is (str/includes? (:because (second out)) "did not rule"))
    (is (= ["aa11" "bb22"] (map :handle out))
        "a finding the warden did not file keeps its own id as its handle")))

(deftest a-finding-the-warden-calls-a-restatement-is-filed-under-the-original
  ;; The whole point: a reviewer's new words must not produce a new identity.
  (let [round2 (stages/apply-rulings
                [{:id "new1" :title "Put the removal below the enablement"}]
                [{:id "new1" :same-as "old1" :disposition :park}]
                {"old1" "old1"})]
    (is (= ["old1"] (map :handle round2)))))

(deftest a-chain-of-restatements-collapses-onto-the-first-raising
  ;; Not onto its immediate predecessor: a defect restated in every round of a
  ;; long run has to stay one handle, or a stall check never sees a repeat.
  (let [round3 (stages/apply-rulings
                [{:id "new2" :title "Move the cleanup below the dropdown"}]
                [{:id "new2" :same-as "new1" :disposition :park}]
                {"old1" "old1" "new1" "old1"})]
    (is (= ["old1"] (map :handle round3)))))

(deftest a-same-as-naming-an-id-this-run-never-issued-is-refused
  (let [out (stages/apply-rulings [{:id "new3" :title "t"}]
                                  [{:id "new3" :same-as "hallucinated" :disposition :fix}]
                                  {"old1" "old1"})]
    (is (= ["new3"] (map :handle out))
        "an invented link welds two defects into one; its own id is the safe answer")))

(defn- promotion
  [overrides]
  (merge {:title "endpoint-only strips the query string but not the credentials"
          :file "/w/src/speech/transport.clj"
          :line 288
          :priority 1
          :owner_layer "speech-transport"
          :body "The redactor's sibling call reaches a telemere ERROR event."
          :because "The round-1 fixer named this in its account and did not touch it."}
         overrides))

(defn- promoted
  "The findings `promoted-findings` makes on a branch with no layers, where there
   is nothing to place a promotion against and the warden's layer stands."
  [handles findings promotions]
  (:findings (stages/promoted-findings "/w" [] handles findings promotions)))

(deftest a-sibling-a-fixer-named-becomes-work-rather-than-prose
  ;; The waste this closes: a sibling a fixer has already located and diagnosed
  ;; used to convert only when a fresh reviewer independently rediscovered it —
  ;; two of five did, each a round later, and three were still standing at the
  ;; end of the run.
  (let [[f :as out] (promoted {} [] [(promotion {})])]
    (is (= 1 (count out)))
    (is (= :fix (:disposition f))
        "a promotion arrives ruled, so the fix stage hands it out this round")
    (is (= "speech-transport" (:owner-layer f))
        "the layer is what the warden adds and the fixer could not")
    (is (= "warden" (:from-layer f))
        "and no layer's reviewer reported it, which is what from-layer says")
    (is (= 288 (:line-start f)) "the fixer is told where to go")
    (is (= (pass/finding-id f) (:id f) (:handle f))
        "identified by what it points at, exactly as a reviewer's finding is")))

(deftest a-promotion-carries-the-class-the-warden-gave-it
  ;; review-50856689: three promotions out of reviewer set-asides were one
  ;; class coming back, each `because` said so in prose, and every one went in
  ;; with class-of null and sweep false — so the class was never swept and the
  ;; came-back escalation never counted it.
  (testing "sibling_of resolves through the handles, as a ruling's does"
    (let [[f] (promoted {"cb2066e7" "cb2066e7"} []
                        [(promotion {:sibling_of "cb2066e7" :sweep true})])]
      (is (= "cb2066e7" (:class-of f)))
      (is (true? (:sweep f)) "the warden may order the class swept")))
  (testing "a link to an id this run never issued is no link"
    (is (nil? (:class-of (first (promoted {} [] [(promotion {:sibling_of "nope"})]))))))
  (testing "never beside a same_as, which already files it under the class"
    (is (nil? (:class-of (first (promoted {"old1" "old1" "cb2066e7" "cb2066e7"} []
                                          [(promotion {:same_as "old1"
                                                       :sibling_of "cb2066e7"})]))))))
  (testing "an omitted sweep is no sweep"
    (is (false? (:sweep (first (promoted {} [] [(promotion {})])))))))

(deftest a-promotion-the-loop-cannot-place-is-not-a-finding
  (testing "no title and no file name no place anything read"
    (is (= [] (promoted {} [] [(promotion {:title "  "})])))
    (is (= [] (promoted {} [] [(promotion {:file nil})]))))
  (testing "a defect a reviewer already reported is that reviewer's finding"
    ;; Promoting it too would put one defect in front of two fixers under two
    ;; ids, and the warden's job on it is to rule rather than to raise.
    (let [reported (assoc (select-keys (promotion {}) [:title :file])
                          :line-start 288)
          id (pass/finding-id reported)]
      (is (= [] (promoted {} [(assoc reported :id id)]
                          [(promotion {})])))))
  (testing "and the same sibling promoted twice in one answer is one finding"
    (is (= 1 (count (promoted {} [] [(promotion {}) (promotion {})]))))))

(deftest a-sibling-promoted-again-is-the-same-defect-and-not-a-fresh-one
  ;; The give-up counter and the stall check key on the handle. A promotion that
  ;; landed a new id every round would make a defect the loop cannot move look
  ;; like a new one each time, and neither check would ever fire.
  (let [r1    (first (promoted {} [] [(promotion {})]))
        later (first (promoted {(:id r1) (:handle r1)} []
                               [(promotion {})]))]
    (is (= (:id r1) (:id later)))
    (is (= (:handle r1) (:handle later))))
  (testing "and a promotion the warden says restates an earlier finding chains onto it"
    (let [out (first (promoted {"old1" "old1"} []
                               [(promotion {:same_as "old1"})]))]
      (is (= "old1" (:handle out))))))

;; ── Placing what no reviewer raised ────────────────────────────────────────

(def ^:private overlapping-toc
  "Three layers, the upper two touching one file between them."
  [{:label "contract"  :files ["src/speech/contract.clj"]}
   {:label "transport" :files ["src/speech/transport.clj" "src/speech/shared.clj"]}
   {:label "recording" :files ["src/speech/recording.clj" "src/speech/shared.clj"]}])

(deftest a-finding-no-reviewer-raised-is-placed-by-its-file
  (testing "a layer the stack still has wins, whatever file the finding is in"
    (is (= "contract" (stages/placed-on "/w" overlapping-toc "contract"
                                        "/w/src/speech/recording.clj"))
        "whoever named the layer read more than a path"))
  (testing "no layer named, or one the stack no longer has, falls to the file"
    (is (= "transport" (stages/placed-on "/w" overlapping-toc nil
                                         "/w/src/speech/transport.clj")))
    (is (= "transport" (stages/placed-on "/w" overlapping-toc "resume-on-drop"
                                         "/w/src/speech/transport.clj"))
        "a label a fold or a rename removed matches no target, so it held nothing open"))
  (testing "a file several layers touch goes to the highest of them"
    (is (= "recording" (stages/placed-on "/w" overlapping-toc nil
                                         "/w/src/speech/shared.clj"))
        "nothing above that layer edits the file, so a repair made there is rebased
         over no later edit to it — one made lower down collides with every one"))
  (testing "a file no layer touches, or no file at all, places nowhere"
    (is (nil? (stages/placed-on "/w" overlapping-toc nil "/w/vendor/lib.clj")))
    (is (nil? (stages/placed-on "/w" overlapping-toc "gone" nil))))
  (testing "a relative path is read against the worktree, as the file lists are"
    (is (= "transport" (stages/placed-on "/w" overlapping-toc nil
                                         "./src/speech/transport.clj")))))

(def ^:private registry-toc
  "review-c4e53bfc's stack, with a top layer that does not own the file."
  [{:label "swiss-german-speaks-de-de" :files ["src/brian/speech/voices.clj"]}
   {:label "names-from-the-registry"   :files ["src/brian/ui/modals.clj"]}
   {:label "top"                       :files ["README.md"]}])

(deftest a-promotion-with-no-layer-lands-on-the-layer-holding-its-file
  ;; review-c4e53bfc: a promotion about names-from-the-registry's own
  ;; ui/modals.clj arrived with owner_layer null. The layer was written
  ;; converged while holding it, and the repair reached the right fixer only
  ;; because the top layer happened to own the file.
  (let [{[f] :findings standing :standing}
        (stages/promoted-findings
         "/w" registry-toc {} []
         [(promotion {:owner_layer nil :file "/w/src/brian/ui/modals.clj"})])]
    (is (= "names-from-the-registry" (:owner-layer f))
        "the layer whose files hold the sibling is the one its convergence must wait on")
    (is (empty? standing))
    (is (str/includes? (:because f) "placed on names-from-the-registry by its file")
        "and the ruling says the layer was derived rather than given"))

  (testing "a layer the warden named that the stack has still wins"
    (let [{[f] :findings} (stages/promoted-findings
                           "/w" registry-toc {} []
                           [(promotion {:owner_layer "top"
                                        :file "/w/src/brian/ui/modals.clj"})])]
      (is (= "top" (:owner-layer f)))
      (is (= (:because (promotion {})) (:because f))
          "a ruling the loop did not touch keeps the warden's words alone"))))

(deftest a-promotion-no-layer-can-take-is-standing-rather-than-work
  ;; The warden is told a sibling it cannot place goes in `standing`. Taken as a
  ;; finding owed of no layer, it held no layer open and went to whichever
  ;; fixer the fallback happened to choose.
  (let [{:keys [findings standing]}
        (stages/promoted-findings
         "/w" registry-toc {} []
         [(promotion {:owner_layer nil :file "/w/vendor/transport.clj"})])]
    (is (empty? findings) "no layer's fixer is there to be handed it")
    (is (= 1 (count standing)))
    (is (str/includes? (:what (first standing)) "/w/vendor/transport.clj:288")
        "the item says where, which is all a person has to go on")
    (is (str/includes? (:why-no-finding (first standing))
                       "no layer of this stack touches its file"))))

(deftest a-promotion-with-no-file-is-standing-rather-than-dropped
  ;; A set-aside the reviewer placed nowhere can reach the warden's `promote`
  ;; with no file. No fixer has a place to start from, and dropped it would
  ;; reach no reader at all.
  (let [{:keys [findings standing]}
        (stages/promoted-findings
         "/w" registry-toc {} []
         [(promotion {:owner_layer "top" :file nil :line nil})])]
    (is (empty? findings))
    (is (= 1 (count standing)))
    (is (str/includes? (:what (first standing)) (:title (promotion {}))))
    (is (= "it carries no file for a fixer to start from"
           (:why-no-finding (first standing))))))

(deftest a-promotion-with-no-layer-holds-the-layer-its-file-is-in-open
  ;; The same run, through the warden stage and into the cache that outlives it:
  ;; names-from-the-registry was read, raised nothing itself, and was written
  ;; converged over an open :fix promotion about its own file.
  (let [written (atom nil)
        answer  (json/generate-string
                 {:decision "continue" :reason "one sibling" :findings []
                  :promote [(promotion {:owner_layer nil
                                        :file "/w/src/brian/ui/modals.clj"})]})]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                         :result-text (str "```json\n" answer "\n```")}))
                  stages/discover-design-record (fn [_] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  cache/read-cache (fn [& _] {})
                  cache/write! (fn [_ _ c] (reset! written c) true)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 3 :history [] :findings []
        :toc registry-toc
        :reviews [{:target {:label "names-from-the-registry" :patch-hash "h-7f8e"}}]
        :skipped [{:label "swiss-german-speaks-de-de" :patch-hash "h-c3ed"}]}))
    (is (= :partial (:status (get @written "h-7f8e")))
        "a layer holding an open promotion about its own file owes something")))

(deftest the-warden-stage-lists-a-promotion-it-could-not-place
  (let [answer (json/generate-string
                {:decision "stop" :reason "nothing left" :findings []
                 :standing [{:what "bb format is red" :why_no_finding "not a fixer's work"}]
                 :promote [(promotion {:owner_layer nil :file "/w/vendor/transport.clj"})]})]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                         :result-text (str "```json\n" answer "\n```")}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2 :findings []
                  :toc registry-toc})]
        (is (= ["bb format is red" (str (:title (promotion {})) " (/w/vendor/transport.clj:288)"
                                        " — promoted by the warden out of a fixer's account or a reviewer's set-aside")]
               (mapv :what (:standing (:warden ctx))))
            "beside what the warden listed, in the slot that reaches the ledger")
        (is (empty? (:findings ctx)))
        (is (= :stop (:control ctx))
            "a promotion that is not work does not outrank the warden's stop")))))

(deftest promoting-outranks-a-stop-in-the-same-answer
  ;; Two fields answering one question — is there work — and the promotion is
  ;; the specific one: it names the work, on a layer, for a fixer.
  (let [answer (json/generate-string
                {:decision "stop" :reason "nothing left" :findings []
                 :promote [(promotion {})]})]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                         :result-text (str "```json\n" answer "\n```")}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings []})]
        (is (= :continue (:control ctx)))
        (is (= :stop (:decision (:warden ctx)))
            "what the warden said is still recorded as what it said")
        (is (= ["speech-transport"] (map :owner-layer (:findings ctx)))
            "and the promotion is a finding of this round, on its layer")
        (is (= 1 (count (:promoted ctx)))
            "kept apart too, because a ruling row cannot say what was raised")))))

(deftest a-round-that-promotes-nothing-decides-for-itself
  (let [answer "```json\n{\"decision\":\"stop\",\"reason\":\"clean\",\"findings\":[]}\n```"]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                         :result-text answer}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings []})]
        (is (= :stop (:control ctx)))
        (is (empty? (:promoted ctx)))))))

(deftest the-warden-is-offered-the-promote-field-only-where-an-account-exists
  ;; Its premise is that a fixer read the code and named what its repair did not
  ;; reach. With no account in front of it there is no such reader, and the
  ;; field would be an invitation to invent findings.
  (let [args {:findings [{:id "aa11" :title "t"}] :history [] :toc []}]
    (is (not (str/includes? (prompts/warden-prompt args) "\"promote\"")))
    (is (str/includes?
         (prompts/warden-prompt
          (assoc args :fix-outcomes
                 [{:outcome :landed :layer "speech-contract" :round 1 :commit "0c181d7"
                   :findings [{:title "the redactor strips only the query string"}]
                   :account "The surviving instance is at speech/transport.clj:288."}]))
         "\"promote\""))
    (is (not (str/includes?
              (prompts/warden-prompt
               (assoc args :fix-outcomes
                      [{:outcome :declined :layer "speech-contract" :round 1
                        :findings [{:id "h1" :title "t"}]
                        :account "speech/transport.clj:288 already strips it"}]))
              "\"promote\""))
        "an argument for changing nothing is not an account of a repair, and
         what it names is the warden's to rule on rather than to promote")))

(deftest a-skipped-layer-something-owes-work-to-is-reopened
  ;; The other half, and the one that made a correct placement worthless: only a
  ;; target a reviewer READ ever rewrites its cache entry, so a defect attributed
  ;; to a converged layer was owed by a patch nothing would look at again. One
  ;; run carried an unrepaired credential leak through three rounds this way and
  ;; ended `clean` with nothing open.
  (let [skipped [{:label "speech-transport" :patch-hash "h-transport"}
                 {:label "quiet" :patch-hash "h-quiet"}
                 {:label "stack" :stack? true :patch-hash "h-stack"}]]
    (is (= ["h-transport" "h-stack"]
           (stages/reopened-patches
            skipped [{:disposition :fix :owner-layer "speech-transport"}] []))
        "the owning layer, and the composition, which converges only on nothing
         being owed anywhere")
    (is (= [] (stages/reopened-patches
               skipped [{:disposition :closed :owner-layer "speech-transport"}] []))
        "a settled finding owes nobody anything")
    (is (= ["h-transport" "h-stack"]
           (stages/reopened-patches
            skipped [] [{:owner-layer "speech-transport"}]))
        "a standing park holds a skipped layer exactly as an open finding does")
    (is (= [] (stages/reopened-patches
               skipped [] [{:owner-layer "speech-transport" :kind :misplaced-cut}]))
        "and a park about the cut holds neither, as it holds neither in
         converged-targets")))

(deftest a-promotion-revokes-the-convergence-of-the-layer-nobody-read
  ;; The two halves as the loop wires them. The promoted finding is owed of a
  ;; layer this round skipped, so the entry that would have skipped it again is
  ;; downgraded — while the layer the round did read and settled still converges.
  (let [written (atom nil)
        cached  {"h-transport" {:status :converged :label "speech-transport"
                                :round 2 :at "2026-09-01T00:00:00Z"
                                :answered [{:id "old" :disposition :declined}]}
                 "h-contract"  {:status :partial :label "speech-contract"}}]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  cache/read-cache (fn [& _] cached)
                  cache/write! (fn [_ _ c] (reset! written c) true)]
      (stages/record-review!
       "/w" {:iter 2 :history []
             :reviews  [{:target {:label "speech-contract" :patch-hash "h-contract"}}]
             :skipped  [{:label "speech-transport" :patch-hash "h-transport"}]
             :findings [{:id "p1" :from-layer "warden" :disposition :fix
                         :owner-layer "speech-transport"}]}))
    (is (= :partial (:status (get @written "h-transport")))
        "the placement now moves the layer, which is the whole of what it could
         not do before")
    (is (= [{:id "old" :disposition :declined}]
           (:answered (get @written "h-transport")))
        "and what an earlier run settled about this unmoved patch survives it")
    (is (= :read-once (:status (get @written "h-contract")))
        "a reopen names the layers something is owed of, not every skipped one —
         this one is short of a second reading, not of an answer")))

(deftest reopening-a-layer-keeps-what-was-settled-about-its-patch
  ;; The patch has not moved, so the answers recorded against it are still about
  ;; this content. A reopen that rewrote the entry would make the next round
  ;; re-argue everything an earlier one decided.
  (let [c {"h" {:status :converged :label "l" :round 2 :at "2026-09-01T00:00:00Z"
                :answered [{:id "aa11" :disposition :declined :because "shipping it"}]}}
        c' (cache/reopen c "h" "2026-09-08T00:00:00Z")]
    (is (false? (cache/converged? c' "h")))
    (is (= [{:id "aa11" :disposition :declined :because "shipping it"}]
           (cache/answered c' "h")))
    (is (= "2026-09-08T00:00:00Z" (:at (get c' "h")))
        "stamped when the convergence was revoked, not when it was granted"))
  (testing "a patch this store has never seen gains no status"
    (is (= {} (cache/reopen {} "h" "2026-09-08T00:00:00Z")))))

(deftest seen-findings-lists-each-earlier-finding-once-at-the-round-it-arrived
  (is (= [{:round 1 :id "aa11" :title "t"}
          {:round 2 :id "bb22" :title "u"}]
         (stages/seen-findings
          [{:iter 1 :findings [{:id "aa11" :title "t"}]}
           {:iter 2 :findings [{:id "aa11" :title "t"} {:id "bb22" :title "u"}]}]))))

(deftest seen-findings-counts-landed-repairs-and-carries-the-last-ruling
  ;; A warden read a PARTIAL hand-off as a failed repair and a finding a fixer
  ;; closed as absent-at-head as a live member of its class. The count is the fix
  ;; rows' `:repaired`, by handle, and the ruling is the newest answer to the row.
  (let [rows (stages/seen-findings
              [{:iter 1
                :findings [{:id "aa11" :handle "aa11" :title "t" :disposition :fix}
                           {:id "cc33" :handle "cc33" :title "v" :disposition :fix}]
                :fixes [{:layer "a" :handed ["aa11" "cc33"] :repaired ["aa11"]
                         :partial [{:id "cc33"}]}]}
               {:iter 2
                :findings [{:id "bb22" :handle "aa11" :same-as "aa11" :title "t again"
                            :disposition :fix}
                           {:id "dd44" :handle "dd44" :title "w" :disposition :fix}]
                :fixes [{:layer "a" :handed ["aa11" "dd44"] :repaired ["aa11"]
                         :absent [{:id "dd44"}]}]}])
        by   (into {} (map (juxt :id identity)) rows)]
    (is (= 2 (:repaired (get by "aa11"))))
    (is (= 2 (:repaired (get by "bb22"))) "a restatement shares its handle's repairs")
    (is (nil? (:repaired (get by "cc33"))) "a partial hand-off is no landed repair")
    (is (= {:disposition :closed :authority "absent-at-head"} (:last (get by "dd44")))
        "the fixer's answer after the warden's fix ruling is the newer one")
    (is (= {:disposition :fix} (:last (get by "aa11"))))
    (is (not-any? :handle rows))))

(deftest fix-plan-groups-by-owner-and-orders-bottom-to-top
  (let [stack [{:bookmark "s--a" :slug "a"} {:bookmark "s--b" :slug "b"}]
        fs    [{:id "1" :disposition :fix :owner-layer "b"}
               {:id "2" :disposition :fix :owner-layer "a"}
               {:id "3" :disposition :closed :owner-layer "a"}]
        plan  (stages/fix-plan stack fs)]
    (is (= ["a" "b"] (map :label plan)) "bottom-up, so an upper fixer works against settled code")
    (is (= ["2"] (map :id (:findings (first plan)))) "a closed finding is not handed to a fixer")))

(deftest fix-plan-sends-an-unplaceable-owner-to-the-top-layer
  (let [stack [{:bookmark "s--a" :slug "a"} {:bookmark "s--b" :slug "b"}]
        plan  (stages/fix-plan stack [{:id "1" :disposition :fix :owner-layer "nope"}])]
    (is (= ["b"] (map :label plan)))))

(deftest settled-by-layer-reaches-the-fixer-of-the-layer-the-decision-is-about
  ;; The deviation that got trampled was reported by the whole-stack pass and
  ;; attributed by the warden to one layer. Keyed on who REPORTED it, as the
  ;; warden's own block is, it would reach that layer's fixer never.
  (let [stack [{:bookmark "s--a" :slug "a"} {:bookmark "s--b" :slug "b"}]
        by    (stages/settled-by-layer
               stack
               [[{:id "0f2" :title "changelog contradicts the branch"
                  :disposition :deviation :of "the claim" :from-layer "stack"
                  :owner-layer "a" :file "recording.clj"}]])]
    (is (= ["0f2"] (map :id (get by "a"))))
    (is (nil? (get by "b")))))

(deftest settled-by-layer-carries-the-round-the-fixer-is-standing-in
  ;; The warden rules and the fixers run inside one round, so the decision a
  ;; fixer is about to walk into is usually one taken minutes earlier. Read off
  ;; :history alone it would not exist yet — the fix stage appends the round
  ;; only once the fixes have landed.
  (let [stack [{:bookmark "s--a" :slug "a"}]
        by    (stages/settled-by-layer
               stack
               [[{:id "old" :disposition :declined :owner-layer "a"}]
                [{:id "new" :disposition :deviation :owner-layer "a"}]])]
    (is (= #{"old" "new"} (set (map :id (get by "a")))))))

(deftest settled-by-layer-holds-only-decisions-not-work
  ;; A finding at :fix is what the fixer was handed. Rendering it as settled too
  ;; would tell it to leave alone the very thing it was sent to repair.
  (let [stack [{:bookmark "s--a" :slug "a"}]
        by    (stages/settled-by-layer
               stack
               [[{:id "work" :disposition :fix :owner-layer "a"}
                 {:id "park" :disposition :park :owner-layer "a"}
                 {:id "kept" :disposition :declined :owner-layer "a"}]])]
    (is (= ["kept"] (map :id (get by "a"))))))

(deftest settled-by-layer-attributes-like-the-plan-it-is-read-beside
  ;; `fix-plan` sends an owner naming no layer of this stack to the top one.
  ;; A second rule here would put the decision on a layer whose fixer never runs
  ;; while the code it is about is handed to one that is never told.
  (let [stack [{:bookmark "s--a" :slug "a"} {:bookmark "s--b" :slug "b"}]
        by    (stages/settled-by-layer
               stack [[{:id "x" :disposition :closed :authority "design"
                        :owner-layer "gone"}]])]
    (is (= ["x"] (map :id (get by "b"))))))

(deftest settled-by-layer-keys-an-unlayered-branch-under-nil
  ;; Where `fix-plan`'s single flat entry looks for it — a branch with no layers
  ;; has one place a defect can live, and the fixer of it is told about all of
  ;; them.
  (let [by (stages/settled-by-layer
            [] [[{:id "x" :disposition :declined :because "shipping it"}]])]
    (is (= ["x"] (map :id (get by nil))))))

(deftest settled-by-layer-takes-the-latest-ruling-on-a-finding
  ;; A round that reverses an earlier decision has decided. A fixer told to
  ;; honour the ruling that was reversed would be honouring nothing.
  (let [by (stages/settled-by-layer
            [{:bookmark "s--a" :slug "a"}]
            [[{:id "x" :handle "x" :disposition :declined :owner-layer "a"}]
             [{:id "x" :handle "x" :disposition :fix :owner-layer "a"}]])]
    (is (nil? (get by "a"))
        "reopened in a later round, so it is work again and not a decision")))

(deftest layer-fixer-sessions-differ-per-layer-and-are-stable
  ;; One session per layer, never one across layers: a resumed fixer would carry
  ;; one layer's context into another.
  (is (= (stages/layer-fixer-session "impl-1" "a") (stages/layer-fixer-session "impl-1" "a")))
  (is (not= (stages/layer-fixer-session "impl-1" "a") (stages/layer-fixer-session "impl-1" "b"))))

(deftest review-stage-surfaces-base-rev-and-manifest
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base (fn [& _] "BASEREV")
                pass/review! (fn [_] {:status nil :findings [{:title "x"}]
                                       :overall-correctness "incorrect"
                                       :base-rev "BASE" :manifest "src/a.clj\nsrc/b.clj"})]
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
      (is (= "BASE" (:base-rev ctx)))
      (is (= "src/a.clj\nsrc/b.clj" (:manifest ctx))))))

(deftest fix-stage-records-implementer-session-first-round
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts] (reset! seen opts)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (fn [& _] {:out "cid-1" :err "" :exit 0})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :impl-session-id "impl-1"} :iter 1
        :findings [{:id "aa11" :title "x" :disposition :fix}]})
      (is (= (stages/layer-fixer-session "impl-1" nil) (:session-id @seen))
          "records under this layer's own fixer session")
      (is (false? (:resume? @seen)) "first round (empty history) records, does not resume"))))

(defn- round-two-launch
  "The launch the round-2 fixer on a layer gets, when the round-1 fixer on the
   same layer came back as `first` — round 2 standing on exactly the carry round
   1 left, passed through `between`, which is what the stages in between may do
   to it. Round 2 is handed a DIFFERENT finding, because the session belongs to
   the layer and not to what it was first opened for."
  [first & {:keys [dirty? conflicts between] :or {dirty? true conflicts [] between identity}}]
  (let [cfg  {:cwd "/w" :run-id "r1" :base "main" :impl-session-id "impl-1"}
        r1   (with-redefs [agent/launch! (launches/as-answer (fn [_] first))
                           stages/working-copy-dirty? (fn [_] dirty?)
                           jj/jj! (jj-scripted conflicts)]
               ((:run stages/fix-stage)
                {:config cfg :iter 1
                 :findings [{:id "aa11" :title "x" :disposition :fix}]}))
        seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts] (reset! seen opts)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  jj/jj! (jj-scripted [])]
      ((:run stages/fix-stage)
       {:config cfg :iter 2 :history (:history r1) :carry (between (:carry r1))
        :findings [{:id "bb22" :title "y" :disposition :fix}]}))
    @seen))

(deftest a-layer-a-fixer-ran-on-resumes-whatever-came-of-the-repair
  ;; claude refuses `--session-id` for an id it already holds, so a layer whose
  ;; session exists and is re-issued one dies at the door: `Session ID … is
  ;; already in use`, a 74-byte err.log and a 0-byte transcript. Reading which
  ;; layers had worked off the landed fixes and the argued refusals missed the
  ;; rollback — four launches in one run and two in another died that way — and
  ;; the budget kill on a clean tree, and every launch after the first miss died
  ;; the same way.
  (let [done   {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}
        argued {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "no minimal edit here is right"}]
    (is (= (stages/layer-fixer-session "impl-1" nil)
           (:session-id (round-two-launch done)))
        "the layer's own session, the same id across rounds")
    (is (true? (:resume? (round-two-launch done))) "after a landed repair")
    (is (true? (:resume? (round-two-launch done :conflicts [["xuspsuww"] []])))
        "after a repair the stack rolled back — the fixer opened its session as
         surely as one whose repair survived")
    (is (true? (:resume? (round-two-launch argued :dirty? false)))
        "after an argued refusal, whose session holds the argument")
    (is (true? (:resume? (round-two-launch {:num-turns nil :tool-calls [{:op :read}] :timed-out? true} :dirty? false)))
        "after a fixer the budget killed with nothing written: it resumes, lap
         and all, because the other launch on that id does not start")
    (is (true? (:resume? (round-two-launch argued :dirty? false
                                           :between #(dissoc % :fixer-declines :rolled-back))))
        "and still once the warden has settled what that fixer was handed and
         pruned the channel that carried it — a session does not close because
         its finding did")))

(deftest a-layer-no-fixer-has-run-on-records-a-new-session
  ;; Resuming an id claude has never recorded is refused too, from the other
  ;; side: `--resume` wants a transcript to continue.
  (is (false? (:resume? (round-two-launch {:exit-code 1 :num-turns nil} :dirty? false)))
      "a launch refused at the door opened nothing, so the next one records"))

(defn- lower-never-starts
  "A launch stub whose fixer on the `lower` layer is refused at the door and
   whose fixer anywhere else lands its repair."
  [{:keys [err-file]}]
  (if (str/includes? (str err-file) "fix-lower-")
    {:exit-code 1 :num-turns nil :result-error? false :result-text nil}
    {:exit-code 0 :num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))

(deftest a-dispatch-whose-fixer-never-started-is-no-attempt-at-its-findings
  ;; The give-up counter asks how many repairs were tried and failed, and it
  ;; read the ruling alone: two runs ended `unfixable` on findings three launches
  ;; were aimed at and one fixer ever read, while the same run's report counted
  ;; the dispatches that had a fixer and published a different number.
  (with-redefs [agent/launch! (launches/as-answer lower-never-starts)
                stages/working-copy-dirty? (fn [_] true)
                stages/session-stack (fn [_ _] two-layer-stack)
                jj/jj! (jj-scripted [])]
    (let [ctx   ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}
                             {:id "cc33" :title "z" :disposition :park :owner-layer "upper"}]})
          by-id (into {} (map (juxt :id identity)) (:findings ctx))]
      (is (false? (stages/repair-attempted? (by-id "aa11")))
          "ruled fix and handed to a fixer that never started: nothing was tried")
      (is (true? (stages/repair-attempted? (by-id "bb22"))))
      (is (not (contains? (by-id "cc33") :fixer-ran?))
          "a finding no launch was handed is left to its ruling")
      (is (= (:findings ctx) (:findings (last (:history ctx))))
          "the round's history entry — which is what the counter reads in the
           rounds after this one — holds the same answer")))
  (testing "a round the fix stage has not reached is judged on its ruling"
    ;; The counter is asked after the warden and before any fixer runs, so the
    ;; current round's findings are unstamped; a ruling to fix is the round
    ;; still aiming a repair.
    (is (true? (stages/repair-attempted? {:disposition :fix})))
    (is (false? (stages/repair-attempted? {:disposition :park :fixer-ran? true}))
        "and a park is not an attempt whatever ran")))

(deftest a-layer-whose-fixer-fails-to-start-twice-running-ends-the-run
  ;; A launch that never started is not an attempt, so the give-up counter never
  ;; reaches its findings. Without a bound of its own the layer is dispatched to
  ;; in every round the rest of the stack lands a repair in, and nothing ends
  ;; the run over it.
  (let [run  (fn [prior]
               (with-redefs [agent/launch! (launches/as-answer lower-never-starts)
                             stages/working-copy-dirty? (fn [_] true)
                             stages/session-stack (fn [_ _] two-layer-stack)
                             jj/jj! (jj-scripted [])]
                 ((:run stages/fix-stage)
                  {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 3
                   :carry {:fixer-launches {"lower" prior}}
                   :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                              {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})))
        ran  {:round 1 :handed ["aa11"] :ran? true}
        dead {:round 2 :handed ["aa11"] :ran? false :exit-code 1}]
    (testing "the second in a row"
      (let [ctx (run [ran dead])]
        (is (= :stop (:control ctx)))
        (is (= :fix-launch-failed (:status ctx))
            "a status about the machinery, not about the defect it never reached")
        (is (= ["upper"] (mapv :layer (:fixes ctx)))
            "the repair that landed on the other layer stays")
        (is (= [{:layer "lower" :round 3 :handed ["aa11"] :exit-code 1}]
               (stages/unstarted-fixers (get-in ctx [:carry :fixer-launches])))
            "and the layer it stopped over is named")))
    (testing "the first"
      (is (nil? (:control (run [ran])))
          "one failure is how anyone finds out whether it is the machinery; the
           round goes on on the repair that landed"))
    (testing "not in a row"
      (is (nil? (:control (run [dead ran])))
          "a fixer ran between the two, so the machinery recovered once"))))

(deftest only-a-layer-whose-latest-launch-never-started-is-standing
  ;; A layer a later fixer ran on has been attempted since; its old failure
  ;; says nothing about what is open now.
  (is (= [{:layer "core" :round 2 :handed ["aa11"] :exit-code 1}]
         (stages/unstarted-fixers
          {"core"   [{:round 1 :handed ["aa11"] :ran? true}
                     {:round 2 :handed ["aa11"] :ran? false :exit-code 1}]
           "wiring" [{:round 1 :handed ["bb22"] :ran? false :exit-code 1}
                     {:round 2 :handed ["bb22"] :ran? true}]})))
  (is (= [] (stages/unstarted-fixers nil)) "a run that launched nothing has nothing standing"))

(deftest the-warden-is-told-which-fixers-never-started
  ;; A finding handed to a process that never took a turn recurs looking exactly
  ;; like one a fixer failed to move. The wardens of one run worked it out round
  ;; after round from the absence of commits, in prose nothing read.
  (let [captured (atom nil)
        ruling "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"fix\",\"because\":\"untried\"}]}\n```"]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text ruling}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [launches {"core" [{:round 2 :handed ["aa11"] :ran? false :exit-code 1}]}
            ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 3
                  :carry {:fixer-launches launches}
                  :findings [{:id "aa11" :title "x"}]})]
        (is (str/includes? @captured "core, round 2 (exit 1): aa11")
            "off the launch record, which is the only thing that holds it")
        (is (= launches (get-in ctx [:carry :fixer-launches]))
            "and the warden leaves the record as it found it: ruling on a finding
             does not close the session its fixer opened")))))

(deftest warden-stage-launches-report-only
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts] (reset! seen opts)
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\"}\n```"}))]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1 :findings [{:title "x"}]})
      (is (= :none (:tools @seen)) "warden launches with tools disabled (report-only)"))))

(deftest review-stage-passes-iter-to-codex
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [opts] (reset! seen opts)
                                  {:status :clean :findings []})]
      ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 3})
      (is (= 3 (:iter @seen)) "review! is told which round it is (for the log name)"))))

(deftest review-stage-aims-the-review-at-the-merge-base-not-the-tip-of-base
  ;; review! is aimed by its caller now; the caller must still resolve the fork
  ;; point, or main's parallel work reappears as spurious deletions.
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [_cwd base] (str "FORK-OF-" base))
                  pass/review!    (fn [opts] (reset! seen opts)
                                     {:status nil :findings []})]
      ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})
      (is (= "FORK-OF-main" (:from @seen)))
      (is (= "@" (:to @seen))))))

(deftest review-stage-hands-the-reviewer-the-standing-verdicts-item
  ;; The whole chain, because every link of it is a one-liner and the feature is
  ;; dead if any one is missing: the ledger's last verdict, through the target,
  ;; into the opts the reviewer is launched with.
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base  (fn [& _] "FORK")
                  cache/read-cache  (fn [& _] {})
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (fn [_ _ kind]
                                    (case kind
                                      :design         {:seq 3}
                                      :design-verdict {:verdict :strained :design-seq 3
                                                       :round 4 :reason "pressure"
                                                       :unraised [{:where "turn.clj:40"
                                                                   :what "close-turn! still tests (empty? open)"}]}
                                      nil))
                  pass/review! (fn [opts] (reset! seen opts)
                                  {:status :clean :findings []})]
      ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})
      (is (= "- turn.clj:40 — close-turn! still tests (empty? open)"
             (get-in @seen [:standing :needs]))))))

;; ---- fan-out: every layer plus the whole stack ---------------------------

(deftest in-parallel-preserves-order
  ;; Order is the contract, and it is not the order they FINISH in: the sleeps
  ;; descend, so with the cap gone every thunk is in flight at once and 5 lands
  ;; first.
  (is (= [1 2 3 4 5] (stages/in-parallel (map (fn [n] #(do (Thread/sleep (- 20 (* 3 n))) n))
                                              [1 2 3 4 5])))))

(deftest in-parallel-propagates-the-original-ex-data
  ;; A bare future deref wraps in ExecutionException, which would hide the
  ;; :review-failed reason the engine branches on.
  (is (= :review-failed
         (try (stages/in-parallel [#(throw (ex-info "boom" {:reason :review-failed}))
                                   (fn [] :ok)])
              nil
              (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))

(deftest review-targets-cover-each-layer-and-the-whole-stack
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base    (fn [& _] "FORK")
                pass/changed-files  (fn [& _] [])
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [_ from rev] {:claims (str "claim of " from ".." rev)})]
    (let [ts (stages/review-targets "/w" "main")]
      (is (= ["a" "b" "stack"] (map :label ts)))
      (is (= [["FORK" "cA"] ["cA" "cB"] ["FORK" "@"]] (map (juxt :from :to) ts)))
      (is (= "claim of FORK..cA" (:claims (:brief (first ts))))
          "each layer carries the brief of its own range, not of its tip alone")
      (is (= [true true] (map :brief? (butlast ts))))
      (is (nil? (:brief (last ts))) "the whole-stack pass is deliberately unbounded")
      (is (= [1 2] (map :index (butlast ts)))
          "a layer is numbered by its place in the stack, bottom→top")
      (is (nil? (:index (last ts)))
          "the composition pass is not a layer and carries no number"))))

(deftest review-targets-skip-the-stack-pass-below-two-layers
  ;; A composition defect needs two layers to compose. With one layer the stack
  ;; pass is the same diff twice.
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [{:bookmark "s" :slug nil :tip "cA"}])
                layers/brief         (fn [& _] nil)]
    (is (= ["stack"] (map :label (stages/review-targets "/w" "main")))))
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [])]
    (is (= ["stack"] (map :label (stages/review-targets "/w" "main"))))))

(deftest review-stage-stamps-each-finding-with-the-layer-that-reported-it
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [& _] nil)
                pass/review!        (fn [{:keys [label]}]
                                       {:status nil
                                        :findings [{:title (str "f-" label) :file "x.clj"
                                                    :line-start 1}]})]
    (let [ctx ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})]
      (is (= #{"a" "b" "stack"} (set (map :from-layer (:findings ctx))))))))

(deftest review-stage-drops-a-finding-two-targets-report-identically
  (with-redefs [layers/patch-hash (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [& _] nil)
                pass/review!        (fn [_] {:status nil
                                              :findings [{:title "same" :file "x.clj"
                                                          :line-start 7}]})]
    (let [ctx ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})]
      (is (= 1 (count (:findings ctx))))
      (is (= "a" (:from-layer (first (:findings ctx))))
          "the layer reviewer's copy wins over the whole-stack copy"))))

(deftest a-rounds-verdict-is-the-worst-answer-its-reviewers-gave
  ;; Observed: a report row read overall-correctness "correct" beside a P1 its
  ;; own findings array held, because the round published the composition pass's
  ;; answer under the round's name while the layer pass on the same round said
  ;; "incorrect". The two fields on one row then contradicted each other with
  ;; nothing to say which was lying.
  (with-redefs [layers/patch-hash    (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                pass/changed-files  (fn [& _] [])
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [& _] nil)
                pass/review!        (fn [{:keys [label]}]
                                       (if (= "stack" label)
                                         {:status nil :findings []
                                          :overall-correctness "correct"}
                                         {:status nil
                                          :findings [{:title (str "f-" label)
                                                      :file "x.clj" :line-start 1}]
                                          :overall-correctness "incorrect"}))]
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})]
      (is (= "incorrect" (:overall-correctness ctx))
          "a composition pass happy with the cut cannot clear a round whose layers
           reported defects — the row would deny its own findings"))))

(deftest a-terminal-clean-round-still-publishes-a-reviewer-that-would-not-clear
  ;; The clean branch assigns the verdict separately, and it is the round whose
  ;; verdict is most worth keeping: a reviewer withholding clearance on a layer
  ;; it found nothing in is the only trace of a doubt the loop is about to end on.
  (let [answers (fn [by-label]
                  (with-redefs [layers/patch-hash    (fn [_ _ to] (str "h-" to))
                                pass/merge-base     (fn [& _] "FORK")
                                pass/changed-files  (fn [& _] [])
                                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                                layers/brief         (fn [& _] nil)
                                pass/review!        (fn [{:keys [label]}]
                                                       {:status nil :findings []
                                                        :overall-correctness (by-label label)})]
                    ;; The SECOND quiet round over the same content, since that
                    ;; is where a round with no findings becomes terminal — see
                    ;; a-layered-stack-earns-clean-the-same-way.
                    (let [round #((:run stages/review-stage)
                                  {:config {:cwd "/w" :base "main" :run-id "r"}
                                   :iter %1 :carry %2})]
                      (round 2 (:carry (round 1 nil))))))]
    (let [ctx (answers {"a" "correct" "b" "incorrect" "stack" "correct"})]
      (is (= :clean (:status ctx)) "no findings, so the round is still terminal")
      (is (= "incorrect" (:overall-correctness ctx))
          "the withheld clearance survives the round it would otherwise be lost in"))
    (is (= "correct" (:overall-correctness (answers (constantly "correct"))))
        "and a round every reviewer cleared reads correct, as it always did")))

(deftest round-correctness-takes-the-first-dissent-verbatim
  (is (= "incorrect" (stages/round-correctness [{:overall-correctness "correct"}
                                                {:overall-correctness "incorrect"}
                                                {:overall-correctness "unsure"}]))
      "target order breaks the tie, so a round two reviewers dissented in reports the
       same answer every time it is read")
  (is (= "unsure" (stages/round-correctness [{:overall-correctness "unsure"}
                                             {:overall-correctness "incorrect"}]))
      "an answer outside the vocabulary is a reviewer that said something; flattening
       it to incorrect would hide that it was never asked for")
  (is (= "correct" (stages/round-correctness [{:overall-correctness "correct"}
                                              {:overall-correctness "correct"}])))
  (is (nil? (stages/round-correctness [{:status :nothing-to-review :findings []}]))
      "a target that read nothing reached no verdict, and a round of them has none
       to publish rather than a clearance nobody gave"))

(deftest the-table-of-contents-names-every-layer-including-the-quiet-ones
  ;; Built from the round's results, the map shrank as the run proceeded: one
  ;; four-layer stack rendered as two layers by round three, because the other
  ;; two had converged and no reviewer ran on them. A reader is then told a
  ;; layer does not exist exactly when it has gone quiet, and a quiet layer is
  ;; still in the stack and still owns its files.
  (with-redefs [layers/patch-hash    (fn [_ _ to] (str "h-" to))
                pass/merge-base     (fn [& _] "FORK")
                pass/changed-files  (fn [_ _ to] [(str to ".clj")])
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                stages/layer-briefs (fn [_ _] [])
                cache/read-cache     (fn [& _] {"h-cA" {:status :converged :round 1}})
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [& _] nil)
                pass/review!        (fn [{:keys [label]}]
                                       {:status nil
                                        :findings [{:title (str "f-" label) :file "x.clj"
                                                    :line-start 1}]})]
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r"} :iter 2})]
      (is (= ["a"] (mapv :label (:skipped ctx)))
          "the precondition: layer a converged, so this round has no result for it")
      (is (= ["a" "b"] (mapv :label (:toc ctx)))
          "the map is of the stack, not of the round that happened to read it")
      (is (= ["cA.clj"] (:files (first (:toc ctx))))
          "and a quiet layer's files are exactly what the map is consulted for"))))

(deftest a-fixer-is-told-which-files-the-layer-above-it-owns
  ;; The round that produced the rollback: the fix prompt carried no stack map,
  ;; so a fixer edited a file its own layer and the layer above both touch, the
  ;; rebase of the layer above conflicted, and the whole repair was restored
  ;; away. The run had already built the map that names the overlap.
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 0 :result-error? false :result-text ""}))
                  stages/session-stack (fn [& _] [{:bookmark "s--bench" :slug "bench" :tip "cA"}
                                                  {:bookmark "s--doc" :slug "doc" :tip "cB"}])
                  jj/jj! (fn [& _] {:out "" :err "" :exit 0})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 3
        :toc [{:label "bench" :files ["bench.clj" "doc.md"]}
              {:label "doc" :files ["doc.md"]}]
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "bench"}]})
      (is (str/includes? @captured "THE LAYERS ABOVE YOURS"))
      (is (str/includes? @captured "2. doc — doc.md")
          "the file the rollback turned on reaches the fixer as another layer's"))))

(deftest a-flat-branch-earns-clean-by-being-quiet-twice
  ;; One whole-diff pass over an unlayered branch is a sample, not a verdict:
  ;; the round that missed a change's only P1 found one of three pre-existing
  ;; defects and reported clean.
  (with-redefs [layers/patch-hash    (fn [& _] "h")
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [])
                pass/review!        (fn [_] {:status :clean :findings []})]
    (let [first-pass  ((:run stages/review-stage)
                       {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})
          second-pass ((:run stages/review-stage)
                       {:config {:cwd "/w" :base "main" :run-id "r"} :iter 2
                        :carry (:carry first-pass)})]
      (is (nil? (:status first-pass)))
      (is (= :next-round (:control first-pass)) "one quiet round is not a verdict")
      (is (= :clean (:status second-pass)))
      (is (= :stop (:control second-pass))))))

(deftest a-layered-stack-earns-clean-the-same-way
  ;; Layers do not cross-check each other: a layer's code is read by its own
  ;; reviewer and by nobody else, since the composition pass is asked about the
  ;; cut and told not to report what the layer reviews hold. A stack that stops
  ;; on one quiet round therefore closes on a single reading of every layer —
  ;; the sample a second reading exists to refuse.
  (with-redefs [layers/patch-hash    (fn [_ _ to] (str "h-" to))
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [& _] nil)
                pass/changed-files  (fn [& _] [])
                pass/review!        (fn [_] {:status :clean :findings []})]
    (let [first-pass  ((:run stages/review-stage)
                       {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})
          second-pass ((:run stages/review-stage)
                       {:config {:cwd "/w" :base "main" :run-id "r"} :iter 2
                        :carry (:carry first-pass)})]
      (is (nil? (:status first-pass)))
      (is (= :next-round (:control first-pass))
          "a layer read once has been sampled, not verified — and the round that
           sampled it has no findings to rule on, so the warden is not launched
           to say so")
      (is (= #{"a" "b" "stack"} (set (:read-once first-pass)))
          "every layer of the stack, because every one of them was read once")
      (is (= :clean (:status second-pass)))
      (is (= :stop (:control second-pass))))))

(deftest a-second-reading-is-paired-per-layer-not-per-round
  ;; review-c4e53bfc: quiet at one patch, then a round that raised two findings
  ;; and landed a 16-file repair, then one quiet reading of the repaired code —
  ;; which published `clean` because a quiet round had once happened. And the
  ;; other end of the same rule: pairing whole ROUNDS by content discarded a
  ;; layer's second reading whenever any other layer moved in between, so a run
  ;; that ended converged recorded convergence for none of the four layers it
  ;; had just read.
  (let [content (atom {"core" "c1" "wiring" "w1"})]
    (with-redefs [layers/patch-hash    (fn [_ _ to] (get @content to))
                  pass/merge-base     (fn [& _] "FORK")
                  stages/session-stack (fn [& _] [{:bookmark "s--core" :slug "core" :tip "core"}
                                                  {:bookmark "s--wiring" :slug "wiring" :tip "wiring"}])
                  layers/brief         (fn [& _] nil)
                  pass/changed-files  (fn [& _] [])
                  pass/review!        (fn [_] {:status nil :findings []})]
      (let [round #((:run stages/review-stage)
                    {:config {:cwd "/w" :base "main" :run-id "r"} :iter %1 :carry %2})
            one   (round 1 nil)
            ;; A repair lands on wiring: its patch moves and the composition's
            ;; with it, while core is untouched.
            _     (swap! content assoc "wiring" "w2")
            two   (round 2 (:carry one))]
        (is (every? (:quiet-reads (:carry one)) ["c1" "w1"])
            "the carry holds each patch a reading found nothing owed of, so a
             pair survives another layer moving")
        (is (= ["wiring"] (remove #{"stack"} (:read-once two)))
            "core paired with its own first reading although the branch moved
             under it; wiring is back to one reading of new content")
        (is (= :next-round (:control two)))
        (is (= :clean (:status (round 3 (:carry two))))
            "and the round that pairs wiring's second reading ends the run")))))

(deftest a-run-whose-only-round-is-quiet-does-not-publish-converged
  ;; The misfire end to end, over the real pipeline: of seventeen runs that
  ;; ended converged in one week, seven were a single round with no finding and
  ;; no repair — one reading of the branch, published as the loop's strongest
  ;; word. The run now takes the second reading first, and the warden is never
  ;; launched for a round that has nothing to rule on.
  (let [rounds  (atom 0)
        wardens (atom 0)]
    (with-redefs [layers/conflicted    (fn [& _] [])
                  layers/patch-hash    (fn [& _] "h")
                  layers/resolve-rev   (fn [& _] "AT")
                  pass/merge-base     (fn [& _] "FORK")
                  stages/session-stack (fn [& _] [])
                  stages/project+ws-from-cwd (fn [_] nil)
                  stages/discover-design-record (fn [_] nil)
                  conformance/reading (fn [& _] {:findings []})
                  agent/launch!        (launches/as-answer (fn [_] (swap! wardens inc)
                                         {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                          :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"nothing\"}\n```"}))
                  pass/review!        (fn [_] (swap! rounds inc)
                                        {:status nil :findings []})]
      (let [out (rloop/run-loop {:run-id "r" :cwd "/w" :base "main" :max-iters 5
                                 :pipeline stages/diff-pipeline
                                 :finding-key stages/default-finding-key})]
        (is (= :clean (:status out))
            "and the status says what was earned: two readings, each of which
             reported nothing")
        (is (= 2 @rounds) "the branch was read twice, at the same content")
        (is (zero? @wardens)
            "no warden was launched — a round with no finding has nothing for
             it to rule on, and its only effect there was the stop that
             published the single sample")))))

(deftest a-reading-that-owed-something-ends-the-pair-standing-at-that-patch
  ;; FU-118, in the vocabulary of patches: a repair the stack later refused
  ;; returns a layer to content an earlier round read quiet. Without the drop,
  ;; that round's reading pairs with one taken after a defect had been found in
  ;; between — two readings of one patch with a third, between them, that says
  ;; the patch owes something.
  (let [core {:label "core" :patch-hash "h"}]
    (is (= #{"h"} (-> {}
                      (stages/with-quiet-reads [[core :converged]] #{"h"})
                      (get-in [:carry :quiet-reads])))
        "a reading that owed nothing is what the next one pairs with")
    (is (= #{} (-> {:carry {:quiet-reads #{"h"}}}
                   (stages/with-quiet-reads [[core :partial]] #{})
                   (get-in [:carry :quiet-reads])))
        "and a reading that owed something takes it back")
    (is (= #{"h"} (-> {}
                      (stages/with-quiet-reads [[core :partial]] #{"h"})
                      (get-in [:carry :quiet-reads])))
        "a reading held open only by a park is still a quiet reading: the park
         is carried from before it, and says nothing about what it saw")))

(deftest a-target-whose-content-could-not-be-hashed-pairs-with-nothing
  ;; Unknown content is no evidence that two readings were of one thing, and it
  ;; cannot become evidence: there is no key to record a reading under. So it is
  ;; recorded nowhere and the next run reviews it again — and it holds nothing
  ;; open either, because a pair that can never be earned would be a round the
  ;; run could never finish.
  (is (= [] (stages/reviewed-statuses [{:target {:label "stack" :patch-hash nil}}] [] []))
      "no hash, no entry — an entry keyed on unknown content is a claim about
       every patch and about none")
  (with-redefs [layers/patch-hash    (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                stages/session-stack (fn [& _] [])
                pass/review!        (fn [_] {:status nil :findings []})]
    (let [ctx ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})]
      (is (= :stop (:control ctx)))
      (is (= :clean (:status ctx))
          "a branch jj could not diff still terminates, at the cost of the
           second reading rather than of the run"))))

(deftest a-first-reading-is-recorded-and-grants-no-skip
  ;; review-c4e53bfc's cache stamps a single quiet reading `:converged`: the
  ;; review stage withheld its own write on a first quiet round and handed the
  ;; round to the warden, which wrote it unguarded. The sample is now recorded
  ;; under its own status instead — which is what lets a LATER run pair with it
  ;; rather than pay for a second fan-out of its own.
  (let [written (atom [])]
    (with-redefs [layers/patch-hash          (fn [& _] "h")
                  pass/merge-base           (fn [& _] "FORK")
                  stages/session-stack       (fn [& _] [])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  stages/discover-design-record (fn [_] nil)
                  stages/read-stance         (fn [_] nil)
                  cache/read-cache           (fn [& _] {})
                  cache/write!               (fn [_ _ c] (swap! written conj c) true)
                  conformance/reading       (fn [& _] {:findings []})
                  pass/review!              (fn [_] {:status nil :findings []})]
      (let [ctx   {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1}
            quiet ((:run stages/review-stage) ctx)]
        (is (seq @written) "the round is recorded — its answers are worth keeping")
        (is (= #{:read-once} (into #{} (map :status) (mapcat vals @written)))
            "a first reading is a sample, and nothing written of it grants a skip")
        (is (false? (cache/converged? (last @written) "h")))

        (testing "and the second reading of the same content does converge"
          (reset! written [])
          ((:run stages/review-stage) (assoc ctx :iter 2 :carry (:carry quiet)))
          (is (= :converged (:status (get (last @written) "h")))))

        (testing "as does a first reading in a run that finds the sample waiting"
          (reset! written [])
          (with-redefs [cache/read-cache (fn [& _] {"h" {:status :read-once :label "stack"}})]
            ((:run stages/review-stage) ctx))
          (is (= :converged (:status (get (last @written) "h")))
              "the two readings need not be in one run — which is what keeps
               the rule affordable on a layer nobody is touching"))))))

(deftest a-round-that-records-a-first-reading-still-reopens-what-is-owed
  ;; Holding a sample back from a skip and revoking one already granted are
  ;; opposite directions, and a promotion out of a quiet round is exactly the
  ;; finding most likely to point at a layer the round skipped.
  (let [written (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  cache/read-cache (fn [& _] {"h-transport" {:status :converged
                                                             :label "speech-transport"}})
                  cache/write! (fn [_ _ c] (reset! written c) true)]
      (stages/record-review!
       "/w" {:iter 2 :history []
             :reviews  [{:target {:label "speech-contract" :patch-hash "h-contract"}}]
             :skipped  [{:label "speech-transport" :patch-hash "h-transport"}]
             :findings [{:id "p1" :from-layer "warden" :disposition :fix
                         :owner-layer "speech-transport"}]}))
    (is (= :read-once (:status (get @written "h-contract")))
        "the layer read once owes nothing and is still not converged")
    (is (= :partial (:status (get @written "h-transport")))
        "the skipped layer the promotion names is reopened all the same")))

(deftest a-warden-stop-over-a-layer-read-once-ends-the-round-not-the-run
  ;; The misfire whole: the review stage ruled round 1 a first reading and asked
  ;; to continue, the warden — never told, because it rules on findings and this
  ;; is a fact about content — answered stop, and the engine published the
  ;; single sample as converged. Seven of seventeen converged runs in one week
  ;; were one round with no finding and no repair.
  (let [written (atom [])]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/discover-design-record (fn [_] nil)
                  stages/read-stance (fn [_] nil)
                  cache/read-cache (fn [& _] {})
                  cache/write! (fn [_ _ c] (swap! written conj c) true)
                  agent/launch! (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                         :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"all settled\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"closed\",\"because\":\"out of scope\"}]}\n```"}))]
      (let [ctx {:config {:cwd "/w" :run-id "r"} :iter 2
                 :history [{:iter 1 :findings [{:id "aa11" :handle "aa11" :disposition :closed}]}]
                 :reviews [{:target {:label "core" :patch-hash "h-core"}}]
                 :findings [{:id "aa11" :title "x" :from-layer "core"}]}
            out ((:run stages/warden-stage) ctx)]
        (is (= :next-round (:control out))
            "the run goes back for the reading, and the warden's rulings stand")
        (is (nil? (:status out)) "the round ended; the run did not")
        (is (= ["core"] (:read-once out)) "and the report can say what for")
        (is (= :read-once (:status (get (last @written) "h-core")))
            "a settled finding leaves the layer owing nothing, which is one
             reading of this content and not the pair")))))

(deftest a-reading-that-raises-something-new-is-not-quiet-whoever-owns-it
  ;; ws-20261012-be947d: a layer read twice at one patch raised a new P2 on its
  ;; second reading, owned by another layer — so both readings paired as quiet by
  ;; owner, the layer converged, and it was skipped for the rest of the run.
  (let [written (atom [])
        warden  (fn [ctx]
                  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                stages/discover-design-record (fn [_] nil)
                                stages/read-stance (fn [_] nil)
                                cache/read-cache (fn [& _] {})
                                cache/write! (fn [_ _ c] (swap! written conj c) true)
                                agent/launch! (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                                       :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"settled\",\"findings\":[{\"id\":\"bb22\",\"disposition\":\"closed\",\"owner_layer\":\"reconcile\",\"because\":\"out of scope\"}]}\n```"}))]
                    ((:run stages/warden-stage) ctx)))
        base    {:config {:cwd "/w" :run-id "r"} :iter 2
                 :reviews [{:target {:label "summaries" :patch-hash "h-s"}}]
                 :findings [{:id "bb22" :title "new" :from-layer "summaries"}]
                 :carry {:quiet-reads #{"h-s"}}}]
    (let [out (warden base)]
      (is (= :partial (:status (get (last @written) "h-s")))
          "a quiet reading on record does not pair with one that raised a new handle")
      (is (= ["summaries"] (:read-once out))
          "and the run goes back for the layer rather than ending on that reading")
      (is (not (contains? (get-in out [:carry :quiet-reads]) "h-s"))
          "the pair restarts: the earlier quiet reading is dropped"))
    (testing "a re-report of a defect the run already holds stays quiet"
      (reset! written [])
      (warden (assoc base :history [{:iter 1 :findings [{:id "bb22" :handle "bb22"}]}]))
      (is (= :converged (:status (get (last @written) "h-s")))))))

(deftest a-converged-patch-that-raises-something-new-is-counted
  ;; ws-20261017-db8927: a patch banked converged after two quiet readings held
  ;; three real defects, and nothing in the run counted the convergence it
  ;; falsified.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                stages/discover-design-record (fn [_] nil)
                stages/read-stance (fn [_] nil)
                cache/read-cache (fn [& _] {})
                cache/write! (fn [& _] true)
                agent/launch! (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":[{\"id\":\"cc33\",\"disposition\":\"fix\",\"owner_layer\":\"markers\"}]}\n```"}))]
    (let [out ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r"} :iter 4
                :reviews [{:target {:label "markers" :patch-hash "h-m"}}
                          {:target {:label "links" :patch-hash "h-l"}}]
                :skipped [{:label "core" :patch-hash "h-c"}
                          {:label "held" :patch-hash "h-p" :park-held true}]
                :findings [{:id "cc33" :title "residue" :from-layer "markers"}]
                :carry {:converged-reads #{"h-m"}}})]
      (is (= ["markers"] (:converged-then-found out)))
      (is (= #{"h-m" "h-c"} (get-in out [:carry :converged-reads]))
          "a skip on a convergence is held, a skip on a park is not"))))

(deftest a-held-round-enters-the-history-with-its-rulings
  ;; review-f6db14a5: the warden parked a finding and stopped, the hold made the
  ;; stop a :next-round, and no fix stage ran to enter the round. The next round
  ;; replaced :findings, and the park went with it — the run ended :clean.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                stages/discover-design-record (fn [_] nil)
                stages/read-stance (fn [_] nil)
                cache/read-cache (fn [& _] {})
                cache/write! (fn [& _] true)
                agent/launch! (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"a person decides\",\"standing\":[{\"what\":\"the deadline question\"}],\"findings\":[{\"id\":\"aa11\",\"disposition\":\"park\",\"because\":\"which deadline\"}]}\n```"}))]
    (let [out ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r"} :iter 3
                :reviews [{:target {:label "core" :patch-hash "h-core"}}]
                :findings [{:id "aa11" :title "x" :from-layer "core"}]})
          entry (last (:history out))]
      (is (= :next-round (:control out)))
      (is (= 3 (:iter entry)) "the held round is in the history")
      (is (= [:park] (mapv :disposition (:findings entry)))
          "with the ruling the run's remainder is folded from")
      (is (= [{:what "the deadline question"}] (get-in entry [:warden :standing]))
          "and the warden whose standing list the report reads when the run ends on the re-reading"))))

;; ---- convergence ---------------------------------------------------------

(deftest to-review-skips-only-a-target-whose-exact-patch-converged
  (let [cached {"h-a" {:status :converged}}
        ts     [{:label "a" :patch-hash "h-a"} {:label "b" :patch-hash "h-b"}]
        {:keys [review skipped]} (stages/to-review cached ts)]
    (is (= ["b"] (map :label review)))
    (is (= ["a"] (map :label skipped)))))

(deftest to-review-always-reviews-a-target-with-no-hash
  ;; jj could not produce the diff. Unknown content is reviewed content.
  (let [{:keys [review]} (stages/to-review {"h" {:status :converged}}
                                           [{:label "a" :patch-hash nil}])]
    (is (= ["a"] (map :label review)))))

(deftest converged-targets-turn-on-ownership-not-on-who-reported
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "b" :patch-hash "h-b"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]
        ;; reported by b, owned by a
        findings [{:disposition :fix :from-layer "b" :owner-layer "a"}]]
    (is (= ["b"] (map :label (stages/converged-targets reviews findings [])))
        "a owns the fix so it is not converged; b needs no change so it is")))

(deftest converged-targets-include-the-stack-only-when-nothing-needs-fixing
  (let [reviews [{:target {:label "stack" :patch-hash "h-s" :stack? true}}]]
    (is (= ["stack"] (map :label (stages/converged-targets reviews [] []))))
    (is (= [] (stages/converged-targets
               reviews [{:disposition :fix :owner-layer "a"}] [])))))

(deftest converged-targets-hold-a-target-whose-finding-was-not-closed
  ;; The disposition that is neither :fix nor :closed is what this turns on.
  ;; Nobody was handed the finding, so nothing about the target will change —
  ;; and recording it converged writes the patch into an append-only store, so a
  ;; later run at the same content skips the target and the finding is gone.
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "b" :patch-hash "h-b"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]]
    (is (= ["b"] (map :label (stages/converged-targets
                              reviews [{:disposition :park :owner-layer "a"}] [])))
        "a parked finding leaves its owner open, and the stack with it")
    (is (= ["a" "b" "stack"]
           (map :label (stages/converged-targets
                        reviews [{:disposition :deviation :owner-layer "a"}] [])))
        "a deviation is a decision, so it settles its target")
    (is (= ["b"] (map :label (stages/converged-targets
                              reviews [{:disposition :declined :owner-layer "a"}
                                       {:disposition :park :owner-layer "a"}] [])))
        "and a decline settles, so only the park is still holding a")
    (is (= ["a" "b" "stack"]
           (map :label (stages/converged-targets
                        reviews [{:disposition :closed :owner-layer "a"}] [])))
        "a close is a decision by a named authority, so its target converges")
    (is (= ["a" "b" "stack"]
           (map :label (stages/converged-targets
                        reviews [{:disposition :declined :owner-layer "a"}] [])))
        "so is a decline: the finding is true and we said we are leaving it")))

(deftest a-duplicate-holds-its-layer-while-the-finding-it-repeats-is-owed
  ;; review-cec1e058, round 1: 7975e026 (P1, completed-turns) closed as the
  ;; duplicate of 457d7bc2, ruled `recut` on conversation-recording. The
  ;; reshape refused the recut and parked it on no layer, so completed-turns
  ;; converged over a P1 nobody had settled and five later runs skipped it.
  (let [reviews [{:target {:label "completed-turns" :patch-hash "h-ct"}}
                 {:target {:label "conversation-recording" :patch-hash "h-cr"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]
        copy    {:id "7975e026" :disposition :closed :authority "duplicate"
                 :duplicate-of "457d7bc2" :owner-layer "completed-turns"}
        target  (fn [d] {:id "457d7bc2" :disposition d :owner-layer "conversation-recording"})]
    (is (= [] (map :label (stages/converged-targets reviews [copy (target :recut)] [])))
        "the copy is owed while its original is, so the layer that saw it stays open")
    (is (= ["completed-turns" "conversation-recording" "stack"]
           (map :label (stages/converged-targets
                        reviews [copy (assoc (target :closed) :authority "false-positive")] [])))
        "and settles when it does: a copy of a false positive is no defect either")
    (is (= ["conversation-recording"]
           (map :label (stages/converged-targets
                        reviews [(assoc copy :duplicate-of "gone0000")
                                 (target :declined)] [])))
        "a copy of a finding this round does not hold cannot be shown settled")))

(deftest a-chain-of-duplicates-is-owed-by-the-finding-at-its-end
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "b" :patch-hash "h-b"}}
                 {:target {:label "c" :patch-hash "h-c"}}]
        dup     (fn [id of layer] {:id id :disposition :closed :authority "duplicate"
                                   :duplicate-of of :owner-layer layer})]
    (is (= ["c"] (map :label (stages/converged-targets
                              reviews [(dup "a1" "b1" "a") (dup "b1" "c1" "b")
                                       {:id "c1" :disposition :park :owner-layer "a"}] [])))
        "every layer that reported a copy waits on the original, however far down")
    (is (= ["c"] (map :label (stages/converged-targets
                              reviews [(dup "a1" "b1" "a") (dup "b1" "a1" "b")] [])))
        "two copies of each other name no original, and neither is settled by it")
    (is (= ["b" "c"] (map :label (stages/converged-targets
                                  reviews [(dup "a1" "a1" "a")] [])))
        "nor is a copy of itself")))

(deftest a-duplicate-the-warden-names-reaches-convergence-through-the-merge
  ;; The pieces as the warden stage wires them. The pointer has to survive
  ;; `apply-rulings` onto the finding, or `owed-by` never sees one and every
  ;; duplicate settles unconditionally again.
  (let [text    (str "```json\n"
                     (json/generate-string
                      {:decision "continue"
                       :findings [{:id "7975e026" :owner_layer "completed-turns"
                                   :disposition "closed" :authority "duplicate"
                                   :duplicate_of "457d7bc2" :because "same defect"}
                                  {:id "457d7bc2" :owner_layer "conversation-recording"
                                   :disposition "recut" :because "a misplaced seam"}]})
                     "\n```")
        ruled   (stages/apply-rulings [{:id "7975e026" :title "t1"} {:id "457d7bc2" :title "t2"}]
                                      (:rulings (stages/parse-warden-decision text))
                                      {})
        reviews [{:target {:label "completed-turns" :patch-hash "h-ct"}}]]
    (is (= "457d7bc2" (:duplicate-of (first ruled))))
    (is (= [["completed-turns" :partial]]
           (map (fn [[t s]] [(:label t) s]) (stages/reviewed-statuses reviews ruled [])))
        "the layer is left to be read again, not written converged into the cache")))

(deftest a-skipped-layer-holding-a-copy-of-an-owed-finding-is-reopened
  ;; The other end of the same derivation. The copy carries its owner layer, so
  ;; once it counts as owed the cache entry that would skip that layer again is
  ;; revoked with no further wiring.
  (let [skipped [{:label "completed-turns" :patch-hash "h-ct"}]
        copy    {:id "7975e026" :disposition :closed :authority "duplicate"
                 :duplicate-of "457d7bc2" :owner-layer "completed-turns"}]
    (is (= ["h-ct"] (stages/reopened-patches
                     skipped [copy {:id "457d7bc2" :disposition :recut}] [])))
    (is (= [] (stages/reopened-patches
               skipped [copy {:id "457d7bc2" :disposition :deviation :of "x"}] []))
        "and left alone once the original is settled")))

(deftest converged-targets-hold-the-stack-for-a-finding-that-names-no-layer
  ;; The warden may rule on a finding without giving it an owner. It then names
  ;; no layer, so it blocks none of them — the whole-stack target is the only
  ;; thing holding it, which is why that target turns on `nothing is open`
  ;; rather than on ownership.
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]]
    (is (= ["a"] (map :label (stages/converged-targets
                              reviews [{:disposition :park :owner-layer nil}] []))))))

(deftest converged-targets-hold-a-target-a-carried-park-names
  ;; A park is raised once and never again, so from the next round on it is in
  ;; the carry and nowhere else. A round that reads only its own findings
  ;; therefore converges the parked layer as soon as a fresh reviewer happens
  ;; not to mention the seam — and the cache only grows, so a later run at that
  ;; same patch skips the layer and the question a human was asked is gone.
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "b" :patch-hash "h-b"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]]
    (is (= ["b"] (map :label (stages/converged-targets
                              reviews [] [{:since 3 :owner-layer "a"}])))
        "a standing park holds its layer out of the cache with no finding to name it")
    (is (= ["a" "b"] (map :label (stages/converged-targets
                                  reviews [] [{:since 3 :owner-layer nil}])))
        "a park that names no layer still holds the stack, which is what carries it")
    (is (= ["a" "b" "stack"] (map :label (stages/converged-targets reviews [] [])))
        "and a run holding no park converges everything it reviewed clean")))

(deftest reviewed-statuses-record-a-target-that-owes-something-as-well
  ;; The two halves of the store. A converged patch is skipped, so nothing ever
  ;; reads what was answered against it; a patch still owing something is
  ;; reviewed again, which makes it the only entry the read path can reach — and
  ;; it was the one nothing was written about.
  (let [reviews [{:target {:label "a" :patch-hash "h-a"}}
                 {:target {:label "b" :patch-hash "h-b"}}
                 {:target {:label "stack" :patch-hash "h-s" :stack? true}}]
        out     (stages/reviewed-statuses
                 reviews [{:disposition :fix :owner-layer "a"}] [])]
    (is (= [["a" :partial] ["b" :converged] ["stack" :partial]]
           (map (fn [[t s]] [(:label t) s]) out))
        "every reviewed target is recorded; only the one owing nothing may be skipped")))

(deftest reviewed-statuses-drop-a-target-whose-patch-is-unknown
  ;; An entry keyed on nil is a claim about every patch and about none.
  (is (= [] (stages/reviewed-statuses [{:target {:label "a" :patch-hash nil}}] [] []))))

(deftest answered-for-carries-only-what-that-target-reported-and-lost
  (is (= ["aa11"]
         (map :id (stages/answered-for
                   "a" [[{:id "aa11" :from-layer "a" :disposition :closed :authority "design"}
                         {:id "bb22" :from-layer "a" :disposition :fix}
                         {:id "cc33" :from-layer "b" :disposition :closed}]])))))

(deftest answered-for-carries-every-decision-not-only-a-close
  ;; A decline re-argued every round is not a decision: the reviewer has no
  ;; memory, so the reason given the first time never reaches the round that
  ;; needs it. A park is NOT carried — nothing was decided about it.
  (let [out (stages/answered-for
             "a" [[{:id "aa11" :from-layer "a" :disposition :declined
                    :because "true, and this branch is leaving it"}
                   {:id "bb22" :from-layer "a" :disposition :deviation :of "the claim"}
                   {:id "cc33" :from-layer "a" :disposition :park}
                   {:id "dd44" :from-layer "a" :disposition :fix}]])]
    (is (= ["aa11" "bb22"] (map :id out)))
    (is (= [:declined :deviation] (map :disposition out))
        "the disposition rides along so the next warden knows what kind of answer it is")))

(deftest answered-for-folds-every-round-not-only-the-one-that-converged
  ;; The converging round is the one least likely to hold anything: a run ends
  ;; by finding nothing, so reading it alone records an empty answer against
  ;; every target the run spent its earlier rounds adjudicating.
  (let [out (stages/answered-for
             "a" [[{:handle "aa11" :id "aa11" :from-layer "a" :disposition :closed
                    :authority "design"}]
                  []])]
    (is (= ["aa11"] (map :id out))
        "a run that converges on an empty round still records what it settled")))

(deftest answered-for-keeps-the-latest-ruling-on-a-finding
  ;; The same identity ruled twice is one answer, and the later round is the one
  ;; that read the earlier one's fix — so a reversal in either direction stands.
  (let [reopened (stages/answered-for
                  "a" [[{:handle "aa11" :id "aa11" :from-layer "a" :disposition :closed}]
                       [{:handle "aa11" :id "aa11" :from-layer "a" :disposition :fix}]])
        settled  (stages/answered-for
                  "a" [[{:handle "bb22" :id "bb22" :from-layer "a" :disposition :fix}]
                       [{:handle "bb22" :id "bb22" :from-layer "a" :disposition :declined}]])]
    (is (= [] reopened) "a finding a later round re-opened is not an answer any more")
    (is (= ["bb22"] (map :id settled))
        "and one a later round decided is, however it was ruled before")))

(deftest answered-by-layer-reads-an-earlier-runs-answers-under-the-patch-hash
  ;; A previous run's answers were about the content it read, so they hang off
  ;; the patch: a layer that has since moved has no answer from it.
  (let [ctx {:cache   {"h-a" {:answered [{:id "aa11" :title "t" :authority "design"}]}
                       "h-b" {:answered []}}
             :reviews [{:target {:label "a" :patch-hash "h-a"}}
                       {:target {:label "b" :patch-hash "h-b"}}
                       {:target {:label "c" :patch-hash "h-moved"}}]}]
    (is (= [{:label "a" :answered [{:id "aa11" :title "t" :authority "design"}]}]
           (stages/answered-by-layer ctx))
        "a layer with nothing answered is dropped, not carried as an empty row")))

(deftest this-runs-answers-survive-the-fix-that-moved-the-layers-patch
  ;; The case the hash cannot key. Round 1 declines a finding on `a` and lands a
  ;; repair on it; round 2 therefore reads different content, so nothing in the
  ;; cache is about the patch under review — one run wrote the same declined
  ;; deviation under three successive hashes and read it back none of the times,
  ;; and the reviewer re-raised it every round at full cost.
  (let [ctx {:cache   {"h-a-round-1" {:answered [{:id "aa11" :disposition :declined}]}}
             :history [{:iter 1
                        :findings [{:id "aa11" :from-layer "a" :disposition :declined
                                    :because "true, and this branch is leaving it"}
                                   {:id "bb22" :from-layer "a" :disposition :fix}]}]
             :reviews [{:target {:label "a" :patch-hash "h-a-round-2"}}]}]
    (is (= [{:label "a"
             :answered [{:id "aa11" :disposition :declined
                         :because "true, and this branch is leaving it"}]}]
           (stages/answered-by-layer ctx))
        "the label is the identity a repair cannot move; the patch hash is not")))

(deftest the-two-sources-of-an-answer-are-joined-on-the-finding-not-appended
  ;; Finding ids are a hash of file, line and title, so the same defect at the
  ;; same site carries one id whichever run raised it. Showing a warden the same
  ;; finding twice — once as an earlier run's decline and once as this run's —
  ;; is a prompt block that argues with itself.
  (let [ctx {:cache   {"h-a" {:answered [{:id "aa11" :disposition :declined
                                          :because "the run before said no"}
                                         {:id "cc33" :disposition :closed}]}}
             :history [{:iter 1 :findings [{:id "aa11" :from-layer "a"
                                            :disposition :closed
                                            :authority "design"}
                                           {:id "bb22" :from-layer "a"
                                            :disposition :declined}]}]
             :reviews [{:target {:label "a" :patch-hash "h-a"}}]}
        answered (:answered (first (stages/answered-by-layer ctx)))]
    (is (= ["aa11" "cc33" "bb22"] (mapv :id answered))
        "one row per finding, the stored ones first so the list reads oldest-first")
    (is (= {:id "aa11" :disposition :closed :authority "design"} (first answered))
        "and where both ruled on it, this run's is the later decision")))

(deftest what-is-written-to-the-cache-is-what-the-next-round-can-read
  ;; The two ends of the answered channel, composed the way a run composes them:
  ;; a round writes, and the next round reads back what it did not skip. While
  ;; only converged targets were written, `in the cache` and `under review` were
  ;; disjoint by construction — every entry was a patch to-review skips, and this
  ;; lookup asked about precisely the complement, so it could never return
  ;; anything and the ALREADY SETTLED block never reached a warden.
  (let [reviews  [{:target {:label "a" :patch-hash "h-a"}}
                  {:target {:label "b" :patch-hash "h-b"}}]
        ;; Round 1: `a` had one finding declined and one parked, so it is
        ;; decided about the first and still owes the second; `b` owes nothing.
        findings [{:id "aa11" :title "already answered" :from-layer "a"
                   :owner-layer "a" :disposition :declined}
                  {:id "bb22" :title "the open question" :from-layer "a"
                   :owner-layer "a" :disposition :park}]
        written  (reduce (fn [c [t status]]
                           (cache/record c (:patch-hash t)
                                         {:status   status
                                          :label    (:label t)
                                          :answered (stages/answered-for (:label t)
                                                                         [findings])}))
                         {}
                         (stages/reviewed-statuses reviews findings []))
        ;; Round 2, at the same content: nothing landed on `a`, because a park
        ;; is what the loop has no move for.
        {:keys [review skipped]} (stages/to-review written
                                                   [{:label "a" :patch-hash "h-a"}
                                                    {:label "b" :patch-hash "h-b"}])]
    (is (= ["b"] (map :label skipped))
        "b owed nothing, so it converged and the next round does not look at it")
    (is (= [{:label "a"
             :answered [{:id "aa11" :title "already answered" :disposition :declined}]}]
           (stages/answered-by-layer
            {:cache written :reviews (mapv (fn [t] {:target t}) review)}))
        "a is reviewed again because a park stands on it — and it arrives carrying the answer")))

;; ---- announcing the round's targets before it starts ---------------------

(deftest announce-targets-publishes-every-target-before-any-agent-runs
  (let [seen (atom [])
        ctx  {:iter 1 :config {:cwd "/definitely/not/a/workspace"
                               :emit #(swap! seen conj %)}}]
    (stages/announce-targets!
     ctx {:review  [{:label "lower" :from "BASE" :to "L"}
                    {:label "stack" :from "BASE" :to "@" :stack? true}]
          :skipped [{:label "upper" :from "L" :to "U"}]})
    (let [ev (first @seen)]
      (is (= :targets-resolved (:event ev)))
      (is (= "BASE" (:base-rev ev)) "base-rev is the stack target's fork point")
      (is (= ["lower" "stack" "upper"] (mapv :label (:targets ev))))
      (is (= ["pending" "pending" "skipped"] (mapv :status (:targets ev))))
      (is (= [false true false] (mapv :stack? (:targets ev))))
      (is (= [] (:files ev))
          "an unresolvable cwd yields no file list rather than taking the run down"))))

(deftest announce-targets-is-inert-without-an-emit
  ;; run-loop defaults :emit to a no-op and tests inject their own; a stage that
  ;; assumed one was present would break every caller that does not care.
  (is (nil? (stages/announce-targets! {:iter 1 :config {:cwd "/tmp"}}
                                      {:review [] :skipped []}))))

(deftest fix-stage-returns-the-working-copy-to-the-top-when-a-layer-dies
  ;; A fix inserts onto its own layer, so a plan that dies part-way through
  ;; leaves `@` inside the stack — and from there `<base>..@` no longer spans
  ;; the branch. The next run would review a truncated stack and say nothing.
  (let [stack     [{:bookmark "sess--lower" :slug "lower" :tip "c1"}
                   {:bookmark "sess--top" :slug "top" :tip "c2"}]
        restored  (atom [])]
    (with-redefs [stages/session-stack      (fn [& _] stack)
                  layers/current-op         (fn [_] "0a1b2c3d")
                  layers/position-for-fix!  (fn [_ layer]
                                              (throw (ex-info (str "cannot position " (:bookmark layer))
                                                              {:reason :stack-unmovable})))
                  layers/restore-top!       (fn [_ s] (swap! restored conj (:bookmark (last s))))
                  agent/launch!             (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}]}))]
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           ((:run stages/fix-stage)
                            {:config {:cwd "/w" :run-id "r1" :impl-session-id "impl-1"} :iter 1
                             :findings [{:id "aa11" :disposition :fix :owner-layer "lower"}]})))]
        (is (str/includes? (ex-message e) "cannot position sess--lower")
            "the original diagnosis reaches the caller, not the restore's")
        (is (= ["sess--top"] @restored)
            "the working copy is put back on the top layer before the failure propagates")))))

(deftest fix-stage-restore-failure-never-masks-the-original-diagnosis
  (with-redefs [stages/session-stack     (fn [& _] [{:bookmark "sess--top" :slug "top" :tip "c1"}])
                layers/current-op        (fn [_] "0a1b2c3d")
                layers/position-for-fix! (fn [& _] (throw (ex-info "the real problem" {:reason :stack-unmovable})))
                layers/restore-top!      (fn [& _] (throw (ex-info "restore also failed" {})))
                agent/launch!            (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}]}))]
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         ((:run stages/fix-stage)
                          {:config {:cwd "/w" :run-id "r1" :impl-session-id "impl-1"} :iter 1
                           :findings [{:id "aa11" :disposition :fix :owner-layer "top"}]})))]
      (is (= "the real problem" (ex-message e))))))


(deftest review-targets-prime-the-stack-pass-with-the-layers-and-their-revisions
  ;; Without :composition the whole-stack target is the flat-branch reviewer
  ;; pointed at the whole branch and never told a stack exists — so it
  ;; re-derives every layer it was supposed to trust, which is the exact cost
  ;; the layering was built to avoid.
  (with-redefs [layers/patch-hash    (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                pass/changed-files  (fn [_ from _to] [(str "touched-since-" from)])
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                layers/brief         (fn [_ _ rev] {:claims       (str "claim of " rev)
                                                    :out-of-scope (str "not " rev)})]
    (let [ls (:layers (:composition (last (stages/review-targets "/w" "main"))))]
      (is (= ["a" "b"] (mapv :label ls)) "in stack order, bottom→top")
      (is (= [["FORK" "cA"] ["cA" "cB"]] (mapv (juxt :from :tip) ls))
          "each layer's own range and the tree its PR would merge")
      (is (= ["claim of cA" "claim of cB"] (mapv :claim ls)))
      (is (= ["not cA" "not cB"] (mapv :out-of-scope ls)))
      (is (= [["touched-since-FORK"] ["touched-since-cA"]] (mapv :files ls))))))

(deftest review-targets-carry-no-composition-below-two-layers
  ;; With nothing to compose the whole-stack target IS the branch review.
  (with-redefs [layers/patch-hash    (fn [& _] nil)
                pass/merge-base     (fn [& _] "FORK")
                pass/changed-files  (fn [& _] [])
                stages/session-stack (fn [& _] [{:bookmark "s" :slug nil :tip "cA"}])
                layers/brief         (fn [& _] nil)]
    (is (nil? (:composition (first (stages/review-targets "/w" "main")))))))

(deftest review-stage-hands-the-stack-pass-its-composition
  (let [seen (atom {})]
    (with-redefs [layers/patch-hash    (fn [& _] nil)
                  pass/merge-base     (fn [& _] "FORK")
                  pass/changed-files  (fn [& _] [])
                  stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                  {:bookmark "s--b" :slug "b" :tip "cB"}])
                  layers/brief         (fn [& _] {:claims "c"})
                  pass/review!        (fn [{:keys [label composition]}]
                                         (swap! seen assoc label (boolean composition))
                                         {:findings [] :manifest "m" :base-rev "FORK"})]
      ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r"} :iter 1})
      (is (= {"a" false "b" false "stack" true} @seen)
          "only the pass that composes layers is primed to compose them"))))

;; ---- reshaping the stack when the remedy is its shape ---------------------

(def ^:private two-layer-stack
  [{:bookmark "s--lower" :slug "lower"} {:bookmark "s--upper" :slug "upper"}])

(def ^:private gapped-stack
  [{:bookmark "s--a" :slug "a"} {:bookmark "s--b" :slug "b"}
   {:bookmark "s--c" :slug "c"} {:bookmark "s--d" :slug "d"}])

(deftest an-order-dependence-plans-the-upper-layer-below-the-lower
  ;; `across` is in stack order, so the upper layer is the one reaching for
  ;; something the lower does not supply — moving it down is the repair.
  (is (= {:remedy :reorder :lower (first two-layer-stack) :upper (second two-layer-stack)
          :fold-legal? true}
         (stages/reshape-plan two-layer-stack
                              {:kind :order-dependence :layers ["lower" "upper"]}))))

(deftest the-span-is-read-in-stack-order-not-the-order-it-was-written
  ;; The reviewer writes the list; the stack decides which end is which. Trusting
  ;; the written order puts `lower` above `upper` and reorders the stack the
  ;; wrong way, on a finding that was right.
  (is (= (stages/reshape-plan two-layer-stack
                              {:kind :order-dependence :layers ["upper" "lower"]})
         (stages/reshape-plan two-layer-stack
                              {:kind :order-dependence :layers ["lower" "upper"]}))))

(deftest a-seam-or-a-duplication-plans-a-fold
  (doseq [k [:misplaced-cut :duplicated-across-layers]]
    (is (= :fold (:remedy (stages/reshape-plan two-layer-stack
                                               {:kind k :layers ["lower" "upper"]})))
        (str (name k) " has no order to correct — the boundary is the defect"))))

(deftest a-fold-refuses-a-span-with-holes
  ;; A fold removes every boundary it spans, so an unnamed layer in between is
  ;; absorbed with them. Attempted across a nine-layer stack it is a squash jj
  ;; can only answer with a conflict, and the round's one attempt is gone.
  (let [p (stages/reshape-plan gapped-stack
                               {:kind :misplaced-cut :layers ["a" "c" "d"]})]
    (is (= :span-has-holes (:refused p)))
    (is (re-find #"absorb b" (:because p)) "and it names what would have been absorbed"))
  (is (= :fold (:remedy (stages/reshape-plan gapped-stack
                                             {:kind :misplaced-cut :layers ["b" "c"]})))
      "adjacent layers still fold — the boundary between them is the only one lost"))

(deftest a-seam-across-a-gapped-span-is-moved-rather-than-refused
  ;; The case: an upper layer rewrote a migration whose checksum a lower layer's
  ;; deploy had already recorded. Folding them would absorb seven layers neither
  ;; the reviewer nor the warden named; moving that one file down absorbs
  ;; nothing, and is the repair both of them actually described.
  (let [p (stages/reshape-plan gapped-stack
                               {:kind :misplaced-cut :layers ["a" "d"]
                                :file "/w/resources/db/V20260825__diary.sql"})]
    (is (= :move (:remedy p)))
    (is (= "/w/resources/db/V20260825__diary.sql" (:file p)))
    (is (= "a" (:slug (:lower p))) "down into the bottom-most named layer")
    (is (= "d" (:slug (:upper p))))))

(deftest a-seam-with-no-file-to-move-is-still-a-judgement
  (let [p (stages/reshape-plan gapped-stack
                               {:kind :misplaced-cut :layers ["a" "d"] :file "  "})]
    (is (= :span-has-holes (:refused p)))))

(deftest a-duplication-across-a-gapped-span-is-not-moved
  ;; Moving one copy down puts both in one layer without removing either, which
  ;; is not what the finding asked for.
  (let [p (stages/reshape-plan gapped-stack
                               {:kind :duplicated-across-layers :layers ["a" "d"]
                                :file "/w/src/a.clj"})]
    (is (= :span-has-holes (:refused p)))))

(deftest a-move-names-a-file-the-upper-layer-does-not-touch-and-is-refused
  ;; jj squash over a fileset the source does not touch moves nothing, says so
  ;; and exits 0 — so without the precondition the round reports a move it did
  ;; not make.
  (with-redefs [jj/jj! (fn [_dir & args]
                         (if (= "diff" (first args))
                           {:exit 0 :out "src/other.clj\n" :err ""}
                           (throw (ex-info "no squash should be attempted" {}))))]
    (let [r (layers/move! "/w" "main" {:bookmark "s--d"} {:bookmark "s--a"}
                          "/w/src/a.clj")]
      (is (false? (:ok? r)))
      (is (str/includes? (:reason r) "does not change it")))))

(deftest a-move-squashes-only-the-named-file-and-keeps-both-bookmarks
  (let [calls (atom [])]
    (with-redefs [jj/jj! (fn [_dir & args]
                           (swap! calls conj (vec args))
                           (cond
                             (= "diff" (first args)) {:exit 0 :out "src/a.clj\n" :err ""}
                             ;; the conflicts() probe attempt-reshape! makes
                             (= "log" (first args))  {:exit 0 :out "" :err ""}
                             :else                   {:exit 0 :out "" :err ""}))]
      (let [r (layers/move! "/w/" "main" {:bookmark "s--d"} {:bookmark "s--a"}
                            "/w/src/a.clj")]
        (is (true? (:ok? r)))
        (is (some #(= ["squash" "--from" "s--d" "--into" "s--a"
                       "--use-destination-message" "src/a.clj"] %) @calls)
            "scoped to the file, path made workspace-relative")
        (is (not-any? #(= "delete" (second %)) @calls)
            "neither bookmark is deleted — both layers survive a move")))))

(deftest a-reorder-is-legal-across-a-span-with-holes
  ;; It moves one layer and absorbs none, so the fold's precondition is not its.
  (let [p (stages/reshape-plan gapped-stack
                               {:kind :order-dependence :layers ["a" "d"]})]
    (is (= :reorder (:remedy p)))
    (is (false? (:fold-legal? p))
        "but the fold it would fall back to is still refused")))

(deftest a-finding-this-stage-cannot-act-on-says-which-precondition-failed
  (is (= :unnamed-layers
         (:refused (stages/reshape-plan two-layer-stack
                                        {:kind :order-dependence :layers ["lower"]})))
      "one layer is by its own account not a composition defect")
  (is (= :unnamed-layers
         (:refused (stages/reshape-plan two-layer-stack
                                        {:kind :order-dependence :layers ["lower" "gone"]})))
      "a label this stack does not have cannot be acted on without guessing")
  (is (= :no-remedy
         (:refused (stages/reshape-plan two-layer-stack
                                        {:kind :broken-intermediate :layers ["lower" "upper"]})))
      "a kind whose remedy is to complete a layer is not a reshape"))

(deftest a-recut-asking-for-a-move-the-loop-does-not-have-is-refused
  ;; The case: a finding whose body said moving the whole document down could
  ;; not resolve the dependency, because the section assumed both fixes already
  ;; existed, and asked for a SPLIT. Its kind alone routes to a fold, and the
  ;; fold is the one move its author had ruled out — so it ran.
  (let [p (stages/reshape-plan two-layer-stack
                               {:kind :duplicated-across-layers :remedy :split
                                :layers ["lower" "upper"]})]
    (is (= :remedy-mismatch (:refused p))
        "a remedy the loop does not have is a decision for a human, not a fold")
    (is (nil? (:remedy p)) "and no plan, so `run-reshape-stage` attempts nothing")
    (is (str/includes? (:because p) "asks for a split")
        "the human deciding it is told what was actually asked for")
    (is (str/includes? (:because p) "not a move the loop has")
        "and that the loop has nothing to offer it, rather than a preference")))

(deftest a-recut-asking-for-another-kinds-move-is-refused-too
  ;; Both halves of the refusal are the same rule — the loop performs the move
  ;; the finding names — and a reorder cannot resolve a duplication any more
  ;; than a split can, so substituting the fold here is the same substitution.
  (let [p (stages/reshape-plan two-layer-stack
                               {:kind :duplicated-across-layers :remedy :reorder
                                :layers ["lower" "upper"]})]
    (is (= :remedy-mismatch (:refused p)))
    (is (str/includes? (:because p) "never another one")
        "and it says the loop does not substitute, not that the move is unknown")))

(deftest a-recut-naming-its-kinds-own-move-is-planned
  (is (= :fold (:remedy (stages/reshape-plan two-layer-stack
                                             {:kind :duplicated-across-layers
                                              :remedy :fold
                                              :layers ["lower" "upper"]})))
      "agreement between the finding and its kind is the case the stage acts on"))

(deftest a-recut-naming-no-remedy-at-all-still-plans-from-its-kind
  ;; The refusal is about a remedy a finding NAMES. A finding carrying none —
  ;; every one raised before the field existed, and every one a test writes —
  ;; is not a finding that asked for something else.
  (is (= :fold (:remedy (stages/reshape-plan two-layer-stack
                                             {:kind :duplicated-across-layers
                                              :layers ["lower" "upper"]})))))

(deftest a-kind-with-no-move-answers-with-its-own-reason
  ;; Not `remedy-mismatch`: that this kind is repaired by completing a layer is
  ;; the more useful thing to tell whoever reads the park, and it is true
  ;; whatever the finding asked for.
  (is (= :no-remedy
         (:refused (stages/reshape-plan two-layer-stack
                                        {:kind :broken-intermediate :remedy :fold
                                         :layers ["lower" "upper"]})))))

(deftest a-recut-refused-for-its-remedy-becomes-a-park
  ;; The whole point of refusing: a recut is withheld from the fixers on
  ;; purpose, so a refusal that went only to the :reshapes array would leave the
  ;; finding with no path at all.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 3
             :findings [{:handle "h-1" :disposition :recut
                         :kind :duplicated-across-layers :remedy :split
                         :layers ["lower" "upper"]
                         :title "the fix-results section belongs above both fixes"}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)]
      (let [out   ((:run stages/reshape-stage) ctx)
            parks (get-in out [:carry :parks])]
        (is (= ["remedy-mismatch"] (mapv :outcome (:reshapes out))))
        (is (= 3 (:since (parks "h-1"))))
        (is (str/includes? (:because (parks "h-1")) "asks for a split"))))))

(deftest a-defect-is-reshaped-once-per-run
  ;; It comes back next round under new words if the reshape did not clear it,
  ;; and without the handle it would be reshaped again every round for as long
  ;; as the run lasted.
  (let [ctx {:config {:cwd "/w" :base "main"}
             :carry  {:reshaped #{"h-1"}}
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"]}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)]
      (let [out ((:run stages/reshape-stage) ctx)]
        (is (= ["already-attempted"] (mapv :outcome (:reshapes out)))
            "nothing is tried again — and the round says so rather than passing in silence")))))

(deftest every-recut-the-round-held-is-reported-on
  ;; The silence this closes: a recut is withheld from the fixers BECAUSE the
  ;; remedy is the shape, so a reshape phase that says nothing leaves the finding
  ;; with no path at all — which is how one was raised four rounds running with
  ;; no record that anything had ever been attempted.
  (let [ctx {:config {:cwd "/w" :base "main"}
             :findings [{:handle "h-1" :disposition :recut :kind :claim-falsified
                         :layers ["a" "d"] :title "t1"}
                        {:handle "h-2" :disposition :recut :kind :misplaced-cut
                         :layers ["a" "d"] :title "t2"}
                        {:handle "h-3" :disposition :fix :title "not a recut"}]}]
    (with-redefs [stages/session-stack (fn [_ _] gapped-stack)]
      (let [out (:reshapes ((:run stages/reshape-stage) ctx))]
        (is (= ["no-remedy" "span-has-holes"] (mapv :outcome out)))
        (is (every? (comp seq :because) out) "each with the reason it could not run")))))

(deftest a-refused-recut-becomes-a-park-carrying-the-reshape-s-own-words
  ;; A recut is withheld from the fixers on purpose, so a refusal left the
  ;; finding with no path at all: it reached the round's :reshapes array and
  ;; nothing the next warden or the termination check could see.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 2
             :findings [{:handle "h-1" :disposition :recut :kind :claim-falsified
                         :layers ["a" "d"] :title "the layer's claim is not true"}
                        {:handle "h-2" :disposition :recut :kind :misplaced-cut
                         :layers ["a" "d"] :title "the seam runs through the migration"}]}]
    (with-redefs [stages/session-stack (fn [_ _] gapped-stack)]
      (let [parks (get-in ((:run stages/reshape-stage) ctx) [:carry :parks])]
        (is (= #{"h-1" "h-2"} (set (keys parks))))
        (is (= 2 (:since (parks "h-1"))) "raised in the round that refused it")
        (is (str/includes? (:because (parks "h-2")) "absorb b")
            "carrying the refusal sentence, which is the thing a human decides on")
        (is (= "the seam runs through the migration" (:title (parks "h-2"))))))))

(deftest a-deferred-recut-is-not-parked
  ;; The one outcome that means try again: another reshape ran this round, so
  ;; the plan was made against a stack that has since moved.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 1
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"] :title "t1"}
                        {:handle "h-2" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"] :title "t2"}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)
                  layers/reorder! (fn [& _] {:ok? true})
                  layers/restore-top! (fn [& _] nil)]
      (let [out   ((:run stages/reshape-stage) ctx)
            parks (get-in out [:carry :parks])]
        (is (= ["reorder" "deferred"] (mapv :outcome (:reshapes out))))
        (is (empty? parks) "neither the one that worked nor the one still to be tried")))))

(deftest a-park-keeps-the-round-it-was-first-raised-in
  ;; What the give-up counter reads. A refusal repeated every round would
  ;; otherwise reset it and the run would never stop for the seam.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 4
             :carry {:parks {"h-1" {:since 1 :title "t1" :because "the first reason"}}}
             :findings [{:handle "h-1" :disposition :recut :kind :claim-falsified
                         :layers ["a" "d"] :title "t1"}]}]
    (with-redefs [stages/session-stack (fn [_ _] gapped-stack)]
      (let [p (get-in ((:run stages/reshape-stage) ctx) [:carry :parks "h-1"])]
        (is (= 1 (:since p)))
        (is (= "the first reason" (:because p)))))))

(deftest a-dry-run-reshapes-nothing
  (let [ctx {:config {:cwd "/w" :base "main" :dry-run? true}
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"]}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)]
      (is (nil? (:reshapes ((:run stages/reshape-stage) ctx)))))))

(deftest a-round-that-reshaped-re-pins-the-revision-it-reviewed
  ;; The reshape rewrites the very commit the round pinned, so a pin left alone
  ;; makes the fix stage read the loop's own rewrite as an outside rebase and
  ;; throw the round's repairs away. Two runs ended that way with a fix plan
  ;; nobody attempted.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 1
             :reviewed-at "THENREV"
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"] :title "t1"}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)
                  layers/descends-from? (fn [_ _] true)
                  layers/reorder! (fn [& _] {:ok? true})
                  layers/restore-top! (fn [& _] nil)
                  layers/resolve-rev (fn [_ _] "AFTERREV")]
      (is (= "AFTERREV" (:reviewed-at ((:run stages/reshape-stage) ctx)))
          "the reviews still stand — a reshape moves boundaries, not content"))))

(deftest a-reshape-the-stack-refused-re-pins-too
  ;; `restore-top!` parks a fresh @ whether the attempt was kept or rolled back,
  ;; and jj drops the empty commit the round pinned either way. Keying the
  ;; re-pin on the attempt having SUCCEEDED would leave a recut jj refused
  ;; ending the run on a drift the loop caused.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 1
             :reviewed-at "THENREV"
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"] :title "t1"}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)
                  layers/descends-from? (fn [_ _] true)
                  layers/reorder! (fn [& _] {:ok? false :reason "it conflicts"})
                  layers/fold! (fn [& _] {:ok? false :reason "it conflicts"})
                  layers/restore-top! (fn [& _] nil)
                  layers/resolve-rev (fn [_ _] "AFTERREV")]
      (let [out ((:run stages/reshape-stage) ctx)]
        (is (= ["refused"] (mapv :outcome (:reshapes out))))
        (is (= "AFTERREV" (:reviewed-at out)))))))

(deftest a-tree-that-moved-under-the-round-keeps-its-pin
  ;; The guard has to stay able to see the rebase it was built for. Re-pinning
  ;; on the way out regardless would launder an outside rewrite into a tree the
  ;; round believes its reviewers read, which is the failure the guard exists
  ;; to prevent rather than the one this re-pin fixes.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 1
             :reviewed-at "THENREV"
             :findings [{:handle "h-1" :disposition :recut :kind :order-dependence
                         :layers ["lower" "upper"] :title "t1"}]}]
    (with-redefs [stages/session-stack (fn [_ _] two-layer-stack)
                  layers/descends-from? (fn [_ _] false)
                  layers/reorder! (fn [& _] {:ok? true})
                  layers/restore-top! (fn [& _] nil)
                  layers/resolve-rev (fn [_ _] "AFTERREV")]
      (is (= "THENREV" (:reviewed-at ((:run stages/reshape-stage) ctx)))))))

(deftest a-round-that-reshaped-nothing-does-not-re-pin
  ;; Nothing moved the working copy, so there is nothing for the pin to follow
  ;; — and answering the drift guard with a revision no reviewer read is what
  ;; the pin exists to stop.
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 1
             :reviewed-at "THENREV"
             :findings [{:handle "h-1" :disposition :recut :kind :claim-falsified
                         :layers ["a" "d"] :title "t1"}]}]
    (with-redefs [stages/session-stack (fn [_ _] gapped-stack)
                  layers/descends-from? (fn [_ _] true)
                  layers/resolve-rev (fn [_ _] "AFTERREV")]
      (is (= "THENREV" (:reviewed-at ((:run stages/reshape-stage) ctx)))))))

(defn- probe-stack!
  "A real two-layer jj stack in a temp dir — `main` at the base, `sess--lower`
   and `sess--upper` above it, and the working copy parked on an empty commit
   on top, which is the shape the review stage pins `@` from.

   Real jj because the defect is in jj's rules and not in this namespace's: the
   empty commit `@` sits on is dropped as soon as the working copy moves off
   it, and that is what takes the round's pin out of `<pinned>::@`."
  []
  (let [dir (fs/create-temp-dir {:prefix "nido-reshape-pipeline"})]
    (jj/jj! dir "git" "init" ".")
    (spit (str (fs/path dir "base.txt")) "base\n")
    (jj/jj! dir "commit" "-m" "base")
    (jj/jj! dir "bookmark" "create" "main" "-r" "@-")
    (spit (str (fs/path dir "lower.txt")) "lower\n")
    (jj/jj! dir "commit" "-m" "lower layer")
    (jj/jj! dir "bookmark" "create" "sess--lower" "-r" "@-")
    (spit (str (fs/path dir "upper.txt")) "upper\n")
    (jj/jj! dir "commit" "-m" "upper layer")
    (jj/jj! dir "bookmark" "create" "sess--upper" "-r" "@-")
    dir))

(deftest a-round-that-folded-two-layers-still-reaches-its-fixers
  ;; The interaction no unit test could see: every drift test stubs
  ;; `descends-from?` and every reshape test drives its stage alone, so the loop
  ;; folding two layers and then refusing to repair either of them stayed
  ;; invisible until a run did it — twice, and deterministically, since the
  ;; reshape stage shipped.
  (let [dir      (probe-stack!)
        launched (atom [])
        ctx      {:config {:cwd dir :base "main" :run-id "r1"} :iter 1
                  :reviewed-at (layers/resolve-rev dir "@")
                  :toc []
                  :findings [{:handle "h-1" :id "h-1" :disposition :recut
                              :kind :duplicated-across-layers
                              :layers ["lower" "upper"]
                              :title "both layers carry the same change"}
                             {:handle "h-2" :id "h-2" :disposition :fix
                              :owner-layer "lower" :priority "P2"
                              :file "lower.txt" :line 1
                              :title "[P2] the lower layer reads an undefined name"}]}]
    (try
      (with-redefs [stages/session-stack (fn [cwd base] (layers/stack cwd "sess" base))
                    agent/launch! (launches/as-answer (fn [m] (swap! launched conj m) {:num-turns 0}))]
        (let [reshaped ((:run stages/reshape-stage) ctx)
              out      ((:run stages/fix-stage) reshaped)]
          (is (= ["fold"] (mapv :outcome (:reshapes reshaped)))
              "the fold is the precondition — without it the round never drifts")
          (is (not= :workspace-drifted (:status out))
              "the loop's own fold is not somebody else moving the tree")
          (is (= 1 (count @launched))
              "the round's one repair was handed to a fixer rather than discarded")))
      (finally (fs/delete-tree dir)))))

(deftest stance-path-falls-back-to-the-common-stance
  ;; Every project reaches a stance. Before the fallback, a project with no file
  ;; of its own left the relation-honest derivation :underivable — a verdict
  ;; naming a missing document, which no amender can repair.
  (let [dir (fs/path (core/nido-source-dir) ".claude" "skills" "design" "stances")]
    (is (= (str (fs/path dir "default.md"))
           (str (stages/stance-path :a-project-with-no-stance-file))))
    (is (seq (stages/read-stance :a-project-with-no-stance-file)))))

(deftest stance-path-prefers-a-projects-own-file
  ;; The override is how a project DECLARES that it diverges, so it has to win.
  (let [dir  (fs/path (core/nido-source-dir) ".claude" "skills" "design" "stances")
        own  (fs/path dir "stance-override-probe.md")]
    (try
      (spit (str own) "# diverges\n")
      (is (= (str own) (str (stages/stance-path :stance-override-probe))))
      (is (str/starts-with? (stages/read-stance :stance-override-probe) "# diverges"))
      (finally (fs/delete-if-exists own)))))

(deftest every-shipped-stance-reaches-a-judge-whole
  ;; The cap guards a prompt against a runaway file; it is not a budget to write a stance to. Past
  ;; it a judge reads the stance cut off from its end — where it says it is amendable — so the
  ;; build refuses a shipped stance that has outgrown it rather than a judge reading less of it.
  (let [cap    @#'stages/stance-char-cap
        stances (fs/glob (fs/path ".claude" "skills" "design" "stances") "*.md")]
    (is (seq stances) "the stances ship in this tree")
    (doseq [f stances]
      (is (<= (count (slurp (str f))) cap)
          (str (fs/file-name f) " is longer than the " cap " characters a judge is shown")))))

(defn- stack-targets
  "A two-layer round's targets: `one`, `two`, and the composition over both.
   `revs` gives each of the three ranges, so a caller can rewrite the commit ids
   without touching anything else."
  [[one two whole]]
  [{:label "one" :from (first one) :to (second one)}
   {:label "two" :from (first two) :to (second two)}
   {:label "stack" :stack? true :from (first whole) :to (second whole)
    :composition {:layers [{:label "one" :from (first one) :tip (second one)}
                           {:label "two" :from (first two) :tip (second two)}]}}])

(defn- composition-key-of
  "The composition target's key, with each range's patch hash supplied by
   `hash-of` — which is what a rewrite that changes no content holds constant."
  [hash-of targets]
  (with-redefs [layers/patch-hash (fn [_ from to] (hash-of [from to]))]
    (:patch-hash (last (stages/with-patch-hashes "/w" targets)))))

(deftest the-composition-key-survives-a-rewrite-that-changes-no-layer
  ;; A rebase, a squash and an amend all give every layer new commit ids and
  ;; leave what they contribute alone. Keyed on composition-of's :from/:tip, the
  ;; composition target missed on all three: one run reviewed a stack that had
  ;; converged eight minutes earlier while both of its layers hit the cache at
  ;; their own unchanged hashes.
  (let [contributes {["b" "c1"] "h-one" ["c1" "c2"] "h-two" ["b" "@"] "h-whole"
                     ["b" "d1"] "h-one" ["d1" "d2"] "h-two"}
        before (composition-key-of contributes
                                   (stack-targets [["b" "c1"] ["c1" "c2"] ["b" "@"]]))
        after  (composition-key-of contributes
                                   (stack-targets [["b" "d1"] ["d1" "d2"] ["b" "@"]]))]
    (is (some? before) "a stack of two known layers has a key")
    (is (= before after)
        "same labels, same order, same contributions — the cut has not moved")))

(deftest re-cutting-a-stack-is-a-different-composition-target
  ;; Re-cutting moves code between layers and leaves base-rev..@ byte-identical.
  ;; Keyed on the patch alone, a composition pass that demanded a re-layering,
  ;; got one, and ran again would skip the very thing it asked for.
  (let [flat  (constantly "SAMEPATCH")
        cut   (fn [targets] (composition-key-of flat targets))
        as-is (cut (stack-targets [["b" "c1"] ["c1" "c2"] ["b" "@"]]))
        moved (cut (update (stack-targets [["b" "c1"] ["c1" "c2"] ["b" "@"]])
                           1 assoc :label "renamed"))]
    (is (not= as-is moved) "the cut is part of what the composition pass reviews")))

(deftest a-layer-is-keyed-on-its-patch-alone
  (with-redefs [layers/patch-hash (fn [_ _ _] "SAMEPATCH")]
    (is (= "SAMEPATCH" (:patch-hash (first (stages/with-patch-hashes
                                             "/w" [{:label "core" :from "b" :to "c"}])))))))

(deftest a-target-whose-hash-cannot-be-computed-is-never-skipped
  ;; Unknown content is reviewed content — folding the composition in must not
  ;; manufacture a key where there was none.
  (with-redefs [layers/patch-hash (fn [_ _ _] nil)]
    (let [t (first (stages/with-patch-hashes
                     "/w" [{:label "stack" :stack? true :from "b" :to "@"
                            :composition {:layers [{:label "one"}]}}]))]
      (is (nil? (:patch-hash t))))))

(deftest one-unknown-layer-leaves-the-whole-composition-unkeyed
  ;; The key is built over the layers, so a hole in them is a hole in it — and a
  ;; key over a hole would let a later run skip a layer nothing has checked.
  (let [k (composition-key-of {["b" "c1"] "h-one" ["b" "@"] "h-whole"}
                              (stack-targets [["b" "c1"] ["c1" "c2"] ["b" "@"]]))]
    (is (nil? k))))

(deftest the-composition-target-keeps-the-range-its-key-was-built-from
  ;; The key is derived, so on its own it can say only that something moved.
  ;; Each layer's half of the cut reaches report.json on that layer's row; this
  ;; is the other half, and without it a composition that failed to skip over
  ;; unchanged layers names no component.
  (with-redefs [layers/patch-hash (fn [_ from to] (str "h-" from ".." to))]
    (let [t (last (stages/with-patch-hashes
                    "/w" (stack-targets [["b" "c1"] ["c1" "c2"] ["b" "@"]])))]
      (is (= "h-b..@" (:range-hash t)))
      (is (not= (:range-hash t) (:patch-hash t))
          "the key folds in the cut as well; the range hash is the patch alone"))))

(deftest a-skipped-target-carries-when-it-converged-not-a-foreign-runs-round
  ;; The cache outlives the run, so the round on an entry belongs to whichever
  ;; run wrote it: a one-round report carried three rows reading `converged-at
  ;; 2`. A timestamp is a fact the reader can place — this entry is six hours
  ;; old, so it is not this run's.
  (let [{:keys [review skipped]}
        (stages/to-review {"h1" {:status :converged :round 4
                                 :at "2026-09-07T10:44:41Z"}}
                          [{:label "core" :patch-hash "h1"}
                           {:label "wiring" :patch-hash "h2"}])]
    (is (= ["wiring"] (mapv :label review)))
    (is (= ["2026-09-07T10:44:41Z"] (mapv :converged-at skipped)))))

(deftest an-entry-with-no-timestamp-stamps-nothing-rather-than-nil
  ;; The store is append-only, so it holds entries written before it recorded
  ;; one. A row that says nothing is honest; a row reading `converged-at nil`
  ;; asserts the field and answers it with a hole.
  (let [{:keys [skipped]}
        (stages/to-review {"h1" {:status :converged :round 4}}
                          [{:label "core" :patch-hash "h1"}])]
    (is (= [false] (mapv #(contains? % :converged-at) skipped)))))

(deftest the-composition-target-carries-this-runs-earlier-composition-findings
  ;; Only findings the composition pass itself made — a layer's own finding is
  ;; already answered where it was raised, and repeating it here would tell the
  ;; pass it reported something it never did.
  (let [history [{:iter 1 :findings [{:from-layer "stack" :title "the seam" :kind "misplaced-cut"}
                                     {:from-layer "core" :title "a typo"}]}
                 {:iter 2 :findings [{:from-layer "stack" :title "the seam again"}]}]
        [layer stack] (stages/with-composition-memory
                        [{:label "core"}
                         {:label "stack" :stack? true :composition {:layers [{:label "core"}]}}]
                        history)
        prior (get-in stack [:composition :already-reported])]
    (is (= ["the seam" "the seam again"] (mapv :title prior)))
    (is (= [1 2] (mapv :round prior)))
    (is (nil? (:composition layer)) "a layer target gets no composition memory")))

(deftest composition-memory-does-not-move-the-cache-key
  ;; The key is the CUT. Fold in a value that changes every round and the cache
  ;; misses every round — switched off rather than made correct.
  (with-redefs [layers/patch-hash (fn [_ _ _] "SAMEPATCH")]
    (let [cut   {:layers [{:label "core"}]}
          cold  (first (stages/with-patch-hashes
                         "/w" [{:label "stack" :stack? true :from "b" :to "@"
                                :composition cut}]))
          warm  (first (stages/with-patch-hashes
                         "/w" [{:label "stack" :stack? true :from "b" :to "@"
                                :composition (assoc cut :already-reported
                                                    [{:round 1 :title "x"}])}]))]
      (is (= (:patch-hash cold) (:patch-hash warm))))))

(deftest a-run-with-no-prior-composition-findings-changes-nothing
  (let [targets [{:label "stack" :composition {:layers [{:label "core"}]}}]]
    (is (= targets (stages/with-composition-memory targets [])))))

(deftest a-park-is-carried-until-something-settles-it
  ;; A park is never raised again — that is what a park IS — so without carrying
  ;; it, it leaves the findings the moment the reviewer stops mentioning it and
  ;; the next warden re-adjudicates the same seam from scratch.
  (let [r1 (stages/carried-parks {} [{:handle "h1" :title "the seam"
                                      :disposition :park :because "for a human"
                                      :owner-layer "source-row-variants"}] 1)
        r2 (stages/carried-parks r1 [{:handle "h9" :disposition :fix}] 2)
        r3 (stages/carried-parks r2 [{:handle "h1" :title "the seam"
                                      :disposition :declined}] 3)]
    (is (= 1 (get-in r1 ["h1" :since])))
    (is (= "for a human" (get-in r1 ["h1" :because])))
    (is (= "source-row-variants" (get-in r1 ["h1" :owner-layer]))
        "the layer rides along so convergence can hold that layer's patch back")
    (is (= r1 r2) "a round that does not mention it does not resolve it")
    (is (empty? r3) "a later round CAN settle it — a park is a question, not a verdict")))

(deftest a-park-does-not-restart-its-clock-by-being-re-parked
  (let [r1 (stages/carried-parks {} [{:handle "h1" :disposition :park}] 1)
        r4 (stages/carried-parks r1 [{:handle "h1" :disposition :park}] 4)]
    (is (= 1 (get-in r4 ["h1" :since]))
        "it has been open since round 1, whatever this round called it")))

(deftest the-warden-is-shown-the-parks-it-is-still-holding
  (let [out (prompts/warden-prompt
             {:findings [] :history [] :design nil
              :parked [{:id "h1" :since 1 :title "the doc-ordering seam"
                        :because "no fixer has standing here"}]})]
    (is (str/includes? out "STILL PARKED"))
    (is (str/includes? out "h1  since round 1: the doc-ordering seam")
        "under the id a ruling on it names")
    (is (str/includes? out "nothing raises a park twice"))))

(defn- warden-round-holding-a-park
  "A warden round answering `rulings` while the run holds one park under the
   handle \"h1\" — first raised as \"r1\" — and reviewers raised `aa11`."
  [rulings]
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text (str "```json\n"
                                                         (json/generate-string
                                                          {:decision "continue" :reason "r"
                                                           :findings rulings})
                                                         "\n```")}))
                stages/discover-design-record (fn [_] nil)
                stages/project+ws-from-cwd (fn [_] nil)]
    ((:run stages/warden-stage)
     {:config {:cwd "/w" :run-id "r1"} :iter 4
      :findings [{:id "aa11" :title "another defect"}]
      :history [{:iter 3 :findings [{:id "r1" :handle "h1" :title "a second baseline check"
                                     :file "/w/work.clj" :disposition :recut}]}]
      :carry {:handles {"r1" "h1" "h1" "h1"}
              :parks {"h1" {:since 3 :title "a second baseline check"}}}})))

(deftest a-park-whose-defect-a-repair-removed-is-closed-by-its-id
  ;; review-1420b1bf: a refused recut was parked in round 3 and a fixer deleted
  ;; the code the same round. No warden could close it, and round 6 ended the
  ;; run unfixable on it.
  (let [gone "wiring's round 3 account: shows-baseline? is deleted from work.clj"
        ctx  (warden-round-holding-a-park
              [{:id "aa11" :disposition "fix"}
               {:id "h1" :disposition "closed" :authority "absent-at-head" :because gone}])
        f    (first (filter #(= "h1" (:handle %)) (:findings ctx)))]
    (is (empty? (get-in ctx [:carry :parks])) "nothing is left to stand too long")
    (is (= [:closed "absent-at-head" gone "/w/work.clj"]
           ((juxt :disposition :authority :because :file) f))
        "the close is a ruling of this round, with the reading it cites, so the
         run's record and the verdict that may contest it both hold it")))

(deftest a-park-takes-no-ruling-by-id-but-an-absent-close-with-its-reading
  ;; Any other ruling would answer, in the person's place, the question the park
  ;; puts to them.
  (doseq [r [{:disposition "declined" :because "not worth it"}
             {:disposition "deviation" :of "a claim"}
             {:disposition "closed" :authority "false-positive" :because "b"}
             {:disposition "closed" :authority "absent-at-head"}
             {:disposition "fix"}]]
    (let [ctx (warden-round-holding-a-park [{:id "aa11" :disposition "fix"}
                                            (assoc r :id "h1")])]
      (is (= ["h1"] (keys (get-in ctx [:carry :parks]))) (pr-str r))
      (is (= ["aa11"] (map :id (:findings ctx))) (pr-str r)))))

(deftest a-park-raised-again-this-round-is-not-closed-as-absent
  (let [absent {:disposition "closed" :authority "absent-at-head" :because "an account"}
        ctx    (warden-round-holding-a-park [{:id "aa11" :same_as "h1" :disposition "fix"}
                                             (assoc absent :id "h1")])]
    (is (= ["h1"] (keys (get-in ctx [:carry :parks]))))
    (is (= [["aa11" :fix]] (map (juxt :id :disposition) (:findings ctx)))
        "a finding filed under the park by `same_as` is the park raised again"))
  (let [ctx (warden-round-holding-a-park
             [{:id "aa11" :same_as "h1" :disposition "closed"
               :authority "absent-at-head" :because "an account"}])
        [f] (:findings ctx)]
    (is (= ["h1"] (keys (get-in ctx [:carry :parks]))))
    (is (= [:fix nil] ((juxt :disposition :authority) f))
        "a reviewer just read the defect, so no account shows it absent")
    (is (str/includes? (:because f) "an account") "and the fixer reads what the warden said")))

(deftest the-fix-stage-refuses-when-the-tree-moved-under-the-round
  ;; Every finding this round holds was found in a state that is no longer what
  ;; @ means, so landing fixes now writes them onto code nobody reviewed. It
  ;; used to end as fix-noop, which says nothing a reader can act on.
  (with-redefs [stages/session-stack (fn [& _] [])
                layers/descends-from? (fn [_ _] false)
                layers/resolve-rev (fn [_ _] "NOWREV")
                agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :reviewed-at "THENREV"
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (= :workspace-drifted (:status ctx)))
      (is (= :stop (:control ctx)))
      (is (= {:reviewed-at "THENREV" :now "NOWREV"} (:drift ctx))
          "both revisions named — that is what makes it actionable"))))

(deftest a-drift-refusal-records-the-fix-plan-it-never-reached
  ;; The stop happens before any fixer is positioned, so every layer the plan
  ;; held is a layer nobody was launched for. Without the list the phase reports
  ;; an empty fix list and nothing else — the same shape a round with no work in
  ;; it produces — and the run that discarded a full plan is the one whose
  ;; repairs a reader most needs named.
  (with-redefs [stages/session-stack (fn [& _] two-layer-stack)
                layers/descends-from? (fn [_ _] false)
                layers/resolve-rev (fn [_ _] "NOWREV")
                agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :reviewed-at "THENREV"
                :findings [{:id "aa11" :handle "h-1" :title "x" :disposition :fix
                            :owner-layer "lower"}
                           {:id "bb22" :handle "h-2" :title "y" :disposition :fix
                            :owner-layer "upper"}]})]
      (is (= [{:layer "lower" :handed ["h-1"]}
              {:layer "upper" :handed ["h-2"]}]
             (:unattempted ctx))
          "both layers, named — the whole plan, because none of it was reached"))))

(deftest a-stale-stop-over-a-stack-jj-will-not-list-names-the-layers-the-review-saw
  ;; A stale copy makes `session-stack` answer [], so a plan drawn over it owed
  ;; everything to `:layer nil` — while the warden had named the owner layer and
  ;; the review phase of the same round had seen both layers.
  (with-redefs [stages/session-stack (fn [& _] [])
                layers/staleness (fn [_] {:since-op "aaa111"})
                agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 1 :reviewed-at "THENREV"
                :toc [{:label "lower"} {:label "upper"}]
                :findings [{:id "aa11" :handle "h-1" :title "x" :disposition :fix
                            :owner-layer "upper"}]})]
      (is (= :workspace-drifted (:status ctx)))
      (is (= [{:layer "upper" :handed ["h-1"]}] (:unattempted ctx))
          "owed by the layer the warden ruled, which the stop can still name"))))

(deftest a-stale-stop-names-the-operation-that-moved-the-copy
  ;; The second drift stop on one workstream recorded `:now nil` and nothing
  ;; else; the op id was in agent.log, from a later agent's own jj call.
  (let [moved-by [{:op "198003fe241d" :at "2026-10-05T19:04:00+00:00"
                   :description "rebase commit abc" :args "jj rebase -b explore/x -d main"}]]
    (with-redefs [stages/session-stack (fn [& _] two-layer-stack)
                  layers/staleness (fn [_] {:since-op "77aa00" :moved-by moved-by})
                  agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2 :reviewed-at "THENREV"
                  :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]})]
        (is (= "77aa00" (get-in ctx [:drift :since-op])))
        (is (= moved-by (get-in ctx [:drift :moved-by]))
            "the command line that staled it is what tells a recurring rewriter apart")))))

(deftest a-merge-base-that-stops-resolving-mid-run-is-the-copy-going-stale
  ;; Round 2 died in 120ms on `jj could not resolve a merge base — cwd is not a
  ;; reviewable workspace`, four minutes after round 1 resolved the same base on
  ;; the same cwd, and the run ended :review-failed — "the reviewer broke".
  (let [refusal (ex-info "jj could not resolve a merge base — cwd is not a reviewable workspace"
                         {:reason :review-failed :step :merge-base :exit 1 :base "main"
                          :err "Error: The working copy is stale (not updated since operation 77aa00)."})]
    (with-redefs [layers/conflicted (fn [& _] [])
                  layers/resolve-rev (fn [& _] nil)
                  pass/merge-base (fn [& _] (throw refusal))
                  layers/staleness (fn [_] {:since-op "77aa00"})]
      (let [ctx ((:run stages/review-stage) {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2})]
        (is (= :workspace-drifted (:status ctx)))
        (is (= :stop (:control ctx)))
        (is (true? (get-in ctx [:drift :stale?])))
        (is (str/includes? (get-in ctx [:drift :recover]) "jj workspace update-stale")
            "the remedy, which a reviewer failure would never have named"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"merge base"
                            ((:run stages/review-stage)
                             {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1}))
          "on the first round no base has resolved yet, so nothing says the cwd ever was reviewable"))
    (with-redefs [layers/conflicted (fn [& _] [])
                  layers/resolve-rev (fn [& _] nil)
                  pass/merge-base (fn [& _] (throw refusal))
                  layers/staleness (fn [_] nil)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"merge base"
                            ((:run stages/review-stage)
                             {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2}))
          "a copy jj still answers for is not drift, and the refusal stands as it was"))))

(deftest a-round-whose-tree-did-not-move-fixes-normally
  (with-redefs [stages/session-stack (fn [& _] [])
                layers/descends-from? (fn [_ _] true)
                agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :reviewed-at "THENREV"
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (not= :workspace-drifted (:status ctx))))))

(deftest a-round-that-could-not-pin-the-tree-still-runs
  ;; The guard cannot become a failure of the thing it guards: an unpinnable
  ;; round proceeds exactly as it did before there was a check.
  (with-redefs [stages/session-stack (fn [& _] [])
                layers/descends-from? (fn [& _] (throw (ex-info "no jj here" {})))
                agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :reviewed-at nil
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (not= :workspace-drifted (:status ctx))))))

(deftest a-stale-copy-stops-the-stage-before-a-fixer-is-positioned-pin-or-none
  ;; Staleness needs no pin to be seen, and a round that could not pin one is
  ;; exactly the round whose jj was already refusing it.
  (with-redefs [stages/session-stack (fn [& _] two-layer-stack)
                layers/staleness (fn [_] {})
                layers/descends-from? (fn [& _] (throw (ex-info "never asked" {})))
                agent/launch! (launches/as-answer (fn [_] (throw (ex-info "no fixer should launch" {}))))]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2 :reviewed-at nil
                :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]})]
      (is (= :workspace-drifted (:status ctx)))
      (is (= {:now nil :stale? true} (dissoc (:drift ctx) :recover))
          "no revision to name on either side, and nothing pretending to be one")
      (is (str/includes? (get-in ctx [:drift :recover]) "jj workspace update-stale")
          "the one command that lifts it, since every other one fails the same way"))))

(deftest a-fixer-returning-to-a-moved-tree-is-copied-out-and-nothing-lands
  ;; The tree can move without going stale — somebody in the same workspace
  ;; checking out another commit — and then every jj call answers, for a tree
  ;; the stage no longer holds. The copy is taken first because the check is
  ;; the first thing that touches jj.
  (let [seen (atom [])]
    (with-redefs [stages/session-stack (fn [& _] two-layer-stack)
                  agent/launch! (launches/as-answer (fn [_] (swap! seen conj :fixer)
                                  {:num-turns 7 :tool-calls [{:op :read}] :result-text "fixed; suite green"}))
                  jj/current-change-id (fn [_] "seatchange")
                  layers/working-copy-patch (fn [_ _] (swap! seen conj :patch) "+fixed\n")
                  layers/staleness (fn [_] (swap! seen conj :guard) nil)
                  layers/descends-from? (fn [_ pin] (not= "seatchange" pin))
                  layers/resolve-rev (fn [_ _] "ELSEWHERE")
                  layers/land-fix! (fn [& _] (throw (ex-info "nothing may land" {})))
                  stages/working-copy-dirty? (fn [_] (throw (ex-info "nothing may be read" {})))
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      (let [home (fs/create-temp-dir {:prefix "nido-drift-home"})]
        (try
          (with-redefs [core/nido-root (constantly (str home))]
            (fs/create-dirs (cstate/run-dir "r1"))
            (let [ctx ((:run stages/fix-stage)
                       {:config {:cwd "/w" :run-id "r1"} :iter 2 :reviewed-at "THENREV"
                        :findings [{:handle "h-1" :id "a" :title "x" :disposition :fix
                                    :owner-layer "lower"}
                                   {:handle "h-2" :id "b" :title "y" :disposition :fix
                                    :owner-layer "upper"}]})]
              (is (= :workspace-drifted (:status ctx)))
              (is (= [:guard :fixer :patch :guard] @seen)
                  "the round's own guard, the fixer, its copy, then the check")
              (is (= [{:layer "upper" :handed ["h-2"]}] (:unattempted ctx)))
              (is (= "+fixed\n" (slurp (:patch (first (:stranded ctx))))))
              (is (= {:reviewed-at "THENREV" :now "ELSEWHERE"}
                     (dissoc (:drift ctx) :recover)))
              (is (str/includes? (get-in ctx [:drift :recover]) (:patch (first (:stranded ctx)))))
              (is (not (str/includes? (get-in ctx [:drift :recover]) "update-stale"))
                  "jj answered, so its remedy for refusing is not this stop's")))
          (finally (fs/delete-tree home)))))))

(defn- probe-workspaces!
  "A real three-layer jj stack — `sess--lower`, `sess--middle`, `sess--upper`
   over `main` — seen from two workspaces of one repo: `:work`, a secondary
   workspace parked on top of the stack the way a session worktree is, and
   `:elsewhere`, the repo's default workspace, standing in for whoever else
   shares it."
  []
  (let [root (fs/create-temp-dir {:prefix "nido-stale-fix"})
        home (str (fs/path root "repo"))
        work (str (fs/path root "work"))]
    (jj/jj! (str root) "git" "init" "repo")
    (spit (str (fs/path home "base.txt")) "base\n")
    (jj/jj! home "commit" "-m" "base")
    (jj/jj! home "bookmark" "create" "main" "-r" "@-")
    (doseq [l ["lower" "middle" "upper"]]
      (spit (str (fs/path home (str l ".txt"))) (str l "\n"))
      (jj/jj! home "commit" "-m" (str l " layer"))
      (jj/jj! home "bookmark" "create" (str "sess--" l) "-r" "@-"))
    (jj/jj! home "workspace" "add" "--name" "work" work)
    {:root (str root) :work work :elsewhere home}))

(defn- rewrite-main-from!
  "Change what `main` contains, from workspace `dir`. Everything above it is
   rebased, including every OTHER workspace's working-copy commit — whose files
   nobody updates, which is what leaves that workspace stale.

   `dir` is brought up to date first. The stage's own landings rewrite its
   working-copy commit too, so by the time a later fixer runs it is stale
   itself — the branch this reproduces went stale, was re-synced, and went
   stale again. Every step must succeed, or the test reproduces nothing."
  [dir]
  (doseq [args [["workspace" "update-stale"] ["new" "main"] :write ["squash" "--into" "main"]]]
    (if (= :write args)
      (spit (str (fs/path dir "outside.txt")) "from outside\n")
      (let [{:keys [exit err]} (apply jj/jj! dir args)]
        (when-not (zero? exit)
          (throw (ex-info (str "outside rewrite failed: " err) {:args args})))))))

(deftest a-workspace-that-goes-stale-under-a-fixer-stops-the-stage-with-what-it-has
  ;; review-1e4b6342 and review-ce58e5fa: a fixer returned a verified repair into
  ;; a working copy another operation had rewritten while it ran. The first run
  ;; read jj's refusal as "nothing written"; the second crashed under a hint
  ;; that could not run; in both, the edits went nowhere a later run could read.
  ;; Here the bottom layer's repair lands, the middle fixer is the one the
  ;; rewrite catches, and the top layer is never reached.
  (let [{:keys [root work elsewhere]} (probe-workspaces!)
        findings (mapv (fn [l] {:handle (str "h-" l) :id (str "h-" l) :disposition :fix
                                :owner-layer l :priority "P2" :file (str l ".txt") :line 1
                                :title (str "[P2] " l " is wrong")})
                       ["lower" "middle" "upper"])]
    (try
      (with-redefs [core/nido-root (constantly (str (fs/path root "home")))
                    stages/session-stack (fn [cwd base] (layers/stack cwd "sess" base))
                    agent/launch! (launches/as-answer (fn [{:keys [err-file]}]
                                    (let [l (second (re-find #"fix-(.+)-round-" err-file))]
                                      (spit (str (fs/path work (str l ".txt"))) (str "fixed " l "\n"))
                                      (when (= "middle" l) (rewrite-main-from! elsewhere))
                                      {:num-turns 19 :tool-calls [{:op :read}] :result-text (str "fixed " l "; suite green")})))]
        (fs/create-dirs (cstate/run-dir "r1"))
        (let [out ((:run stages/fix-stage)
                   {:config {:cwd work :base "main" :run-id "r1"} :iter 1
                    :reviewed-at (layers/resolve-rev work "@") :toc []
                    :findings findings})
              [s] (:stranded out)]
          (is (= :workspace-drifted (:status out)))
          (is (= ["lower"] (mapv :layer (:fixes out)))
              "the repair that landed before the move stays landed")
          (is (= [{:layer "upper" :handed ["h-upper"]}] (:unattempted out))
              "the layer the stop never reached, owed and named")
          (is (= ["middle" ["h-middle"] "fixed middle; suite green"]
                 [(:layer s) (:handed s) (:account s)])
              "the fixer the move caught is neither a landing nor a decline")
          (is (str/includes? (slurp (:patch s)) "+fixed middle")
              "its edits, copied out although jj refuses every command here")
          (is (= (cstate/run-dir "r1") (str (fs/parent (:patch s))))
              "in the run dir, beside the fixer's logs")
          (is (true? (get-in out [:drift :stale?])))
          (is (str/includes? (get-in out [:drift :recover]) "jj workspace update-stale"))
          (is (str/includes? (get-in out [:drift :recover]) (:patch s))
              "the recovery names where the edits are, since the update takes
               them off the disk")
          (is (= "fixed middle\n" (slurp (str (fs/path work "middle.txt"))))
              "and nothing the stage did after the move touched the files")))
      (finally (fs/delete-tree root)))))

;; ---- what an aborted round leaves behind ---------------------------------

(deftest salvaged-statuses-converge-a-layer-that-read-and-reported-nothing
  ;; A reviewer that read a manifest and found nothing has issued a clean bill
  ;; on that exact patch, and a sibling's billing quota does not retract it.
  ;; Recording it is what stops the next run re-paying for a review that already
  ;; happened — one round threw away two finished layer reviews, 265,708 codex
  ;; tokens between them, because the third reviewer could not be launched.
  (let [out (stages/salvaged-statuses
             [{:target {:label "a" :patch-hash "h-a"} :findings []}
              {:target {:label "b" :patch-hash "h-b"} :findings [{:title "a bug"}]}])]
    (is (= [["a" :converged] ["b" :partial]]
           (map (fn [[t s]] [(:label t) s]) out))
        "a target that reported something is re-reviewed; only the quiet one
         may be skipped")))

(deftest salvaged-statuses-never-converge-the-composition-target
  ;; It converges on `nothing anywhere is open`, and a round that lost a
  ;; reviewer cannot know that — the target nobody read is exactly the one that
  ;; might have had something for it.
  (is (= [["stack" :partial]]
         (map (fn [[t s]] [(:label t) s])
              (stages/salvaged-statuses
               [{:target {:label "stack" :patch-hash "h-s" :stack? true} :findings []}])))))

(deftest salvaged-statuses-record-nothing-about-a-patch-nobody-read
  ;; Convergence is a memory of content having been reviewed. An empty patch has
  ;; no content to remember, and an entry keyed on nil is a claim about every
  ;; patch and about none.
  (is (= [] (stages/salvaged-statuses
             [{:target {:label "a" :patch-hash "h-a"} :status :nothing-to-review
               :findings []}
              {:target {:label "b" :patch-hash nil} :findings []}]))))

(deftest an-aborted-fan-out-records-the-reviews-it-already-paid-for
  ;; The stage has no round after it — the engine short-circuits on the throw —
  ;; so this is the last point at which anything can be kept. Before, the whole
  ;; round evaporated: the cache file kept the previous round's mtime and a
  ;; re-run after the quota reset re-reviewed every layer from scratch.
  (let [written (atom nil)
        events  (atom [])]
    (with-redefs [layers/patch-hash    (fn [_ from to] (str "h-" from "-" to))
                  pass/merge-base     (fn [& _] "FORK")
                  layers/resolve-rev   (fn [& _] "AT")
                  layers/brief         (fn [& _] nil)
                  pass/changed-files  (fn [& _] [])
                  stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                  {:bookmark "s--b" :slug "b" :tip "cB"}])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  cache/read-cache     (fn [& _] {})
                  cache/write!         (fn [_ _ c] (reset! written c) true)
                  pass/review!        (fn [{:keys [label]}]
                                         (if (= "b" label)
                                           (throw (ex-info "You've hit your usage limit."
                                                           {:reason :reviewer-unavailable}))
                                           {:status nil :findings [] :manifest "x"}))]
      (let [thrown (try ((:run stages/review-stage)
                         {:config {:cwd "/w" :base "main" :run-id "r"
                                   :emit #(swap! events conj %)}
                          :iter 2 :history []})
                        nil
                        (catch clojure.lang.ExceptionInfo e e))
            entries (vals @written)]
        (is (= :reviewer-unavailable (:reason (ex-data thrown)))
            "the round still fails — salvaging is not swallowing")
        (is (= [["a" :read-once] ["stack" :read-once]]
               (sort (map (juxt :label :status) (filter #(= :read-once (:status %)) entries))))
            "layer a and the composition each read their patch and reported
             nothing, so a re-run has the readings it already paid for and needs
             only the second — the composition is paired on its reading, though
             an aborted round never grants it convergence")
        (is (= #{"a" "stack"} (set (map :label entries)))
            "the layer nobody reviewed is not recorded at all")
        (is (= 2 (:round (first (filter #(= "a" (:label %)) entries))))
            "stamped with the round it was reviewed in, like any other entry")
        (is (some #(and (= :target-moved (:event %)) (= "b" (:label %))
                        (= "error" (:status %)))
                  @events)
            "the report names the reviewer that died, not just the phase — an
             aborted round used to leave every unfinished row reading `running`")))))

(deftest an-aborted-fan-out-keeps-the-failed-reviewer-s-last-line
  (with-redefs [layers/patch-hash    (fn [_ from to] (str "h-" from "-" to))
                pass/merge-base     (fn [& _] "FORK")
                layers/resolve-rev   (fn [& _] "AT")
                layers/brief         (fn [& _] nil)
                pass/changed-files  (fn [& _] [])
                stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                {:bookmark "s--b" :slug "b" :tip "cB"}])
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                stages/layer-briefs (fn [_ _] [])
                stages/discover-design-record (fn [_] nil)
                stages/prior-open    (fn [_] nil)
                stages/standing-needs (fn [& _] nil)
                cache/read-cache     (fn [& _] {})
                cache/write!         (fn [& _] true)
                pass/review!        (fn [{:keys [label]}]
                                       (if (= "b" label)
                                         (throw (ex-info "codex review failed"
                                                         {:reason :review-failed
                                                          :last-line "ERROR: model stream closed"}))
                                         {:status nil :findings [] :manifest "x"}))]
    (let [round (:ctx (ex-data (try ((:run stages/review-stage)
                                     {:config {:cwd "/w" :base "main" :run-id "r"}
                                      :iter 1 :history []})
                                    nil
                                    (catch clojure.lang.ExceptionInfo e e))))]
      (is (= [["b" "ERROR: model stream closed"]] (mapv (juxt :label :last-line) (:failed round)))
          "the cause, onto the target the report rows as `error` — the ex-message only says it failed"))))

(deftest an-aborted-fan-out-ends-the-run-on-the-round-it-reached
  ;; The engine ends a run on the ctx a terminal throw carries, and without one
  ;; on the ctx the stage was handed — which holds no design, so a workstream
  ;; with one refused the run's :review entry, and no finding a surviving
  ;; reviewer returned, so a P1 at confidence 1.0 reached no report body.
  (let [u {:signal :usage-limit :message "You've hit your usage limit."}]
    (with-redefs [layers/patch-hash    (fn [_ from to] (str "h-" from "-" to))
                  pass/merge-base     (fn [& _] "FORK")
                  layers/resolve-rev   (fn [& _] "AT")
                  layers/brief         (fn [& _] nil)
                  pass/changed-files  (fn [& _] [])
                  stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                  {:bookmark "s--b" :slug "b" :tip "cB"}])
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  stages/discover-design-record (fn [_] {:seq 7 :claims []})
                  stages/prior-open    (fn [_] nil)
                  stages/standing-needs (fn [& _] nil)
                  cache/read-cache     (fn [& _] {})
                  cache/write!         (fn [& _] true)
                  pass/review!        (fn [{:keys [label]}]
                                         (case label
                                           "b" (throw (ex-info (:message u)
                                                               {:reason :reviewer-unavailable
                                                                :unavailable u}))
                                           "a" {:status nil :manifest "x"
                                                :findings [{:id "p1" :title "Pin the speech impl"
                                                            :file "a.clj" :line-start 3}]}
                                           {:status nil :findings [] :manifest "x"}))]
      (let [thrown (try ((:run stages/review-stage)
                         {:config {:cwd "/w" :base "main" :run-id "r"}
                          :iter 2 :history []})
                        nil
                        (catch clojure.lang.ExceptionInfo e e))
            data   (ex-data thrown)
            round  (:ctx data)]
        (is (= :reviewer-unavailable (:reason data)) "the round still ends on the failure")
        (is (= u (:unavailable data)) "carrying what the reviewer said, unread")
        (is (= 7 (get-in round [:design :seq]))
            "the design the reviewers were given — the one citation the :review
             entry may carry")
        (is (= [["Pin the speech impl" "a"]] (mapv (juxt :title :from-layer) (:findings round)))
            "what a surviving reviewer found, attributed to the layer that read it")
        (is (every? (complement :disposition) (:findings round))
            "and ruled on by nobody: no warden ran")
        (is (= ["b"] (mapv :label (:failed round)))
            "the target the round lost, so the report can still row it")
        (is (= #{"a" "stack"} (set (map (comp :label :target) (:reviews round)))))
        (is (= ["a" "b"] (mapv :label (:toc round))))
        (is (true? (:review-aborted? round))
            "marked, so the fold does not read the round as a check on the one
             before it")))))

(deftest a-layer-is-told-what-a-fixer-already-landed-on-it
  ;; :handed has recorded the join since it was added and no reviewer used it,
  ;; so nobody was ever asked whether a fix closed what it was handed — a swept
  ;; defect came back at the same window three rounds running.
  (let [history [{:iter 1
                  :fixes [{:layer "core" :commit "4d52d218" :handed ["h1"]
                           :account "fixed the enum check; V243 is untouched"}]
                  :findings [{:handle "h1" :id "aa11" :title "bad enum reaches the insert"
                              :sweep true}]}]
        [core wiring] (stages/with-fix-memory
                        [{:label "core"} {:label "wiring"}]
                        (stages/fix-outcomes history nil)
                        (mapv :findings history))
        [prior] (:prior-fixes core)]
    (is (= 1 (:round prior)))
    (is (= :landed (:outcome prior)))
    (is (= "4d52d218" (:commit prior)))
    (is (= [{:id "h1" :title "bad enum reaches the insert" :sweep true}] (:findings prior))
        "the words the fixer saw, from the round it saw them in")
    (is (= "fixed the enum check; V243 is untouched" (:account prior)))
    (is (nil? (:prior-fixes wiring)) "a layer no fixer touched is told nothing")))

(deftest a-repair-its-fixer-never-checked-is-marked-for-the-next-reviewer
  (let [history [{:iter 1
                  :fixes [{:layer "core" :commit "c1" :handed ["h1" "h2"]
                           :verified {:ran? false :stated? false}
                           :residual [{:id "h2" :evidence "left"}]}]
                  :findings [{:handle "h1" :title "one"} {:handle "h2" :title "two"}]}]
        [row] (stages/fix-outcomes history nil)]
    (is (= [{:id "h1" :title "one" :sweep false :unverified true}
            {:id "h2" :title "two" :sweep false :answer :residual}]
           (:findings row))
        "only what the fixer counts as repaired is unverified; a residual is owed already")))

(deftest the-warden-is-shown-the-accounts-of-every-layer-not-just-one
  ;; with-fix-memory keys accounts by the layer the fix landed on, so the
  ;; sentence a fixer is ordered to write about somewhere ELSE reaches only the
  ;; reviewer that cannot go there. The warden holds the file lists; it is the
  ;; one reader that can place a named path in another layer.
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 2 :findings [{:title "x"}]
        :history [{:iter 1
                   :fixes [{:layer "github-outcomes" :commit "44249c19" :handed ["h1"]
                            :account "siblings outside this change: deploy_hotfix.yml:211"}
                           {:layer "notion-lifecycle" :commit "11fcfa55" :handed ["h2"]
                            :account "the reopening sweep is unchanged"}]
                   :findings [{:handle "h1" :title "the recorder is skipped" :sweep true}
                              {:handle "h2" :title "the window is wrong"}]}]})
      (is (str/includes? @captured "deploy_hotfix.yml:211")
          "the account naming a path is what the warden is here to attribute")
      (is (str/includes? @captured "notion-lifecycle")
          "every layer's account, not the one whose reviewer would have got it anyway")
      (is (= 1 (count (re-seq #"deploy_hotfix\.yml:211" @captured)))
          "and once — the accounts used to ride along whole inside the pr-str of
           the round history, where nothing told the warden they were there"))))

(deftest a-class-already-swept-is-marked-with-the-rounds-that-swept-it
  ;; A sweep that comes back has disproved its own remedy, and only the run's
  ;; history says so. The fixer starts cold every round, so without this the
  ;; third sweep of one class is asked for in exactly the words of the first.
  (let [history [{:iter 2 :fixes [{:handed ["h1" "h2"]}]
                  :findings [{:handle "h1" :id "aa11" :sweep true}
                             ;; Two instances of one class in a single
                             ;; round: same-as folds both onto h1, and
                             ;; naming round 2 twice would read as two
                             ;; failed sweeps.
                             {:handle "h1" :id "aa12" :sweep true}
                             {:handle "h2" :id "bb22"}]}
                 {:iter 3 :fixes [{:handed ["h1"]}]
                  :findings [{:handle "h1" :id "cc33" :sweep true}]}]
        [repeat-of-h1 h2 fresh]
        (stages/with-sweep-memory
          [{:handle "h1" :id "dd44" :sweep true}
           {:handle "h2" :id "bb22" :sweep true}
           {:id "ee55" :sweep true}]
          history)]
    (is (= [2 3] (:swept-before repeat-of-h1))
        "the handle is what survives a rewording, so the class is what is matched, not the id")
    (is (nil? (:swept-before h2))
        "a class raised in an earlier round but never swept has had no remedy fail")
    (is (nil? (:swept-before fresh)))))

(deftest a-sweep-no-landed-fix-named-is-no-sweep
  ;; A round enters the history once its warden rules, so a round whose fixer
  ;; declined — or that the read-once hold ended before any fixer ran — is in it
  ;; holding a `:sweep` ruling nobody carried out.
  (let [history [{:iter 2 :findings [{:handle "h1" :id "aa11" :sweep true}]}
                 {:iter 3 :fixes [{:handed ["h2"]}]
                  :findings [{:handle "h1" :id "cc33" :sweep true}]}]]
    (is (nil? (:swept-before (first (stages/with-sweep-memory
                                      [{:handle "h1" :id "dd44" :sweep true}] history))))
        "telling a fixer its remedy already failed, when no fixer ever tried it,
         talks it out of the one remedy nobody has tested")))

(deftest a-run-that-has-swept-nothing-marks-nothing
  (let [findings [{:handle "h1" :sweep true}]]
    (is (= findings (stages/with-sweep-memory findings [])))
    (is (= findings (stages/with-sweep-memory
                      findings [{:iter 1 :findings [{:handle "h1"}]}])))))

(deftest the-fixer-is-told-when-its-sweep-is-a-repeat
  ;; :history is in scope at the fix-prompt call site and was rendered only to
  ;; the reviewer, so the one reader that could change the remedy was the one
  ;; never shown that the last remedy had failed.
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts]
                                  (reset! seen (:first-message opts))
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "no"}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 3
        :history [{:iter 2 :fixes [{:handed ["h1"]}]
                   :findings [{:handle "h1" :id "aa11" :sweep true}]}]
        :findings [{:id "bb22" :handle "h1" :title "x" :body "y"
                    :sweep true :disposition :fix}]})
      (is (str/includes? @seen "already swept in round 2")
          "the memory has to reach the prompt, not merely be derivable beside it"))))

(deftest the-fixer-is-told-what-its-own-round-settled
  ;; The rulings are in scope at the fix-prompt call site and reached only the
  ;; reviewer and the warden, so the one reader able to undo a decision was the
  ;; one never shown it. This round's own rulings are the case that matters: the
  ;; warden rules and the fixers run inside one round, and :history does not
  ;; hold the round until the fixes have landed.
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts]
                                  (reset! seen (:first-message opts))
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "no"}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1
        :findings [{:id "aa11" :title "the cue is read twice" :body "y"
                    :disposition :fix}
                   {:id "0f2ea8d2" :title "changelog contradicts the branch"
                    :disposition :deviation :of "the pre-branch turn-detection modes"
                    :file "recording.clj" :line-start 1 :line-end 24}]})
      (is (str/includes? @seen "ALREADY DECIDED")
          "a decision has to reach the prompt, not merely be derivable beside it")
      (is (str/includes? @seen "recording.clj:1-24")
          "a decision the fixer cannot locate is one it can only honour by accident")
      (is (str/includes? @seen "the pre-branch turn-detection modes"))
      (is (not (str/includes? @seen "[P1] changelog contradicts the branch"))
          "settled is not work: the same finding handed as both is a contradiction"))))

(deftest a-flat-branchs-fix-reaches-the-target-that-reviews-it
  ;; fix-plan groups an unlayered branch under nil and review-targets labels its
  ;; one target "stack". The two vocabularies meet only here, and matching on
  ;; the review label alone loses the memory in the commonest case there is.
  (let [history [{:iter 1 :fixes [{:layer nil :commit "c1" :handed ["h1"]}]
                  :findings [{:handle "h1" :title "the defect"}]}]
        [whole] (stages/with-fix-memory
                  [{:label "stack" :stack? true}] (stages/fix-outcomes history nil)
                  (mapv :findings history))]
    (is (= ["the defect"] (mapv :title (:findings (first (:prior-fixes whole)))))))

  (testing "and a stacked branch's composition target is not the flat one"
    (let [history [{:iter 1 :fixes [{:layer nil :commit "c1" :handed ["h1"]}]
                    :findings [{:handle "h1" :title "the defect"}]}]
          [whole] (stages/with-fix-memory
                    [{:label "stack" :stack? true :composition {:layers [{:label "core"}]}}]
                    (stages/fix-outcomes history nil)
                    (mapv :findings history))]
      (is (nil? (:prior-fixes whole))))))

(deftest a-run-with-no-landed-fix-changes-nothing
  (let [targets [{:label "core"}]]
    (is (= targets (stages/with-fix-memory targets (stages/fix-outcomes [] nil) [])))
    (is (= targets (stages/with-fix-memory
                     targets (stages/fix-outcomes [{:iter 1 :fixes [] :findings []}] {})
                     [[]])))))

(deftest fix-memory-does-not-move-the-cache-key
  ;; A value that changes every round folded into the key switches the cache
  ;; off rather than making it correct.
  (with-redefs [layers/patch-hash (fn [_ _ _] "SAMEPATCH")]
    (let [cold (first (stages/with-patch-hashes "/w" [{:label "core" :from "a" :to "b"}]))
          warm (first (stages/with-patch-hashes
                        "/w" [{:label "core" :from "a" :to "b"
                               :prior-fixes [{:round 1 :commit "c1"}]}]))]
      (is (= (:patch-hash cold) (:patch-hash warm))))))

(deftest the-reviewer-is-handed-what-a-fixer-landed-on-its-target
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [opts] (reset! seen opts)
                                  {:status :clean :findings []})]
      ((:run stages/review-stage)
       {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
        :history [{:iter 1 :fixes [{:layer nil :commit "c1" :handed ["h1"]}]
                   :findings [{:handle "h1" :title "the defect"}]}]})
      (is (= ["the defect"] (mapv :title (:findings (first (:prior-fixes @seen)))))
          "the memory reaches the reviewer, not only the target it was stamped on"))))

(deftest the-review-stage-reads-a-refusal-off-the-carry-not-the-history
  ;; The seam the whole channel hangs on. A round appends to :history only when
  ;; a fix LANDED, so a refused repair reaches the next round's reviewer through
  ;; :carry or through nothing — and a `with-fix-memory` that is right while the
  ;; call site passes it nothing is the same silence with more code.
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [opts] (reset! seen opts)
                                  {:status :clean :findings []})]
      ((:run stages/review-stage)
       {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
        :history []
        :carry {:rolled-back
                {nil {:layer nil :since 1 :conflicted ["lktsqrrn"]
                      :account "added the digest to all five contracts"
                      :findings [{:id "h1" :title "the digest is not in the contracts"}]}}}})
      (is (= [:refused ["lktsqrrn"]]
             ((juxt :outcome :conflicted) (first (:prior-fixes @seen))))
          "the reviewer about to read the unchanged code is the one reader that
           can turn a refused repair back into a finding"))))

(deftest the-review-stage-hands-the-reviewer-a-decline-off-the-carry
  ;; A decline leaves the patch byte-identical, so the reviewer who reads it
  ;; next is the one reader that can check the fixer's evidence against the
  ;; code — one such account held an integration test executed and the refusal
  ;; firing on the very case its finding described.
  (let [seen (atom nil)]
    (with-redefs [layers/patch-hash (fn [& _] nil)
                  pass/merge-base (fn [& _] "BASEREV")
                  pass/review! (fn [opts] (reset! seen opts)
                                  {:status :clean :findings []})]
      ((:run stages/review-stage)
       {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 4
        :history []
        :carry {:fixer-declines
                {nil {:layer nil :since 3
                      :reason "ran the integration test: 4 assertions, 0 failures"
                      :findings [{:id "h1" :title "a drag order reaches a single choice"}]}}}})
      (let [[prior] (:prior-fixes @seen)]
        (is (= :declined (:outcome prior))
            "the reader of the code the fixer argued about, told that it argued")
        (is (= "ran the integration test: 4 assertions, 0 failures" (:account prior))
            "with its evidence, put to the one reader that can check it against the code")))))

(deftest a-fixer-that-refuses-names-what-it-was-handed
  ;; :handed on the decline row for the same reason it is on a landed fix and on
  ;; an unattempted layer: the four lists are one account of every :fix ruling
  ;; the round held, and this was the row that named a layer and nothing else.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "the seam spans two layers"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :handle "h1" :title "x" :disposition :fix}]})]
      (is (= ["h1"] (:handed (first (:declined ctx))))))))

(deftest a-fixers-refusal-is-carried-to-the-next-round
  ;; A fixer that changes nothing leaves the finding at :fix, so the round after
  ;; it re-derives the same repair from a fresh session and puts it to a warden
  ;; that has never read the refutation the last fixer spent its turns building.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "Datastar binds $ to one global root"}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :handle "h1" :title "$ is not per element"
                            :disposition :fix}]})
          entry (get-in ctx [:carry :fixer-declines nil])]
      (is (= 2 (:since entry)))
      (is (= "Datastar binds $ to one global root" (:reason entry)))
      (is (= [{:id "h1" :title "$ is not per element"}] (:findings entry))
          "named by handle, as :handed is, so the two point at one finding"))))

(deftest a-repair-the-stack-refused-is-carried-to-the-next-round
  ;; The channel a decline already had, over the other thing a fixer can leave
  ;; behind. A rolled-back repair leaves the finding at :fix and the code
  ;; byte-identical, so without this the round after re-reads the same patch
  ;; cold: one did, and returned `correct` on a P2 whose repair had been
  ;; written and refused twenty minutes earlier.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "added the digest to all five contracts"}))
                stages/working-copy-dirty? (fn [_] true)
                stages/session-stack (fn [_ _] two-layer-stack)
                jj/jj! (jj-scripted [["xuspsuww"] [] []])]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                :findings [{:id "aa11" :handle "h1" :title "the digest is not in the contracts"
                            :sweep true :disposition :fix :owner-layer "lower"}
                           {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})
          entry (get-in ctx [:carry :rolled-back "lower"])]
      (is (= 2 (:since entry)))
      (is (= ["xuspsuww"] (:conflicted entry))
          "what the rebase collided with — the layer order is what has to move")
      (is (= "added the digest to all five contracts" (:account entry))
          "five minutes of the fixer's reading of an edit nobody can see again")
      (is (= [{:id "h1" :title "the digest is not in the contracts" :sweep true}]
             (:findings entry))
          "named by handle, as :handed is, so the carry and the report row point
           at one finding rather than at two spellings of it a round apart")
      (is (nil? (get-in ctx [:carry :rolled-back "upper"]))
          "the layer whose repair the stack took has nothing to carry"))))

(deftest the-next-rounds-reviewer-of-that-layer-is-told-the-repair-was-refused
  ;; The carry is only worth writing if it reaches the one reader that can act
  ;; on it. It cannot come off :history — a round appends there only when a fix
  ;; LANDED, which is exactly what did not happen.
  (let [[lower upper]
        (stages/with-fix-memory
          [{:label "lower"} {:label "upper"}]
          (stages/fix-outcomes
           []
           {:rolled-back
            {"lower" {:layer "lower" :since 1 :conflicted ["lktsqrrn"]
                      :account "added the digest to all five contracts"
                      :findings [{:id "h1" :title "the digest is not in the contracts"
                                  :sweep true}]}}})
          [])
        [prior] (:prior-fixes lower)]
    (is (= [:refused ["lktsqrrn"]] ((juxt :outcome :conflicted) prior))
        "the refusal travels with the row, so the reviewer is not left to infer
         from a missing commit that the repair is absent")
    (is (= "added the digest to all five contracts" (:account prior)))
    (is (= [{:id "h1" :title "the digest is not in the contracts" :sweep true}]
           (:findings prior))
        "the words the fixer saw, which is what a reviewer matches its own
         reading of those lines against")
    (is (nil? (:prior-fixes upper)) "a layer nothing was refused on is told nothing"))

  (testing "a layer that had one repair land and one refused gets both, in round order"
    (let [[core] (stages/with-fix-memory
                   [{:label "core"}]
                   (stages/fix-outcomes
                    [{:iter 2 :fixes [{:layer "core" :commit "c2" :handed ["h2"]}]
                      :findings [{:handle "h2" :title "the second"}]}]
                    {:rolled-back {"core" {:layer "core" :since 1 :conflicted ["x1"]
                                           :findings [{:id "h1" :title "the first"}]}}})
                   [])]
      (is (= [1 2] (mapv :round (:prior-fixes core)))
          "one list of what has already been tried here, oldest first")
      (is (= [:refused :landed] (mapv :outcome (:prior-fixes core)))
          "and each row says for itself whether the edit is in the range"))))

(deftest every-outcome-the-fix-stage-records-is-a-row-of-one-record
  ;; A reader handed a subset reasons from what it was not handed: a warden
  ;; wrote that no fixer account existed for a layer whose refused row held
  ;; one. One derivation makes what each reader sees a choice rather than an
  ;; accident of when its channel was wired.
  (let [rows (stages/fix-outcomes
              [{:iter 1 :fixes [{:layer "core" :commit "c1" :handed ["h1"]
                                 :account "guarded the insert"}]
                :findings [{:handle "h1" :id "aa11" :title "the insert is unguarded"}]}]
              {:rolled-back    {"wiring" {:layer "wiring" :since 2 :commit "f89f411b"
                                          :conflicted ["rzummpkt"]
                                          :account "made the gate connection-valued"
                                          :findings [{:id "h2" :title "the gate is boolean"
                                                      :sweep false}]}}
               :fixer-declines {"ui" {:layer "ui" :since 2
                                      :reason "the handler already refuses it"
                                      :findings [{:id "h3" :title "a drag order is taken"}]}}
               :fixer-launches {"api" [{:round 3 :handed ["h4"] :ran? false :exit-code 1}]}})]
    (is (= [[:landed "core" 1] [:declined "ui" 2] [:refused "wiring" 2] [:unstarted "api" 3]]
           (mapv (juxt :outcome :layer :round) rows))
        "all four, oldest round first, each saying which it is and whose")
    (is (= {:commit "f89f411b" :conflicted ["rzummpkt"]
            :account "made the gate connection-valued"}
           (select-keys (nth rows 2) [:commit :conflicted :account]))
        "a refusal keeps its commit: the judge can open it, and it is the whole
         of what `recover the repair at <commit>` needs")
    (is (= "the handler already refuses it" (:account (nth rows 1)))
        "a decline's argument sits where every other row keeps what its fixer said")
    (is (= [{:id "h4"}] (:findings (nth rows 3)))
        "a launch that never started names what it was handed by id — the
         launch record holds nothing else")
    (is (= 1 (:exit-code (nth rows 3))))
    (is (= [{:id "h1" :title "the insert is unguarded" :sweep false}] (:findings (first rows)))
        "a landed row names its findings by handle, as the carried ones do")))

(deftest a-reviewer-is-told-what-its-fixer-argued-and-not-what-never-started
  (let [[core] (stages/with-fix-memory
                 [{:label "core"}]
                 (stages/fix-outcomes
                  []
                  {:fixer-declines {"core" {:layer "core" :since 2
                                            :reason "the integration test passes as written"
                                            :findings [{:id "h1" :title "t"}]}}
                   :fixer-launches {"core" [{:round 1 :handed ["h0"] :ran? false}]}})
                 [])]
    (is (= [:declined] (mapv :outcome (:prior-fixes core)))
        "a decline moved nothing, so the reviewer of the unchanged patch is the
         one reader that can check the argument against the code — and a launch
         that never started wrote nothing, said nothing, and names its findings
         by ids this reader has never seen")))

(deftest a-layer-is-told-of-a-repair-that-landed-above-it-for-what-it-reported
  ;; The warden files a finding under the layer that owns it, and the layer that
  ;; reported it is still read at its own head, beneath the repair. Keyed on the
  ;; landing layer alone, that reviewer never heard of it: one run re-raised a
  ;; repaired defect a line lower and reworded, and another sent a fixer after
  ;; one that found the repair already in and wrote nothing.
  (let [history [{:iter 2
                  :fixes [{:layer "splice" :commit "c0815bd9" :handed ["b065c965" "324b4dd1"]
                           :account "close-session! records the continuation"}]
                  :findings [{:handle "b065c965" :id "b065c965" :from-layer "splice"
                              :title "advance the splice timeline without flooring"}
                             {:handle "324b4dd1" :id "324b4dd1" :from-layer "warden"
                              :title "carry the continuation through the collector"}]}
                 {:iter 3
                  :fixes [{:layer "splice" :commit "c44f0b4e" :handed ["09efe791"]}]
                  :findings [{:handle "324b4dd1" :id "be951974" :from-layer "lifecycle"
                              :title "preserve continuations in the recording collector too"
                              :disposition :closed :authority :false-positive}
                             {:handle "324b4dd1" :id "5d1c0a2e" :from-layer "stack"
                              :title "completed sessions drop their continuation"}
                             {:handle "09efe791" :id "09efe791" :from-layer "splice"
                              :title "advance splice boundaries by whole samples"}]}]
        [lifecycle middle splice whole]
        (stages/with-fix-memory
          [{:label "lifecycle"} {:label "middle"} {:label "splice"}
           {:label "stack" :stack? true :composition {:layers []}}]
          (stages/fix-outcomes history nil)
          (mapv :findings history))
        [prior & more] (:prior-fixes lifecycle)]
    (is (= [:landed true "splice" "c0815bd9" 2]
           ((juxt :outcome :above :layer :commit :round) prior))
        "the repair, marked as one that is not in this layer's range, and where
         it is instead")
    (is (nil? more) "and only the repair aimed at what this layer reported")
    (is (= ["324b4dd1"] (mapv :id (:findings prior)))
        "only the finding this layer raised: the other one that repair closed was
         never in its range, and the block says what it lists still is")
    (is (= "close-session! records the continuation" (:account prior))
        "the fixer's account is the only reading of the repair this reviewer gets")
    (is (nil? (:prior-fixes middle)) "a layer that reported none of it is told nothing")
    (is (= [[2 nil] [3 nil]] (mapv (juxt :round :above) (:prior-fixes splice)))
        "the layer the repairs landed on keeps them as its own, unmarked")
    (is (nil? (:prior-fixes whole))
        "the whole-stack pass reads every layer's repairs in its own range, so
         telling it one is out of range would be false")))

(deftest only-a-repair-landed-above-its-reporter-is-filed-under-it
  (testing "a repair on a lower layer is in the tree the reporter reads"
    (let [history [{:iter 1 :fixes [{:layer "lower" :commit "c1" :handed ["h1"]}]
                    :findings [{:handle "h1" :id "aa11" :from-layer "upper" :title "t"}]}]
          [_ upper] (stages/with-fix-memory
                      [{:label "lower"} {:label "upper"}]
                      (stages/fix-outcomes history nil)
                      (mapv :findings history))]
      (is (nil? (:prior-fixes upper)))))

  (testing "a refusal or a decline above moved nothing the reporter is not reading"
    (let [rounds [[{:handle "h1" :id "aa11" :from-layer "lower" :title "t"}
                   {:handle "h2" :id "bb22" :from-layer "lower" :title "u"}]]
          [lower] (stages/with-fix-memory
                    [{:label "lower"} {:label "upper"}]
                    (stages/fix-outcomes
                     []
                     {:rolled-back    {"upper" {:layer "upper" :since 1 :conflicted ["x1"]
                                                :findings [{:id "h1" :title "t"}]}}
                      :fixer-declines {"upper" {:layer "upper" :since 1 :reason "no"
                                                :findings [{:id "h2" :title "u"}]}}})
                    rounds)]
      (is (nil? (:prior-fixes lower))
          "the merged tree holds what the reporter reads, so there is nothing it
           cannot see from here"))))

(deftest the-review-stage-hands-a-lower-layer-the-repair-that-landed-above-it
  ;; The rows are only derivable if the call site hands over the rounds, and a
  ;; `with-fix-memory` that is right while it is handed none is the same
  ;; silence with more code.
  (let [seen (atom {})]
    (with-redefs [layers/patch-hash    (fn [& _] nil)
                  pass/merge-base     (fn [& _] "FORK")
                  pass/changed-files  (fn [& _] [])
                  stages/session-stack (fn [& _] [{:bookmark "s--lower" :slug "lower" :tip "cL"}
                                                  {:bookmark "s--upper" :slug "upper" :tip "cU"}])
                  layers/brief         (fn [& _] nil)
                  pass/review!        (fn [opts]
                                         (swap! seen assoc (:label opts) opts)
                                         {:status :clean :findings []})]
      ((:run stages/review-stage)
       {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
        :history [{:iter 1 :fixes [{:layer "upper" :commit "c1" :handed ["h1"]}]
                   :findings [{:handle "h1" :id "aa11" :from-layer "lower"
                               :owner-layer "upper" :title "the defect"}]}]})
      (is (= [[true "upper" ["the defect"]]]
             (mapv (juxt :above :layer (comp (partial mapv :title) :findings))
                   (get-in @seen ["lower" :prior-fixes])))
          "the reviewer that raised it, reading beneath the repair, is told"))))

(deftest a-carried-refusal-is-dropped-once-the-finding-is-settled
  ;; Same lifetime rule as a decline: the entry is about a finding, so it is
  ;; spent the moment that finding is answered. Held longer it would send the
  ;; next reviewer looking for a defect this round has just closed.
  (let [prior {"lower" {:layer "lower" :since 1 :conflicted ["x1"]
                        :findings [{:id "h1" :title "a"}]}}]
    (is (= prior (stages/carried-while-open prior [{:handle "h1" :disposition :fix}]))
        "handed back to a fixer is not an answer")
    (is (empty? (stages/carried-while-open
                 prior [{:handle "h1" :disposition :declined :because "shipping it"}]))
        "and a decision to ship it is")))

(deftest a-fixer-that-never-ran-carries-no-argument
  ;; Zero turns is a no-show, not a refutation. Carried, it would tell the next
  ;; warden a fixer argued something nobody ever said.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 0 :result-error? false :result-text ""}))
                stages/working-copy-dirty? (fn [_] false)
                jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (empty? (get-in ctx [:carry :fixer-declines]))))))

(deftest a-carried-decline-lives-exactly-as-long-as-the-finding-is-open
  (let [prior {"core" {:layer "core" :since 1 :reason "the bundle says otherwise"
                       :findings [{:id "h1" :title "a"} {:id "h2" :title "b"}]}}]
    (is (= [{:id "h2" :title "b"}]
           (:findings (get (stages/carried-while-open
                            prior [{:handle "h1" :disposition :declined :because "shipping it"}])
                           "core")))
        "half the batch answered leaves the other half still argued")
    (is (empty? (stages/carried-while-open
                 prior [{:handle "h1" :disposition :closed :authority "duplicate"}
                        {:handle "h2" :disposition :deviation :of "the claim"}]))
        "a layer whose every finding was settled drops out")
    (is (= prior (stages/carried-while-open prior [{:handle "h1" :disposition :fix}]))
        "a finding handed back to a fixer is not an answer to the argument")))

(deftest a-landed-fix-keeps-the-fixers-own-account
  ;; A repair and a blocked verification arrive in one message. Kept on the
  ;; decline branch alone, the second half of every such message was deleted —
  ;; one fixer reported that neither gate it was told to run could build a
  ;; classpath in that worktree, and it survived only in agent.log.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false
                                       :result-text "fixed; bb lint:comments cannot resolve a private dep"}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (fn [& _] {:out "cid-1" :err "" :exit 0})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (= "fixed; bb lint:comments cannot resolve a private dep"
             (:account (first (:fixes ctx))))))))

(deftest a-silent-fixer-adds-no-empty-account
  ;; An empty string on the row reads as a fixer that was asked and said
  ;; nothing, which is not what a missing result-text means.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text ""}))
                stages/working-copy-dirty? (fn [_] true)
                jj/jj! (fn [& _] {:out "cid-1" :err "" :exit 0})]
    (let [ctx ((:run stages/fix-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 2
                :findings [{:id "aa11" :title "x" :disposition :fix}]})]
      (is (not (contains? (first (:fixes ctx)) :account))))))

(deftest the-warden-reads-a-carried-decline-and-drops-it-once-it-has-answered
  (let [captured (atom nil)
        ruling "```json\n{\"decision\":\"stop\",\"reason\":\"r\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"declined\",\"because\":\"the bundle behaves as the fixer says\"}]}\n```"]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text ruling}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 2
                  :carry {:fixer-declines
                          {"core" {:layer "core" :since 1
                                   :reason "Datastar binds $ to one global root"
                                   :findings [{:id "aa11" :title "$ is not per element"}]}}}
                  :findings [{:id "aa11" :title "$ is not per element"}]})]
        (is (str/includes? @captured "Datastar binds $ to one global root")
            "the argument reaches the reader that can settle the finding")
        (is (empty? (get-in ctx [:carry :fixer-declines]))
            "and stops being carried the moment it has")))))

(deftest the-warden-is-shown-a-repair-the-stack-refused
  ;; A refused repair leaves no commit, so without its row the warden reads the
  ;; returning finding as one no fixer could move: one wrote that no fixer
  ;; account for the layer existed while the refused row held 2.6 KB of one.
  (let [captured (atom nil)
        ruling "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":[{\"id\":\"aa11\",\"disposition\":\"fix\",\"because\":\"b\"}]}\n```"]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text ruling}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 4
        :carry {:rolled-back
                {"resume-across-connections"
                 {:layer "resume-across-connections" :since 1 :commit "797b4fef"
                  :conflicted ["sptvtsxnvzzu"]
                  :account "repaired; recording_test.clj:453 now fails without it"
                  :findings [{:id "71ca41c9" :title "the first connection is guessed"}]}}}
        :findings [{:id "aa11" :handle "71ca41c9" :title "the first connection is guessed"}]})
      (is (str/includes? @captured "THE REPAIR WAS PUT BACK")
          "a refused repair reaches the reader that rules on its finding")
      (is (str/includes? @captured "recording_test.clj:453 now fails without it")
          "with the fixer's account, which is the evidence the repair exists")
      (is (str/includes? @captured "sptvtsxnvzzu")
          "and what it collided with, which is where the layer order is wrong"))))

(deftest a-verdict-against-a-superseded-design-record-is-not-a-standing-answer
  ;; The pass is asked whether THIS design survived. A verdict reached against
  ;; the record before it was superseded answered a different question, and
  ;; handing it back would have the judge defend a yardstick nobody is using.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] {:verdict :sound :design-seq 3 :seq 9})]
    (is (= 9 (:seq (stages/discover-prior-verdict "/w" {:seq 3}))))
    (is (nil? (stages/discover-prior-verdict "/w" {:seq 4})))
    (is (nil? (stages/discover-prior-verdict "/w" {}))
        "a design record with no seq is not a record any verdict could be about")))

;; ── The standing verdict's unanswered item, back into the loop ─────────────

(defn- ledger-of
  "A ledger holding one :design record at seq 3 and one verdict against it."
  [verdict]
  (fn [_ _ kind]
    (case kind
      :design         {:seq 3}
      :design-verdict verdict
      nil)))

(deftest a-standing-verdicts-unanswered-item-becomes-the-next-runs-question
  ;; The verdict pass runs after the loop returns, so nothing in the run that
  ;; produced one can act on it. Without this it is written, read back by
  ;; discover-prior-verdict, and dropped — which is how one item was named by
  ;; two consecutive verdicts of the same branch, both times as still unraised.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                ws/latest-entry (ledger-of {:verdict :strained :design-seq 3 :round 4
                                            :reason "the seam is under pressure"
                                            :unraised [{:where "turn.clj:40"
                                                        :what "close-turn! still tests (empty? open)"}]
                                            :needs "re-baseline the turn record"})]
    (is (= {:round 4 :verdict :strained
            :needs "- turn.clj:40 — close-turn! still tests (empty? open)"}
           (stages/standing-needs "/w" nil))
        "the located defects, and not the advice beside them"))

  (testing "advice alone is not a question a reviewer can answer in code"
    ;; One verdict's :needs became `The earlier outstanding item is unchanged`,
    ;; and ten reviewers were handed it as a thing to find.
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (ledger-of {:verdict :sound :design-seq 3 :round 2
                                              :reason "nothing moved"
                                              :needs "The earlier outstanding item is unchanged."})]
      (is (nil? (stages/standing-needs "/w" nil)))))

  (testing "a verdict that named nothing outstanding seeds nothing"
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (ledger-of {:verdict :sound :design-seq 3 :round 2
                                              :reason "implementation details"})]
      (is (nil? (stages/standing-needs "/w" nil))))))

;; ── A park a person answered, back to the reviewer ────────────────────────

(defn- parked-ledger
  "A ledger whose last review (seq 4) left one park open beside a fixed row,
   judged by a verdict at seq 5 that named nothing unraised, with `answers` after it."
  [answers]
  (let [review  {:seq 4 :kind :review
                 :open [{:id "56510786" :title "Persist the recommendation before appending the stop"
                         :where "/Users/me/w/src/nido/review/record.clj:11274"
                         :disposition :park :because "put! appends the original rec" :layer "stack"}
                        {:id "aaaa0000" :title "still owed" :where "src/nido/review/record.clj:9"
                         :disposition :fix :layer "stack"}]}
        verdict {:seq 5 :kind :design-verdict :verdict :strained :design-seq 3 :round 3
                 :reason "r" :unraised []}
        entries (into [{:seq 3 :kind :design} review verdict] answers)]
    {:latest  (fn [_ _ kind] (case kind :design {:seq 3} :design-verdict verdict :review review nil))
     :entries entries}))

(deftest a-park-a-person-has-answered-is-put-to-the-next-runs-reviewer
  ;; Once a person answers, prior-open stops carrying a park, and the verdict
  ;; carries only rows nobody raised. A park answered `take the repair` stood in
  ;; the code for three rounds of the next run with no reviewer asked about it.
  (let [{:keys [latest entries]} (parked-ledger [{:seq 6 :kind :blocker}
                                                 {:seq 7 :kind :blocker-answered}])]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry latest
                  ws/read-ws (fn [_ _] {:entries entries})]
      (let [{:keys [needs]} (stages/standing-needs "/w" ["src/nido/review/record.clj"])]
        (is (str/starts-with? needs "- src/nido/review/record.clj:11274 — Persist the recommendation")
            "located in the reviewer's own tree, not the warden's worktree")
        (is (str/includes? needs "put! appends the original rec")
            "with the warden's reading of what is wrong")
        (is (str/includes? needs "56510786"))
        (is (not (str/includes? needs "still owed"))
            "a row prior-open still carries is not handed twice"))
      (is (nil? (stages/standing-needs "/w" ["src/other.clj"]))
          "out of the range it is a silence, as any verdict row is")
      (is (seq (prompts/standing-needs-block (stages/standing-needs "/w" nil)))
          "and it reaches the reviewer through the verdict's own block")))

  (testing "a park nobody has answered stays the warden's and the person's"
    (let [{:keys [latest entries]} (parked-ledger [{:seq 6 :kind :blocker}])]
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                    ws/latest-entry latest
                    ws/read-ws (fn [_ _] {:entries entries})]
        (is (= [] (#'stages/answered-parks "/w" nil)))
        (is (nil? (stages/standing-needs "/w" nil)))))))

;; ── Which of a verdict's rows a reviewer can act on ────────────────────────

(deftest a-verdict-row-is-in-the-range-only-when-it-names-a-file-the-range-holds
  (let [files ["src/main/brian/ui/course_tab.clj" "test/brian/x_test.clj"]]
    (is (stages/in-files? files "course_tab.clj:879")
        "a judge abbreviates the path, and the abbreviation still names the file")
    (is (stages/in-files? files "src/main/brian/ui/course_tab.clj:879-881 (owner-selection)"))
    (is (stages/in-files? files "/Users/me/w/src/main/brian/ui/course_tab.clj:3")
        "an absolute path names the same file as the range's relative one")
    (is (not (stages/in-files? files "tab.clj:879"))
        "a bare substring is another file: matching it would hand a reviewer a row
         about code it never reads")
    (is (not (stages/in-files? files ".fukan/regionmodel/brian.clj:103")))
    (is (not (stages/in-files? files "the region model"))
        "a row naming no file is in no range")))

(deftest an-unraised-row-names-the-layer-that-wrote-its-line
  ;; Two layers touch one file. Placing by the file gives it to the higher one
  ;; whichever wrote the defect, so a report could not say which layer's reading
  ;; missed it.
  (let [dir  (str (fs/create-temp-dir {:prefix "nido-written-by"}))
        tip  #(str/trim (:out (jj/jj! dir "log" "--no-graph" "-r" "@-" "-T" "commit_id")))
        file (str (fs/path dir "src/s.clj"))]
    (try
      (jj/jj! dir "git" "init" ".")
      (fs/create-dirs (fs/path dir "src"))
      (spit file "base1\nbase2\nbase3\n")
      (jj/jj! dir "commit" "-m" "base")
      (let [base (tip)]
        (spit file "base1\nbase2\nbase3\na4\n")
        (jj/jj! dir "commit" "-m" "layer a")
        (let [a (tip)]
          (spit file "base1\nb2\nbase3\na4\n")
          (jj/jj! dir "commit" "-m" "layer b")
          (let [b     (tip)
                rows  [{:where "s.clj:4" :what "from a"}
                       {:where "src/s.clj:2-3 (f)" :what "from b"}
                       {:where "s.clj:1" :what "before the branch"}
                       {:where "other.clj:1" :what "in no range"}]
                final {:reviews [{:target {:label "a" :from base :to a}}
                                 {:target {:label "stack" :stack? true :from base :to "@"}}]
                       :skipped [{:label "b" :from a :to b}]}]
            (is (= [{:where "s.clj:4" :what "from a" :written-by "a"}
                    {:where "src/s.clj:2-3 (f)" :what "from b" :written-by "b"}
                    {:where "s.clj:1" :what "before the branch"}
                    {:where "other.clj:1" :what "in no range"}]
                   (stages/written-by dir final rows))
                "a skipped layer's line is its own, and a line the branch did not write is nobody's")
            (let [link (str dir "-link")]
              (try
                (fs/create-sym-link link dir)
                (is (= "a" (:written-by (first (stages/written-by link final rows))))
                    "reached through a symlink — a session home's worktree/ — the line is still blamed")
                (finally (fs/delete-if-exists link))))
            (is (= "stack"
                   (:written-by (first (stages/written-by
                                        dir {:reviews [{:target {:label "stack" :stack? true
                                                                 :from base :to "@"}}]}
                                        rows))))
                "a branch with no layers names the whole branch")
            (is (= rows (stages/written-by (str (fs/path dir "gone")) final rows))
                "a blame jj cannot give leaves the rows as they were"))))
      (finally (fs/delete-tree dir)))))

(deftest a-standing-row-about-a-file-the-branch-never-touches-is-not-a-reviewers-question
  ;; The reviewer is told out of range is a silence, so such a row could only
  ;; come back unraised and be copied forward as kept, run after run.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                ws/latest-entry (ledger-of {:verdict :sound :design-seq 3 :round 2
                                            :reason "r"
                                            :unraised [{:where "turn.clj:40" :what "in range"}
                                                       {:where ".fukan/regionmodel/brian.clj:103"
                                                        :what "outside it"}]})]
    (is (= "- turn.clj:40 — in range"
           (:needs (stages/standing-needs "/w" ["src/turn.clj"]))))
    (is (nil? (stages/standing-needs "/w" ["src/other.clj"]))
        "with nothing left in range there is nothing to seed")))

(defn- amended-ledger
  "A ledger whose design record is at seq 5, amended since the verdict at seq 4
   that judged the record at seq 3."
  [design verdict]
  (fn [_ _ kind]
    (case kind
      :design         (assoc design :seq 5)
      :design-verdict (assoc verdict :seq 4)
      nil)))

(deftest a-verdicts-unraised-rows-carry-across-an-amendment-that-does-not-name-them
  ;; A row is a defect at a line, not a judgment of the record. Dropped on every
  ;; amendment, the same located defects reappeared verdict after verdict with no
  ;; reviewer in between ever asked about them.
  (let [verdict {:verdict :sound :design-seq 3 :round 2 :reason "r"
                 :unraised [{:where "job/eduplaces_sync.clj:244" :what "two writes, no transaction"}
                            {:where "handlers/admin_sso_conflicts.clj:356" :what "no door"}]}
        design  {:shape "the admin door is decided per handler in admin_sso_conflicts.clj"}]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (amended-ledger design verdict)]
      (is (nil? (stages/discover-prior-verdict "/w" (assoc design :seq 5)))
          "the old JUDGMENT is still not a standing answer for the new record")
      (is (= [{:where "job/eduplaces_sync.clj:244" :what "two writes, no transaction"}]
             (:unraised (stages/across-amendment "/w" (assoc design :seq 5))))
          "only the row the amendment does not name: one it names may be what it re-decided")
      (is (= "- job/eduplaces_sync.clj:244 — two writes, no transaction"
             (:needs (stages/standing-needs "/w" ["src/brian/job/eduplaces_sync.clj"])))
          "and that row reaches the next run's reviewers"))
    (testing "a verdict against the current record is not an amendment's"
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                    ws/latest-entry (amended-ledger design (assoc verdict :design-seq 5))]
        (is (nil? (stages/across-amendment "/w" (assoc design :seq 5))))))
    (testing "an amendment naming every row carries nothing"
      (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                    ws/latest-entry (amended-ledger design verdict)]
        (is (nil? (stages/across-amendment
                   "/w" {:seq 5 :shape "eduplaces_sync.clj and admin_sso_conflicts.clj"})))))))

(deftest a-question-put-to-a-human-is-not-seeded-to-a-reviewer
  ;; :invalidated and :standing-challenged put their :needs to a person — that
  ;; is what makes them decisions, and parked-blocker already carries one to the
  ;; gate. Seeding it here too would have a reviewer raise, and a fixer patch,
  ;; the very question somebody was asked to answer.
  (doseq [v [:invalidated :standing-challenged]]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (ledger-of {:verdict v :design-seq 3 :round 1
                                              :reason "the invariant cannot hold"
                                              :needs "supersede the record"})]
      (is (nil? (stages/standing-needs "/w" nil))
          (str "a " (name v) " verdict is a decision, not a defect to review")))))

(deftest the-standing-item-reaches-every-reviewer-that-reads-code
  (let [[core wiring stack]
        (stages/with-standing-needs
          [{:label "core"} {:label "wiring"}
           {:label "stack" :stack? true :composition {:layers [{:label "core"}]}}]
          {:round 4 :verdict :strained :needs "the seam"})]
    (is (= "the seam" (:needs (:standing core))))
    (is (= "the seam" (:needs (:standing wiring))))
    (is (nil? (:standing stack))
        "the composition pass is asked whether the cut holds and is told not to
         report what the layer reviews hold — a defect at a line is exactly what
         it must not answer with"))

  (testing "and on a flat branch the whole-stack target is the only one there is"
    (let [[whole] (stages/with-standing-needs
                    [{:label "stack" :stack? true}]
                    {:round 4 :verdict :strained :needs "the seam"})]
      (is (= "the seam" (:needs (:standing whole))))))

  (testing "a run with no standing item changes nothing"
    (let [targets [{:label "core"}]]
      (is (= targets (stages/with-standing-needs targets nil))))))

(deftest the-standing-item-does-not-move-the-cache-key
  ;; It is the same string every round, so folding it into the key would switch
  ;; the cache off for a whole run rather than making it correct.
  (with-redefs [layers/patch-hash (fn [_ _ _] "SAMEPATCH")]
    (let [cold (first (stages/with-patch-hashes "/w" [{:label "core" :from "a" :to "b"}]))
          warm (first (stages/with-patch-hashes
                        "/w" (stages/with-standing-needs
                               [{:label "core" :from "a" :to "b"}]
                               {:round 4 :verdict :strained :needs "the seam"})))]
      (is (= (:patch-hash cold) (:patch-hash warm))
          "a target skipped on a converged hash is one whose code nobody claims
           changed, and the standing item says nothing about the code"))))

;; ── The last run's unmet obligations, back into this one ───────────────────

(defn- review-ledger
  "A ledger whose last :review entry holds `open`."
  [open]
  (fn [_ _ kind]
    (when (= :review kind) {:format :review-report :open open})))

(deftest the-last-runs-open-list-is-read-back
  ;; Every run writes it and, until this, no run read it — so a finding ruled
  ;; :fix and never repaired reached the next run through no channel at all.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (review-ledger
                                 [{:id "cc56069f" :layer "method-extraction"
                                   :title "Preserve tagged-literal identity"
                                   :where "core.clj:122" :disposition :fix}])]
    (is (= ["cc56069f"] (mapv :id (stages/prior-open "/w")))))

  (testing "a row an earlier run already inherited is not inherited again"
    ;; The carry is one hop by construction. A defect whose owning layer was
    ;; handed to a reviewer and still went unreported is not evidence enough to
    ;; hold the branch open for ever, and a stale one would otherwise block
    ;; every future run with no exit but a human.
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (review-ledger
                                   [{:id "a" :layer "core" :title "t" :disposition :fix}
                                    {:id "b" :layer "core" :title "u" :disposition :fix
                                     :inherited true}])]
      (is (= ["a"] (mapv :id (stages/prior-open "/w"))))))

  (testing "a row a fixer said belongs in another layer's file is carried past one hop"
    ;; review-d1b147e8: 278bef8b was confirmed real and declined only on
    ;; ownership, was inherited once, and lapsed to `clean` with the code unchanged.
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (review-ledger
                                   [{:id "b" :layer "core" :title "u" :disposition :fix
                                     :inherited true :belongs-in "org/domain.clj"}])]
      (is (= ["b"] (mapv :id (stages/prior-open "/w")))
          "the layer that reads it is not the one that may repair it, so quiet runs
           answer nothing")))

  (testing "a workstream with no review behind it seeds nothing"
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [& _] nil)]
      (is (empty? (stages/prior-open "/w"))))))

;; ── An inherited row is dated by the patch it was raised on ─────────────────

(deftest an-inherited-row-is-dated-by-the-run-and-patch-it-was-raised-on
  ;; ws-20261017-2af6e4: a park's :because was printed after a verdict refuted it,
  ;; and a warden counted parks about replaced code toward recurrence.
  (testing "a row the last run raised takes that entry and its layer's hash there"
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/last-review (fn [_ _] {:seq 71 :layers [{:label "core" :patch-hash "h1"}]
                                                :open [{:id "a" :layer "core" :title "t"
                                                        :disposition :park}]})]
      (is (= {:seq 71 :patch-hash "h1"} (:raised (first (stages/prior-open "/w")))))))
  (testing "a row carried from an earlier run keeps the date it was raised on"
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/last-review (fn [_ _] {:seq 75 :layers [{:label "core" :patch-hash "h2"}]
                                                :open [{:id "a" :layer "core" :title "t"
                                                        :disposition :park :inherited true
                                                        :raised {:seq 71 :patch-hash "h1"}}]})]
      (is (= {:seq 71 :patch-hash "h1"} (:raised (first (stages/prior-open "/w")))))))
  (testing "against this round's layers, a row says whether its layer moved"
    (let [rows    [{:id "a" :layer "core" :raised {:seq 71 :patch-hash "h1"}}
                   {:id "b" :layer "wiring" :raised {:seq 71 :patch-hash "w1"}}
                   {:id "c" :layer "core" :raised {:seq 71} :moved true}]
          targets [{:label "core" :patch-hash "h2"} {:label "wiring" :patch-hash "w1"}
                   {:label "stack" :stack? true :patch-hash "s"}]]
      (is (= [true false nil] (mapv :moved (stages/with-layer-moves rows targets)))
          "a hash unknown on either side says nothing, and drops what an earlier round said"))))

(deftest an-inherited-obligation-reaches-the-reviewer-of-its-own-layer
  (let [[core wiring stack]
        (stages/with-prior-open
          [{:label "core"} {:label "wiring"}
           {:label "stack" :stack? true :composition {:layers [{:label "core"}]}}]
          [{:id "a" :layer "core" :title "the extent reader" :disposition :fix}])]
    (is (= ["a"] (mapv :id (:prior-open core)))
        "matched on the label — a repair moves the patch a hash is taken over,
         so the hash cannot carry an obligation across the repair it asks for")
    (is (nil? (:prior-open wiring)) "a layer nothing is owed of is told nothing")
    (is (nil? (:prior-open stack))
        "the composition pass is asked whether the cut holds and told not to
         answer with a defect at a line"))

  (testing "a park is withheld: it is a question already put to a human"
    ;; parked-blocker carries it to the gate. A reviewer asked to re-report it
    ;; would have a fixer patch away the very question somebody is answering.
    (let [[core] (stages/with-prior-open
                   [{:label "core"}]
                   [{:id "p" :layer "core" :title "t" :disposition :park}])]
      (is (nil? (:prior-open core)))))

  (testing "a run with nothing inherited changes nothing"
    (let [targets [{:label "core"}]]
      (is (= targets (stages/with-prior-open targets []))))))

(deftest an-obligation-this-run-ruled-on-is-this-runs
  ;; Answered means RULED, not repaired: from the moment a reviewer raises it
  ;; again the run's own accounting decides what is owed, and carrying the
  ;; inherited copy beside it would count one defect twice.
  (let [inherited [{:id "a" :layer "core" :title "t"}
                   {:id "b" :layer "core" :title "u"}]]
    (is (= ["b"] (mapv :id (stages/unanswered-of
                            inherited
                            [[{:id "a" :title "t" :disposition :fix}]]))))
    (is (= ["a" "b"] (mapv :id (stages/unanswered-of inherited [[]]))))))

(deftest an-unanswered-obligation-denies-its-layer-the-irrevocable-mark
  ;; cache.clj states :converged is not granted by an agent and cannot be
  ;; revoked by one, so a layer that takes it while a known defect stands in it
  ;; is exempt from the code lane until somebody happens to edit the file.
  (let [core   {:label "core" :patch-hash "h1"}
        wiring {:label "wiring" :patch-hash "h2"}]
    (is (= [[core :partial] [wiring :converged]]
           (stages/deny-inherited-convergence
            [[core :converged] [wiring :converged]]
            [{:id "a" :layer "core" :title "t"}])))
    (is (= [[core :converged]]
           (stages/deny-inherited-convergence [[core :converged]] []))
        "nothing inherited is nothing to deny")))

(deftest a-quiet-round-over-an-unanswered-obligation-is-not-clean
  ;; The miss whole: the reviewer of the file holding an open :fix finding
  ;; returned no findings, and the run published that nothing was owed.
  (let [ctx {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
             :carry {:quiet-reads #{"h"}
                     :inherited-open [{:id "a" :layer "core" :title "t"}]}}]
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base  (fn [& _] "FORK")
                  cache/read-cache  (fn [& _] {})
                  cache/write!      (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry (review-ledger [{:id "a" :layer "core" :title "t"
                                                   :disposition :fix}])
                  pass/review! (fn [_] {:status nil :findings []})]
      (is (= :unresolved (:status ((:run stages/review-stage) ctx)))
          "a quiet round is evidence about what the reviewers read, never
           evidence that a defect somebody already ruled :fix has gone")

      (testing "and a round that answered it earns clean back"
        (is (= :clean
               (:status ((:run stages/review-stage)
                         (assoc ctx :history
                                [{:iter 1 :findings [{:id "a" :title "t"
                                                      :disposition :fix}]}])))))))))

(def ^:private a-landed-partial
  {nil {:layer nil :since 1 :commit "c1" :reason "narrowed the guard"
        :findings [{:id "d021e5fb" :title "the composers" :answer :partial
                    :evidence "date pickers and switches are still unguarded"}
                   {:id "9a" :title "disputed" :answer :disputed}]}})

(deftest a-quiet-round-holding-an-unruled-partial-goes-to-the-warden
  ;; review-b771fee0: a round whose reviewers were quiet skipped the warden while
  ;; the carry held a fixer's partial no warden had ruled on, so the run could
  ;; end on work nobody ruled on and no fixer was handed.
  (let [ctx {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
             :carry {:quiet-reads #{"h"} :fixer-declines a-landed-partial}}]
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base  (fn [& _] "FORK")
                  cache/read-cache  (fn [& _] {})
                  cache/write!      (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry (review-ledger [])
                  pass/review! (fn [_] {:status nil :findings []})]
      (let [out ((:run stages/review-stage) ctx)]
        (is (= [] (:findings out)))
        (is (nil? (:control out)) "the round goes on to its warden")
        (is (nil? (:status out))))
      (testing "and once a warden has been shown it, the quiet round ends as before"
        (is (= :stop (:control ((:run stages/review-stage)
                                (assoc-in ctx [:carry :fixer-declines nil :shown] 2))))))))
  (testing "only a partial or residual beside a landed edit is unruled work"
    (is (= [{:id "d021e5fb" :layer nil :answer :partial
             :evidence "date pickers and switches are still unguarded"}]
           (stages/unruled-residuals a-landed-partial)))
    (is (empty? (stages/unruled-residuals
                 (update a-landed-partial nil dissoc :commit)))
        "an argument for writing nothing is the warden's to answer, not open work")))

(def ^:private a-named-sibling
  {"core" {:layer "core" :since 1 :commit "c1"
           :siblings [{:where "src/ui/view.clj:42"
                       :evidence "the same unguarded read, in the ui layer"}]}})

(deftest a-quiet-round-holding-an-unshown-sibling-goes-to-the-warden
  ;; review-6e11524e, review-d3d19a5b, review-9c3bdadf: the last fix round named
  ;; a SIBLING in another layer, every round after it was quiet, so no warden
  ;; was shown the sibling and the run ended clean over open work.
  (let [ctx {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 2
             :carry {:quiet-reads #{"h"} :fixer-siblings a-named-sibling}}]
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base  (fn [& _] "FORK")
                  cache/read-cache  (fn [& _] {})
                  cache/write!      (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry (review-ledger [])
                  pass/review! (fn [_] {:status nil :findings []})]
      (let [out ((:run stages/review-stage) ctx)]
        (is (= [] (:findings out)))
        (is (nil? (:control out)) "the round goes on to its warden")
        (is (nil? (:status out)) "and may not publish clean over the sibling"))
      (testing "and once a warden has been shown it, the quiet round ends as before"
        (is (= :stop (:control ((:run stages/review-stage)
                                (assoc-in ctx [:carry :fixer-siblings "core" :shown] 2))))))))
  (is (= [{:layer "core" :where "src/ui/view.clj:42"
           :evidence "the same unguarded read, in the ui layer"}]
         (stages/unshown-siblings a-named-sibling)))
  (is (empty? (stages/unshown-siblings (assoc-in a-named-sibling ["core" :shown] 2)))
      "a sibling a warden was shown is the warden's to have placed or let stand"))

(deftest a-partial-the-warden-leaves-unruled-is-handed-to-the-next-fixer
  ;; review-f5fc8c57: three rounds running, a reviewer re-found what the fixer
  ;; before it had named as the unfinished part of its partial.
  (let [rounds  [[{:handle "d021e5fb" :id "x1" :title "the composers"
                   :disposition :fix :owner-layer "ui"}]]
        unruled (stages/unruled-residuals a-landed-partial)
        [f]     (stages/handed-residuals unruled [] rounds [])]
    (is (= ["d021e5fb" :fix "ui"] ((juxt :id :disposition :owner-layer) f)))
    (is (str/includes? (:because f) "date pickers and switches are still unguarded")
        "the next fixer reads what its predecessor left")
    (is (empty? (stages/handed-residuals unruled [{:id "d021e5fb" :disposition :closed}]
                                         rounds []))
        "a ruling on it is the warden's answer")
    (is (empty? (stages/handed-residuals unruled [] rounds [{:id "n" :handle "d021e5fb"}]))
        "one the round raised again is the raising finding's")))

(deftest an-inherited-row-naming-no-live-layer-is-placed-by-its-file
  ;; review-830f5aec read 33d8458e from an entry written with no :layer at all.
  ;; Grouped under nil it reached no reviewer and denied no layer its
  ;; convergence, while the run counted it open.
  (let [toc [{:label "resume-on-drop"     :files ["src/babel/speech.clj"]}
             {:label "resume-on-schedule" :files ["src/babel/schedule.clj"]}]
        {:keys [rows unplaced]}
        (stages/place-inherited
         "/w" toc
         [{:id "33d8458e" :title "t" :where "/w/src/babel/speech.clj:1342"}
          {:id "folded" :title "u" :layer "name-refused-resumption"
           :where "/w/src/babel/schedule.clj:10"}
          {:id "named" :title "v" :layer "resume-on-drop"
           :where "/w/src/babel/schedule.clj:3"}
          {:id "outside" :title "w" :layer "gone" :where "/w/vendor/lib.clj:1"}])]
    (is (= ["resume-on-drop" "resume-on-schedule" "resume-on-drop" "gone"]
           (mapv :layer rows))
        "no layer, or a folded one, goes by file; a live one stands; one that places
         nowhere keeps what it named")
    (is (= ["outside"] (mapv :id unplaced))
        "and is set apart, so the run can say so instead of counting it in silence"))

  (testing "a flat branch has one reviewer and every row is its"
    (is (= ["stack" "stack"]
           (mapv :layer (:rows (stages/place-inherited
                                "/w" []
                                [{:id "a" :title "t" :layer "resume-on-drop"}
                                 {:id "b" :title "u"}])))))))

(deftest a-row-owed-of-a-layer-the-stack-lost-reaches-the-layer-holding-its-file
  ;; review-830f5aec, through the stage: a row no layer label matched was handed
  ;; to no reviewer and denied no layer its convergence, and the run's 80 KB
  ;; report never named it.
  (let [handed  (atom {})
        written (atom nil)
        ledger  [{:id "33d8458e" :title "the drop path forgets the connection"
                  :where "/w/src/babel/speech.clj:1342" :disposition :fix}
                 {:id "e9" :title "a vendored copy" :where "/w/vendor/lib.clj:2"
                  :disposition :fix}]]
    (with-redefs [layers/patch-hash    (fn [_ _ to] (str "h-" to))
                  pass/merge-base     (fn [& _] "FORK")
                  stages/session-stack (fn [& _] [{:bookmark "s--drop" :slug "resume-on-drop" :tip "cA"}
                                                  {:bookmark "s--sched" :slug "resume-on-schedule" :tip "cB"}])
                  layers/brief         (fn [& _] nil)
                  pass/changed-files  (fn [_ _ to] (case to
                                                      "cA" ["src/babel/speech.clj"]
                                                      "cB" ["src/babel/schedule.clj"]
                                                      []))
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry      (review-ledger ledger)
                  cache/read-cache     (fn [& _] {})
                  cache/write!         (fn [_ _ c] (reset! written c) true)
                  conformance/reading (fn [& _] {:findings []})
                  pass/review!        (fn [{:keys [label prior-open]}]
                                         (swap! handed assoc label (mapv :id prior-open))
                                         {:status nil :findings []})]
      (let [round  #((:run stages/review-stage)
                     {:config {:cwd "/w" :base "main" :run-id "r"} :iter %1 :carry %2})
            quiet  (round 1 nil)
            again  (round 2 (:carry quiet))]
        (is (= ["33d8458e"] (get @handed "resume-on-drop"))
            "the reviewer of the file holding it is told what the last run left there")
        (is (= [] (get @handed "resume-on-schedule")))
        (is (= :partial (:status (get @written "h-cA")))
            "and that layer takes no convergence over it")
        (is (= :converged (:status (get @written "h-cB"))))
        (is (= :unresolved (:status again)))
        (is (= ["a vendored copy (/w/vendor/lib.clj:2) — left owed by the last review of this workstream"]
               (mapv :what (:unplaced again)))
            "a row no layer holds is named as the run's, rather than counted in silence")
        (is (= ["resume-on-drop" "resume-on-schedule"] (mapv :label (:toc quiet)))
            "a first quiet round carries the map too: its warden, handed none, is told
             the branch is flat and never asked which layer a promotion belongs to")))))

;; ── Evidence that a round moved the code ───────────────────────────────────

(deftest content-hashes-cover-the-targets-the-round-skipped
  ;; A layer left alone because it converged is still part of what the branch
  ;; holds. Read only over what was REVIEWED, the set would shrink the round a
  ;; layer starts hitting the cache and read as a change nobody made.
  (is (= #{"a" "b"}
         (stages/content-hashes [{:label "core" :patch-hash "a"}
                                 {:label "wiring" :patch-hash "b"}]))))

(deftest a-target-whose-patch-could-not-be-hashed-is-not-evidence
  (is (= #{} (stages/content-hashes [{:label "core" :patch-hash nil}]))
      "a round jj could not diff knows nothing, and nothing is not a change"))

(deftest a-round-whose-fixes-moved-the-branch-is-a-round-that-changed
  (is (stages/round-changed?
       {:iter 2 :patch-hashes #{"a992b884"}}
       [{:iter 1 :fixed-count 2 :patch-hashes #{"ad285eea"}}])
      "two repairs landed and the reviewers of this round read different code —
       the one case a repeated finding set must not be called a stall"))

(deftest a-round-whose-fixes-did-not-reach-the-branch-changed-nothing
  ;; The fixers ran and committed; the content they left is what the last round
  ;; already read. Commits are not progress.
  (is (not (stages/round-changed?
            {:iter 2 :patch-hashes #{"ad285eea"}}
            [{:iter 1 :fixed-count 2 :patch-hashes #{"ad285eea"}}]))))

(deftest a-round-that-landed-no-repair-changed-nothing
  (is (not (stages/round-changed?
            {:iter 2 :patch-hashes #{"a992b884"}}
            [{:iter 1 :fixed-count 0 :patch-hashes #{"ad285eea"}}]))
      "content that moved with no repair behind it is not the loop making
       progress — it is the worktree moving under the run"))

(deftest the-round-before-this-one-is-found-by-its-iter
  ;; `last` would answer with round 1 for a round-3 question whenever round 2
  ;; left no entry, comparing across two rounds of repairs and calling a stall
  ;; progress.
  (is (not (stages/round-changed?
            {:iter 3 :patch-hashes #{"b"}}
            [{:iter 1 :fixed-count 2 :patch-hashes #{"a"}}]))))

(deftest content-nobody-could-hash-leaves-the-stall-check-as-strict-as-it-was
  (is (not (stages/round-changed?
            {:iter 2 :patch-hashes #{}}
            [{:iter 1 :fixed-count 2 :patch-hashes #{"ad285eea"}}])))
  (is (not (stages/round-changed?
            {:iter 2 :patch-hashes #{"a992b884"}}
            [{:iter 1 :fixed-count 2 :patch-hashes #{}}]))))

(deftest a-round-stamps-what-its-reviewers-read-onto-the-ctx
  ;; What the next round compares against. Without it on the ctx there is no
  ;; second reading to take, and the fix stage has nothing to put in history.
  (with-redefs [layers/patch-hash (fn [_ _ to] (str "hash-" to))
                pass/merge-base (fn [& _] "BASEREV")
                pass/review! (fn [_] {:status :ok :findings [{:title "x" :file "a.clj"}]})]
    (let [out ((:run stages/review-stage)
               {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1})]
      (is (seq (:patch-hashes out)))
      (is (every? string? (:patch-hashes out))))))

;; ── the reviewer's invariant citation ───────────────────────────────────────

(deftest a-verbatim-citation-is-kept-and-a-paraphrase-is-demoted
  ;; The reviewer prompt tells a reviewer the field is checked against the list,
  ;; so something has to check it — a promise of a check no code performs buys
  ;; the compliance of whoever believed it and none of the guarantee. Same
  ;; failure this exists for as `uncited-invariant` one reader downstream: a
  ;; clause restated slightly wider is a DIFFERENT rule, and park ground (a)
  ;; turns on the citation.
  (let [design {:invariants ["a caller never holds a connection across a reconnect"]}
        out (#'stages/cite-invariants
             [{:id "a" :contradicts "a caller never holds a connection across a reconnect"}
              {:id "b" :contradicts "a caller must not keep a connection when reconnecting"}
              {:id "c"}]
             design)]
    (is (= "a caller never holds a connection across a reconnect"
           (:contradicts (first out)))
        "quoted from the list, so it stands")
    (is (nil? (:contradicts (second out)))
        "a paraphrase stops counting as a citation")
    (is (= "a caller must not keep a connection when reconnecting" (:miscited (second out)))
        "and is MOVED rather than dropped — the reading may be right where the
         quoting was sloppy, and the warden is the reader that can tell")
    (is (= {:id "c"} (nth out 2)) "a finding citing nothing is left alone")))

(deftest a-citation-survives-typographic-drift-in-what-the-reviewer-copied
  ;; Curly quotes, dashes and run lengths of whitespace are differences nobody
  ;; intended — `citation-text` normalises them for the warden's own citations
  ;; and this reads the same list through the same lens.
  (let [design {:invariants ["a caller never holds a connection - not across a reconnect"]}
        out (#'stages/cite-invariants
             [{:id "a" :contradicts "A caller never holds a connection — not   across a reconnect"}]
             design)]
    (is (some? (:contradicts (first out))))))

(deftest a-citation-against-a-workstream-with-no-invariants-cites-nothing
  (let [out (#'stages/cite-invariants [{:id "a" :contradicts "anything at all"}] nil)]
    (is (nil? (:contradicts (first out))))
    (is (= "anything at all" (:miscited (first out))))))

(deftest a-reviewer-cites-a-shared-model-claim-by-its-id
  (let [design {:model {:elements [{:id "db/pool" :sort :module}]
                        :claims   [{:id "no-held-connection" :about ["db/pool"]
                                    :statement "a caller never holds a connection across a reconnect"
                                    :evidence {:by :round}}]}}
        out (#'stages/cite-invariants
             [{:id "a" :contradicts "no-held-connection"}
              {:id "b" :contradicts "connection-never-held"}
              {:id "c" :contradicts "held-connection"}
              {:id "d" :contradicts "a caller never holds a connection across a reconnect"}]
             design)]
    (is (= "no-held-connection" (:contradicts (first out)))
        "the id the prompt asked for stands")
    (is (= "connection-never-held" (:miscited (second out)))
        "an id the design never named is moved, as a paraphrase is")
    (is (= "held-connection" (:miscited (nth out 2)))
        "part of an id names no claim")
    (is (= "a caller never holds a connection across a reconnect" (:miscited (nth out 3)))
        "nor does the claim's wording: a design that names its claims is cited by id")))

(deftest a-reviewer-is-handed-the-rounds-design
  ;; The wire itself. `fan-out-reviews` reads the record once per round — every
  ;; reviewer is judging one change against one design, so a second read could
  ;; only differ by racing an author editing the ledger mid-round, which would
  ;; put two reviewers of the same change on two yardsticks — and this is where
  ;; it reaches the reviewer.
  (let [seen (atom [])]
    (with-redefs [pass/review! (fn [m] (swap! seen conj (:design m))
                                  {:findings [] :status nil})]
      (#'stages/review-target!
       {:config {:cwd "/w" :run-id "r1"} :iter 1 :design {:invariants ["x"]}}
       {:label "lower" :from "a" :to "b"})
      (is (= [{:invariants ["x"]}] @seen)
          "the reviewer holds the design the round is judging against"))))

(deftest the-fixer-model-is-the-fixers-alone
  ;; The fixer is the one launch whose cost is dominated by generation —
  ;; measured over 81 launches its wall is 69% API time and 62% of what it
  ;; generates is thinking. The reviewers are codex and the warden answers in one
  ;; turn, so a model named here says nothing about how the branch was judged.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  lifecycle/session-from-cwd (fn [_] nil)
                  jj/jj! (jj-scripted [[] []])]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :base "main" :fixer-model "sonnet"} :iter 1
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}
                   {:id "bb22" :title "y" :disposition :fix :owner-layer "upper"}]})
      (is (= ["sonnet" "sonnet"] (mapv :model @launches))
          "every fixer of the round, and nothing else in the loop")))
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  lifecycle/session-from-cwd (fn [_] nil)
                  jj/jj! (jj-scripted [[] []])]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 1
        :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]})
      (is (= [nil] (mapv :model @launches))
          "unnamed, the launch is exactly what it was before the key existed"))))

;; ── How the diff review tells its findings apart ────────────────────────────

(deftest default-finding-key-is-the-handle-the-warden-filed-a-finding-under
  (is (= "h-7"
         (stages/default-finding-key {:file "a.clj" :line-start 4 :line-end 9
                                      :title "t" :priority 1 :handle "h-7"})))
  (is (= "h-7"
         (stages/default-finding-key {:file "moved.clj" :line-start 91
                                      :title "the same defect, said differently"
                                      :handle "h-7"}))
      "a restatement at a new place under a new title is one finding"))

(deftest default-finding-key-falls-back-to-the-diff-triple
  ;; A finding that never reached the warden has no handle. Falling back means
  ;; an unrecognised repeat, which costs a round; the alternative is every such
  ;; finding colliding on nil, which ends a run that was still working.
  (is (= ["a.clj" 4 "t"]
         (stages/default-finding-key {:file "a.clj" :line-start 4 :line-end 9
                                      :title "t" :priority 1}))))

(deftest record-findings-all-collide-under-the-diff-key
  ;; Why a record pipeline passes its own. Two unrelated record findings are
  ;; one key under the diff review's, so an uncapped record loop run on it would
  ;; stop on its second round no matter what the judge said.
  (is (= (stages/default-finding-key {:cites ["a"] :claim "one"})
         (stages/default-finding-key {:cites ["b"] :claim "two"}))))

;; ── Whether an amender wrote to the tree ────────────────────────────────────

(defn- a-jj-repo []
  (let [dir (str (fs/create-temp-dir {:prefix "nido-amend-tree"}))]
    (jj/jj! dir "git" "init" ".")
    (spit (str (fs/path dir "a.clj")) "a\n")
    dir))

(defn- transcript!
  "An agent transcript at `path` holding `calls` as tool_use blocks, in the stream-json claude writes."
  [path & calls]
  (spit path (str/join "\n" (for [c calls]
                              (json/generate-string
                               {:type "assistant"
                                :message {:content [(assoc c :type "tool_use")]}}))))
  path)

(deftest a-full-write-is-known-whatever-preceded-it
  ;; An edit whose old text the launch snapshot did not hold (a person changed the file) leaves
  ;; the path unknown — until a full Write states it whole again.
  (let [dir (str (fs/create-temp-dir))
        f   (str (fs/path dir "canvas/a.clj"))
        log (str (fs/path dir "t.log"))]
    (try
      (transcript! log
                   {:id "1" :name "Edit" :input {:file_path f :old_string "not there" :new_string "x"}}
                   {:id "2" :name "Write" :input {:file_path f :content "whole\n"}})
      (is (= {"canvas/a.clj" "whole\n"}
             (stages/amender-left {:transcript log :cwd dir :permitted ["canvas"]
                                   :before {"canvas/a.clj" "a\n"}})))
      (transcript! log
                   {:id "1" :name "Write" :input {:file_path f :content "whole\n"}}
                   {:id "2" :name "Edit" :input {:file_path f :old_string "not there" :new_string "x"}})
      (is (= {"canvas/a.clj" :nido.review.stages/unknown}
             (stages/amender-left {:transcript log :cwd dir :permitted ["canvas"]
                                   :before {"canvas/a.clj" "a\n"}}))
          "an edit the replay cannot make after it is still unknown")
      (finally (fs/delete-tree dir)))))

(deftest the-tree-reading-ignores-a-commit-that-leaves-the-tree-as-it-was
  ;; Two runs lost an amendment with @'s tree byte-identical either side of the
  ;; amend window: a caller's `jj commit` moved @'s parent, so `jj diff --git` —
  ;; @ against that parent — moved while nothing in the tree did.
  (let [dir (a-jj-repo)]
    (try
      (let [before (stages/working-copy-state dir)]
        (jj/jj! dir "commit" "-m" "a caller commits")
        (is (= (:identity before) (:identity (stages/working-copy-state dir)))
            "a commit is not a write, and must not read as one")
        (spit (str (fs/path dir "a.clj")) "b\n")
        (is (= ["a.clj"] (:moved (stages/amender-trespass
                                  {:before before :after (stages/working-copy-state dir)
                                   :cwd dir})))
            "an edit moves the tree, and names the path it moved"))
      (finally (fs/delete-tree dir)))))

(deftest a-tree-jj-cannot-read-is-unreadable-never-empty
  ;; A failed `jj diff` read as "" compared unequal to the other side, so a
  ;; round that could not look at the tree reported that the amender wrote to it.
  (let [dir (str (fs/create-temp-dir {:prefix "nido-not-a-repo"}))]
    (try
      (let [state (stages/working-copy-state dir)]
        (is (string? (:unreadable state)))
        (is (not (contains? state :entries)))
        (is (= [] (:attributed (stages/amender-trespass {:before state :after state :cwd dir})))
            "and nothing unreadable is held against an amender that wrote nothing"))
      (finally (fs/delete-tree dir)))))

(def ^:private before-tree {:identity "t1" :entries {"src/human.clj" "h1" "src/x.clj" "x1"}})

(defn- trespass [after & calls]
  (let [t (str (fs/create-temp-file {:suffix ".log"}))]
    (try
      (stages/amender-trespass {:before before-tree :after after :cwd "/w"
                                :transcript (apply transcript! t calls)})
      (finally (fs/delete-if-exists t)))))

(deftest a-path-somebody-else-moved-is-reported-not-attributed
  ;; The commonest misfire: a person, their agent, or an editor cache writes to
  ;; the live session worktree while the amender only reads and writes its answer
  ;; into the run dir.
  (let [t (trespass (assoc-in before-tree [:entries "src/human.clj"] "h2")
                    {:name "Bash" :input {:command "grep -n foo src/x.clj"}}
                    {:name "Write" :input {:file_path "/runs/r1/amend-round-1.edn"}})]
    (is (= ["src/human.clj"] (:moved t)))
    (is (= [] (:attributed t)))))

(deftest a-path-the-amender-pointed-a-tool-at-is-attributed
  (let [t (trespass (assoc-in before-tree [:entries "src/x.clj"] "x2")
                    {:name "Edit" :input {:file_path "/w/src/x.clj"}})]
    (is (= ["src/x.clj"] (:attributed t)))))

(deftest a-shell-command-convicts-nothing
  ;; A run lost a correct amendment because its amender ran `sed -n` and `grep -n` on
  ;; changelog.clj while the implementing session edited it: on a live worktree the amender reads
  ;; exactly the area the implementer writes. Its shell is confined to reads, so a command
  ;; naming a moved path is evidence of nothing.
  (let [moved (assoc-in before-tree [:entries "src/x.clj"] "x2")]
    (is (= [] (:attributed (trespass moved {:name "Bash" :input {:command "sed -n 730,775p src/x.clj"}})))
        "a read of a path somebody else moved is not a write")
    (is (= ["src/x.clj"] (:moved (trespass moved {:name "Bash" :input {:command "grep -n foo src/x.clj"}})))
        "and the move is still reported")))

(deftest a-write-that-came-back-an-error-convicts-nothing
  ;; A confined amender's Write outside its answer file is DENIED, and the transcript still
  ;; carries the tool_use. It wrote nothing; the error result says so.
  (let [t    (str (fs/create-temp-file {:suffix ".log"}))
        line (fn [e] (json/generate-string e))]
    (try
      (spit t (str/join "\n"
                        [(line {:type "assistant"
                                :message {:content [{:type "tool_use" :id "w1" :name "Write"
                                                     :input {:file_path "/w/src/x.clj"}}]}})
                         (line {:type "user"
                                :message {:content [{:type "tool_result" :tool_use_id "w1"
                                                     :is_error true :content "Permission denied"}]}})
                         (line {:type "assistant"
                                :message {:content [{:type "tool_use" :id "w2" :name "Edit"
                                                     :input {:file_path "/w/src/human.clj"}}]}})]))
      (let [r (stages/amender-trespass
               {:before before-tree :cwd "/w" :transcript t
                :after (-> before-tree (assoc-in [:entries "src/x.clj"] "x2")
                           (assoc-in [:entries "src/human.clj"] "h2"))})]
        (is (= ["src/human.clj"] (:attributed r))
            "a denied write is not the amender's; one with no error result, as when it was killed mid-write, is"))
      (finally (fs/delete-if-exists t)))))

(deftest the-amender-may-write-only-its-answer-and-permitted-dirs
  ;; The confinement is what makes attribution from write tools exact: nothing else the
  ;; amender can run writes a path. How a profile becomes rules — both spellings of a place
  ;; reached through a symlink among them — is the adapter's, and its tests pin it.
  (let [dir (str (fs/canonicalize (fs/create-temp-dir {:prefix "nido-amender-tools"})))]
    (try
      (let [{:keys [tools writable writable-files commands exact-commands]}
            (stages/amender-tools {:cwd dir :out-path (str dir "/run/amend-round-1.edn")
                                   :permitted ["canvas"] :check-cmd "bb nido:review:amend:check :file a.edn"})]
        (is (= :confined tools) "every call no rule admits is denied")
        (is (= [(str dir "/run/amend-round-1.edn")] writable-files) "its answer file")
        (is (= [(str dir "/canvas")] writable) "and the permitted dirs, nothing else")
        (is (= ["bb nido:review:amend:check :file a.edn"] exact-commands)
            "the check command exactly")
        (is (every? #(str/starts-with? % "jj --ignore-working-copy ") commands)
            "every jj read skips the snapshot: a snapshot writes the working-copy lock, which a read-only sandbox denies")
        (is (not-any? #(re-find #"^jj --ignore-working-copy (new|describe|squash)" %) commands)
            "and none of them writes"))
      (is (= [] (:exact-commands (stages/amender-tools {:cwd dir :out-path (str dir "/a.edn")}))))
      (finally (fs/delete-tree dir)))))

(deftest a-permitted-dir-moves-without-counting-against-the-amender
  (let [t (stages/amender-trespass {:before before-tree
                                    :after (assoc-in before-tree [:entries "canvas/strata.clj"] "c")
                                    :cwd "/w" :permitted ["canvas"]
                                    :transcript (transcript! (str (fs/create-temp-file))
                                                             {:name "Edit" :input {:file_path "/w/canvas/strata.clj"}})})]
    (is (= ["canvas/strata.clj"] (:permitted t)))
    (is (= [] (:attributed t)))))

(deftest with-the-tree-unreadable-only-a-file-writing-tool-convicts
  (let [gone {:unreadable "jj debug tree exited 1"}]
    (is (= [] (:attributed (trespass gone {:name "Bash" :input {:command "cat src/x.clj"}}))))
    (is (= ["src/x.clj"] (:attributed (trespass gone {:name "Write" :input {:file_path "/w/src/x.clj"}}))))
    (is (= "jj debug tree exited 1" (:unreadable (trespass gone))))))

;; ── What the last run left owed, in front of the warden ──────────────────────

(deftest an-inherited-row-is-answered-by-a-same-as-naming-it
  ;; A defect re-found under new wording got a new id, was fixed, and the row
  ;; it repeated was carried as owed beside the finding that repaired it.
  (let [inherited [{:id "a" :layer "core" :title "Apply the byte limit to errors"}
                   {:id "b" :layer "core" :title "u"}]]
    (is (= ["b"] (mapv :id (stages/unanswered-of
                            inherited
                            [[{:id "x" :handle "a" :title "Bound non-200 bodies"
                               :disposition :fix}]])))
        "the warden's same_as files the fresh finding under the row's id, and
         that is this run owning the defect")))

(deftest an-inherited-row-a-reviewer-answered-repaired-is-answered
  (let [inherited [{:id "a" :title "t" :answered {:by "core" :round 1 :evidence "x.clj:3"}}
                   {:id "b" :title "u"}]]
    (is (= ["b"] (mapv :id (stages/unanswered-of inherited [[]])))
        "an explicit, evidenced answer settles a row; silence still does not")))

(deftest a-reviewer-answer-counts-only-when-asked-and-evidenced
  (let [results [{:target {:label "core" :prior-open [{:id "a"} {:id "b"} {:id "c"}]}
                  :prior-open-answers [{:id "a" :status "repaired" :evidence "core.clj:12 bounds it"}
                                       {:id "b" :status "repaired" :evidence "  "}
                                       {:id "c" :status "still_present" :evidence "core.clj:40"}
                                       {:id "z" :status "repaired" :evidence "elsewhere"}]}]]
    (is (= {"a" {:by "core" :round 2 :evidence "core.clj:12 bounds it"}}
           (#'stages/reviewer-answers results 2))
        "`repaired` with nothing behind it is silence spelled as a word, a
         still_present is carried by the finding it comes with, and an id the
         target was never asked about is not this reviewer's to answer")))

(deftest an-answered-row-is-not-asked-again
  (let [[core] (stages/with-prior-open
                 [{:label "core"}]
                 [{:id "a" :layer "core" :title "t" :disposition :fix
                   :answered {:by "core" :round 1 :evidence "e"}}
                  {:id "b" :layer "core" :title "u" :disposition :fix}])]
    (is (= ["b"] (mapv :id (:prior-open core))))))

(deftest a-verdict-need-naming-a-park-is-not-put-to-a-reviewer
  ;; ws-20260923-31f9cf: the verdict's :needs named parked question 8fe6d19e,
  ;; the reviewer re-raised it, the warden ruled it fix, and a fixer wrote one
  ;; answer to a question a person was still being asked.
  (let [standing {:round 3 :verdict :sound
                  :needs "a human needs to decide the parked question (8fe6d19e)"}]
    (is (nil? (#'stages/unless-parked standing [{:id "8fe6d19e" :disposition :park}])))
    (is (= standing (#'stages/unless-parked standing [{:id "8fe6d19e" :disposition :fix}]))
        "only a park is a question somebody else is answering")
    (is (= standing (#'stages/unless-parked standing [])))))

(deftest the-warden-is-shown-the-last-runs-rows-parks-included
  ;; The warden saw only this run's parks, so a park re-raised from the last run
  ;; arrived with no history, was ruled fix, and cost a fixer and a round before
  ;; the recurrence brake parked it again.
  (let [captured (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! captured first-message)
                                  {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                   :result-text "```json\n{\"decision\":\"stop\",\"reason\":\"r\"}\n```"}))
                  stages/discover-design-record (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      ((:run stages/warden-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1
        :findings [{:id "f1" :title "x"}]
        :carry {:inherited-open [{:id "8fe6d19e" :title "Identity in Phase 1"
                                  :layer "core" :disposition :park :attempts 2}
                                 {:id "done" :title "Zqx already settled row" :disposition :fix
                                  :answered {:by "core" :round 1 :evidence "e"}}]}})
      (let [p @captured]
        (is (str/includes? p "LEFT OWED BY THE LAST RUN"))
        (is (str/includes? p "8fe6d19e  Identity in Phase 1")
            "under its own id, which is what a ruling or a same_as names")
        (is (str/includes? p "left park after 2 landed repairs")
            "with how the last run left it")
        (is (str/includes? p "last run 8fe6d19e")
            "and in the pool same_as points into")
        (is (not (str/includes? p "Zqx already settled row"))
            "a row a reviewer already answered is not a question any more")))))

(deftest a-warden-ruling-lands-on-an-inherited-row
  (letfn [(warden [json-findings]
            (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 1 :tool-calls [{:op :read}] :result-error? false
                                                 :result-text (str "```json\n{\"decision\":\"continue\",\"reason\":\"r\",\"findings\":"
                                                                   json-findings "}\n```")}))
                          stages/discover-design-record (fn [_] nil)
                          stages/project+ws-from-cwd (fn [_] nil)]
              ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 1
                :findings [{:id "f1" :title "x"}]
                :carry {:inherited-open [{:id "p1" :title "which layer owns the socket"
                                          :where "/w/core.clj:40" :layer "core"
                                          :disposition :park}
                                         {:id "q1" :title "left alone" :layer "core"
                                          :disposition :fix}]}})))]
    (let [ctx (warden "[{\"id\":\"f1\",\"disposition\":\"fix\"},{\"id\":\"p1\",\"disposition\":\"fix\",\"because\":\"answered on the ledger; now a repair\"}]")
          p1  (first (filter #(= "p1" (:id %)) (:findings ctx)))]
      (is (= :fix (:disposition p1)) "a ruling on a row makes it this round's work")
      (is (= ["/w/core.clj" 40 "core"] [(:file p1) (:line-start p1) (:owner-layer p1)])
          "at the row's own site, owned by the layer the row was placed on")
      (is (not-any? #(= "q1" (:id %)) (:findings ctx))
          "a row the warden said nothing about is not made fix by omission")
      (is (= ["q1"] (mapv :id (stages/unanswered-of (get-in ctx [:carry :inherited-open])
                                                    [(:findings ctx)])))
          "and it is the only row still unanswered"))
    (let [ctx (warden "[{\"id\":\"f1\",\"same_as\":\"p1\",\"disposition\":\"park\",\"because\":\"the same question\"}]")]
      (is (= "p1" (:handle (first (:findings ctx))))
          "a same_as naming the row files the fresh finding under the row's id")
      (is (contains? (get-in ctx [:carry :parks]) "p1")
          "and the park is carried as this run's, under that id"))))

(deftest a-park-does-not-cancel-the-second-reading
  ;; ws-20260922-14d73b: a run carrying a park ended clean on ONE reading of a
  ;; patch its fixer had rewritten, because the park held the target :partial and
  ;; only a :converged was ever paired.
  (let [core {:label "core" :patch-hash "h"}]
    (is (= [[core :read-once]] (stages/pair-quiet-readings [[core :partial]] #{} #{"h"}))
        "a first quiet reading is owed a second, whatever holds the target open")
    (is (= [[core :partial]] (stages/pair-quiet-readings [[core :partial]] #{"h"} #{"h"}))
        "and the second earns the reading, not the convergence the park withholds")
    (is (= [[core :partial]] (stages/pair-quiet-readings [[core :partial]] #{} #{}))
        "a reading that owed something is no quiet reading at all")
    (is (= [[core :partial]] (stages/pair-quiet-readings [[core :converged]] #{"h"} #{}))
        "nor is one that raised something new, even with nothing owed of its target")))

(deftest a-quiet-round-over-a-standing-park-is-not-clean
  ;; review-036204ac wrote `clean` with `reason.parked [08469cff]` in the same
  ;; report, and that `clean` is what the next run inherited.
  (let [ctx {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 3
             :carry {:quiet-reads #{"h"}
                     :parks {"08469cff" {:since 1 :title "who owns it" :owner-layer nil}}}}]
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base  (fn [& _] "FORK")
                  cache/read-cache  (fn [& _] {})
                  cache/write!      (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry (fn [& _] nil)
                  pass/review! (fn [_] {:status nil :findings []})]
      (is (= :unresolved (:status ((:run stages/review-stage) ctx)))
          "a run holding a question for a person cannot emit the loop's
           strongest nothing-owed signal"))))

(deftest an-inherited-park-is-carried-until-a-person-answers
  ;; Every park on ws-20260831-bee656 lived exactly two entries and reached no
  ;; blocker: the one-hop drop answered the question for the person.
  (let [open [{:id "p" :title "q" :disposition :park :inherited true}
              {:id "f" :title "d" :disposition :fix :inherited true}
              {:id "g" :title "e" :disposition :fix}]]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ kind]
                                    (when (= :review kind) {:seq 5 :open open}))]
      (with-redefs [ws/read-ws (fn [& _] {:entries [{:kind :review :seq 5}]})]
        (is (= ["p" "g"] (mapv :id (stages/prior-open "/w")))
            "an inherited defect has had its one hop; an inherited park has not"))
      (with-redefs [ws/read-ws (fn [& _] {:entries [{:kind :review :seq 5}
                                                    {:kind :blocker-answered :seq 7}]})]
        (is (= ["g"] (mapv :id (stages/prior-open "/w")))
            "a person answering after the entry that carried the parks answers
             them — including this run's own, which that blocker listed")))))

;; ── Routing a repair to a layer whose fixer may write it ────────────────────

(def ^:private fenced-toc
  "review ws-20260918-e2578e's shape: one file touched by layers 1, 2 and 3."
  [{:label "creation-step" :files ["src/handlers/dialogue.clj"]}
   {:label "oral-preview"  :files ["src/handlers/dialogue.clj" "src/preview.clj"]}
   {:label "mode-set-once" :files ["src/handlers/dialogue.clj" "src/mode.clj"]}])

(defn- ruling [overrides]
  (merge {:id "f1" :title "t" :file "/w/src/handlers/dialogue.clj"
          :disposition :fix :owner-layer "oral-preview" :because "caused here"}
         overrides))

(deftest a-fix-owned-below-a-layer-touching-its-file-goes-to-the-highest-toucher
  ;; The fixer of oral-preview is told dialogue.clj is layer 3's and may not
  ;; edit it; three rounds ruled it there anyway, and each was declined or
  ;; rolled back.
  (let [[f] (stages/within-the-fence "/w" fenced-toc [(ruling {})])]
    (is (= "mode-set-once" (:owner-layer f))
        "the only fixer the fence lets edit the file is the highest one touching it")
    (is (str/starts-with? (:because f) "caused here — moved up from oral-preview to mode-set-once")
        "the warden's reason survives, and the move says where it came from and why"))
  (testing "a relative path is read against the worktree, as the file lists are"
    (is (= "mode-set-once"
           (:owner-layer (first (stages/within-the-fence
                                 "/w" fenced-toc [(ruling {:file "src/handlers/dialogue.clj"})]))))))
  (testing "never down: an owner above every toucher was put there on purpose"
    (let [f (ruling {:file "/w/src/preview.clj" :owner-layer "mode-set-once"})]
      (is (= [f] (stages/within-the-fence "/w" fenced-toc [f])))))
  (testing "a layer nothing above touches the file of keeps it"
    (let [f (ruling {:file "/w/src/preview.clj"})]
      (is (= [f] (stages/within-the-fence "/w" fenced-toc [f])))))
  (testing "only a fix is work for a fixer; any other ruling is left as the warden made it"
    (let [f (ruling {:disposition :deviation})]
      (is (= [f] (stages/within-the-fence "/w" fenced-toc [f])))))
  (testing "no file, or no layers, places nothing"
    (let [f (ruling {:file nil})]
      (is (= [f] (stages/within-the-fence "/w" fenced-toc [f]))))
    (let [f (ruling {})]
      (is (= [f] (stages/within-the-fence "/w" [] [f]))))))

(deftest a-fix-is-fenced-by-where-its-repair-is-written-not-by-its-symptom
  ;; review-9c3bdadf round 2: the warden owned a finding cited in render.clj at
  ;; the layer owning the describer files its repair edits, the fence moved it to
  ;; the highest toucher of render.clj, and that fixer repaired nothing.
  (let [toc [{:label "described-anchors" :files ["src/describe.clj" "src/render.clj"]}
             {:label "highlight-tool"    :files ["src/render.clj"]}]
        f   {:id "b74a" :file "/w/src/render.clj" :disposition :fix
             :owner-layer "described-anchors" :because "the repair is in the describer"
             :repair-files ["/w/src/describe.clj"]}]
    (is (= [f] (stages/within-the-fence "/w" toc [f]))
        "the only toucher of the repair file keeps it")
    (testing "with no repair site named, the cited file is the one placed by"
      (is (= "highlight-tool"
             (:owner-layer (first (stages/within-the-fence
                                   "/w" toc [(dissoc f :repair-files)]))))))
    (testing "of several repair files, the highest toucher of any, so its fixer may edit them all"
      (let [[g] (stages/within-the-fence
                 "/w" toc [(assoc f :repair-files ["/w/src/describe.clj" "/w/src/render.clj"])])]
        (is (= "highlight-tool" (:owner-layer g)))
        (is (str/includes? (:because g) "touching /w/src/render.clj, where the repair is written"))))
    (testing "a repair file no layer touches moves nothing"
      (is (= [(assoc f :repair-files ["/w/src/new.clj"])]
             (stages/within-the-fence "/w" toc [(assoc f :repair-files ["/w/src/new.clj"])]))))))

(deftest a-wardens-repair-files-replace-the-reviewers
  (let [rule (fn [r] (first (stages/apply-rulings
                             [{:id "aa11" :title "t" :repair-files ["/w/reviewer.clj"]}]
                             [(merge {:id "aa11" :disposition :fix} r)] {})))]
    (is (= ["/w/warden.clj"] (:repair-files (rule {:repair-files ["/w/warden.clj"]})))
        "the warden read the stack map the reviewer never saw")
    (is (= ["/w/reviewer.clj"] (:repair-files (rule {:repair-files nil})))
        "a warden naming none leaves the reviewer's standing"))
  (is (= ["/w/a_test.clj"]
         (-> (str "```json\n{\"decision\":\"continue\",\"findings\":"
                  "[{\"id\":\"aa11\",\"disposition\":\"fix\","
                  "\"repair_files\":[\"/w/a_test.clj\",\"\"]}]}\n```")
             stages/parse-warden-decision :rulings first :repair-files))))

(deftest the-warden-stage-routes-its-fix-rulings-inside-the-fence
  ;; Through the stage, so a ruling the fix plan reads is the one routed: the
  ;; function existing is not the same as the warden's answer passing through it.
  (let [answer (json/generate-string
                {:decision "continue" :reason "one fix"
                 :findings [{:id "f1" :disposition "fix" :owner_layer "creation-step"
                             :because "caused in the creation step"}]})]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                         :result-text (str "```json\n" answer "\n```")}))
                  stages/discover-design-record (fn [_] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)]
      (let [ctx ((:run stages/warden-stage)
                 {:config {:cwd "/w" :run-id "r1"} :iter 1 :history []
                  :toc fenced-toc
                  :findings [{:id "f1" :title "t" :priority 1 :from-layer "oral-preview"
                              :file "/w/src/handlers/dialogue.clj" :line-start 3 :line-end 3}]})]
        (is (= "mode-set-once" (:owner-layer (first (:findings ctx))))
            "a repair ruled onto a fenced layer never reaches the fixer that would have to break the fence")))))

(deftest a-lower-fixers-account-reaches-the-fixer-whose-files-it-names
  (let [said [{:layer "voice-conduct" :handed 1
               :account "Still needed in voice_socket.clj (layer 10): build the outcome from ex-data."}
              {:layer "voice-recording" :handed 1 :account "Fixed. Nothing else."}]]
    (is (= ["voice-conduct"]
           (mapv :layer (stages/accounts-naming said ["src/voice/voice_socket.clj"])))
        "a fixer names a file as often by its name as by its path")
    (is (= ["voice-recording"]
           (mapv :layer (stages/accounts-naming
                         [{:layer "voice-recording" :account "edited src/voice/rec.clj"}]
                         ["src/voice/rec.clj"]))))
    (is (empty? (stages/accounts-naming said ["src/other.clj"]))
        "an account about somebody else's files is not handed over")
    (is (empty? (stages/accounts-naming said nil))
        "a layer with no file list is handed nothing")))

;; ── A delivered design is not a yardstick ───────────────────────────────────

(deftest a-design-a-merge-has-followed-is-not-offered-as-the-yardstick
  ;; A workstream whose design landed and whose branch then carried unrelated
  ;; work: four runs were judged against the landed record and each came back
  ;; :sound over files the design never names.
  (let [rows (fn [& kinds] (vec (map-indexed (fn [i k] {:kind k :seq (inc i)}) kinds)))]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (fn [_ _ _] {:seq 1 :shape "the door"})
                  ws/read-ws (fn [_ _] {:entries (rows :design :review :merged :review)})]
      (is (nil? (stages/discover-design-record "/w"))
          "its code is on main, so the diff under review is not what it describes")
      (is (= 1 (:seq (stages/delivered-design "/w")))
          "and the gate is told which record it declined"))
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (fn [_ _ _] {:seq 1 :shape "the door"})
                  ws/read-ws (fn [_ _] {:entries (rows :design :review)})]
      (is (= 1 (:seq (stages/discover-design-record "/w"))) "unlanded, it is the yardstick")
      (is (nil? (stages/delivered-design "/w"))))
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  standing/governing-design (fn [p w] (ws/latest-entry p w :design))
                  ws/latest-entry (fn [_ _ _] {:seq 1 :shape "the door"})
                  ws/read-ws (fn [_ _] (throw (ex-info "unreadable" {})))]
      (is (= 1 (:seq (stages/discover-design-record "/w")))
          "a ledger nobody can read shows no landing, so the design is not withheld"))))

;; ── A design that names none of the stack ───────────────────────────────────

(def ^:private data-privacy-design
  "ws-20260831-bee656's seq 45, reduced to what names the code."
  {:seq 45
   :shape "Transport reaches brian.domain.data-privacy through the door; brian.persistence.data-privacy owns every statement, and job/identity_cutover.clj still reads the approval table by name."
   :strata ["policy-row-level" "policy-resolution-level"]})

(def ^:private data-privacy-baseline
  {:read ["src/main/brian/database/data_privacy.clj"
          "src/main/brian/handlers/auth.clj:150-235"]})

(deftest named-locations-reads-the-places-a-design-and-its-survey-name
  (is (= #{"brian/domain/data_privacy" "brian/persistence/data_privacy" "job/identity_cutover"
           "src/main/brian/database/data_privacy" "src/main/brian/handlers/auth"}
         (stages/named-locations data-privacy-design data-privacy-baseline))
      "surveyed files with their line ranges dropped, namespaces as the paths they live at"))

(deftest a-design-naming-none-of-the-stack-is-standing-not-a-yardstick
  ;; The Organization-domains stack was judged four times against this record and
  ;; passed :sound with six data-privacy invariants "held".
  (let [domains ["src/main/brian/database/organization_domain.clj"
                 "src/main/brian/domain/organization/domains.clj"
                 "src/main/brian/handlers/admin_domains.clj"]
        item    (stages/off-yardstick data-privacy-design data-privacy-baseline domains)]
    (is (some? item) "a record about other code is flagged")
    (is (str/includes? (:what item) "entry 45") "naming the record it is about")
    (is (:why-no-finding item) "and saying why no fixer can act on it"))
  (is (nil? (stages/off-yardstick data-privacy-design data-privacy-baseline
                                  ["src/main/brian/domain/data_privacy/door.clj"
                                   "src/main/brian/database/organization_domain.clj"]))
      "one file under a namespace it names is enough: the record speaks to this stack")
  (is (nil? (stages/off-yardstick data-privacy-design data-privacy-baseline
                                  ["src/main/brian/handlers/auth.clj"]))
      "a file its baseline surveyed is covered")
  (is (nil? (stages/off-yardstick {:seq 1 :shape "one level, no names"} nil
                                  ["src/main/brian/anything.clj"]))
      "a record that names no place says nothing either way, so nothing is flagged")
  (is (nil? (stages/off-yardstick data-privacy-design data-privacy-baseline []))
      "an empty stack is off nothing"))

;; ── The last run's standing, carried ────────────────────────────────────────

(deftest the-last-runs-standing-is-carried-until-a-person-answers
  ;; ws-20260831-bee656 entry 59 said "the wrong design record was attached";
  ;; the quiet run after it wrote an entry with no :standing at all.
  (let [item {:what "the wrong design record was attached" :why-no-finding "a person checks"}]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ kind]
                                    (when (= :review kind) {:seq 5 :standing [item]}))]
      (with-redefs [ws/read-ws (fn [& _] {:entries [{:kind :review :seq 5}]})]
        (is (= [item] (stages/prior-standing "/w"))
            "a quiet run is no answer to an item addressed to a person"))
      (with-redefs [ws/read-ws (fn [& _] {:entries [{:kind :review :seq 5}
                                                    {:kind :blocker-answered :seq 7}]})]
        (is (= [] (stages/prior-standing "/w")) "a person answering after it ends the carry"))))
  (with-redefs [stages/project+ws-from-cwd (fn [_] nil)]
    (is (= [] (stages/prior-standing "/w")))))

(deftest an-escalating-round-repairs-only-what-no-park-holds
  ;; The escalation's parks are the question; a `fix` beside them is a defect the warden already
  ;; judged repairable alone. One ruled under a parked handle is the question's own subject.
  (let [launches (atom [])]
    (with-redefs [agent/launch! (launches/as-answer (fn [m] (swap! launches conj m)
                                  {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "done"}))
                  stages/working-copy-dirty? (fn [_] true)
                  stages/session-stack (fn [_ _] two-layer-stack)
                  jj/jj! (jj-scripted [[] []])]
      (let [ctx ((:run stages/fix-stage)
                 {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 3 :control :escalate
                  :carry {:parks {"h2" {:since 3 :owner-layer "upper"}}}
                  :findings [{:id "aa11" :handle "h1" :title "x" :disposition :fix :owner-layer "lower"}
                             {:id "bb22" :handle "h2" :title "y" :disposition :fix :owner-layer "upper"}
                             {:id "cc33" :handle "h2" :title "z" :disposition :park :owner-layer "upper"}]})]
        (is (= ["lower"] (fixers-run @launches)) "the parked subject's layer gets no fixer")
        (is (= [["h1"]] (mapv #(:handed %) (:fixes ctx))))
        (is (= :escalate (:control ctx)) "the round still ends on the question")
        (is (nil? (:status ctx)))
        (is (= 3 (count (:findings ctx))) "every ruling stays on the round for the report")))))

(deftest a-declined-repair-under-an-escalation-does-not-replace-it
  ;; A fixer saying no beside a design question leaves the question what the person is asked;
  ;; :fix-declined there would read as the whole story.
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-error? false :result-text "no"}))
                stages/working-copy-dirty? (fn [_] false)
                stages/session-stack (fn [_ _] two-layer-stack)
                jj/jj! (jj-scripted [[] []])]
    (let [plain {:config {:cwd "/w" :run-id "r1" :base "main"} :iter 2
                 :findings [{:id "aa11" :title "x" :disposition :fix :owner-layer "lower"}]}]
      (is (= :fix-declined (:status ((:run stages/fix-stage) plain))) "the same round, not escalating")
      (let [ctx ((:run stages/fix-stage) (assoc plain :control :escalate))]
        (is (nil? (:status ctx)))
        (is (= :escalate (:control ctx)))
        (is (seq (:declined ctx)) "the decline is still on the round, beside the question")))))

(deftest a-recut-waits-on-an-escalation
  (let [ctx {:config {:cwd "/w" :base "main"} :iter 2 :control :escalate
             :findings [{:id "a" :handle "h" :disposition :recut}]}]
    (with-redefs [stages/session-stack (fn [_ _] (throw (ex-info "reshape planned" {})))]
      (is (thrown? clojure.lang.ExceptionInfo ((:run stages/reshape-stage) (dissoc ctx :control)))
          "the probe: outside an escalation the stage reads the stack")
      (is (= ctx ((:run stages/reshape-stage) ctx)) "under one it leaves the cut alone"))))

(deftest repair-before-escalate-asks-for-an-unparked-fix
  (is (true? (stages/repair-before-escalate?
              {:findings [{:id "a" :disposition :fix}]})))
  (is (false? (stages/repair-before-escalate?
               {:carry {:parks {"a" {}}} :findings [{:id "a" :disposition :fix}]})))
  (is (false? (stages/repair-before-escalate?
               {:findings [{:id "a" :disposition :park} {:id "b" :disposition :declined}]}))))

(deftest owed-reading-is-a-round-sent-on-for-a-second-reading
  (is (= {:read-once ["lower" "stack"]}
         (stages/owed-reading {:control :next-round :read-once ["lower" "stack"]})))
  (is (nil? (stages/owed-reading {:control :continue :read-once ["lower"]}))
      "a round continuing to a repair owes the repair, which the cap does bound")
  (is (nil? (stages/owed-reading {:control :next-round}))))

(defn- diff-shaped-run
  "A diff-loop-shaped run: round 1 finds and repairs, every round after reads quiet and owes a
   second reading of `owes` until round `clean-at`, which ends :clean."
  [max-iters clean-at]
  (rloop/run-loop
   {:run-id "r" :max-iters max-iters :judged-after :warden
    :finding-key :id :owes-reading stages/owed-reading :repair-at-cap? true
    :pipeline [{:name :review
                :run (fn [c] (cond
                               (= 1 (:iter c))        (assoc c :findings [{:id "f"}])
                               (>= (:iter c) clean-at) (assoc c :findings [] :control :stop :status :clean)
                               :else (assoc c :findings [] :control :next-round :read-once ["lower"])))}
               {:name :warden :run (fn [c] (assoc c :control :continue))}
               {:name :fix :run (fn [c] (update c :history (fnil conj []) {:iter (:iter c) :fixed-count 1}))}]}))

(deftest a-cap-of-two-reaches-the-second-reading-of-a-repair
  ;; A run capped at 2 repaired four defects in round 1, read every layer quiet in round 2, and
  ;; ended :max-iters with nothing open: round 2 was the repaired layers' FIRST quiet reading.
  (is (= :clean (:status (diff-shaped-run 2 3)))
      "the round going back only to read again is not counted against the cap")
  (let [out (diff-shaped-run 2 99)]
    (is (= :owed-second-reading (:status out))
        "a cap that still falls on owed readings says so, not that findings were open")
    (is (= {:read-once ["lower"]} (:owed-reading out)))))

(deftest the-stack-delta-tells-a-layer-put-back-from-a-layer-moved-on
  ;; Watched: the previous run's domain went b435bc54→…→4e746c49 through fixes; this run had
  ;; domain back at b435bc54 and a new transport layer, visible only by joining two reports with
  ;; review-cache.edn. The cache holding the hash is what says 'put back' rather than 'changed'.
  (let [previous [{:label "persistence" :patch-hash "41e9434d"}
                  {:label "domain" :patch-hash "4e746c49"}
                  {:label "stack" :patch-hash "aaaa0000"}]
        targets  [{:label "persistence" :patch-hash "41e9434d" :index 1}
                  {:label "domain" :patch-hash "b435bc54" :index 2}
                  {:label "transport" :patch-hash "cccc0000" :index 3}
                  {:label "the branch" :stack? true :patch-hash "dddd0000"}]
        cache    {"b435bc54" {:status :partial :label "domain"}
                  "41e9434d" {:status :converged :label "persistence"}}
        delta    (stages/stack-delta previous targets cache)]
    (is (= {:added ["transport"] :removed ["stack"] :changed []
            :reverted [{:label "domain" :from "4e746c49" :to "b435bc54"}]}
           delta)
        "domain is at content an earlier reading saw, so it was put back, not moved on")
    (is (= "added transport · removed stack · reverted domain (4e746c49→b435bc54)"
           (stages/stack-delta-line delta)))
    (is (= {:added [] :removed [] :changed [{:label "domain" :from "4e746c49" :to "b435bc54"}] :reverted []}
           (stages/stack-delta [{:label "domain" :patch-hash "4e746c49"}]
                               [{:label "domain" :patch-hash "b435bc54"}] {}))
        "the same move with no reading of the new content behind it is a change")
    (is (= "unchanged" (stages/stack-delta-line (stages/stack-delta previous previous cache)))
        "nothing moved reads as nothing, not as an empty list of movements")))

(deftest layer-identities-keep-what-the-run-ended-over-in-stack-order
  (let [final {:reviews [{:target {:label "stack" :stack? true :patch-hash "s"}}
                         {:target {:label "domain" :index 2 :patch-hash "d2"}}
                         {:target {:label "unhashed" :index 3}}]
               :skipped [{:label "persistence" :index 1 :patch-hash "p1"}]}]
    (is (= [{:label "persistence" :patch-hash "p1"}
            {:label "domain" :patch-hash "d2"}
            {:label "unhashed"}]
           (stages/layer-identities final))
        "skipped layers count — they are part of what the branch held — and the composition pass does not")))

(deftest a-sibling-link-is-a-class-and-never-an-identity
  ;; same_as welds two findings into one defect, so a warden that saw a sibling
  ;; of a swept class had only two answers, and both were wrong: weld it, and
  ;; one defect is never fixed; leave it fresh, and the fixer is told to
  ;; enumerate a class that has already disproved enumeration.
  (let [rule (fn [m] (-> (str "```json\n{\"decision\":\"continue\",\"findings\":["
                              (json/generate-string (merge {:id "bb22" :disposition "fix"} m))
                              "]}\n```")
                         stages/parse-warden-decision :rulings first))]
    (is (= "aa11" (:sibling-of (rule {:sibling_of "aa11"}))))
    (is (nil? (:sibling-of (rule {:same_as "aa11" :sibling_of "aa11"})))
        "beside a same_as the finding already carries the earlier handle, and with it the class"))
  (let [[f g] (stages/apply-rulings [{:id "bb22" :title "t"} {:id "cc33" :title "u"}]
                                    [{:id "bb22" :disposition :fix :sibling-of "aa12"}
                                     {:id "cc33" :disposition :fix :sibling-of "zz99"}]
                                    {"aa12" "aa11"})]
    (is (= "bb22" (:handle f)) "a sibling keeps its own identity, so both defects stay open")
    (is (= "aa11" (:class-of f)) "the link resolves to the handle the class was filed under")
    (is (nil? (:class-of g))
        "an id this run never issued links nothing — an invented class would send a
         fixer the derive-from-the-source remedy for a class that was never swept")))

(deftest a-sibling-of-a-swept-class-is-told-to-sweep-again
  ;; The sibling a sweep left behind returned under a fresh handle in run after
  ;; run, so a memory keyed on handle alone never fired for it.
  (let [history [{:iter 1 :fixes [{:handed ["h1"]}]
                  :findings [{:handle "h1" :id "h1" :sweep true}]}
                 {:iter 2 :fixes [{:handed ["h2"]}]
                  :findings [{:handle "h2" :id "h2" :sweep true :class-of "h1"}]}]
        [sib sib-of-sib] (stages/with-sweep-memory
                           [{:handle "h3" :id "h3" :sweep true :class-of "h1"}
                            {:handle "h4" :id "h4" :sweep true :class-of "h2"}]
                           history)]
    (is (= [1 2] (:swept-before sib))
        "a class is every round that swept a member of it, not only the first")
    (is (= [1 2] (:swept-before sib-of-sib))
        "a link to a sibling resolves through it to the class, so the key does not
         depend on which member the warden happened to name")))

(deftest a-defect-a-swept-repair-wrote-inherits-that-sweep
  ;; The warden's identity call on one class drifted sibling, sibling, same over
  ;; three rounds. Which repair wrote a defect is already recorded, so this half
  ;; of the memory needs no identity call at all.
  (let [history [{:iter 2 :fixes [{:handed ["h1"]}]
                  :findings [{:handle "h1" :id "h1" :sweep true :owner-layer "figures"}]}]
        [made other-layer unswept-round]
        (stages/with-sweep-memory
          [{:handle "h5" :id "h5" :sweep true :introduced-by-round 2 :owner-layer "figures"}
           {:handle "h6" :id "h6" :sweep true :introduced-by-round 2 :owner-layer "pages"}
           {:handle "h7" :id "h7" :sweep true :introduced-by-round 1 :owner-layer "figures"}]
          history)]
    (is (= [2] (:swept-before made)))
    (is (nil? (:swept-before other-layer))
        "a repair on another layer did not write this; inheriting its sweep would
         tell a fixer a remedy failed that never touched its code")
    (is (nil? (:swept-before unswept-round)))))

(deftest a-class-link-cycle-does-not-hang-the-memory
  (let [history [{:iter 1 :fixes [{:handed ["a" "b"]}]
                  :findings [{:handle "a" :id "a" :sweep true :class-of "b"}
                             {:handle "b" :id "b" :sweep true :class-of "a"}]}]]
    (is (vector? (stages/with-sweep-memory [{:handle "c" :id "c" :class-of "a"}] history)))))

(def ^:private class-swept-twice
  "Two rounds each landed a swept repair of one member of a class: h1, then its
   sibling h2."
  [{:iter 1 :fixes [{:handed ["h1"]}]
    :findings [{:handle "h1" :id "h1" :sweep true :disposition :fix}]}
   {:iter 2 :fixes [{:handed ["h2"]}]
    :findings [{:handle "h2" :id "h2" :sweep true :disposition :fix :class-of "h1"}]}])

(deftest a-fix-on-a-class-swept-twice-is-escalated-not-fixed
  ;; review-76418572: the warden named the fourth member of one class and ruled
  ;; it `fix`, because its count was asked only before a park; seven members and
  ;; eleven rounds later the run ended clean with the design question unasked.
  (let [{[f] :findings escalated :escalated}
        (stages/with-repair-history
          [{:handle "h3" :id "h3" :disposition :fix :class-of "h2" :because "fix it"}]
          class-swept-twice)]
    (is (= :park (:disposition f)) "the class goes to a person, not a third fixer")
    (is (= {:class "h1" :members ["h1" "h2"]} (:repair-history f)))
    (is (str/includes? (:because f) "the class of h1 has 2 earlier swept members (h1, h2)")
        "the person is told the count the escalation rests on")
    (is (= 1 (count escalated)))))

(deftest a-class-below-the-count-is-fixed-as-ruled
  (let [ruled [{:handle "h3" :id "h3" :disposition :fix :class-of "h1"}]]
    (is (= ruled (:findings (stages/with-repair-history ruled (subvec class-swept-twice 0 1)))))))

(deftest a-member-closed-as-not-real-is-not-counted
  (let [history (conj class-swept-twice
                      {:iter 3 :findings [{:handle "h2" :id "h2" :disposition :closed
                                           :authority "false-positive"}]})]
    (is (nil? (stages/repair-history {:handle "h3" :class-of "h1"} history))
        "a defect that was never this code's is no evidence the design produces it")))

(deftest a-finding-with-no-link-or-mark-has-no-history-to-count
  ;; A recurrence under its own handle is ground (b)'s, counted in landed repairs.
  (is (nil? (stages/repair-history {:handle "h2" :id "h9"} class-swept-twice))))

(deftest a-repair-of-a-repair-written-defect-is-escalated
  ;; review-4aa6df82: a chain of repairs each writing the next defect was ruled
  ;; `fix` at every link because no park was in view.
  (let [history [{:iter 1 :fixes [{:handed ["g1"]}]
                  :findings [{:handle "g1" :id "g1" :disposition :fix :owner-layer "a"}]}
                 {:iter 2 :fixes [{:handed ["g2"]}]
                  :findings [{:handle "g2" :id "g2" :disposition :fix :owner-layer "a"
                              :introduced-by-round 1}]}]]
    (is (= {:made-by-repair-of "g2"}
           (stages/repair-history {:handle "g3" :introduced-by-round 2 :owner-layer "a"} history)))
    (is (nil? (stages/repair-history {:handle "g3" :introduced-by-round 2 :owner-layer "b"} history))
        "a repair on another layer did not write this defect")
    (is (nil? (stages/repair-history {:handle "g3" :introduced-by-round 1 :owner-layer "a"} history))
        "made by the repair of a defect the branch had before any fixer is one repair deep")))

(deftest a-settled-ruling-is-not-reopened-by-its-history
  (let [ruled [{:handle "h3" :id "h3" :disposition :declined :class-of "h2" :because "b"}]]
    (is (= ruled (:findings (stages/with-repair-history ruled class-swept-twice))))))

(deftest the-warden-round-escalates-on-a-met-repair-history
  (with-redefs [agent/launch! (launches/as-answer (fn [_] {:num-turns 3 :tool-calls [{:op :read}] :result-error? false
                                       :result-text (str "```json\n"
                                                         (json/generate-string
                                                          {:decision "continue" :reason "keep going"
                                                           :findings [{:id "h3" :disposition "fix"
                                                                       :sibling_of "h2" :sweep true}
                                                                      {:id "bb22" :disposition "fix"}]})
                                                         "\n```")}))
                stages/discover-design-record (fn [_] nil)
                stages/project+ws-from-cwd (fn [_] nil)]
    (let [ctx ((:run stages/warden-stage)
               {:config {:cwd "/w" :run-id "r1"} :iter 3
                :findings [{:id "h3" :title "a third member"} {:id "bb22" :title "unrelated"}]
                :history class-swept-twice
                :carry {:handles {"h1" "h1" "h2" "h2"}}})]
      (is (= :escalate (:control ctx)) "the warden's `continue` does not outrank a met history")
      (is (= :escalate (get-in ctx [:warden :decision])) "the report reads the round as escalated")
      (is (str/includes? (get-in ctx [:warden :reason]) "Escalated h3 on its repair history"))
      (is (contains? (get-in ctx [:carry :parks]) "h3") "the class is the question the person is asked")
      (is (= [:park :fix] (map :disposition (:findings ctx)))
          "the unrelated fix is still repaired before the run ends"))))

(deftest reviewers-are-handed-the-claims-a-sweep-was-ruled-for
  ;; Three instances of one break: a sweep was ruled, two siblings were raised
  ;; by no round, and only the post-run verdict found them.
  (let [design  {:shape "s"
                 :invariants ["every transport call reaches identity through its doors"
                              "identity queries are total over their inputs"]}
        history [{:iter 1
                  :findings [{:sweep true :disposition :fix
                              :because "breaks \"every transport call reaches identity through its doors\""}
                             {:sweep false :disposition :fix
                              :contradicts "identity queries are total over their inputs"}]}]]
    (is (= ["every transport call reaches identity through its doors"]
           (stages/swept-claims history design))
        "only a SWEPT ruling says the claim can fail at another site")
    (is (= [] (stages/swept-claims history nil)))
    (is (= [] (stages/swept-claims
               [{:iter 1 :findings [{:sweep true :disposition :fix
                                     :because "breaks \"transport reaches identity somehow\""}]}]
               design))
        "a paraphrase cites nothing, and a lens on a claim nothing broke spends every reviewer's attention")))

(deftest the-fixer-is-shown-the-design-it-repairs-against
  ;; Repairs that satisfied the one clause a ruling cited and broke an uncited
  ;; one in the same files were, run after run, where a later round's defect
  ;; came from — and the fixer had never been shown the record.
  (let [seen (atom nil)]
    (with-redefs [agent/launch! (launches/as-answer (fn [opts]
                                  (reset! seen (:first-message opts))
                                  {:num-turns 3 :tool-calls [{:op :read}] :result-error? false :result-text "no"}))
                  stages/working-copy-dirty? (fn [_] false)
                  jj/jj! (fn [& _] {:exit 0 :out "" :err ""})]
      ((:run stages/fix-stage)
       {:config {:cwd "/w" :run-id "r1"} :iter 1
        :design {:shape "s" :invariants ["search ranks blocks and returns passages"]
                 :strata ["domain" "ui"]}
        :findings [{:id "aa11" :handle "aa11" :title "x" :body "y" :disposition :fix}]})
      (is (str/includes? @seen "search ranks blocks and returns passages"))
      (is (str/includes? @seen "THE STRATA")))))

(deftest a-park-that-has-stood-too-long-ends-the-run-before-the-round-reads
  ;; Decided after the warden, a park whose staleness was certain at round
  ;; start still cost a full fan-out — and its fix rulings were then thrown away
  ;; to stop. A read-once round has no warden at all and went past it.
  (let [parks {"edc1d304" {:since 1 :title "who owns the cut"}
               "0b1deca4" {:since 3 :title "rebuild the index"}
               "c4c4c4c4" {:since 1 :kind :misplaced-cut :title "a cut question"}}]
    (is (nil? (#'stages/stood-too-long parks 3))
        "three rounds standing is not yet four")
    (is (= ["edc1d304"] (#'stages/stood-too-long parks 4))
        "round 4 opens with the round-1 park at its fourth round; a cut park never blocks")
    (with-redefs [stages/stack-conflicts (fn [& _] (throw (ex-info "the round must not read" {})))]
      (let [ctx (#'stages/run-review-stage {:config {:cwd "/w" :base "main"} :iter 4
                                            :carry {:parks parks}})]
        (is (= :unfixable (:status ctx)))
        (is (= ["edc1d304"] (:parks-stood ctx) (:unfixable ctx)))
        (is (not (:review-aborted? ctx))
            "the round before ran no repair, so reading nothing leaves nothing unchecked")))))

(deftest a-round-whose-park-stops-the-next-dispatches-no-repair
  ;; Round 5 repaired two findings, round 6 stopped on a round-3 park before it
  ;; read a line, and nothing ever reviewed the repairs (4e4595b3, 59716e6b).
  (let [parks    {"edc1d304" {:since 1 :title "who owns the cut"}}
        findings [{:id "aa11" :handle "aa11" :title "x" :disposition :fix}
                  {:id "bb22" :handle "bb22" :title "y" :disposition :recut
                   :kind :duplicated-across-layers :remedy :split :layers ["lower" "upper"]}]
        ctx      {:config {:cwd "/w" :base "main"} :iter 3 :control :continue
                  :carry {:parks parks} :findings findings}]
    (with-redefs [stages/session-stack (fn [& _] (throw (ex-info "nothing may be repaired" {})))]
      (let [out ((:run stages/reshape-stage) ctx)]
        (is (= :unfixable (:status out)))
        (is (= :stop (:control out)))
        (is (= ["edc1d304"] (:parks-stood out) (:unfixable out)))
        (is (= findings (:findings out))
            "the round's rulings are what the run hands on, owed")))
    (testing "a park that would not yet stand next round leaves the round to repair"
      (with-redefs [stages/session-stack (fn [& _] [])]
        (is (nil? (:status ((:run stages/reshape-stage)
                            (assoc ctx :iter 2 :findings [])))))))
    (testing "an escalating round is the run's last anyway, and keeps its repairs"
      (let [out ((:run stages/reshape-stage) (assoc ctx :control :escalate))]
        (is (nil? (:status out)))
        (is (= :escalate (:control out)))))))

(deftest a-layer-held-only-by-its-park-is-answered-from-the-park
  ;; ledger-entries sat at hash 5f810601 from R2 to R5 owing nothing but a
  ;; park, was read every round, and re-raised the parked defect three times
  ;; under three fresh ids for a warden to rule again.
  (let [parks {"0b1deca4" {:since 2 :owner-layer "ledger-entries" :title "rebuild the index"}}]
    (testing "which layers a park alone holds"
      (is (= #{"ledger-entries"}
             (#'stages/park-held-layers [{:id "a" :disposition :closed :owner-layer "surfaces"}]
                                      parks)))
      (is (= #{}
             (#'stages/park-held-layers [{:id "b" :disposition :fix :owner-layer "ledger-entries"}]
                                      parks))
          "a repair owed on the same layer is a reviewer's to check")
      (is (= #{}
             (#'stages/park-held-layers [] {"c" {:since 1 :owner-layer "ledger-entries"
                                               :kind :misplaced-cut}}))
          "a park that does not block holds nothing open, so it answers nothing either"))
    (testing "skipped while its patch is the one the park was read at"
      (let [targets [{:label "ledger-entries" :patch-hash "5f810601"}
                     {:label "surfaces" :patch-hash "aa"}
                     {:label "stack" :stack? true :patch-hash "5f810601"}]
            {:keys [review held]} (#'stages/answered-by-park {"ledger-entries" "5f810601"
                                                            "stack" "5f810601"}
                                                           targets)]
        (is (= ["surfaces" "stack"] (mapv :label review))
            "the composition is never answered by a park")
        (is (= [{:label "ledger-entries" :patch-hash "5f810601" :park-held true}] held))))
    (testing "read again once its content moves, or a row from the last run is owed of it"
      (is (empty? (:held (#'stages/answered-by-park {"ledger-entries" "5f810601"}
                                                  [{:label "ledger-entries" :patch-hash "77"}]))))
      (is (empty? (:held (stages/answered-by-park
                          {"ledger-entries" "5f810601"}
                          [{:label "ledger-entries" :patch-hash "5f810601"
                            :prior-open [{:id "r1"}]}])))))))

(deftest a-fix-owned-above-its-reporter-leaves-a-broken-intermediate
  ;; figure-store reported two defects in figures.clj; both were owned and fixed
  ;; on figure-recipe above it. figure-store converged with both still at its
  ;; tip, and only one was ever re-found and recorded as a deviation.
  (let [order  ["figure-store" "figure-recipe"]
        claims {"figure-store" "figures are stored once"}
        r1     [{:id "a80e283d" :handle "a80e283d" :title "store reads twice" :file "/w/figures.clj"
                 :disposition :fix :from-layer "figure-store" :owner-layer "figure-recipe"}
                {:id "c1" :title "local" :disposition :fix
                 :from-layer "figure-recipe" :owner-layer "figure-recipe"}
                {:id "s1" :title "composition" :disposition :fix
                 :from-layer "stack" :owner-layer "figure-recipe"}]
        [dev :as devs] (stages/broken-intermediates order claims [r1])]
    (is (= 1 (count devs)) "one deviation, for the one finding routed above its reporter")
    (is (= :deviation (:disposition dev)))
    (is (= "figure-store" (:owner-layer dev) (:from-layer dev))
        "owned by the layer whose tip keeps the defect, so its stamp lands there")
    (is (= "figures are stored once" (:of dev)) "it qualifies the reporter's own claim")
    (is (stages/settled? dev) "it holds nothing open: the routing chose exactly this code")
    (testing "two layers re-reporting one defect each keep their own"
      (is (= #{"bi-figure-store-H" "bi-figure-tray-H"}
             (set (map :id (stages/broken-intermediates
                            ["figure-store" "figure-tray" "figure-recipe"] {}
                            [[{:handle "H" :disposition :fix :from-layer "figure-store"
                               :owner-layer "figure-recipe"}
                              {:handle "H" :disposition :fix :from-layer "figure-tray"
                               :owner-layer "figure-recipe"}]]))))))
    (testing "a later round that moves the repair onto the reporter withdraws it"
      (is (empty? (stages/broken-intermediates
                   order claims
                   [r1 [{:id "x" :handle "a80e283d" :disposition :fix
                         :from-layer "figure-store" :owner-layer "figure-store"}]]))
          "the reporter's own tip is being repaired, so it no longer holds the defect"))))

(deftest a-fix-sent-up-to-an-owner-that-found-its-file-already-rewritten-is-a-broken-intermediate
  ;; review-82abf881: source-link findings on core.clj were moved up to
  ;; source-markers as `fix` in rounds 2 and 3; its fixer found the code already
  ;; rewritten in its parent and closed each absent-at-head, two launches spent.
  (let [toc     [{:label "source-link" :claim "links render from the source"}
                 {:label "source-markers"}]
        closed  {:id "16d8" :file "/w/src/core.clj" :from-layer "source-link"
                 :owner-layer "source-markers" :disposition :closed
                 :authority "absent-at-head"}
        f       {:id "5f55" :file "/w/src/core.clj" :disposition :fix :because "the render"
                 :from-layer "source-link" :owner-layer "source-markers"}
        [g]     (#'stages/already-rewritten-above "/w" toc [[closed]] [f])]
    (is (= :deviation (:disposition g)) "no fixer is sent to code its own head no longer holds")
    (is (= "source-link" (:owner-layer g)) "owned by the layer whose tip keeps the defect")
    (is (= "links render from the source" (:of g)) "it qualifies the reporter's claim")
    (is (stages/settled? g))
    (is (str/starts-with? (:because g) "the render — not sent to source-markers"))
    (testing "a relative path names the same file"
      (is (= :deviation (:disposition (first (#'stages/already-rewritten-above
                                              "/w" toc [[closed]]
                                              [(assoc f :file "src/core.clj")]))))))
    (testing "the rule needs every part of that evidence"
      (doseq [[why hist g] [["no absent close this run" [] f]
                            ["a close on another file" [[(assoc closed :file "/w/src/other.clj")]] f]
                            ["a close on another authority" [[(assoc closed :authority "duplicate")]] f]
                            ["a close the owner's own reviewer raised"
                             [[(assoc closed :from-layer "source-markers")]] f]
                            ["a fix on the reporting layer itself" [[closed]]
                             (assoc f :owner-layer "source-link")]
                            ["a ruling that is not a fix" [[closed]] (assoc f :disposition :park)]]]
        (is (= [g] (#'stages/already-rewritten-above "/w" toc hist [g])) why)))))

(deftest the-warden-is-told-every-cited-files-layers-uncapped
  ;; Each layer's file list stops at twelve. A warden owning a finding whose
  ;; file sat past `+16 more` guessed, and said so in its standing list.
  (let [many  (mapv #(str "src/f" % ".clj") (range 20))
        toc   [{:label "domain" :files (conj many "src/entitlement.clj")}
               {:label "transport" :files ["src/entitlement.clj" "src/route.clj"]}]
        cited (#'stages/cited-files "/w" toc [{:file "/w/src/entitlement.clj"}
                                            {:file "/w/src/f19.clj"}
                                            {:file "/w/src/elsewhere.clj"}
                                            {:file "/w/src/entitlement.clj"}])
        out   (prompts/warden-prompt {:findings [] :history [] :design nil
                                      :toc toc :cited cited})]
    (is (= [{:file "/w/src/entitlement.clj" :layers ["domain" "transport"]}
            {:file "/w/src/f19.clj" :layers ["domain"]}
            {:file "/w/src/elsewhere.clj" :layers []}]
           cited))
    (is (str/includes? out "+9 more") "the map is still capped")
    (is (str/includes? out "- /w/src/f19.clj — domain")
        "a file the cap hides is still placed for the warden")
    (is (str/includes? out "- /w/src/elsewhere.clj — no layer of this stack"))
    (is (= "transport" (stages/placed-on "/w" toc nil "/w/src/entitlement.clj"))
        "placement is still the highest toucher, the last layer the block names")))

(deftest the-warden-is-told-the-layers-of-a-findings-repair-site
  ;; review-a859e3bc round 2: a finding cited file_management.clj and its body
  ;; named the test its repair edits; only the cited file was placed, and the
  ;; warden could not confirm no higher layer touched the test.
  (let [toc   [{:label "image-profile" :files ["src/fm.clj" "test/fm_test.clj"]}
               {:label "upload" :files ["test/fm_test.clj"]}]
        cited (#'stages/cited-files "/w" toc [{:file "/w/src/fm.clj"
                                              :repair-files ["/w/test/fm_test.clj"]}])]
    (is (= [{:file "/w/src/fm.clj" :layers ["image-profile"]}
            {:file "/w/test/fm_test.clj" :layers ["image-profile" "upload"]}]
           cited))
    (is (str/includes? (prompts/warden-prompt {:findings [] :history [] :design nil
                                               :toc toc :cited cited})
                       "- /w/test/fm_test.clj — image-profile, upload"))))

(deftest a-layers-reviewer-is-told-what-is-already-ruled-against-it
  ;; poll-domain's round-3 and round-4 prompts were byte-identical and named
  ;; none of the five deviations already ruled against it, so its reviewer
  ;; re-raised the same broken intermediate each time it was read.
  (let [targets [{:label "poll-domain" :patch-hash "p1" :brief {:claims "polls are domain values"}}
                 {:label "poll-transport" :patch-hash "p2" :brief {:claims "routes serve polls"}}
                 {:label "stack" :stack? true :composition {} :patch-hash "p3"}]
        ctx     {:history [{:findings [{:id "09376bb0" :title "route model missing"
                                        :from-layer "poll-domain" :owner-layer "poll-transport"
                                        :disposition :deviation :because "transport adds it"}
                                       {:id "78f90e36" :handle "78f90e36" :title "votes keyed by a constructed key"
                                        :from-layer "poll-domain" :owner-layer "poll-transport"
                                        :disposition :fix}]}]
                 :carry {:parks {"ecbe91d8" {:since 1 :owner-layer "poll-domain"
                                             :title "who owns votes" :because "a person decides"}}}}
        cached  {"p1" {:answered [{:id "d349a785" :title "false alarm" :disposition :closed
                                   :authority "false-positive" :because "read the guard"}]}}
        toc     [{:label "poll-domain"} {:label "poll-transport"}]
        [domain transport stack] (#'stages/with-rulings-against targets ctx cached toc)]
    (is (= ["d349a785" "09376bb0" "bi-poll-domain-78f90e36" "ecbe91d8"]
           (mapv :id (:ruled-against domain)))
        "earlier runs' answers on this patch, this run's rulings, the broken
         intermediate its routing left here, and its standing parks")
    (is (= [{:label "poll-transport" :claim "routes serve polls"}] (:above domain))
        "an intermediate layer is told what the layers above it close")
    (is (nil? (:above transport)) "the top layer has nothing above it")
    (is (nil? (:ruled-against stack)) "the composition judges the cut, not lines")
    (let [block (prompts/ruled-against-block (:ruled-against domain) (:above domain))]
      (is (str/includes? block "09376bb0  route model missing\n  deviation: transport adds it"))
      (is (str/includes? block "false-positive"))
      (is (str/includes? block "Do NOT report any of these again"))
      (is (str/includes? block "- poll-transport: routes serve polls")))))

(deftest a-deviation-ruled-beneath-a-layer-reaches-its-reviewer
  ;; review-e20eb7a1: 08ed6d0a, from and owned by source-viewer, was ruled a
  ;; deviation in round 3; round 4's source-markers reviewer, whose tip holds
  ;; that code, raised the same claim at source_marker.clj:87.
  (let [targets [{:label "source-viewer" :patch-hash "p1"}
                 {:label "source-markers" :patch-hash "p2"}
                 {:label "source-export" :patch-hash "p3"}]
        ctx     {:history [{:findings [{:id "08ed6d0a" :title "pages are not rendition pages"
                                        :from-layer "source-viewer" :owner-layer "source-viewer"
                                        :disposition :deviation :of "pages are rendition pages"
                                        :because "the viewer pages by source"}
                                       {:id "5d1c0a77" :title "export unpaged"
                                        :from-layer "source-viewer" :owner-layer "source-markers"
                                        :disposition :deviation :of "pages are rendition pages"
                                        :because "markers page it"}
                                       {:id "c3e2b190" :title "a stale cache"
                                        :from-layer "source-viewer" :owner-layer "source-viewer"
                                        :disposition :closed :authority "false-positive"}]}]}
        toc     [{:label "source-viewer"} {:label "source-markers"} {:label "source-export"}]
        [viewer markers export] (#'stages/with-rulings-against targets ctx {} toc)]
    (is (= ["08ed6d0a" "5d1c0a77" "c3e2b190"] (mapv :id (:ruled-against viewer)))
        "the layer it was ruled at still reads it as its own")
    (is (= ["08ed6d0a"] (mapv :id (:ruled-against markers)))
        "a kept deviation beneath is in this tip; one this layer remedies is not,
         and a close is about the lower patch's lines alone")
    (is (= ["08ed6d0a"] (mapv :id (:ruled-against export)))
        "nor is one a layer between remedies")
    (let [block (prompts/ruled-against-block (:ruled-against markers) nil)]
      (is (str/includes? block "deviation at source-viewer, beneath this layer"))
      (is (str/includes? block "of the claim: pages are rendition pages"))
      (is (str/includes? block "do not report its claim again at another")))))

(deftest a-deviation-of-a-layers-name-is-no-claim-and-is-fixed
  ;; ec4fcc9c was ruled a deviation `of` "voice-materials-tools" — a layer, not
  ;; a claim — while a finding of the same shape beside it was sent to a fixer.
  (let [toc [{:label "voice-materials-tools"} {:label "dialogue-session-rag"}]
        [named claimed] (#'stages/of-a-claim
                         toc
                         [{:id "ec4fcc9c" :disposition :deviation :of " voice-materials-tools "
                           :because "the head holds the remedy"}
                          {:id "0678b459" :disposition :deviation :of "dialogue-rag-iff-links"}])]
    (is (= :fix (:disposition named)))
    (is (nil? (:of named)))
    (is (str/includes? (:because named) "names no claim"))
    (is (str/includes? (:because named) "the head holds the remedy")
        "what the warden said survives behind the refusal")
    (is (= :deviation (:disposition claimed)) "a claim is still a claim")))

(deftest a-standing-park-ends-a-quiet-round-without-its-second-reading
  ;; The inherited park already decided the run ends unresolved; the second
  ;; reading of patch 7e7149e2 changed nothing and left its cache entry at
  ;; :partial all the same.
  (let [ctx {:config {:cwd "/w" :base "main" :run-id "r1"} :iter 1
             :carry {:parks {"08469cff" {:since 1 :title "who owns it" :owner-layer nil}}}}]
    (with-redefs [layers/patch-hash (fn [& _] "h")
                  pass/merge-base  (fn [& _] "FORK")
                  stages/session-stack (fn [& _] [])
                  cache/read-cache  (fn [& _] {})
                  cache/write!      (fn [& _] true)
                  conformance/reading (fn [& _] {:findings []})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/layer-briefs (fn [_ _] [])
                  ws/latest-entry (fn [& _] nil)
                  pass/review! (fn [_] {:status nil :findings []})]
      (let [out ((:run stages/review-stage)
                 (assoc-in ctx [:config :owed]
                           (fn [_] [{:id "08469cff" :disposition :park}])))]
        (is (= :unresolved (:status out))
            "a first quiet reading under a blocking park ends the run as the park decides")
        (is (nil? (:read-once out)) "and goes back for no second reading")))))

(deftest a-review-or-verdict-before-a-re-cut-is-not-the-new-generations
  ;; What crosses a re-cut is what its :generation entry carries. The last review's open and
  ;; standing items, and the last verdict's unraised rows and :needs, were owed to a design the
  ;; re-cut replaced.
  (let [rows [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :review}
              {:seq 4 :kind :design-verdict} {:seq 5 :kind :recut} {:seq 6 :kind :generation}
              {:seq 7 :kind :design}]]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:brian "ws-1"])
                  ws/read-ws (fn [_ _] {:entries rows})
                  ws/latest-entry (fn [_ _ kind]
                                    (case kind
                                      :review {:seq 3 :open [{:what "owed"}]}
                                      :design-verdict {:seq 4 :design-seq 2 :verdict :sound
                                                       :unraised [{:where "a.clj:1" :what "w"}]
                                                       :needs "do it"}
                                      nil))]
      (is (nil? (stages/last-review :brian "ws-1")))
      (is (nil? (stages/across-amendment "/w" {:seq 7 :format :design})))
      (testing "within one generation the newest is read as before"
        (with-redefs [ws/read-ws (fn [_ _] {:entries (take 4 rows)})]
          (is (= 3 (:seq (stages/last-review :brian "ws-1")))))))))

(deftest what-the-cache-knows-of-a-patch-stays-in-its-generation
  ;; A patch converged, or ruled on, under the design a re-cut replaced is reviewed afresh.
  (let [rows  [{:seq 1 :kind :intent} {:seq 2 :kind :design} {:seq 3 :kind :recut} {:seq 4 :kind :generation}]
        cache {"h-old" {:status :converged} "h-new" {:status :converged :generation 2}}]
    (with-redefs [cache/read-cache (fn [_ _] cache)
                  ws/read-ws       (fn [_ _] {:entries rows})]
      (is (= #{"h-new"} (set (keys (#'stages/generation-cache :brian "ws-1" (#'stages/current-generation :brian "ws-1")))))))
    (with-redefs [cache/read-cache (fn [_ _] cache)
                  ws/read-ws       (fn [_ _] {:entries (take 2 rows)})]
      (is (= #{"h-old"} (set (keys (#'stages/generation-cache :brian "ws-1" (#'stages/current-generation :brian "ws-1")))))
          "a workstream never re-cut reads its cache as it did"))))

(deftest a-verb-in-a-core-turn-works-on-the-turns-workstream
  (with-redefs [ws/turn-ws                (fn [& _] [:nido "ws-turn"])
                lifecycle/session-from-cwd (fn [& _] (throw (ex-info "the worktree is not read" {})))]
    (is (= [:nido "ws-turn"] (stages/project+ws-from-cwd "/any/where"))
        "a unit's session the core provisioned names no workstream; the turn's environment does")))

(deftest a-finding-cites-an-envisioned-design-s-claim-by-its-id
  (let [d {:format :design :envisioned true :summary "s"
           :argue [{:element "e" :part 1 :premises ["one-reader"] :because "b"}]
           :rested-on [{:id "one-reader" :statement "Exactly one reader reads the address."}]}]
    (is (= [{:title "t" :contradicts "one-reader"} {:title "u" :miscited "another"}]
           (#'stages/cite-invariants [{:title "t" :contradicts "one-reader"}
                                      {:title "u" :contradicts "another"}] d)))))

(deftest an-envisioned-design-holds-no-brief-to-strata
  (let [d {:format :design :envisioned true :summary "s"
           :argue [{:element "e" :part 1 :premises ["one-reader"] :because "b"}]}]
    (is (= [] (#'stages/undeclared-strata d [{:label "L1" :brief {:stratum "core"}}]))
        "an envisioned design decides no strata, so a brief's stratum is held to none")))

(deftest a-slice-is-not-judged-on-a-site-its-coordinator-carved-off
  ;; A ready gate over "every site in the plan" held a slice to a site its coordinator had carved
  ;; out as a misfit, so its review could never pass and an autonomous drain stalled on it.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [p :nido
              d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
              v (drain/approve-recipe!
                 p d (drain/propose-recipe!
                      p d {:reason "r"
                           :recipe {:steps ["s"] :standing-orders []
                                    :ready-gates ["design:check --focus <site> for every site in the plan"]
                                    :counter {:command "bb countdown"}}}))
              c (drain/record-census! p d {:recipe v :remaining 3 :groups []})
              s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["reorder" "visibility" "mcp.change"]
                                                                :rests-on [] :census c})
                                    :nido)
              shape #(:shape (#'stages/slice-yardstick p s))]
          (is (str/includes? (shape) "reorder, visibility, mcp.change") "nothing carved: the whole plan")
          (let [m (drain/record-misfit! p d {:slice s :site "mcp.change" :note "callers outside the plan"})]
            (drain/answer-misfit! p d m {:as :carved :site "mcp.change" :disposition {:to :closing}}))
          (let [y (#'stages/slice-yardstick p s)]
            (is (str/includes? (:shape y) "on the drain): reorder, visibility. ")
                "the sites it is judged on leave the carved one out")
            (is (str/includes? (:shape y) "took mcp.change off this slice")
                "and name it, so a gate over every site in the plan reads without it")
            (is (= {:seq v} (:recipe y)))
            (is (= ["Step: s" "Ready gate: design:check --focus <site> for every site in the plan"]
                   (:invariants y))
                "the recipe stays verbatim"))))
      (finally (fs/delete-tree tmp)))))
