;; test/nido/review/verdict_test.clj
(ns nido.review.verdict-test
  (:require
   [nido.test.old-records :as old-records]
   [nido.test.launches :as launches]
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.report :as report]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.core :as core]
   [nido.review.report]
   [nido.review.stages :as stages]
   [nido.review.verdict :as verdict]
   [tasks.nido-review :as nido-review]))

(use-fixtures :each old-records/writes-old-records)

(def ^:private design
  {:seq 3
   :shape "one rounding boundary at the order aggregate"
   :invariants ["a total is rounded exactly once"]
   :rejected [{:alternative "round at render time" :why-not "money math in the view"}]
   :assumes [{:about "line totals are computed per-item" :read ["src/order/calc.clj"]}]})

(defn- fenced [m] (str "prose before\n```json\n" m "\n```"))

(deftest a-verdict-records-only-claim-ids-its-design-states
  (let [held-to-record #'verdict/held-to-record
        ids            #{"rounded-once" "one-summing-path"}]
    (testing "a held id the design does not state is dropped and recorded, and brackets are not part of an id"
      (is (= {:verdict :sound :invariants-held ["rounded-once"]
              :off-record [{:id "a total is rounded" :listed-as :invariants-held}]}
             (held-to-record {:verdict :sound :invariants-held ["[rounded-once]" "a total is rounded"]}
                             ids nil #{} #{}))
          "a confirmation of nothing is drift, and drift kept silent is banked as confirmation"))
    (testing "a broken id the design does not state makes the answer a non-answer"
      (is (nil? (held-to-record {:verdict :invalidated :needs "n"
                                 :invariants-broken [{:invariant "not-a-claim" :finding "f"}]}
                                ids nil #{} #{})))
      (is (= [{:invariant "one-summing-path" :finding "f"}]
             (:invariants-broken (held-to-record {:verdict :invalidated :needs "n"
                                                  :invariants-broken [{:invariant "[one-summing-path]"
                                                                       :finding "f"}]}
                                                 ids nil #{} #{})))))
    (testing "a design from before the shared model has no ids to hold a verdict to"
      (let [v {:verdict :sound :invariants-held ["a total is rounded exactly once"]}]
        (is (= v (held-to-record v nil nil #{} #{})))))))

(deftest a-load-bearing-id-is-held-to-the-cited-baseline
  (let [v ((var verdict/held-to-record)
           {:verdict :sound :load-bearing-held ["[headings-shape-every-row]" "rounded-once"]}
           #{"rounded-once"} #{"headings-shape-every-row"} #{} #{})]
    (is (= ["headings-shape-every-row"] (:load-bearing-held v))
        "a design invariant listed as a baseline property confirms no property of the baseline")
    (is (= [{:id "rounded-once" :listed-as :load-bearing-held}] (:off-record v))
        "what was dropped stays visible, so the judge's drift can be seen")
    (let [e (assoc v :format :design-verdict :round 1 :reason "r")]
      (is (= e (report/validate-event :design-verdict e))
          "the ledger takes what the boundary records"))))

(deftest a-load-bearing-id-the-design-declares-broken-is-not-recorded-as-held
  (let [v ((var verdict/held-to-record)
           {:verdict :sound :load-bearing-held ["[calls-block-their-turn]" "headings-shape-every-row"]}
           #{"calls-block-their-turn"} #{"calls-block-their-turn" "headings-shape-every-row"}
           #{"calls-block-their-turn"} #{})]
    (is (= ["headings-shape-every-row"] (:load-bearing-held v))
        "a property the change makes false on purpose is not confirmed, even when the design reuses its id")
    (is (= [{:id "calls-block-their-turn" :listed-as :load-bearing-held :reason :declared-broken}]
           (:off-record v)))
    (let [e (assoc v :format :design-verdict :round 1 :reason "r")]
      (is (= e (report/validate-event :design-verdict e))
          "the ledger takes what the boundary records"))))

(deftest an-on-completion-invariant-is-not-owed-while-a-later-phase-remains
  (let [phased  {:seq 3 :shape "s" :model {:elements [] :claims [{:id "one-writer" :about [] :statement "x" :evidence {:by :round}}
                                                                  {:id "rounded-once" :about [] :statement "y" :evidence {:by :round}}]}
                 :holds {"one-writer" :on-completion}
                 :phases [{:claim "expand"} {:claim "contract"}]}
        pending ((var verdict/pending-claims) phased {:current 1 :of 2 :next {:claim "contract"}})
        v       ((var verdict/held-to-record)
                 {:verdict :sound
                  :invariants-unverified [{:invariant "one-writer" :missing "phase 2"}
                                          {:invariant "rounded-once" :missing "a live run"}]}
                 #{"one-writer" "rounded-once"} nil #{} pending)]
    (is (= #{"one-writer"} pending))
    (is (= [{:invariant "rounded-once" :missing "a live run"}] (:invariants-unverified v))
        "only what is owed now is counted as owed")
    (is (= [{:invariant "one-writer" :missing "phase 2"}] (:invariants-pending v))
        "the pending one is still recorded, under its own name")
    (is (= #{} ((var verdict/pending-claims) phased {:current 2 :of 2 :next nil}))
        "on the last phase every invariant is owed")
    (is (= #{} ((var verdict/pending-claims) phased nil))
        "a position nobody could read is not one an invariant is excused at")
    (testing "a clause from before the shared model, by its text"
      (is (= #{"one writer"}
             ((var verdict/pending-claims)
              {:invariants [{:invariant "one writer" :holds :on-completion} "rounded once"]}
              {:next {:claim "c"}}))))))

(deftest prompt-carries-the-record-and-fences-off-the-stance
  (let [p (verdict/build-prompt {:design design :stance "shape of the data is the design"
                                 :findings [] :history [] :rounds 2})]
    (is (str/includes? p "a total is rounded exactly once"))
    (is (str/includes? p "round at render time"))
    (is (str/includes? p "ANSWERED"))
    (is (str/includes? p "line totals are computed per-item")
        "assumptions reach the verdict — a false premise is a different failure than a bad design")
    (is (str/includes? p "never cite it against a specific\nfinding"))
    (is (str/includes? p "THIS IS THE EXPECTED\n  OUTCOME") "sound must stay the cheap default")))

(deftest the-verdict-is-told-where-unit-tests-run-or-that-none-can
  ;; Told only "the unit tests a REPL here can load", judges looked for a REPL themselves, found
  ;; none in a jj worktree or one serving another checkout, and handed every test-settled
  ;; invariant to a person — while the run's fixers tested over the session's nREPL.
  (testing "a live session's nREPL is named by its port"
    (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1
                                   :repl {:port 45175}})]
      (is (str/includes? p "port 45175"))
      (is (str/includes? p "clj-nrepl-eval -p 45175"))
      (is (not (str/includes? p "a REPL here can load")))))
  (testing "no REPL is said once, with why, and the judge is told not to look for one"
    (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1
                                   :repl {:none "the session is down"}})]
      (is (str/includes? p "no REPL serves this worktree (the session is down)"))
      (is (str/includes? p "Do not look for one"))
      (is (not (str/includes? p "clj-nrepl-eval")))))
  (testing "no REPL but a shell test command: the command is the reach, and no search is forbidden"
    (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1
                                   :repl {:none "the session is down"
                                          :tests "bb nido:test :namespaces [<ns> …]"}})]
      (is (str/includes? p "`bb nido:test :namespaces [<ns> …]`"))
      (is (not (str/includes? p "no unit test")))
      (is (not (str/includes? p "Do not look for one")))))
  (testing "an unresolved answer reads as none, never as an invitation to search"
    (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1})]
      (is (str/includes? p "no REPL serves this worktree")))))

(deftest parses-a-sound-verdict-and-keeps-what-it-confirmed
  (let [v (verdict/parse (fenced "{\"verdict\":\"sound\",\"reason\":\"nits only\",\"invariants_held\":[\"a total is rounded exactly once\"]}")
                         2 3)]
    (is (= :sound (:verdict v)))
    (is (= ["a total is rounded exactly once"] (:invariants-held v)))
    (is (= 2 (:round v)))
    (is (= 3 (:design-seq v)))
    (is (= v (report/validate-event :design-verdict v)) "parse output must satisfy the schema")))

(deftest parses-standing-challenged-through-its-underscore-spelling
  (let [v (verdict/parse (fenced "{\"verdict\":\"standing_challenged\",\"reason\":\"r\",\"needs\":\"amend the stance?\"}")
                         1 nil)]
    (is (= :standing-challenged (:verdict v)))
    (is (verdict/decision? v))
    (is (= v (report/validate-event :design-verdict v)))))

(deftest invalidated-parses-with-its-broken-invariants
  (let [v (verdict/parse (fenced "{\"verdict\":\"invalidated\",\"reason\":\"r\",\"needs\":\"redesign?\",\"invariants_broken\":[{\"invariant\":\"i\",\"finding\":\"f\"}],\"findings_classified\":[{\"finding\":\"f\",\"as\":\"design\"}]}")
                         3 3)]
    (is (= :invalidated (:verdict v)))
    (is (= [{:invariant "i" :finding "f"}] (:invariants-broken v)))
    (is (= [{:finding "f" :as :design}] (:findings-classified v)))
    (is (= v (report/validate-event :design-verdict v)))))

(deftest a-non-answer-is-nil-never-a-fabricated-verdict
  (is (nil? (verdict/parse "no json here" 1 nil)))
  (is (nil? (verdict/parse (fenced "{\"verdict\":\"vibes\",\"reason\":\"r\"}") 1 nil)))
  (is (nil? (verdict/parse (fenced "{not json") 1 nil)))
  (is (nil? (verdict/parse nil 1 nil))))

(deftest sound-is-not-a-decision
  (is (not (verdict/decision? {:verdict :sound})))
  (is (not (verdict/decision? {:verdict :strained})))
  (is (verdict/decision? {:verdict :invalidated})))

(deftest verdict-runs-when-there-is-anything-to-judge
  (is (nido-review/verdict-worth-running? :converged {:findings [{:title "x"}]} nil))
  (is (nido-review/verdict-worth-running? :max-iters {:history [{:iter 1}]} nil))
  (is (not (nido-review/verdict-worth-running? :clean {:findings [] :history []} nil))
      "no findings and no design to check against is no evidence either way")
  ;; The case the findings-only gate could not reach. Confirming an invariant
  ;; needs the code, not a finding — and on a clean run this pass is the only
  ;; thing that reads the change against what it committed to.
  (is (nido-review/verdict-worth-running?
       :clean {:findings [] :history []}
       {:invariants ["the fragment endpoint refuses exactly what the page refuses"]})
      "a clean review still has the design's invariants left to confirm")
  (is (not (nido-review/verdict-worth-running? :clean {:findings [] :history []} {:invariants []}))
      "a design naming no invariants leaves a clean run nothing to confirm")
  ;; Status still decides first: neither of these produced anything to judge,
  ;; whatever the design claims.
  (is (not (nido-review/verdict-worth-running? :review-failed {:findings [{:title "x"}]} nil)))
  (is (not (nido-review/verdict-worth-running? :dry-run {:findings [{:title "x"}]} nil)))
  (is (not (nido-review/verdict-worth-running? :dry-run {} {:invariants ["x"]}))
      "a dry run changed nothing, so there is nothing to confirm an invariant against")
  (is (not (nido-review/verdict-worth-running? :stack-unmovable {:findings [{:title "x"}]}
                                               {:invariants ["x"]}))
      "a run jj stopped mid-step left the working copy wherever the refusal did,
       and the pass would judge that tree as the branch"))

(deftest verdict-prompt-foregrounds-structural-findings
  (let [p (verdict/build-prompt
           {:design design :findings [{:priority 1 :title "t" :body "b" :reach :structural}]
            :history [] :rounds 1})]
    (is (str/includes? p "[P1/structural] t"))
    (is (str/includes? p "the reviewer\ncould not see the design, and you can"))))

(deftest still-open-drops-what-the-warden-closed
  ;; A closed finding was decided, by a named authority. Handing it to the
  ;; verdict as "still open" re-adjudicates a settled question.
  (is (= ["b"] (map :title (verdict/still-open
                            [{:title "a" :disposition :closed :authority "duplicate"}
                             {:title "b" :disposition :fix}]))))
  (is (= ["a"] (map :title (verdict/still-open [{:title "a"}])))
      "a finding with no disposition at all is still open"))

;; ── The baseline as a second yardstick ─────────────────────────────────────

(def ^:private baseline
  {:seq 2 :format :baseline
   :area "order totalling"
   :load-bearing [{:property "the aggregate is the only summing path"
                   :evidence ["src/order/aggregate.clj:12"]}
                  {:property "a line item's amount is never rounded in place"
                   :evidence ["src/order/calc.clj:41"]}]})

(def ^:private baselined-design
  (-> design
      (dissoc :assumes)
      (assoc :baseline {:seq 2 :relation :within})))

(deftest prompt-hands-the-judge-the-load-bearing-properties
  (let [p (verdict/build-prompt {:design baselined-design :baseline baseline
                                 :findings [] :history [] :rounds 2})]
    (is (str/includes? p "the aggregate is the only summing path"))
    (is (str/includes? p "src/order/aggregate.clj:12")
        "with where it was read — the judge has tools and can check")
    (is (str/includes? p "declared itself WITHIN"))
    (is (str/includes? p "needs NONE of those properties to change"))
    (is (str/includes? p "load_bearing_broken"))
    (is (str/includes? p "re-survey"))))

(deftest prompt-tells-the-judge-what-a-revisit-was-allowed-to-break
  (let [p (verdict/build-prompt
           {:design (assoc baselined-design
                           :baseline {:seq 2 :relation :revisit
                                      :breaks ["the aggregate is the only summing path"]
                                      :note "invoices need their own total"})
            :baseline baseline :findings [] :history [] :rounds 1})]
    (is (str/includes? p "declared itself REVISIT"))
    (is (str/includes? p "named these as the ones it has to break"))
    (is (str/includes? p "named and broke on purpose is NOT a finding")
        "a declared break must not come back as a finding — that is the whole
         point of declaring it")))

(deftest prompt-without-a-baseline-invents-nothing
  (let [p (verdict/build-prompt {:design design :baseline nil
                                 :findings [] :history [] :rounds 1})]
    (is (not (str/includes? p "WHAT THE AREA ALREADY WAS"))
        "a pre-baseline design has no baseline, and the judge is not handed one")
    (is (str/includes? p "line totals are computed per-item")
        "the legacy :assumes still reaches it, so an old workstream is not left blind")))

(deftest a-shared-model-record-reaches-the-judge-as-claims-by-id
  ;; The judge's answer names what held and what broke. A record in the shared model
  ;; names its claims, so the judge is shown the ids and asked for them back.
  (let [aggregate {:id "order/aggregate" :sort :module}
        p (verdict/build-prompt
           {:design   {:seq 3 :shape "one rounding boundary at the order aggregate"
                       :model {:elements [aggregate]
                               :claims   [{:id "rounded-once" :about ["order/aggregate"]
                                           :statement "a total is rounded exactly once"
                                           :evidence {:by :round}}]}
                       :baseline {:seq 2 :relation :within}}
            :baseline {:seq 2 :format :baseline
                       :model {:elements [aggregate]
                               :claims   [{:id "one-summing-path" :about ["order/aggregate"]
                                           :statement "the aggregate is the only summing path"
                                           :evidence {:by :round}
                                           :read-at ["src/order/aggregate.clj:12"]}]}}
            :findings [] :history [] :rounds 1})]
    (is (str/includes? p "[rounded-once] a total is rounded exactly once [holds always]"))
    (is (str/includes? p "answer each by its id in claims"))
    (is (str/includes? p "- [one-summing-path] the aggregate is the only summing path [src/order/aggregate.clj:12]"))
    (is (str/includes? p "\"claims\": [{\"id\""))
    (doseq [slot ["invariants_held" "invariants_broken" "load_bearing_held" "load_bearing_broken"]]
      (is (not (str/includes? p slot))
          "a judge shown ids the records already type is never asked which list each belongs in"))))

(deftest a-per-id-answer-is-placed-by-the-record-that-states-each-id
  (let [answer (fn [rows]
                 (-> (verdict/parse (fenced (json/generate-string {"verdict" "sound" "reason" "r"
                                                                   "claims" rows}))
                                    1 3)
                     ((var verdict/held-to-record)
                      #{"rounded-once" "shared"} #{"one-summing-path" "shared" "now-broken"}
                      #{"now-broken"} #{})))
        v      (answer [{"id" "[rounded-once]" "status" "held"}
                        {"id" "one-summing-path" "status" "held"}
                        {"id" "shared" "status" "held"}
                        {"id" "now-broken" "status" "held"}])]
    (is (= ["rounded-once" "shared"] (:invariants-held v)))
    (is (= ["one-summing-path" "shared"] (:load-bearing-held v))
        "a baseline confirmation is banked whichever slot a judge would have chosen")
    (is (= [{:id "now-broken" :listed-as :load-bearing-held :reason :declared-broken}] (:off-record v))
        "a property the change declared it breaks is still never confirmed")
    (let [e (assoc v :format :design-verdict :round 1 :reason "r")]
      (is (= e (report/validate-event :design-verdict e))))
    (testing "broken and unverified carry the judge's because into the row the record keeps"
      (let [v (answer [{"id" "rounded-once" "status" "unverified" "because" "run the slow suite"}
                       {"id" "one-summing-path" "status" "broken" "because" "invoice.clj sums"}
                       {"id" "shared" "status" "unverified" "because" "a live system"}])]
        (is (= [{:invariant "rounded-once" :missing "run the slow suite"}
                {:invariant "shared" :missing "a live system"}]
               (:invariants-unverified v))
            "a baseline property left unverified is recorded nowhere: it is not held, and no list keeps it")
        (is (= [{:invariant "one-summing-path" :finding "invoice.clj sums"}] (:load-bearing-broken v)))))
    (testing "an id no record states"
      (is (= [{:id "made-up" :listed-as :claims}]
             (:off-record (answer [{"id" "made-up" "status" "held"}])))
          "is drift, kept visible and never banked")
      (is (nil? (answer [{"id" "made-up" "status" "broken" "because" "f"}]))
          "and broken, makes the answer a non-answer"))))

;; ── What the fixers did not get into the code ──────────────────────────────

(deftest a-rolled-back-run-tells-the-judge-the-repair-is-not-in-the-code
  ;; A judge that believes the loop's fixes are in finds a put-back repair's
  ;; defect in the tree and prescribes the repair afresh — one did, on a
  ;; `fix-rolled-back` run, in nearly the words of the account it never saw.
  (let [p (verdict/build-prompt
           {:design design :findings [] :history [] :rounds 4
            :status :fix-rolled-back
            :fix-outcomes [{:outcome :refused :layer "resume-on-drop" :round 4
                            :commit "f89f411b" :conflicted ["rzummpktxmum" "mnrvzmsrqlon"]
                            :findings [{:id "40d93891" :title "the delivered window is untranscribed"}
                                       {:id "4a3f5b01" :title "first-connection is guessed"}]
                            :account "delivering-fn answers which connection the input reaches"}]})]
    (is (not (str/includes? p "already in"))
        "a run holding a repair that is not in the code is never told its fixes are in")
    (is (str/includes? p "finished, on `fix-rolled-back`")
        "the opening names how the loop ended")
    (is (str/includes? p "Not everything they were handed\nis — see NOT IN THE CODE below"))
    (is (str/includes? p "REFUSED — commit f89f411b, conflicted rzummpktxmum, mnrvzmsrqlon")
        "the commit is what `recover the repair at` needs, and this reader can open it")
    (is (str/includes? p "40d93891 the delivered window is untranscribed")
        "with the findings the repair was handed, so the judge can join it to the tree")
    (is (str/includes? p "recover the repair at")
        "and the words `needs` should use instead of describing the repair again")
    (is (str/includes? p "delivering-fn answers which connection the input reaches")
        "the account is the only reading anyone has of an edit nobody reviewed")))

(deftest a-run-whose-repairs-all-landed-lists-nothing-beside-them
  (let [p (verdict/build-prompt
           {:design design :findings [] :history [] :rounds 2 :status :converged
            :fix-outcomes [{:outcome :landed :layer "core" :round 1 :commit "c1"
                            :findings [{:id "h1" :title "t"}]}]})]
    (is (str/includes? p "finished, on `converged`.\nWhat its fixers landed is in the code.\n\n"))
    (is (not (str/includes? p "NOT IN THE CODE"))
        "a landed repair is in the round history already, and an empty heading
         reads as repairs the judge failed to be shown")))

(deftest a-judge-is-shown-the-repairs-nobody-ran-and-what-a-fixer-left-open
  ;; Untested repairs reached the judge only as fixer prose, and it restated
  ;; them in `needs` when it happened to read them; a residual beside a landed
  ;; edit read as part of the repair.
  (let [p (verdict/build-prompt
           {:design design :findings [] :history [] :rounds 2 :status :converged
            :fix-outcomes [{:outcome :landed :layer "core" :round 1 :commit "c1"
                            :verified {:ran? false :what "the integration shard was not run"}
                            :findings [{:id "h1" :title "t"} {:id "h2" :title "u" :answer :residual}]}
                           {:outcome :landed :layer "ui" :round 1 :commit "c2"
                            :verified {:ran? true :what "bb test :only ui-test"}
                            :findings [{:id "h3" :title "v"}]}
                           {:outcome :declined :layer "core" :round 1 :commit "c1"
                            :findings [{:id "h2" :title "u" :answer :residual
                                        :evidence "the build job is still missing"}]}]})]
    (is (str/includes? p "LANDED AND UNVERIFIED"))
    (is (str/includes? p "core, round 1, landed c1: h1 — the integration shard was not run")
        "only the repaired id, with what the fixer said it did not run")
    (is (not (str/includes? p "landed c2:")) "a verified repair is not listed")
    (is (str/includes? p "core, round 1, LEFT OPEN beside the edit it landed at c1"))
    (is (str/includes? p "h2 u — RESIDUAL: the build job is still missing"))))

(deftest a-decline-beside-a-landed-edit-is-not-labelled-an-argument-for-no-edit
  ;; With a commit the fixer's words describe the edit it landed; only without
  ;; one are they its case for writing nothing.
  (let [p (fn [row] (verdict/build-prompt
                     {:design design :findings [] :history [] :rounds 2 :status :converged
                      :fix-outcomes [(merge {:outcome :declined :layer "core" :round 1
                                             :findings [{:id "h2" :title "u" :answer :partial
                                                         :evidence "one site left"}]
                                             :account "I fixed the finding at seven sites"}
                                            row)]}))]
    (is (str/includes? (p {:commit "c1"}) "the fixer's account of the edit it landed: I fixed"))
    (is (not (str/includes? (p {:commit "c1"}) "argument for changing nothing")))
    (is (str/includes? (p {}) "the fixer's argument for changing nothing: I fixed"))))

(deftest a-judge-is-told-what-was-argued-and-what-nobody-tried
  ;; One judge read a defect ruled `fix` three rounds running with no commit on
  ;; its layer as pressure on the design. One repair had been written and put
  ;; back, and no fixer had started in the other two rounds.
  (let [p (verdict/build-prompt
           {:design design :history [] :rounds 4 :status :unfixable
            :findings [{:handle "71ca41c9" :priority 1 :reach :local
                        :title "the first connection is guessed" :body "b"}]
            :fix-outcomes [{:outcome :declined :layer "gate" :round 3
                            :findings [{:id "h2" :title "a drag order is taken"}]
                            :account "the handler refuses it; the integration test passes"}
                           {:outcome :unstarted :layer "resume" :round 3 :exit-code 1
                            :findings [{:id "71ca41c9"}]}]})]
    (is (str/includes? p "gate, round 3, ARGUED — no edit was written")
        "ARGUED, because this reader also holds the warden's `declined` rulings")
    (is (str/includes? p "the handler refuses it; the integration test passes")
        "the argument is evidence about the finding the judge is classifying")
    (is (str/includes? p "resume, round 3, NEVER STARTED (exit 1) — no fixer read these"))
    (is (str/includes? p "untried,\n  not resisted")
        "the reading a judge needs before it calls a recurrence design pressure")
    (is (str/includes? p "[P1/local] 71ca41c9 the first connection is guessed")
        "an open finding carries the id a launch that never started names it by,
         or the two lists cannot be joined")))

(deftest the-pass-reads-the-runs-fix-record-off-its-carry
  ;; A round enters the history only when a fix landed, so the judge's record
  ;; of a repair put back in the last round has to come off the carry.
  (let [seen (atom nil)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] nil)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}))]
      (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                     :final {:status :fix-rolled-back
                             :findings [{:handle "40d93891" :title "t" :body "b"
                                         :disposition :fix}]
                             :history []
                             :carry {:rolled-back
                                     {"resume-on-drop"
                                      {:layer "resume-on-drop" :since 4 :commit "f89f411b"
                                       :conflicted ["rzummpktxmum"]
                                       :findings [{:id "40d93891" :title "t"}]}}}}
                     :report {:summary {:rounds 4 :fix-attempts 1}}})
      (is (str/includes? @seen "REFUSED — commit f89f411b")
          "the judge is handed the run's whole fix record, not only the rounds
           that landed something")
      (is (str/includes? @seen "finished, on `fix-rolled-back`")))))

(deftest parses-load-bearing-verdict-fields
  (let [v (verdict/parse
           (fenced (str "{\"verdict\": \"invalidated\","
                        " \"reason\": \"the change moved summing into the invoice reader\","
                        " \"invariants_broken\": [{\"invariant\": \"a total is rounded exactly once\","
                        " \"finding\": \"invoice re-rounds\"}],"
                        " \"load_bearing_held\": [\"a line item's amount is never rounded in place\"],"
                        " \"load_bearing_broken\": [{\"invariant\": \"the aggregate is the only summing path\","
                        " \"finding\": \"invoice.clj sums lines directly\"}],"
                        " \"findings_classified\": [{\"finding\": \"invoice re-rounds\", \"as\": \"baseline\"}],"
                        " \"needs\": \"is the aggregate still the only summer?\"}"))
           3 7)]
    (is (= ["a line item's amount is never rounded in place"] (:load-bearing-held v)))
    (is (= [{:invariant "the aggregate is the only summing path"
             :finding   "invoice.clj sums lines directly"}]
           (:load-bearing-broken v)))
    (is (= [{:finding "invoice re-rounds" :as :baseline}] (:findings-classified v))
        ":baseline is a classification the judge can now actually record")
    (is (report/validate-event :design-verdict (dissoc v :seq))
        "and the widened schema accepts it")))

(def ^:private template-answer
  "What a judge that answered every question the prompt's JSON template asks
   returns, minus \"verdict\" itself, which each case below supplies.

   Every list is non-empty on purpose. `parse` attaches a list field only when
   the judge sent something in it, so a field left empty here would reach the
   schema as an absent key — and a key the branch did not expect, present, is
   the only thing that has ever refused a verdict."
  {"reason"              "the rounding boundary held; the break is local"
   "invariants_held"     ["a total is rounded exactly once"]
   "invariants_unverified" [{"invariant" "the aggregate rounds half-even"
                             "missing"   "a run over a negative total"}]
   "invariants_broken"   [{"invariant" "a total is rounded exactly once"
                           "finding"   "the invoice reader re-rounds"}]
   "load_bearing_held"   ["a line item's amount is never rounded in place"]
   "load_bearing_broken" [{"invariant" "the aggregate is the only summing path"
                           "finding"   "invoice.clj sums lines directly"}]
   "findings_classified" [{"finding" "the invoice reader re-rounds"
                           "as"      "implementation"}]
   "unraised"            [{"where" "invoice.clj:40" "what" "sums lines itself"
                           "finding" nil}]
   "standing_answered"   [{"index" 0 "answer" "the suite ran green"}]
   "inherited_answered"  [{"id" "row-1" "evidence" "invoice.clj:52 — the guard is there"}]
   "contested_closes"    [{"id" "h-closed" "reason" "the reader still re-rounds"}]
   "set_aside_ruled"     [{"index" 0 "ruling" "dismissed"
                           "evidence" "invoice.clj:12 — the guard rounds once"}]
   "unmet_lifted"        [{"invariant" "a total is rounded exactly once"
                           "changed"   "invoice.clj:40 — the reader no longer sums"}]
   "pressure"            "the aggregate boundary carries the invoice's summing too"
   "needs"               "move the sum back behind the aggregate"
   "advice_kept"         [0]})

(def ^:private a-run-holding-what-the-template-names
  "A terminal ctx holding an inherited row and a closed finding under the ids
   `template-answer` names, so neither answer is dropped as naming nothing."
  {:findings [{:handle "h-closed" :title "re-rounds" :disposition :closed}]
   :history  []
   :carry    {:inherited-open [{:id "row-1" :title "unguarded" :disposition :fix}]
              :set-aside [{:layer "invoice" :round 1 :observation "rounds twice?" :why "unsure"}]}})

(defn- template-fields
  "The fields verdict.clj's JSON template asks a judge to fill, read off a built
   prompt. Top-level keys only: the nested \"invariant\", \"finding\" and \"as\"
   are parts of a value, not fields of the answer."
  [prompt]
  (->> (str/split (subs prompt (str/index-of prompt "Return EXACTLY one fenced"))
                  #"\n\n")
       first
       (re-seq #"(?m)^[{ ]\"([a-z_]+)\":")
       (map second)
       set))

(deftest every-field-the-template-offers-is-kept-on-every-verdict
  ;; Three verdicts were lost to one class, not three keys: a judge answered the
  ;; template exactly, and the branch it reached refused a field the template had
  ;; asked for, which a closed map turns into a refusal of the whole entry.
  (let [prompt (verdict/build-prompt {:design baselined-design :baseline baseline
                                      :findings [] :history [] :rounds 1})]
    (is (= (conj (set (keys template-answer)) "verdict")
           (template-fields prompt))
        "the answer above IS the template — a field added to the prompt and not
         filled here would leave the class half closed, which is how it opened")
    (doseq [v ["sound" "strained" "invalidated" "standing_challenged"]]
      (testing v
        (let [parsed (-> (verdict/parse
                          (fenced (json/generate-string (assoc template-answer "verdict" v)))
                          2 3)
                         (verdict/against-the-run a-run-holding-what-the-template-names
                                                  ["confirm the suite passes"] nil)
                         (#'verdict/with-advice [{:text "reconcile the badge" :since-seq 12}]))]
          (is (= #{:format :verdict :round :design-seq :reason
                   :invariants-held :invariants-unverified :invariants-broken
                   :load-bearing-held :load-bearing-broken
                   :findings-classified :unraised :standing-answered
                   :inherited-answered :contested-closes :set-aside-ruled :pressure :needs
                   :advice}
                 (set (keys parsed)))
              "parse keeps every field the template asked for, whatever the
               verdict — it is not the place a branch's vocabulary is applied")
          (is (= parsed (report/validate-event :design-verdict parsed))
              "and the ledger takes it: which verdict was reached decides what a
               verdict REQUIRES, never what it may carry"))))))

(deftest a-model-template-asks-each-id-once-and-the-record-keeps-every-list
  ;; The template's per-id answer must reach every list it stands in for, or a
  ;; judge answering it exactly loses what the lists used to carry.
  (let [aggregate {:id "order/aggregate" :sort :module}
        claim     (fn [id] {:id id :about ["order/aggregate"] :statement id :evidence {:by :round}})
        prompt    (verdict/build-prompt
                   {:design   {:seq 3 :shape "s" :model {:elements [aggregate] :claims (mapv claim ["rounded-once" "half-even" "one-writer"])}
                               :baseline {:seq 2 :relation :within}}
                    :baseline {:seq 2 :format :baseline
                               :model {:elements [aggregate] :claims [(claim "one-summing-path")]}}
                    :findings [] :history [] :rounds 1})
        answer    (-> template-answer
                      (select-keys (remove #{"invariants_held" "invariants_unverified" "invariants_broken"
                                             "load_bearing_held" "load_bearing_broken"}
                                           (keys template-answer)))
                      (assoc "claims" [{"id" "rounded-once" "status" "held"}
                                       {"id" "half-even" "status" "unverified" "because" "slow suite"}
                                       {"id" "one-writer" "status" "broken" "because" "f"}
                                       {"id" "one-summing-path" "status" "held"}
                                       {"id" "one-summing-path" "status" "broken" "because" "f"}]
                             "verdict" "strained"))]
    (is (= (set (keys answer)) (template-fields prompt)))
    (let [v (-> (verdict/parse (fenced (json/generate-string answer)) 2 3)
                ((var verdict/held-to-record) #{"rounded-once" "half-even" "one-writer"}
                 #{"one-summing-path"} #{} #{})
                (verdict/against-the-run a-run-holding-what-the-template-names
                                         ["confirm the suite passes"] nil)
                (#'verdict/with-advice [{:text "reconcile the badge" :since-seq 12}]))]
      (is (every? v [:invariants-held :invariants-unverified :invariants-broken
                     :load-bearing-held :load-bearing-broken]))
      (is (= v (report/validate-event :design-verdict v))))))

(deftest an-unknown-classification-is-still-dropped
  (let [v (verdict/parse
           (fenced (str "{\"verdict\": \"sound\", \"reason\": \"fine\","
                        " \"findings_classified\": [{\"finding\": \"x\", \"as\": \"vibes\"}]}"))
           1 2)]
    (is (empty? (:findings-classified v))
        "the vocabulary stayed closed when it widened — a value outside it is
         dropped rather than stored for the schema to reject at the boundary.
         Empty rather than absent: the key is assoc'd from the raw list being
         non-empty, which is how it behaved before :baseline was added too.")
    (is (report/validate-event :design-verdict (dissoc v :seq)))))

(deftest terminal-tells-redesign-and-re-survey-apart
  ;; Two remedies, and naming the wrong one is worse than naming none: a broken
  ;; load-bearing property means the change did not do what it said; a :baseline
  ;; finding means the baseline was wrong and the design may be fine.
  (let [out (with-out-str
              (#'tasks.nido-review/print-verdict!
                {:verdict :strained :round 2 :reason "pressure on the aggregate"
                 :load-bearing-broken [{:invariant "the aggregate is the only summing path"
                                        :finding "invoice.clj sums lines directly"}]}))]
    (is (str/includes? out "broken without being declared"))
    (is (str/includes? out "the aggregate is the only summing path"))
    (is (str/includes? out ":relation :revisit"))
    (is (not (str/includes? out "re-survey"))))
  (let [out (with-out-str
              (#'tasks.nido-review/print-verdict!
                {:verdict :sound :round 1 :reason "fine"
                 :findings-classified [{:finding "totals are not per-item" :as :baseline}]}))]
    (is (str/includes? out "BASELINE was wrong"))
    (is (str/includes? out "re-survey"))
    (is (not (str/includes? out "supersede the design record"))
        "a wrong premise under a sound design is not a supersession"))
  (let [out (with-out-str
              (#'tasks.nido-review/print-verdict!
                {:verdict :sound :round 1 :reason "findings were implementation details"}))]
    (is (not (str/includes? out "⚠")) "the expected outcome stays quiet")))

(deftest open-across-run-finds-a-park-the-final-round-cannot-show
  ;; The case the count was built for and could not see: a seam parked in round
  ;; 1 is never raised again — that is what a park IS — so the final round holds
  ;; no trace of it and `still-open` reports zero.
  (let [final {:status  :converged
               :history [{:iter 1 :findings [{:handle "h1" :title "the seam"
                                              :disposition :park
                                              :because "needs a human"}
                                             {:handle "h2" :title "a typo"
                                              :disposition :fix}]}
                         {:iter 2 :findings [{:handle "h2" :title "a typo"
                                              :disposition :closed}]}]
               :findings []}
        open  (verdict/open-across-run final)]
    (is (= 0 (count (verdict/still-open (:findings final))))
        "the final round shows nothing — this is the defect")
    (is (= ["the seam"] (mapv :title open)))
    (is (= "needs a human" (:because (first open))))))

(deftest open-across-run-takes-the-latest-ruling-per-finding
  ;; Parked in round 1, closed in round 3. It is closed.
  (let [final {:status :converged
               :history [{:iter 1 :findings [{:handle "h" :title "t" :disposition :park}]}
                         {:iter 2 :findings [{:handle "h" :title "t" :disposition :fix}]}
                         {:iter 3 :findings [{:handle "h" :title "t" :disposition :closed}]}]
               :findings []}]
    (is (empty? (verdict/open-across-run final)))))

(deftest a-same-round-duplicate-close-does-not-close-the-fix-it-restates
  ;; The warden welded two reports under one handle: the fresh one ruled `fix`,
  ;; the original closed as its duplicate. The repair is still owed.
  (let [round [{:id "b2c1f0ec" :handle "29135e5d" :title "t" :disposition :fix}
               {:id "29135e5d" :handle "29135e5d" :title "t" :disposition :closed
                :authority "duplicate" :duplicate-of "b2c1f0ec"}]
        final {:status :converged :history [{:iter 1 :findings []}] :findings round}]
    (is (= [:fix] (mapv :disposition (verdict/open-across-run final))))
    (is (= [:fix] (mapv :disposition (verdict/open-across-run
                                      (update final :findings (comp vec reverse)))))
        "whichever order the round reports them in")
    (is (= ["b2c1f0ec"]
           (mapv :id (verdict/settled-by-fixing
                      {:status  :converged
                       :history [{:iter 1 :fixes [{:layer "core" :commit "c1"
                                                   :handed ["29135e5d"]}]
                                  :findings round}
                                 {:iter 2 :findings []}]
                       :findings []})))
        "and once it lands and the next round is silent, the fix is what it settled")))

(deftest a-landed-partial-closed-into-its-residual-is-a-repair
  ;; The partial landed most of the repair; the next round raised what it left
  ;; under a new handle and closed this one as its duplicate. Uncounted, the
  ;; landed part was credited nowhere.
  (let [run (fn [close]
              {:status :converged
               :history [{:iter 1
                          :fixes [{:layer "core" :commit "c1" :handed ["h"] :repaired []
                                   :partial [{:id "h" :evidence "one site left"}]}]
                          :findings [{:handle "h" :title "t" :disposition :fix}]}
                         {:iter 2 :findings [close
                                             {:handle "r" :title "residual" :disposition :fix}]}
                         {:iter 3 :findings []}]
               :findings []})]
    (is (= ["t"] (mapv :title (verdict/settled-by-fixing
                               (run {:handle "h" :title "t" :disposition :closed
                                     :authority "duplicate" :duplicate-of "r"})))))
    (is (empty? (verdict/settled-by-fixing
                 (run {:handle "h" :title "t" :disposition :closed :authority "out-of-scope"})))
        "a close on any other ground says nothing about where the residual went")))

(deftest a-fix-is-owed-only-in-the-final-round
  ;; A repair that LANDED in an earlier round was checked by the round after it.
  ;; The last round's was not — there is no round after it to re-report the
  ;; failure.
  (let [earlier {:status :converged
                 :history [{:iter 1
                            :fixes [{:layer "core" :commit "c1" :handed ["h"]}]
                            :findings [{:handle "h" :title "t" :disposition :fix}]}
                           {:iter 2 :findings []}]
                 :findings []}
        latest  {:status :converged
                 :history [{:iter 1 :findings []}]
                 :findings [{:handle "h" :title "t" :disposition :fix}]}]
    (is (empty? (verdict/open-across-run earlier)))
    (is (= ["t"] (mapv :title (verdict/open-across-run latest))))
    ;; The same rule read the other way round: what leaves the owed list because
    ;; a repair held is exactly what the run removed.
    (is (= ["t"] (mapv :title (verdict/settled-by-fixing earlier)))
        "the round after read the repaired code and had nothing to say, which is
         the only evidence a defect came off the branch")
    (is (empty? (verdict/settled-by-fixing latest))
        "a repair in the final round settles nothing — no reviewer has read it,
         and counting it is how a run publishes fixes nobody checked")))

(deftest a-park-ruled-in-a-held-round-is-owed-and-not-repaired
  ;; review-f6db14a5, the shape it ended in: round 1 repaired H, round 2 parked a
  ;; recurrence filed under H in a round the read-once hold carried on from, and
  ;; round 3 was quiet. The run published :clean, `0 still open`, and counted H
  ;; settled by fixing.
  (let [final {:history  [{:iter 1 :fixes [{:layer "core" :commit "c1" :handed ["H"]}]
                           :findings [{:id "H" :handle "H" :title "deadline" :disposition :fix}]}
                          {:iter 2 :findings [{:id "p2" :handle "H" :title "deadline again"
                                               :disposition :park :because "which deadline"}]}]
               :findings []
               :carry {:parks {"H" {:since 2 :title "deadline again" :because "which deadline"}}}}]
    (is (= [["H" :park]] (mapv (juxt :handle :disposition) (verdict/still-owed final)))
        "the park is what the branch is waiting on, and it is in the remainder once")
    (is (empty? (verdict/settled-by-fixing final))
        "the round after the repair parked the same defect, so the repair did not settle it")
    (is (some? (nido-review/parked-blocker (verdict/owed-rows final) nil))
        "the decision the park asks for reaches a person as a blocker")
    (is (= ["H"] (mapv :handle (#'verdict/owed-and-final final)))
        "and the design judge is shown it, not only the quiet final round")))

(deftest a-carried-park-no-entered-round-holds-is-owed
  ;; The carry holds every park no later ruling settled, so a park ruled in a
  ;; round the history does not hold is still in the remainder.
  (let [final {:history [] :findings []
               :carry {:parks {"q1" {:since 1 :title "who owns the socket" :owner-layer "net"}}}}]
    (is (= [{:id "q1" :handle "q1" :disposition :park :title "who owns the socket"
             :owner-layer "net"}]
           (verdict/open-across-run final))))
  (testing "a park the fold knows is the fold's to decide"
    (let [final {:history [{:iter 1 :fixes [{:handed ["q1"]}]
                            :findings [{:handle "q1" :title "t" :disposition :fix}]}]
                 :findings []
                 :carry {:parks {"q1" {:since 1 :title "t"}}}}]
      (is (empty? (verdict/open-across-run final))
          "re-ruled :fix and repaired, it is settled whatever the carry still holds"))))

(deftest the-loop-made-counts-only-settled-defects-the-warden-attributed
  ;; Two defects removed in round 2: one the branch arrived with, one round 1's
  ;; own repair created. Both are settled; only the second is the loop's.
  (let [final {:status :converged
               :history [{:iter 1 :fixes [{:layer "core" :commit "c1" :handed ["a"]}]
                          :findings [{:handle "a" :title "arrived" :disposition :fix}]}
                         {:iter 2 :fixes [{:layer "core" :commit "c2" :handed ["b"]}]
                          :findings [{:handle "b" :title "made" :disposition :fix
                                      :introduced-by-round 1}]}
                         {:iter 3 :findings []}]
               :findings []}]
    (is (= ["arrived" "made"] (mapv :title (verdict/settled-by-fixing final))))
    (is (= ["made"] (mapv :title (verdict/settled-the-loop-made final)))
        "a run whose repairs broke what they touched must not read as one that
         simply found and fixed more")))

(deftest the-loop-made-counts-what-a-fixer-repaired-unhanded-and-blamed-on-a-repair
  ;; Round 2's fixer repaired, besides what it was handed, a defect round 1's
  ;; repair made and one the branch arrived with. No reviewer ever raised either.
  (let [final {:status :converged
               :history [{:iter 1 :fixes [{:layer "core" :commit "c1" :handed ["a"]}]
                          :findings [{:handle "a" :title "arrived" :disposition :fix}]}
                         {:iter 2 :fixes [{:layer "core" :commit "c2" :handed []
                                           :also-fixed [{:where "src/a.clj:4" :made-by-repair? true
                                                         :evidence "memberships dropped"}
                                                        {:where "src/b.clj:9" :made-by-repair? false
                                                         :evidence "old typo"}]}]
                          :findings []}]
               :findings []}]
    (is (= [{:title "memberships dropped" :file "src/a.clj:4" :also-fixed? true}]
           (verdict/settled-the-loop-made final))
        "a defect the loop made and quietly unmade is still one the loop made;
         one the branch arrived with is not")))

(deftest a-repair-that-did-not-take-settles-nothing
  ;; The fixer reported success and the next round raised the finding again. The
  ;; later report is the one that survives the fold, so the finding is owed and
  ;; the dispatch that produced it bought nothing.
  (let [final {:status :escalated
               :history [{:iter 1 :fixed-count 1
                          :fixes [{:layer "core" :commit "c1" :handed ["h"]}]
                          :findings [{:handle "h" :title "t" :disposition :fix}]}]
               :findings [{:handle "h" :title "t" :disposition :fix}]}]
    (is (empty? (verdict/settled-by-fixing final)))
    (is (= ["t"] (mapv :title (verdict/open-across-run final))))))

(deftest a-finding-nobody-repaired-settles-nothing-however-it-was-ruled
  ;; Only a repair settles a defect here. A close, a decline and a park are
  ;; decisions — real outcomes, counted elsewhere — and rolling them into
  ;; "defects removed" is the same overstatement under a different name.
  (let [final {:status :converged
               :history [{:iter 1
                          :findings [{:handle "a" :title "closed" :disposition :closed
                                      :authority "duplicate"}
                                     {:handle "b" :title "declined" :disposition :declined
                                      :because "the shape is wrong"}]}
                         {:iter 2 :findings []}]
               :findings []}]
    (is (empty? (verdict/settled-by-fixing final)))))

(deftest unruled-findings-do-not-collapse-onto-each-other
  ;; No handle and no id: identity falls back to file/line/title. Keyed on nil
  ;; these would fold into one, turning three open findings into one.
  (let [final {:status :escalated
               :history []
               :findings [{:file "a.clj" :line-start 1 :title "x"}
                          {:file "b.clj" :line-start 2 :title "y"}
                          {:file "c.clj" :line-start 3 :title "z"}]}]
    (is (= 3 (count (verdict/open-across-run final))))))

(deftest a-repair-in-the-branch-is-told-from-a-finding-nobody-touched
  ;; Both are still open and one number counted both: a run that aborted its fix
  ;; plan reported `1 fixed · 11 still open` out of eleven findings, with the one
  ;; repaired-but-unchecked finding sitting in the same total as nine no fixer
  ;; was ever launched for.
  (let [final {:status  :fix-conflicted
               :history [{:iter 1 :fixed-count 1
                          :fixes [{:layer "diary-paging" :commit "d92edf80"
                                   :handed ["dd463b20"]}]
                          :findings []}]
               ;; The round's own fix rows, which is where a fix-conflicted ctx
               ;; carries them as well as into the history entry above.
               :fixes [{:layer "diary-paging" :commit "d92edf80"
                        :handed ["dd463b20"]}]
               :findings [{:handle "dd463b20" :title "the repaired one" :disposition :fix}
                          {:handle "4a9816d2" :title "nobody reached it" :disposition :fix}]}
        handed (verdict/handed-to-a-fixer final)
        open   (verdict/open-across-run final)]
    (is (= 2 (count open)) "both are still owed; that much was already right")
    (is (= ["the repaired one"]
           (mapv :title (filter #(verdict/handed? handed %) open)))
        "the join fixes[].handed has offered since it was added and nothing read")))

(deftest a-repair-the-stack-refused-leaves-its-ruling-standing
  ;; The round after a `fix` is the check only where a repair actually landed.
  ;; This one was rolled back, so round 2 re-read a byte-identical patch and had
  ;; nothing to say — and the ruling dropped out of the fold, so a run with the
  ;; defect still in the branch recorded `0 still open` and ended `clean`.
  (let [final {:status  :clean
               :history [{:iter 1
                          :fixes [{:layer "a2" :commit "9c1f2ab0" :handed ["e5d2c118"]}]
                          :rolled-back [{:layer "a1" :handed ["d74147c1"]
                                         :conflicted ["lktsqrrnxszy"]}]
                          :findings [{:handle "d74147c1" :title "the digest is not on the contract"
                                      :disposition :fix}
                                     {:handle "e5d2c118" :title "the or-default" :disposition :fix}]}]
               :findings []}]
    (is (= ["the digest is not on the contract"]
           (mapv :title (verdict/open-across-run final)))
        "a repair the stack put back left the code exactly as the reviewers read
         it, so the ruling on it is still the last word — while the repair that
         DID land in the same round was checked by the round after and is gone")))

(deftest an-aborted-round-hands-nothing-however-many-earlier-rounds-did
  ;; Round 4's fix stage aborted before it launched anything, and the finding it
  ;; was still holding had been repaired in round 1 and re-raised twice since —
  ;; three reviewers read that commit. Reported as a repair nobody had checked,
  ;; it sends whoever picks the branch up to verify work the run itself found
  ;; wanting.
  (let [final {:status  :workspace-drifted
               :history [{:iter 1
                          :fixes [{:layer "conversation-recording" :commit "48bfcef7"
                                   :handed ["0ea2065e"]}]
                          :findings [{:handle "0ea2065e" :title "samples split across chunks"
                                      :disposition :fix}]}]
               :unattempted [{:layer "audio-start" :handed ["0ea2065e"]}]
               :findings [{:handle "0ea2065e" :title "samples split across chunks"
                           :disposition :fix}]}
        handed (verdict/handed-to-a-fixer final)
        open   (verdict/open-across-run final)]
    (is (= ["samples split across chunks"] (mapv :title open))
        "still owed: the round that was going to repair it never ran")
    (is (empty? (filter #(verdict/handed? handed %) open))
        "and owed as work to DO, not work to check — no fixer was launched in
         the round that stopped, whatever an earlier round landed")))

(deftest a-round-whose-review-aborted-checks-no-repair-before-it
  ;; Round 2's reviewers hit a quota. Folded as a round that read the branch and
  ;; was silent, it made round 1's repair `settled` — published as `1 defect
  ;; settled · 0 still open` about a commit no reviewer ever read.
  (let [history [{:iter 1 :fixed-count 1
                  :fixes [{:layer "opening-turn" :commit "c1" :handed ["h1"]}]
                  :findings [{:handle "h1" :title "assert-context! reclassified"
                              :disposition :fix}]}]
        aborted {:status :reviewer-unavailable :review-aborted? true
                 :history history
                 :findings [{:id "p1" :title "a P1 a surviving reviewer returned"
                             :from-layer "voice-speech-contract"}]}
        handed  (verdict/handed-to-a-fixer aborted)
        open    (verdict/open-across-run aborted)]
    (is (empty? (verdict/settled-by-fixing aborted))
        "a repair is settled by a round that read it, and this one read nothing whole")
    (is (= ["assert-context! reclassified" "a P1 a surviving reviewer returned"]
           (mapv :title open))
        "the unread repair is still owed, and so is what the survivors found")
    (is (= ["assert-context! reclassified"]
           (mapv :title (filter #(verdict/handed? handed %) open)))
        "owed as a repair to CHECK — it is in the branch — where the P1 is work
         nobody has started")
    (is (= ["assert-context! reclassified"]
           (mapv :title (verdict/settled-by-fixing
                         (assoc aborted :review-aborted? false :findings []))))
        "the same history under a round that did read the branch settles it,
         which is the reading the mark exists to withhold")))

(deftest a-rolled-back-repair-leaves-a-finding-as-untouched-as-any-other
  ;; The commit is gone, so the code is exactly what the reviewers read. Counting
  ;; it as repaired would tell a reader to go and check a fix that is not there.
  (let [final {:status  :fix-rolled-back
               :history []
               :rolled-back [{:layer "upper" :handed ["bb22"] :conflicted ["xuspsuww"]}]
               :findings [{:handle "bb22" :title "t" :disposition :fix}]}
        handed (verdict/handed-to-a-fixer final)]
    (is (empty? (filter #(verdict/handed? handed %) (verdict/open-across-run final))))))

(deftest a-decided-finding-is-not-owed-and-is-not-lost
  ;; The two readers disagreeing is the defect: one run reported `converged · 2
  ;; rounds · 2 fixed · 1 still open` about a finding its own convergence check
  ;; had already settled, because convergence reads `stages/settled?` and this
  ;; fold removed only :closed. Both halves of the answer are asserted — the
  ;; count has to drop the decision AND the record has to keep it, or fixing the
  ;; first deletes a defect somebody agreed to ship.
  (let [final {:status  :converged
               :history [{:iter 1 :findings [{:handle "h1" :title "the shipped defect"
                                              :disposition :declined
                                              :because "the shape is wrong, not this line"}
                                             {:handle "h2" :title "the overstated claim"
                                              :disposition :deviation
                                              :of "every envelope resolves through policy-for-reason"}
                                             {:handle "h3" :title "a duplicate"
                                              :disposition :closed :authority "duplicate"}
                                             {:handle "h4" :title "needs a human"
                                              :disposition :park}]}]
               :findings []}]
    (is (= ["needs a human"] (mapv :title (verdict/open-across-run final)))
        "only the park is still owed — a decline and a deviation were decided,
         and convergence has said so since :settles? was introduced")
    (is (= ["the shipped defect" "the overstated claim"]
           (mapv :title (verdict/kept-across-run final)))
        "and the decisions survive, because a branch shipping a known defect is
         exactly what a record is for")
    (is (empty? (filter #(= "a duplicate" (:title %)) (verdict/kept-across-run final)))
        "a close is not kept: once a duplicate is decided there is nothing left
         of it to carry")))

(deftest a-decline-reversed-in-a-later-round-is-owed-again
  ;; Both folds read the ruling that stuck, so a finding cannot sit in the two
  ;; lists at once — which is what makes the counts add up.
  (let [final {:status :escalated
               :history [{:iter 1 :findings [{:handle "h" :title "t" :disposition :declined
                                              :because "not this branch's problem"}]}]
               :findings [{:handle "h" :title "t" :disposition :park}]}]
    (is (= ["t"] (mapv :title (verdict/open-across-run final))))
    (is (empty? (verdict/kept-across-run final)))))

(deftest a-repair-keeps-its-fate-beside-a-later-deviation-on-a-lower-layer
  ;; review-042c88e7: round 2 repaired 3daf2b4d at readers-state-what-is-there
  ;; and round 3 did not raise it again. Round 4 ruled a broken intermediate at
  ;; availability-from-set `same_as` it, and the run published the confirmed
  ;; repair as a kept defect.
  (let [final {:status :clean
               :history [{:iter 1 :findings []}
                         {:iter 2 :fixes [{:layer "readers-state-what-is-there" :commit "a0879919"
                                           :handed ["3daf2b4d"]}]
                          :findings [{:id "3daf2b4d" :handle "3daf2b4d" :title "any set is settled"
                                      :owner-layer "readers-state-what-is-there" :disposition :fix}]}
                         {:iter 3 :findings []}
                         {:iter 4 :findings [{:id "80da808d" :handle "3daf2b4d" :same-as "3daf2b4d"
                                              :title "any set is settled, at the lower head"
                                              :kind :broken-intermediate
                                              :owner-layer "availability-from-set"
                                              :disposition :deviation :of "settled-stays-linked"}]}]
               :findings []}]
    (is (= ["any set is settled"] (mapv :title (verdict/settled-by-fixing final)))
        "a repair the next round read and passed is a defect the run removed; a
         later reading of a lower layer does not put it back on the branch")
    (is (= [["availability-from-set" :deviation]]
           (mapv (juxt :owner-layer :disposition) (verdict/kept-across-run final)))
        "the lower layer's tip still holds the defect by the stack's cut, so its
         claim is still qualified and must still be stamped")
    (is (empty? (verdict/open-across-run final)))))

(deftest a-deviation-on-the-layer-that-holds-the-repair-closes-as-its-duplicate
  ;; review-7e485452: 2e5ba023 was repaired at job-claim-log, and a later
  ;; finding `same_as` it was ruled a deviation owned by job-claim-log — whose
  ;; head carries the repair. The claim was stamped false on a layer where it
  ;; holds.
  (let [final {:status :clean
               :history [{:iter 1 :fixes [{:layer "job-claim-log" :commit "717ba8ab"
                                           :handed ["2e5ba023"]}]
                          :findings [{:id "2e5ba023" :handle "2e5ba023" :title "unlogged claim"
                                      :owner-layer "job-claim-log" :disposition :fix}]}
                         {:iter 2 :findings [{:id "74be3751" :handle "2e5ba023" :same-as "2e5ba023"
                                              :title "unlogged claim, read again"
                                              :owner-layer "job-claim-log" :disposition :deviation
                                              :of "every handler run is preceded by its claim log"}]}
                         {:iter 3 :findings []}]
               :findings []}]
    (is (= ["unlogged claim"] (mapv :title (verdict/settled-by-fixing final))))
    (is (empty? (verdict/kept-across-run final))
        "nothing is left to stamp: the claim holds at the head the repair landed on")
    (is (= [["74be3751" :closed "duplicate" "2e5ba023"]]
           (mapv (juxt :id :disposition :authority :duplicate-of)
                 (#'verdict/closed-across-run final)))
        "the close is still on record, naming the repair it repeats")
    (testing "a defect re-raised after the repair is not repaired, whatever came between"
      (let [again (update final :history conj
                          {:iter 4 :findings [{:id "x" :handle "2e5ba023" :title "unlogged claim"
                                               :owner-layer "job-claim-log" :disposition :fix}]})]
        (is (empty? (verdict/settled-by-fixing again)))
        (is (= ["x"] (mapv :id (verdict/open-across-run again))))))))

;; ── The standing verdict ───────────────────────────────────────────────────

(def ^:private standing
  "A verdict already on the ledger against `design`, at entry 12."
  {:format :design-verdict :verdict :strained :round 4 :design-seq 3
   :seq 12 :at "2026-09-03T22:15:00Z"
   :reason "the unread indicator is read in two places"
   :patch-hashes ["aaa" "bbb"]
   :unraised [{:where "header.clj:12" :what "reads the unread count a second time"}]
   :needs "reconcile the indicator with the header badge, or say why both"})

(deftest the-prompt-hands-the-judge-what-it-already-concluded
  ;; Six passes on one branch each rewrote the same outstanding question in
  ;; fresh prose, so one standing decision read as six and two of them
  ;; contradicted each other about a broken invariant.
  (let [p (verdict/build-prompt {:design design :prior standing
                                 :findings [] :history [] :rounds 5})]
    (is (str/includes? p "the unread indicator is read in two places"))
    (is (str/includes? p "reconcile the indicator with the header badge"))
    (is (str/includes? p "verdict strained"))
    (is (str/includes? p "header.clj:12 — reads the unread count a second time")
        "the defects it found are shown located, so a judge can copy them forward")
    (is (str/includes? p "do NOT answer `unchanged`")
        "a pointer in place of the defect lost the defect one run later")
    (is (str/includes? p "Overturning it is allowed")
        "a standing answer is a default to confirm or move, never a ruling to defer to")))

(deftest the-standing-verdict-comes-after-this-rounds-evidence
  ;; It is what the new evidence is weighed against, not the frame it is read
  ;; through — so the findings have to be read first.
  (let [p (verdict/build-prompt
           {:design design :prior standing :rounds 1 :history []
            :findings [{:priority 1 :title "a real one" :body "b" :reach :structural}]})]
    (is (< (str/index-of p "a real one") (str/index-of p "WHAT YOU CONCLUDED LAST TIME")))))

(deftest a-pass-with-no-standing-verdict-is-told-nothing
  (let [p (verdict/build-prompt {:design design :prior nil
                                 :findings [] :history [] :rounds 1})]
    (is (not (str/includes? p "WHAT YOU CONCLUDED LAST TIME"))
        "a first pass has no prior answer, and one is not invented for it")))

(def ^:private same-tree #{"bbb" "aaa"})

(deftest a-standing-verdict-answers-a-run-that-moved-nothing
  (let [quiet {:status :clean :findings [] :history [] :patch-hashes same-tree}]
    (is (verdict/still-answers? standing quiet {:summary {:fix-attempts 0}}))
    (is (not (verdict/still-answers? nil quiet {:summary {:fix-attempts 0}}))
        "no prior verdict is nothing to carry, not a licence to skip the pass")))

(deftest a-verdict-is-carried-only-over-the-tree-it-read
  ;; Four runs carried a verdict across a branch rebased, re-cut or edited
  ;; between runs — one over the very repair of the defect its :needs named,
  ;; one over a layer no judge had read. Dispatching no fixer is a fact about
  ;; THIS run; the tree moving between runs is not.
  (let [rpt {:summary {:fix-attempts 0}}
        run #(hash-map :status :clean :findings [] :history [] :patch-hashes %)]
    (is (not (verdict/still-answers? standing (run #{"aaa" "ccc"}) rpt))
        "one layer's patch moved: the verdict read code that is no longer there")
    (is (not (verdict/still-answers? standing (run #{}) rpt))
        "a tree nobody could hash is not known to be the same tree")
    (is (not (verdict/still-answers? (dissoc standing :patch-hashes) (run same-tree) rpt))
        "a verdict that recorded no tree read one nobody can compare")))

(deftest a-run-holding-anything-re-derives-the-verdict
  ;; Each of these is evidence the standing verdict was never shown.
  (let [rpt {:summary {:fix-attempts 0}}]
    (is (not (verdict/still-answers?
              standing
              ;; A park raised in round 1 is never raised again, so the final
              ;; round is empty and only the across-run fold can see it.
              {:status :escalated :findings []
               :history [{:iter 1 :findings [{:handle "h" :title "t" :disposition :park}]}]}
              rpt))
        "a question put to a human is exactly the evidence this pass classifies")
    (is (not (verdict/still-answers?
              standing
              {:status :converged :findings []
               :history [{:iter 1 :findings [{:handle "h" :title "the shipped defect"
                                              :disposition :declined
                                              :because "the shape is wrong, not this line"}]}]}
              rpt))
        "a defect the branch decided to ship is a real defect the last verdict never saw")
    (is (not (verdict/still-answers?
              standing {:status :converged :findings [] :history []}
              {:summary {:fix-attempts 2}}))
        "a fixer edits code, and a repair that moves a boundary is what this pass exists to catch")
    (is (not (verdict/still-answers?
              standing
              {:status :clean :findings [] :history [] :patch-hashes same-tree
               :carry {:inherited-open [{:id "a" :layer "core"
                                         :title "the extent reader" :disposition :fix}]}}
              rpt))
        "the other three tests are all about this run — a run whose reviewers
         said nothing over a defect an earlier one ruled :fix passes every one
         of them, and carrying the verdict there republishes a :needs naming
         the unrepaired defect as a thing to do")
    (is (verdict/still-answers?
         standing
         {:status :clean :findings [] :patch-hashes same-tree
          :history [{:iter 1 :findings [{:id "a" :title "t" :disposition :closed}]}]
          :carry {:inherited-open [{:id "a" :layer "core" :title "t"}]}}
         rpt)
        "an inherited finding this run ruled on is answered, and the pass has
         no new evidence to weigh")))

(deftest a-decision-is-re-asked-rather-than-re-asserted
  ;; :invalidated and :standing-challenged are questions owed to a human.
  ;; Carrying one unlooked-at would escalate every run over a design that may
  ;; since have been repaired in the code.
  (let [quiet {:status :clean :findings [] :history [] :patch-hashes same-tree}
        rpt   {:summary {:fix-attempts 0}}]
    (is (not (verdict/still-answers?
              (assoc standing :verdict :invalidated
                     :invariants-broken [{:invariant "i" :finding "f"}])
              quiet rpt)))
    (is (not (verdict/still-answers?
              (assoc standing :verdict :standing-challenged) quiet rpt)))))

(deftest a-carried-verdict-says-where-it-was-reached
  (let [v (verdict/carried-forward standing)]
    (is (= 4 (:round v))
        "the round it was REACHED after: its reason quotes that run's rounds, and
         restamped it read `after round 2` over prose about round 3")
    (is (= 12 (:carried-from v)))
    (is (nil? (:seq v)) "the reader's stamp cannot be written back")
    (is (nil? (:at v)))
    (is (= v (report/validate-event :design-verdict v))
        "an unmarked carry would claim a reading of the code that never happened,
         so the write contract has to admit the mark")))

(deftest a-carried-verdict-does-not-narrate-the-run-it-came-from
  (let [v (verdict/carried-forward
           (assoc standing
                  :reason "the only fix in round 3 capped the count, and it holds"
                  :findings-classified [{:finding "3ac05c0b" :as :implementation}]))]
    (is (not (str/includes? (:reason v) "round 3"))
        "the reason narrates what a judge saw in the run it read; restated over a
         run with no fixes it described a repair this run never made")
    (is (str/includes? (:reason v) "entry 12")
        "the real reasoning is on the entry the judgment was reached at, and the
         carry is where a reader has to be sent to find it")
    (is (nil? (:findings-classified v))
        "a carry raised and classified nothing; kept, it counted the earlier run's
         implementation findings as this run's")
    (is (= (:unraised standing) (:unraised v))
        "the judgment itself carries: what it found and left open is still open")
    (is (= v (report/validate-event :design-verdict v)))))

(deftest the-next-judge-reads-the-reasoning-not-the-pointer
  ;; A carried entry becomes the latest verdict, so it is what the next fresh
  ;; pass is offered as standing.
  (let [seen    (atom nil)
        carried (assoc (verdict/carried-forward standing) :seq 15)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] carried)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] ["nido" "ws-1"])
                  ws/entry-at-seq (fn [_ _ n] (when (= 12 n) standing))
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"strained\",\"reason\":\"unmoved\"}")}))]
      (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                     :final {:status :escalated
                             :findings [{:title "t" :body "b" :disposition :park}]
                             :history []}
                     :report {:summary {:rounds 3 :fix-attempts 0}}})
      (is (str/includes? @seen "the unread indicator is read in two places")
          "a judge asked to confirm or move a verdict has to be shown why it was
           reached; a pointer to another entry gives it nothing to weigh"))))

(deftest a-carry-of-a-carry-still-names-the-entry-a-judge-reached-it-at
  ;; Five runs later the pointer must still land on the one place a judgment was
  ;; made, not on the last copy of it.
  (let [once  (assoc (verdict/carried-forward standing) :seq 15)
        twice (verdict/carried-forward once)]
    (is (= 12 (:carried-from twice)))))

(deftest the-pass-is-not-launched-when-the-standing-verdict-answers
  (let [launched (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] standing)
                  agent/launch! (launches/as-answer (fn [_] (reset! launched true) {:num-turns 1 :result-text ""}))]
      (let [v (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                             :final {:status :clean :findings [] :history []
                                     :patch-hashes same-tree}
                             :report {:summary {:rounds 2 :fix-attempts 0}}})]
        (is (false? @launched) "the minutes an agent costs are the whole point of the carry")
        (is (= 12 (:carried-from v)))))))

(deftest a-run-with-something-to-judge-launches-the-pass-holding-the-prior
  (let [seen (atom nil)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] standing)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"strained\",\"reason\":\"unmoved\"}")}))]
      (let [v (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                             :final {:status :escalated
                                     :findings [{:title "t" :body "b" :disposition :park}]
                                     :history []}
                             :report {:summary {:rounds 3 :fix-attempts 0}}})]
        (is (str/includes? @seen "reconcile the indicator with the header badge")
            "the judge that does run is still shown what it already concluded")
        (is (= :strained (:verdict v)))
        (is (nil? (:carried-from v)) "a verdict an agent reached is not marked as carried")
        (is (= 3 (:design-seq v)))))))

(defn- run-with-launch
  "verdict/run! over a run with something to judge and no standing verdict, where the agent's
   launch answers `launch`. Returns [what run! returned, the prompt the agent was handed]."
  ([launch] (run-with-launch launch {}))
  ([launch final-extra]
   (let [seen (atom nil)]
     (with-redefs [stages/discover-design-record (fn [_] design)
                   stages/discover-prior-verdict (fn [_ _] nil)
                   stages/discover-baseline (fn [_ _] nil)
                   stages/read-stance (fn [_] nil)
                   stages/project+ws-from-cwd (fn [_] nil)
                   agent/launch! (launches/as-answer (fn [{:keys [first-message]}] (reset! seen first-message) launch))]
       [(verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                       :final (merge {:status :escalated
                                      :findings [{:title "t" :body "b" :disposition :park}]
                                      :history []}
                                     final-extra)
                       :report {:summary {:rounds 1 :fix-attempts 0}}})
        @seen]))))

(deftest a-pass-whose-launch-failed-returns-why-rather-than-nothing
  ;; The verdict pass returned nil for a rate-limited launch, and its caller wrote
  ;; `the pass ran and its answer carried no verdict` — the collapse warden-failure
  ;; was already fixed for, still standing one stage later.
  (is (= {:outcome :launch-failed :because "API Error: 529 overloaded"}
         (first (run-with-launch {:num-turns 1 :result-error? true
                                  :result-text "API Error: 529 overloaded"}))))
  (let [[v] (run-with-launch {:num-turns 1 :result-error? true
                              :result-text "You've hit your session limit · resets 6:10pm"
                              :usage-limit {:type "five_hour" :resets-at-ms 1791475800000}})]
    (is (= :usage-limited (:outcome v)) "a usage limit is its own cause, as it is for the warden")
    (is (= "2026-10-08T16:10:00Z" (get-in v [:usage-limit :resets-at]))))
  (is (nil? (first (run-with-launch {:num-turns 0 :result-error? false})))
      "an agent that ran no turns and reported no error still has nothing to record"))

(deftest a-pass-after-the-tree-moved-is-told-which-tree-to-judge
  ;; After a drift stop the judge found the stale copy on its own, read a mix of
  ;; trees, and stamped its verdict with the round's pre-rewrite patch hashes.
  (let [[_ prompt] (run-with-launch {:num-turns 1 :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}
                                    {:status :workspace-drifted
                                     :drift {:reviewed-at "f66d089c" :now nil :stale? true}})]
    (is (str/includes? prompt "THE WORKING COPY MOVED UNDER THIS RUN"))
    (is (str/includes? prompt "jj file show -r f66d089c")
        "the tree the reviewers read, and how to read it without the disk")
    (is (str/includes? prompt "stale")))
  (let [[_ prompt] (run-with-launch {:num-turns 1 :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")})]
    (is (not (str/includes? prompt "MOVED UNDER THIS RUN")) "and nothing when nothing moved")))

(def ^:private phased
  (assoc design
         :invariants [{:invariant "a total is rounded exactly once" :holds :always}
                      {:invariant "one writer maintains the total" :holds :on-completion}]
         :phases [{:claim "both writers maintain the total" :habitable "h1"
                   :exit {:kind :soak :criterion "a week"}}
                  {:claim "the old writer is removed" :habitable "h2"
                   :exit {:kind :completion :criterion "done"}}]))

(defn- phased-prompt [progress]
  (verdict/build-prompt {:design phased :findings [] :history [] :rounds 1 :progress progress}))

(deftest a-phased-prompt-names-the-current-phase
  (testing "before the last phase, an on-completion invariant is excused"
    (let [p (phased-prompt {:current 1 :of 2 :landed? true :next {:claim "the old writer is removed"}})]
      (is (str/includes? p "THIS CHANGE IS PHASE 1 OF 2 — not the last"))
      (is (str/includes? p "NOT expected to hold yet"))))
  (testing "on the last phase, it is owed like any other"
    (let [p (phased-prompt {:current 2 :of 2 :landed? true :next nil})]
      (is (str/includes? p "THIS CHANGE IS PHASE 2 OF 2 — the LAST"))
      (is (str/includes? p "judge one marked \"holds on completion\" as required"))
      (is (not (str/includes? p "NOT expected to hold")))))
  (testing "when the ledger could not be read, the pass is told so"
    (is (str/includes? (phased-prompt nil) "Which phase is current could not be read"))))

(deftest an-unreadable-ledger-still-builds-the-phased-prompt
  (let [seen (atom nil)]
    (with-redefs [stages/discover-design-record (fn [_] phased)
                  stages/discover-prior-verdict (fn [_ _] nil)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/read-ws (fn [& _] (throw (ex-info "malformed ledger" {})))
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}))]
      (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                     :final {:status :clean :findings [] :history []}
                     :report {:summary {:rounds 1 :fix-attempts 0}}})
      (is (str/includes? @seen "Which phase is current could not be read")
          "a ledger that throws is an unread position, not a lost verdict"))))

(deftest a-verdict-from-an-earlier-phase-is-not-carried
  (let [same-phase? #(#'stages/same-phase? %1 %2 (constantly %3))
        prior   (assoc standing :seq 12)
        gate    {:seq 14 :kind :phase-gate :opens "the old writer is removed"}
        before  [{:seq 10 :kind :design} {:seq 12 :kind :design-verdict}]]
    (testing "a gate opened after the verdict moved the question it answered"
      (is (not (same-phase? phased prior (conj before gate)))))
    (testing "within one phase, the verdict still answers"
      (is (same-phase? phased prior before))
      (is (same-phase? phased (assoc prior :seq 15) (conj before gate))))
    (testing "an unread position is not one the verdict is known to share"
      (is (not (same-phase? phased prior nil))))
    (testing "an unphased design has no phase to move"
      (is (same-phase? design prior nil))))
  (let [launched (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] phased)
                  ws/latest-entry (fn [_ _ kind]
                                    (when (= :design-verdict kind) (assoc standing :seq 12)))
                  standing/governing-design (fn [_ _] phased)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/read-ws (fn [& _] {:entries [{:seq 12 :kind :design-verdict}
                                                  {:seq 14 :kind :phase-gate
                                                   :opens "the old writer is removed"}]})
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! launched first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}))]
      (let [v (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                             :final {:status :clean :findings [] :history []}
                             :report {:summary {:rounds 2 :fix-attempts 0}}})]
        (is (str/includes? @launched "THIS CHANGE IS PHASE 2 OF 2 — the LAST")
            "the last phase's judgment of :on-completion claims is made, not carried")
        (is (nil? (:carried-from v)))
        (is (not (str/includes? @launched "WHAT YOU CONCLUDED LAST TIME"))
            "an earlier phase's verdict is not offered as the standing answer")
        (is (nil? (stages/standing-needs "/w" nil))
            "nor are its :needs handed to the next run's reviewers as outstanding")))
    (with-redefs [stages/discover-design-record (fn [_] phased)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/read-ws (fn [& _] {:entries [{:seq 12 :kind :design-verdict}]})
                  ws/latest-entry (fn [_ _ kind]
                                    (when (= :design-verdict kind) (assoc standing :seq 12)))]
      (is (= "- header.clj:12 — reads the unread count a second time"
             (:needs (stages/standing-needs "/w" nil)))
          "within its own phase, the verdict's unraised defects still reach the reviewers"))))

(deftest an-unphased-prompt-says-nothing-about-phases
  (is (not (str/includes? (verdict/build-prompt {:design design :findings [] :history [] :rounds 1})
                          "PHASES"))))

(deftest still-owed-counts-an-inherited-row-once
  ;; The one derivation the status, the entry and the headline all read.
  (let [final {:history []
               :findings [{:id "x" :handle "a" :title "re-found under new words"
                           :disposition :fix}]
               :carry {:inherited-open [{:id "a" :title "the original" :disposition :fix}
                                        {:id "b" :title "untouched" :disposition :park
                                         :handed true}]}}]
    (is (= [["x" nil] ["b" true]]
           (mapv (juxt :id :inherited) (verdict/still-owed final)))
        "a row a finding was filed under is that finding's; the rest are
         carried, marked, and without the last run's claim of an unread repair")
    (is (not (verdict/still-answers? {:verdict :sound} (assoc final :findings []) {}))
        "a verdict is not carried over a workstream still holding a row")))

(deftest the-file-a-fixer-named-rides-on-the-owed-row
  ;; prior-open carries a row past one hop on `:belongs-in`, and it can only read
  ;; what the entry wrote — on this run's own rows and on the inherited ones alike.
  (let [final {:history []
               :findings [{:id "x" :title "t" :disposition :fix :belongs-in "org/domain.clj"}]
               :carry {:inherited-open [{:id "b" :title "u" :disposition :fix
                                         :belongs-in "org/other.clj"}]}}]
    (is (= [["x" "org/domain.clj"] ["b" "org/other.clj"]]
           (mapv (juxt :id :belongs-in) (verdict/owed-rows final))))))

(deftest a-finding-settled-absent-and-not-raised-again-is-owed-by-nobody
  ;; review-d28d73aa published 7 open where the tip held 1 park: two of them were
  ;; findings a fixer had shown were already gone.
  (let [final {:history [{:iter 1 :fixes []
                          :findings [{:id "a" :title "t" :disposition :closed
                                      :authority "absent-at-head"}]}]
               :findings []}]
    (is (empty? (verdict/still-owed final)))))

;; ── A verdict reconciled with the run it judged ────────────────────────────

(def ^:private judged
  {:format :design-verdict :verdict :sound :round 2 :design-seq 3 :reason "r"})

(deftest an-unraised-row-restating-a-raised-finding-is-not-kept-again
  ;; Two runs published `2 still open · 1 kept` over one set of two defects:
  ;; the verdict restated the open findings, and the count took it for a third.
  (let [final {:findings [{:handle "54a44beb" :title "sniff" :disposition :fix}]
               :history []}
        v     (verdict/against-the-run
               (assoc judged :unraised [{:where "a.clj:1" :what "the sniff again"
                                         :finding "54a44beb"}
                                        {:where "b.clj:9" :what "nobody saw this"}])
               final [] nil)]
    (is (= [{:where "b.clj:9" :what "nobody saw this"}] (:unraised v))
        "a row naming a finding the run raised is that finding, counted already")))

(deftest an-invariant-an-open-finding-contradicts-is-unmet-not-held
  ;; A sound verdict has no slot for a design the code falls short of, so the
  ;; judge listed as confirmed the claim a still-open finding contradicts by id.
  (let [final {:findings [{:handle "54a44beb" :title "sniff" :disposition :fix
                           :contradicts "parsed-before-kept"}]
               :history []}
        v     (verdict/against-the-run
               (assoc judged :invariants-held ["[parsed-before-kept]" "one-writer"])
               final [] nil)]
    (is (= ["one-writer"] (:invariants-held v))
        "the ledger may not call a claim confirmed that an open finding contradicts")
    (is (= [{:invariant "[parsed-before-kept]" :finding "54a44beb"}] (:invariants-unmet v))
        "the design stands and the code falls short, which is a different entry")
    (is (= v (report/validate-event :design-verdict v)))))

(deftest an-invariant-the-judge-could-not-verify-is-never-held
  ;; A sound verdict listed `linux-unchanged` as confirmed while its own :needs
  ;; said the Linux path was never run, and the owed verification read as
  ;; nobody owing anything.
  (let [v (verdict/parse
           (fenced (str "{\"verdict\":\"sound\",\"reason\":\"r\","
                        "\"invariants_held\":[\"[linux-unchanged]\",\"one-writer\"],"
                        "\"invariants_unverified\":[{\"invariant\":\"linux-unchanged\","
                        "\"missing\":\"the cgroup tests on Linux\"},{\"invariant\":\" \"}]}"))
           2 3)
        r (verdict/against-the-run v {:findings [] :history []} [] nil)]
    (is (= [{:invariant "linux-unchanged" :missing "the cgroup tests on Linux"}]
           (:invariants-unverified r))
        "the evidence that would confirm it is what the person owes, so it travels with the row")
    (is (= ["one-writer"] (:invariants-held r))
        "held means the judge confirmed it — an invariant it says it could not confirm is not held")
    (is (= r (report/validate-event :design-verdict r)))))

(deftest an-unverified-invariant-an-open-finding-contradicts-is-unmet
  (let [final {:findings [{:handle "54a44beb" :title "t" :disposition :fix
                           :contradicts "linux-unchanged"}]
               :history []}
        v     (verdict/against-the-run
               (assoc judged
                      :invariants-held ["linux-unchanged"]
                      :invariants-unverified [{:invariant "[linux-unchanged]" :missing "m"}])
               final [] nil)]
    (is (= [{:invariant "linux-unchanged" :finding "54a44beb"}] (:invariants-unmet v))
        "the finding answers what the missing evidence was for, and it is counted once")
    (is (nil? (:invariants-unverified v)))
    (is (nil? (:invariants-held v)))))

(deftest an-unverified-id-the-design-does-not-state-is-dropped-and-recorded
  (let [v ((var verdict/held-to-record)
           {:verdict :sound
            :invariants-unverified [{:invariant "[rounded-once]" :missing "m"}
                                    {:invariant "not-a-claim" :missing "m"}]}
           #{"rounded-once"} nil #{} #{})]
    (is (= [{:invariant "rounded-once" :missing "m"}] (:invariants-unverified v))
        "an id no record carries is owed by nobody, and counted it moved the owed figure over an unmoved tree")
    (is (= [{:id "not-a-claim" :listed-as :invariants-unverified}] (:off-record v)))))

(deftest a-standing-answer-is-recorded-with-the-item-it-answers
  (let [v (verdict/against-the-run
           (assoc judged ::verdict/standing-answers [{:index 1 :answer "179 tests, no stall"}
                                                     {:index 5 :answer "names nothing"}])
           {} ["the UTC question" "confirm the live tests do not stall"] nil)]
    (is (= [{:item "confirm the live tests do not stall" :answer "179 tests, no stall"}]
           (:standing-answered v))
        "matched by index, and an index outside the list names nothing")
    (is (= v (report/validate-event :design-verdict v)))))

(def ^:private roster-item
  "A standing item as `report/stopped-on` builds it — a map, not a sentence."
  {:what "Observe roster reads before the cut" :why-no-finding "no layer owns it"})

(deftest a-standing-answer-carries-the-item-that-retires-it
  ;; The answer was recorded as the item printed whole, the payload compared that
  ;; string against the maps it was filtering, nothing ever matched, and every
  ;; item a verdict answered was published open again beside its answer.
  (let [v (verdict/against-the-run
           (assoc judged ::verdict/standing-answers [{:index 0 :answer "repaired at roster.clj:93"}])
           {} [roster-item] nil)
        answered (:standing-answered v)]
    (is (= [{:item (:what roster-item) :standing roster-item
             :answer "repaired at roster.clj:93"}]
           answered)
        "a person reads the text; the run retires the item")
    (is (verdict/answers-standing? answered roster-item)
        "the answer names the very item the warden left standing")
    (is (not (verdict/answers-standing? answered {:what "something else"})))
    (is (= v (report/validate-event :design-verdict v))
        "and the ledger takes the item it carries")
    (is (verdict/answers-standing? [{:item (str roster-item) :answer "a"}] roster-item)
        "a verdict recorded before answers carried the item is still carried
         forward, and its printed item must still retire what it answered")))

(def ^:private unplaced-row
  "A row the last run left owed whose layer this stack no longer has."
  {:id "12a4597f" :title "roster reads race the cut" :where "students.clj:93"
   :layer "students-domain" :disposition :fix})

(def ^:private quiet-run-over-an-unplaced-row
  "Two quiet rounds, the only thing owed a row no reviewer was ever shown — the
   terminal ctx the run in ws-20261002-d44a4e ended on."
  (let [final {:status :unresolved :findings [] :history [{:findings []}] :iter 2
               :carry {:inherited-open [unplaced-row]}
               :unplaced [(stages/unplaced-standing unplaced-row)]}]
    (assoc final :owed (verdict/still-owed final))))

(deftest an-inherited-row-the-verdict-answers-is-settled-before-the-status
  (let [v     (verdict/against-the-run
               (assoc judged ::verdict/inherited-answers
                      [{:id "12a4597f" :evidence "students.clj:93-105 guards the read"}
                       {:id "not-held" :evidence "x.clj:1"}])
               quiet-run-over-an-unplaced-row [] nil)
        final (verdict/settled quiet-run-over-an-unplaced-row v)]
    (is (= [{:id "12a4597f" :evidence "students.clj:93-105 guards the read"}]
           (:inherited-answered v))
        "an id the run is not holding answers nothing")
    (is (= v (report/validate-event :design-verdict v)))
    (is (= :clean (:status final))
        "two quiet readings and nothing owed is clean — unresolved asked a person
         to decide what the run's own verdict had already read in the code")
    (is (empty? (verdict/owed-rows final))
        "the :review entry and the gate read this list, so neither re-asks it")
    (is (nil? (:standing (nido.review.report/stopped-on final)))
        "nor does the report still name the row as handed to nobody")))

(deftest a-repair-the-verdict-reads-in-the-code-is-not-owed
  ;; review-d8d12d48: a fixer landed a repair and left bf3d5dac partial, the
  ;; verdict read it repaired, and the run ended :unresolved over it all the
  ;; same. review-9c3bdadf: the cap ended the run on a repair no round re-read,
  ;; the verdict said it was fixed, and the headline still counted it open.
  (let [final (let [f {:status :unresolved :iter 3
                       :history [{:iter 1
                                  :fixes [{:layer "a" :commit "c1" :handed ["bf3d5dac"] :repaired []
                                           :partial [{:id "bf3d5dac" :evidence "the label"}]}]
                                  :findings [{:handle "bf3d5dac" :title "exercise id"
                                              :disposition :fix}]}
                                 {:iter 2
                                  :fixes [{:layer "a" :commit "c2" :handed ["1d32b0e2"]}]
                                  :findings [{:handle "1d32b0e2" :title "registry"
                                              :disposition :fix}]}]
                       :fixes [{:layer "a" :commit "c2" :handed ["1d32b0e2"]}]
                       :findings [{:handle "1d32b0e2" :title "registry" :disposition :fix}
                                  {:handle "77aa" :title "untouched" :disposition :fix}]}]
                (assoc f :owed (verdict/still-owed f)))
        v     (verdict/against-the-run
               (assoc judged ::verdict/inherited-answers
                      [{:id "bf3d5dac" :evidence "analytics.clj:294 prints it"}
                       {:id "1d32b0e2" :evidence "registry.clj:12 agrees"}
                       {:id "77aa" :evidence "x.clj:1"}])
               final [] nil)
        final' (verdict/settled final v)]
    (is (= ["bf3d5dac" "1d32b0e2"] (mapv :handle (verdict/repaired-unread final)))
        "a partial beside a landed edit, and a repair the final round landed")
    (is (= #{"bf3d5dac" "1d32b0e2"} (set (map :id (:inherited-answered v))))
        "a row no fixer repaired is not the verdict's to answer")
    (is (= {"bf3d5dac" "analytics.clj:294 prints it" "1d32b0e2" "registry.clj:12 agrees"}
           (:verified-by-verdict final')))
    (is (= ["77aa"] (mapv :handle (:owed final')))
        "what the verdict read repaired is not owed")
    (is (= :unresolved (:status final')))
    (testing "and with nothing else owed the run ends as its rounds would have"
      (let [f (update final :findings (partial filterv #(not= "77aa" (:handle %))))]
        (is (= :converged (:status (verdict/settled f (verdict/against-the-run
                                                       (assoc judged ::verdict/inherited-answers
                                                              (:inherited-answered v))
                                                       f [] nil))))))))
  (testing "the judge is asked about them by id"
    (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 2
                                   :repaired-unread [{:handle "bf3d5dac" :title "exercise id"}]})]
      (is (str/includes? p "OPEN BESIDE A REPAIR NO ROUND RE-READ"))
      (is (str/includes? p "- bf3d5dac exercise id")))))

(deftest an-inherited-row-is-put-to-the-verdict-as-a-question
  ;; A row no reviewer was shown, or that no warden ever ruled on, is one the
  ;; verdict is the only reader of — told so, it answers rather than glances.
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 2
                                 :inherited [(assoc unplaced-row :question :unplaced)
                                             {:id "0146e478" :title "t" :question :unruled}]})]
    (is (str/includes? p "12a4597f roster reads race the cut"))
    (is (str/includes? p "no reviewer was shown it"))
    (is (str/includes? p "no warden ever ruled on it"))
    (is (str/includes? p "inherited_answered by its id"))))

(def ^:private closed-placement
  {:handle "f4b8ffc6" :title "parse-ops placement" :disposition :closed
   :authority :false-positive :owner-layer "parse-ops" :because "the record allows it"})

(deftest a-close-the-verdict-contests-reopens-as-a-park
  ;; The warden closed one placement three rounds running; the verdict said the
  ;; close did not settle it, and the run counted it settled all the same.
  (let [final (let [f {:status :converged :findings [closed-placement] :history [] :iter 3}]
                (assoc f :owed (verdict/still-owed f)))
        v     (verdict/against-the-run
               (assoc judged ::verdict/contested-closes
                      [{:id "f4b8ffc6" :reason "parse_ops.clj:40 still reads the cache"}
                       {:id "never-closed" :reason "r"}])
               final [] nil)
        final' (verdict/settled final v)
        [park] (verdict/owed-rows final')]
    (is (= [{:id "f4b8ffc6" :reason "parse_ops.clj:40 still reads the cache"}]
           (:contested-closes v))
        "only a finding a warden closed can have its close contested")
    (is (= :unresolved (:status final')) "a park is owed, so the run did not converge")
    (is (= :park (:disposition park)) "it goes to a person as a question, not to a fixer")
    (is (str/includes? (:because park) "parse_ops.clj:40")
        "and the person is told why the close did not hold")
    (is (contains? (get-in final' [:carry :parks]) "f4b8ffc6")
        "the report's :parked names it too")))

(deftest a-standing-item-the-verdict-answered-leaves-the-entry
  ;; A quiet run has no warden, so the item was carried to the next run and the
  ;; one after, each re-publishing what a verdict had already answered.
  (let [final {:status :clean :findings [] :history [{:findings []}]
               :carry {:inherited-standing [roster-item]}}
        v     (verdict/against-the-run
               (assoc judged ::verdict/standing-answers [{:index 0 :answer "answered"}])
               final [roster-item] nil)]
    (is (nil? (:standing (nido.review.report/stopped-on (verdict/settled final v))))
        "the :review entry's :standing is what the next run's prior-standing reads")
    (is (= final (verdict/settled final nil)) "no verdict answers nothing")))

(deftest a-verdict-records-the-tree-it-read
  (is (= ["aaa" "bbb"]
         (:patch-hashes (verdict/against-the-run judged {:patch-hashes #{"bbb" "aaa"}} [] nil)))
      "sorted, so two runs over one tree record one value")
  (is (nil? (:patch-hashes (verdict/against-the-run
                            judged {:patch-hashes #{"aaa"} :fixes [{:layer "l"}]} [] nil)))
      "a repair after the reading moved the tree the judge read, so the hashes
       before it are not that tree — and an unstamped verdict is never carried"))

(deftest the-prompt-numbers-the-standing-items
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1
                                 :standing ["the UTC question" "run the live tests"]})]
    (is (str/includes? p "0: the UTC question\n1: run the live tests")
        "answered by index, so the fold that retires one never matches reworded prose")))

;; ── What the next judge is told about the standing verdict ─────────────────

(defn- judged-prompt
  "The prompt `run!` hands the judge for `final`, with `prior` standing."
  [prior final]
  (let [seen (atom nil)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] prior)
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"strained\",\"reason\":\"r\"}")}))]
      (verdict/run! {:cwd "/w" :run-id "r" :budget "30m" :final final
                     :report {:summary {:rounds 2 :fix-attempts 0}}})
      @seen)))

(deftest the-standing-verdict-is-named-by-entry-and-run
  ;; Named by round alone, a judge cited `round 6` — another run's — in an entry
  ;; headed `after round 3`, and a reader could not tell which run it meant.
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 3
                                 :prior (assoc standing :run-id "review-9c8c06e1")})]
    (is (str/includes? p "entry 12, reached by run review-9c8c06e1, after its round 4")
        "the entry and the run are what place a round number that is not this run's")
    (is (str/includes? p "never as `round N`")))
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 3
                                 :prior (assoc (verdict/carried-forward standing) :seq 15)})]
    (is (str/includes? p "entry 12")
        "a carried verdict is named where a judge reached it, not where it was copied")))

(deftest the-judge-is-told-which-layers-moved-since-its-verdict
  ;; Told the verdict stood `unless this round moved it`, a judge answered
  ;; `nothing moved` over three layers edited between runs, and republished
  ;; advice about a fixer this run never dispatched.
  (let [p (judged-prompt standing
                         {:status :escalated :history []
                          :findings [{:title "t" :body "b" :disposition :park}]
                          :patch-hashes #{"aaa" "ccc"}
                          :reviews [{:target {:label "tool-env" :patch-hash "ccc"}}]
                          :skipped [{:label "drop-loop" :patch-hash "aaa"}]})]
    (is (str/includes? p "SINCE THAT VERDICT THESE LAYERS CHANGED: tool-env.")
        "only the layer holding a patch that verdict never read is named")
    (is (str/includes? p "drop any that names a fixer or a repair of that earlier run")))
  (let [p (judged-prompt standing
                         {:status :escalated :history []
                          :findings [{:title "t" :body "b" :disposition :park}]
                          :patch-hashes #{"aaa" "bbb"}
                          :reviews [{:target {:label "tool-env" :patch-hash "bbb"}}]})]
    (is (str/includes? p "The tree is the one that verdict read")
        "an unmoved tree is said so, so `nothing moved` is a reading and not a guess")
    (is (not (str/includes? p "THESE LAYERS CHANGED"))))
  (let [p (judged-prompt (dissoc standing :patch-hashes)
                         {:status :escalated :history []
                          :findings [{:title "t" :body "b" :disposition :park}]
                          :patch-hashes #{"aaa"}})]
    (is (not (or (str/includes? p "THESE LAYERS CHANGED")
                 (str/includes? p "The tree is the one")))
        "a verdict that recorded no tree supports no claim about movement either way")))

(deftest earlier-advice-is-offered-by-index-with-the-entry-it-was-first-given-in
  ;; Asked to copy earlier advice into `needs` word for word, a judge prefixed it
  ;; `Copied from the earlier verdict, still owed.` once per verdict, so the label
  ;; piled up and nothing said how old the advice was.
  (let [p (verdict/build-prompt {:design design :prior standing
                                 :findings [] :history [] :rounds 2})]
    (is (str/includes? p "0: (owed since entry 12) reconcile the indicator with the header badge"))
    (is (str/includes? p "Keep each\n  piece of its advice by index in `advice_kept`"))
    (is (not (str/includes? p "WORD FOR WORD")))))

(deftest advice-items-age-from-the-entry-that-first-gave-them
  (is (= [{:text "reconcile the indicator with the header badge, or say why both" :since-seq 12}]
         (#'verdict/advice-items standing))
      "a verdict recorded before advice was itemised offers its :needs as one item")
  (is (= [{:text "old" :since-seq 4} {:text "new" :since-seq 9}]
         (#'verdict/advice-items {:seq 20 :carried-from 9
                                :advice [{:text "old" :since-seq 4} {:text "new"}]}))
      "an item with no age is the entry's own, and a carried entry's own is the one it was carried from")
  (is (= [] (#'verdict/advice-items {:seq 3 :needs "  "}))))

(deftest kept-advice-is-carried-with-its-age-and-new-advice-comes-first
  (let [offered [{:text "say why both badges" :since-seq 12} {:text "rename the flag" :since-seq 30}]
        v (#'verdict/with-advice {:verdict :strained :needs " amend the record "
                                ::verdict/advice-kept [1 1 7]}
                               offered)]
    (is (= [{:text "amend the record"} {:text "rename the flag" :since-seq 30}] (:advice v))
        "a kept index is carried once; one outside what was offered names nothing")
    (is (= "amend the record\n\n(owed since entry 30) rename the flag" (:needs v))
        ":needs stays the one string every reader of advice reads, its age from the data")
    (is (not (contains? v ::verdict/advice-kept))))
  (is (= {:verdict :sound}
         (#'verdict/with-advice {:verdict :sound} [{:text "x" :since-seq 1}]))
      "advice the judge did not keep is let go"))

(deftest each-set-aside-is-ruled-by-index-and-recorded-in-its-own-words
  ;; With no slot for a dismissal, dismissed set-asides left no record and came
  ;; back in a later run as fresh findings.
  (let [final {:findings [] :history []
               :carry {:set-aside [{:layer "route" :round 1 :observation "reads twice" :why "cheap"}
                                   {:layer "view" :round 2 :observation "label drifts" :why "style"}]}}
        v (verdict/against-the-run
           {:format :design-verdict :verdict :sound :round 2 :design-seq 3 :reason "r"
            ::verdict/set-aside-ruled [{:index 1 :ruling :dismissed :evidence "view.clj:4 — one label"}
                                       {:index 1 :ruling :confirmed :evidence "view.clj:9 — again"}
                                       {:index 5 :ruling :dismissed :evidence "x.clj:1 — nothing"}
                                       {:index 0 :ruling :confirmed :evidence "route.clj:7 — reads twice"}]}
           final [] nil)]
    (is (= [{:observation "reads twice" :layer "route" :round 1 :ruling :confirmed
             :evidence "route.clj:7 — reads twice"}
            {:observation "label drifts" :layer "view" :round 2 :ruling :dismissed
             :evidence "view.clj:4 — one label"}]
           (:set-aside-ruled v)))
    (is (= v (report/validate-event :design-verdict v)))))

(deftest the-set-aside-list-is-numbered-and-kept-out-of-the-findings
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1
                                 :set-aside [{:layer "route" :round 1 :observation "reads twice" :why "cheap"}]})]
    (is (str/includes? p "0: route, round 1: reads twice — set aside: cheap"))
    (is (str/includes? p "a fresh reading, even where an earlier verdict's advice covers the same"))
    (is (str/includes? p "never name one in findings_classified"))))

(def ^:private unmet-prior
  (assoc standing :invariants-unmet [{:invariant "a total is rounded exactly once"
                                      :finding "f94e0553"}]))

(def ^:private run-holding-the-park
  "A run whose only remainder is a park the last run left, filed under an id that
   is not the finding the prior verdict named."
  {:findings [] :history []
   :carry {:inherited-open [{:id "ecbe91d8" :title "census misses the moved owners"
                             :disposition :park}]}})

(defn- judged-over-the-park [answer prior]
  (-> (verdict/parse (fenced (json/generate-string (merge {"verdict" "sound" "reason" "r"} answer)))
                     2 3)
      (verdict/against-the-run run-holding-the-park [] prior)))

(deftest an-unmet-invariant-stays-unmet-while-its-park-is-open
  ;; A judge citing its last verdict flipped an invariant from unmet to held,
  ;; calling the evidence unchanged, while the park that kept it unmet was open.
  (let [v (judged-over-the-park {"invariants_held" ["a total is rounded exactly once"]} unmet-prior)]
    (is (= [{:invariant "a total is rounded exactly once" :finding "ecbe91d8"}]
           (:invariants-unmet v))
        "held over an open park and no stated change, it is recorded unmet — and
         named by the park still holding it, since the prior's finding is gone")
    (is (nil? (:invariants-held v)))
    (is (= v (report/validate-event :design-verdict v))))
  (let [v (judged-over-the-park {} unmet-prior)]
    (is (= ["a total is rounded exactly once"] (map :invariant (:invariants-unmet v)))
        "a judge that says nothing about it does not quietly retire it either"))
  (testing "the prompt says so, and names the parks"
    (let [p (verdict/build-prompt {:design design :prior unmet-prior :parks [{:id "ecbe91d8" :title "t"}]
                                   :findings [] :history [] :rounds 2})]
      (is (str/includes? p "It named these invariants UNMET"))
      (is (str/includes? p "- ecbe91d8 t"))
      (is (str/includes? p "STAYS unmet unless you name what\nchanged")))))

(deftest an-unmet-invariant-is-lifted-only-by-naming-what-changed
  (let [v (judged-over-the-park {"invariants_held" ["a total is rounded exactly once"]
                   "unmet_lifted" [{"invariant" "a total is rounded exactly once"
                                    "changed" "census.clj:557 — the scanner now tracks the doors"}]}
                  unmet-prior)]
    (is (= ["a total is rounded exactly once"] (:invariants-held v)))
    (is (nil? (:invariants-unmet v)))
    (is (str/includes? (:reason v) "census.clj:557 — the scanner now tracks the doors")
        "what changed is on the entry that lifts it, where a reader of the flip finds it")
    (is (= v (report/validate-event :design-verdict v))))
  (let [v (judged-over-the-park {"invariants_held" ["a total is rounded exactly once"]
                   "inherited_answered" [{"id" "ecbe91d8" "evidence" "census.clj:557 — tracked"}]}
                  unmet-prior)]
    (is (= ["a total is rounded exactly once"] (:invariants-held v))
        "a park the verdict settles with evidence holds nothing open"))
  (let [v (judged-over-the-park {"invariants_held" ["a total is rounded exactly once"]
                   "unmet_lifted" [{"invariant" "a total is rounded exactly once" "changed" "x"}]}
                  nil)]
    (is (= "r" (:reason v))
        "a lift of something no verdict held unmet lifts nothing and says nothing")))

(deftest the-verdict-prompt-is-kept-in-the-run-dir
  ;; The prompt is an argument, so agent.log never held it, and what a judge was
  ;; told could only be inferred from source at the machinery's revision.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (fs/create-dirs (fs/path tmp "runs" "r"))
        (let [seen (atom nil)
              v    (with-redefs [stages/discover-design-record (fn [_] design)
                                 stages/discover-prior-verdict (fn [_ _] nil)
                                 stages/discover-baseline (fn [_ _] nil)
                                 stages/read-stance (fn [_] nil)
                                 stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                 agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                                 (reset! seen first-message)
                                                 {:num-turns 1
                                                  :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}))]
                         (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                                        :final {:status :clean :findings [] :history []}
                                        :report {:summary {:rounds 1 :fix-attempts 0}}}))]
          (is (= @seen (slurp (str (fs/path tmp "runs" "r" "verdict-prompt.txt"))))
              "the file is exactly what the judge was handed")
          (is (= "r" (:run-id v))
              "and the verdict names the run, which is what the next judge is shown")
          (is (= v (report/validate-event :design-verdict v)))))
      (finally (fs/delete-tree tmp)))))

;; ── :unraised is what a reviewer can act on ────────────────────────────────

(deftest the-judge-holds-unraised-to-the-reviewers-bar
  ;; Its rows are seeded to reviewers told to ignore documentation nits, so a
  ;; nit filed there can never become a finding and is copied forward as kept.
  (let [p (verdict/build-prompt {:design design :findings [] :history [] :rounds 1})]
    (is (str/includes? p "hold a row to that bar")
        "unraised is held to the bar of the reviewers it is handed to")
    (is (str/includes? p "A stale docstring or comment, a test name, a label, naming or style is\n  NOT a defect here")
        "tidying is named, since it is what filled unraised")
    (is (str/includes? p "a chore for a person, and goes in\n  needs")
        "and it has somewhere to go that a person reads")))

(deftest a-row-outside-the-reviewed-change-is-a-persons-to-act-on
  (let [v {:verdict :sound :reason "r" :needs "decide how the region model classifies db"
           :unraised [{:where "turn.clj:40" :what "reads twice"}
                      {:where ".fukan/regionmodel/brian.clj:103" :what "misclassifies db"}]}
        r (verdict/outside-the-change v ["src/turn.clj"])]
    (is (= [{:where "turn.clj:40" :what "reads twice"}] (:unraised r))
        "a row in range stays where the next run's reviewers read it")
    (is (str/starts-with? (:needs r) "decide how the region model classifies db\n\n")
        "the judge's own advice is kept, first")
    (is (str/includes? (:needs r) "- .fukan/regionmodel/brian.clj:103 — misclassifies db")
        "and the row no reviewer of this branch can raise reaches a person instead"))
  (testing "with every row outside, nothing is left kept"
    (is (nil? (:unraised (verdict/outside-the-change
                          {:verdict :sound :unraised [{:where "a.clj:1" :what "w"}]}
                          ["src/b.clj"])))))
  (testing "a range nobody recorded moves nothing"
    (let [v {:verdict :sound :unraised [{:where "a.clj:1" :what "w"}]}]
      (is (= v (verdict/outside-the-change v nil)))
      (is (= v (verdict/outside-the-change v []))))))

(deftest the-judge-is-shown-the-rows-an-amendment-did-not-answer
  ;; It is the one reader that writes unraised. A row it is never shown is lost
  ;; after the first run on the amended record, however long it stays in the code.
  (let [seen (atom nil)]
    (with-redefs [stages/discover-design-record (fn [_] design)
                  stages/discover-prior-verdict (fn [_ _] nil)
                  stages/across-amendment (fn [_ _] {:verdict :sound :design-seq 2
                                                     :unraised [{:where "job/sync.clj:244"
                                                                 :what "two writes, no transaction"}]})
                  stages/discover-baseline (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! seen first-message)
                                  {:num-turns 1
                                   :result-text (fenced "{\"verdict\":\"sound\",\"reason\":\"r\"}")}))]
      (verdict/run! {:cwd "/w" :run-id "r" :budget "30m"
                     :final {:status :clean :findings [] :history []}
                     :report {:summary {:rounds 1 :fix-attempts 0}}})
      (is (str/includes? @seen "BEFORE THE DESIGN RECORD WAS LAST AMENDED"))
      (is (str/includes? @seen "- job/sync.clj:244 — two writes, no transaction"))
      (is (not (str/includes? @seen "WHAT YOU CONCLUDED LAST TIME"))
          "its verdict judged another record and is still not the standing answer"))))

(deftest a-park-keeps-its-handle-as-its-ledger-id
  ;; One parked question took a new id every run — edc1d304, then 303ca07e,
  ;; then 593ee1d3 — because its :open row was written under the reviewer's
  ;; per-run id and the next run seeds its handles from the row ids.
  (let [final {:status :unresolved :iter 2 :history [{:findings []}]
               :findings [{:id "73ebd36a" :handle "593ee1d3" :title "who owns the cut"
                           :disposition :park :owner-layer "domain"}]}
        [row] (verdict/owed-rows (assoc final :owed (verdict/still-owed final)))]
    (is (= "593ee1d3" (:id row))
        "the row is filed under the handle, so the next run, its report and its blocker name one park")))

(deftest a-row-filed-under-its-handle-still-answers-to-a-plain-re-raise
  ;; Filed under the handle, a row's id is the FIRST raising's; a reviewer
  ;; re-raising the defect at its latest site derives the latest one, and no
  ;; warden is there to say they are the same.
  (let [final {:status :unresolved :iter 2 :history [{:findings []}]
               :findings [{:id "73ebd36a" :handle "593ee1d3" :title "t" :disposition :fix}]}
        [row] (verdict/owed-rows (assoc final :owed (verdict/still-owed final)))]
    (is (= {:id "593ee1d3" :aka "73ebd36a"} (select-keys row [:id :aka])))
    (is (empty? (stages/unanswered-of [(assoc row :inherited true)]
                                      [[{:id "73ebd36a" :title "t" :disposition :fix}]]))
        "a re-raise under the latest id is this run's again, not counted twice")))

(deftest the-judge-is-told-what-it-can-run-and-what-no-round-could-raise
  (let [p (verdict/build-prompt
           {:design design :findings [] :history [] :rounds 1
            :toc [{:label "layer-4" :out-of-scope "admin and jobs' direct Persistence calls"}
                  {:label "layer-1"}]
            :set-aside [{:layer "materials" :round 1
                         :observation "read_passage marks a page before the first block"
                         :why "its own tests expect it"}]
            :amended {:unraised [] :needs "Decide whether this round is phase 1's boundary"}})]
    (is (str/includes? p "layer-4: admin and jobs' direct Persistence calls")
        "a gap a brief deferred must not read as reviewer blindness")
    (is (not (str/includes? p "layer-1:")) "a layer that declared nothing has no row")
    (is (str/includes? p "0: materials, round 1: read_passage marks a page")
        "a mismatch a reviewer already read is confirmed or dismissed, not re-derived")
    (is (str/includes? p "Decide whether this round is phase 1's boundary")
        "advice survives an amendment instead of being re-spent per record")
    (is (str/includes? p "OUT OF YOUR\n  REACH")
        "unverified is for what the judge cannot run, not what it did not")
    (is (str/includes? p "in pressure.")
        "a pressure found with no finding has its own field, not :sound plus prose"))
  (is (not (str/includes? (verdict/build-prompt {:design design :findings [] :history [] :rounds 1})
                          "OUT OF SCOPE"))))

(deftest a-pressure-is-parsed-into-its-own-field
  (let [v (verdict/parse (fenced "{\"verdict\":\"strained\",\"reason\":\"r\",\"pressure\":\" the model reaches the engine \"}")
                         1 3)]
    (is (= "the model reaches the engine" (:pressure v)))
    (is (= v (report/validate-event :design-verdict v)))))

(deftest a-design-check-the-last-round-could-not-decide-holds-the-run-unresolved
  (testing "the verdict reads no checker, so an answer it gives cannot settle what one would have"
    (let [gap {:what "design undecided: one law over its budget" :why-no-finding "…"}]
      (is (= :unresolved (:status (verdict/settled {:status :clean :iter 2 :findings []
                                                    :design-undecided gap}
                                                   {})))))))

(deftest a-review-entry-names-only-the-cited-designs-claims
  (let [entry {:format :review-report
               :open [{:title "a" :claims ["c1" "gone"]} {:title "b" :claims ["gone"]}
                      {:title "c" :inherited true :claims ["c2"]}]
               :kept [{:title "d" :claims ["c2" "c1"]}]}
        cut   (verdict/cut-row-claims entry #{"c1" "c2"})]
    (is (= [["c1"] nil ["c2"]] (mapv :claims (:open cut)))
        "each row cut to the design's ids, inherited rows too")
    (is (not (contains? (second (:open cut)) :claims)) "a row left naming none carries no :claims")
    (is (= [["c2" "c1"]] (mapv :claims (:kept cut))))
    (is (every? #(not (contains? % :claims)) (:open (verdict/cut-row-claims entry #{})))
        "an entry citing no design names none")))

(deftest a-ledger-row-keeps-the-claims-its-finding-named
  (is (= ["c1"] (:claims (first (verdict/ledger-findings #{} [{:id "f" :title "t" :claims ["c1"]}])))))
  (is (not (contains? (first (verdict/ledger-findings #{} [{:id "f" :title "t"}])) :claims))))

(def ^:private an-envisioned-design
  {:seq 4 :format :design :envisioned true :intent {:seq 1} :summary "one reader of the address"
   :scope ["shop.address"] :serves {"address-read" [1]}
   :argue [{:element "address-read" :part 1 :premises ["one-reader" "declared-elsewhere"]
            :because "one reader agrees with itself"}]
   :design {:claims {"no-loss" {:doc "No address\n   is lost." :owner "address-read"
                                :reads ["address-read"]}}}})

(deftest the-judge-is-shown-the-claims-an-envisioned-design-rests-on
  ;; An envisioned record names its claims and does not state them, so the judge would be shown no
  ;; design at all: the prompt carries each claim, its statement and its owner, as the design
  ;; record was offered with them (`stages/discover-design-record`).
  (let [d (assoc an-envisioned-design
                 :rested-on [{:id "one-reader" :statement "Exactly one reader reads the address."
                              :owner "address-read"}
                             {:id "declared-elsewhere"}
                             {:id "no-loss" :statement "No address is lost." :owner "address-read"}])
        p (verdict/build-prompt {:design d :findings [] :history [] :rounds 1})]
    (is (str/includes? p "Summary: one reader of the address"))
    (is (str/includes? p "[one-reader] Exactly one reader reads the address. (owner: address-read) [holds always]"))
    (is (str/includes? p "[no-loss] No address is lost. (owner: address-read)"))
    (is (str/includes? p "[declared-elsewhere] (not stated in the design this worktree holds"))
    (is (str/includes? p "\"claims\": [{\"id\""))
    (is (not (str/includes? p "invariants_held")) "answered by id, not clause by clause")))

(deftest an-envisioned-design-owes-its-on-completion-claims-at-the-last-phase
  ;; The plan lives on the envisioned design, keyed by claim name.
  (let [d {:format :design :envisioned true :phases [{:claim "p1"} {:claim "p2"}]
           :holds {"one-reader" :on-completion "no-loss" :always}}]
    (is (= #{"one-reader"} ((var verdict/pending-claims) d {:current 1 :of 2 :next {:claim "p2"}})))
    (is (= #{} ((var verdict/pending-claims) d {:current 2 :of 2 :next nil})))))
