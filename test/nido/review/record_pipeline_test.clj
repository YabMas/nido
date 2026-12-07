;; test/nido/review/record_pipeline_test.clj
(ns nido.review.record-pipeline-test
  "The baseline round driven as a loop: what each stage does with an answer, and
   which of the ways it can go wrong are terminal. Both agents are seams — the
   codex judge through `baseline-review!`, the amender through `agent/launch!` —
   so nothing here spawns a process."
  (:require
   [nido.test.launches :as launches]
   [nido.core.client :as client]
 [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.design.check :as design-check]
   [nido.review.frontend :as frontend]
   [nido.review.layers :as layers]
   [nido.review.loop :as rloop]
   [nido.review.posing :as posing]
   [nido.review.record :as record]
   [nido.coordinator.report :as ledger-report]
   [nido.review.report :as report]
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
  "No test here launches a reviewer: a round a test does not answer itself answers nothing, and a
   stop's posing judge keeps the words it is shown (`posing/posing`). A test that answers rounds
   itself rebinds `record/run-round!` inside."
  [f]
  (with-redefs [record/run-round! (posing/posing (fn [_] {:outcome :no-output :detail "no reviewer in tests"}))]
    (f)))

(use-fixtures :each with-tmp-nido-root with-no-reviewer)

(def ^:private a-baseline
  {:format :baseline
   :modules [{:id "mod-the-order-aggregate" :module "the order aggregate"
              :hides "the order in which lines are summed"
              :interface "an order's total"}]
   :composition "only the aggregate sees the lines, so only it sums them"
   :area "order totalling"
   :bounded-by "money amounts on an order"
   :shape "the aggregate is the only thing that sums lines"
   :load-bearing [{:id "c1" :property "the aggregate is the only summing path"
                   :evidence ["src/order/aggregate.clj:12"]}]
   :health [{:id "invoice-resums" :axis :design :observation "two summing paths"
             :evidence ["src/order/invoice.clj:88"]}]
   :read ["src/order/aggregate.clj"]})

(def ^:private a-finding
  {:cites ["the aggregate is the only summing path"]
   :claim "the invoice renderer sums independently"
   :evidence ["src/order/invoice.clj:88"]})

(defn- ctx [& {:as over}]
  (merge {:config {:cwd "/w" :run-id "r1"} :iter 1 :control :continue} over))

(defn- run [stage c] ((:run stage) c))

;; ── What identifies a baseline finding ──────────────────────────────────────

(deftest a-finding-is-keyed-on-the-code-it-cites-not-the-prose
  ;; The amender rewrites :cites — it quotes the property being refuted — so a
  ;; key over that text would make every round look new and the stall detector
  ;; would never fire.
  (is (= (record/baseline-finding-key a-finding)
         (record/baseline-finding-key
          (assoc a-finding :cites ["the aggregate is the only summing path, restated"]
                 :claim "the invoice renderer sums independently, restated")))))

(deftest two-findings-about-different-code-are-different-findings
  (is (not= (record/baseline-finding-key a-finding)
            (record/baseline-finding-key (assoc a-finding :evidence ["src/order/csv.clj:4"])))))

(deftest a-finding-citing-no-code-falls-back-to-its-text-and-cannot-collide
  (let [no-ev (dissoc a-finding :evidence)]
    (is (not= (record/baseline-finding-key no-ev)
              (record/baseline-finding-key a-finding)))
    (is (= [:cites (:cites no-ev)] (record/baseline-finding-base-key no-ev)))))

;; ── The judge stage ─────────────────────────────────────────────────────────

(deftest the-judge-reads-the-code-cwd-and-the-ledger-reads-the-other-one
  ;; A baseline describes the area BEFORE a change. Judged against a worktree that
  ;; already carries that change, the round reports the change's own modules as
  ;; things the baseline failed to mention, and the amender folds the change into
  ;; the record it was supposed to be judged against. So the revision is its own
  ;; axis: the agents read :code-cwd, the workstream still resolves from :cwd.
  (let [seen (atom nil)]
    (with-redefs [record/run-round! (fn [opts] (reset! seen opts) {:ok "{}"})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)]
      (record/baseline-review! {:cwd "/ledger" :code-cwd "/base" :run-id "r1"})
      (is (= "/base" (:cwd @seen))
          "the judge reads the base revision, not the tree the work is in"))))

(deftest code-cwd-defaults-to-the-ledger-cwd
  (let [seen (atom nil)]
    (with-redefs [record/run-round! (fn [opts] (reset! seen opts) {:ok "{}"})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)]
      (record/baseline-review! {:cwd "/ledger" :run-id "r1"})
      (is (= "/ledger" (:cwd @seen))
          "they are the same tree in the ordinary case, and nothing has to say so"))))

;; ── The tree a review read ──────────────────────────────────────────────────

(defn- reviewed-over
  "baseline-review! with a judge that finds the baseline sufficient, while the code
   identity reads as `trees` in turn — the first as the judge launches, the second
   as it returns. `answer` replaces what the round returns."
  ([trees] (reviewed-over trees {:ok "{\"verdict\":\"sufficient\",\"reason\":\"ok\",\"confirmed\":[\"c1\"],\"findings\":[]}"}))
  ([trees answer]
   (let [left (atom trees)]
     (with-redefs [record/run-round! (fn [_] answer)
                   stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                   ws/latest-entry (fn [_ _ _] (assoc a-baseline :seq 2))
                   settled/code-identity (fn [_] (let [t (first @left)] (swap! left rest) t))]
       (record/baseline-review! {:cwd "/w" :run-id "r1"})))))

(deftest a-review-names-the-tree-its-judge-read
  (let [r (reviewed-over ["tree-a" "tree-a"])]
    (is (= :sufficient (:verdict r)))
    (is (= "tree-a" (:code-identity r)))))

(deftest a-tree-that-moved-under-the-judge-is-not-recorded
  ;; The judge reads the live tree, so a confirmation made while it moved names no
  ;; single tree. The verdict still stands; it just settles nothing later.
  (let [r (reviewed-over ["tree-a" "tree-b"])]
    (is (= :sufficient (:verdict r)))
    (is (not (contains? r :code-identity)))))

(deftest a-tree-with-no-identity-is-not-recorded
  (is (not (contains? (reviewed-over [nil nil]) :code-identity))))

(deftest a-round-that-did-not-run-carries-no-tree
  (let [r (reviewed-over ["tree-a" "tree-a"] {:outcome :codex-failed :detail "d"})]
    (is (= :codex-failed (:outcome r)))
    (is (not (contains? r :code-identity)))))

(deftest an-accurate-verdict-stops-the-loop
  (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review
                                                 :verdict :sufficient :reason "ok"})
                record/append! (fn [_ _] nil)]
    (let [out (run record/judge-stage (ctx))]
      (is (= :stop (:control out)))
      (is (= :sufficient (:status out)))
      (is (= [] (:findings out))))))

(deftest findings-carry-into-the-context-and-the-loop-continues
  (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review
                                                 :verdict :falsified
                                                 :findings [a-finding]})
                record/append! (fn [_ _] nil)]
    (let [out (run record/judge-stage (ctx))]
      (is (nil? (:status out)))
      (is (= [(assoc a-finding :disputed-n 0 :raised-since 1)] (:findings out))
          "each finding carries how many times it has been objected to"))))

(deftest a-round-that-could-not-run-keeps-its-own-name
  ;; The distinction the one-shot round already held, and which matters more in
  ;; a loop: :codex-failed on round three is not convergence.
  (doseq [outcome [:codex-failed :no-output :nothing-to-check :no-record
                   :no-workstream :round-crashed :unusable-answer
                   :subjects-undeclared :declaration-unreadable]]
    (with-redefs [record/baseline-review! (fn [_] {:outcome outcome :detail "d"})
                  record/append! (fn [_ _] nil)]
      (is (= outcome (:status (run record/judge-stage (ctx))))
          (str outcome " must terminate under its own name")))))

(deftest a-judge-the-account-refused-stops-the-baseline-run-usage-limited
  (let [limit {:agent "judge" :type "seven_day" :resets-at "2026-11-29T06:00:00Z"}]
    (with-redefs [record/baseline-review! (fn [_] {:outcome :usage-limited :usage-limit limit :detail "d"})
                  record/append! (fn [_ _] nil)]
      (let [out (run record/judge-stage (ctx))]
        (is (= :usage-limited (:status out))
            "the amender, the warden and the fixers stop on this status; a refused judge is the same wait")
        (is (= limit (:usage-limit out)) "the reset is what tells a reader when a re-run can answer")))))

(deftest a-baseline-run-judges-the-ledger-it-pinned-at-start
  (let [seen (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                  record/baseline-review!    (fn [opts] (reset! seen (:ledger opts))
                                               {:outcome :no-record :detail "d"})
                  record/append!             (fn [_ _] nil)]
      (let [out (run record/judge-stage (ctx :config {:cwd "/w" :run-id "r1" :ledger [:nido "ws-1"]}))]
        (is (= [:nido "ws-1"] @seen)
            "a session restarting under the run must not change which workstream it judges")
        (is (= [:nido "ws-1"] (get-in out [:carry :ledger]))
            "the ledger rides in :carry, so a later round can tell a lost one from none")))))

(deftest a-baseline-ledger-lost-mid-run-keeps-its-own-name
  (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                record/append!             (fn [_ _] nil)]
    (is (= :ledger-lost (:status (run record/judge-stage (ctx :carry {:ledger [:nido "ws-1"]}))))
        "a run that had a workstream must not report that it never had one")))

;; ── What a claim is about ───────────────────────────────────────────────────

(def ^:private a-model-baseline
  {:format :baseline :strata [] :area "order totalling" :bounded-by "money amounts on an order"
   :model {:elements [{:id "canvas.order/aggregate" :sort :module}
                      {:id "canvas.order/total" :sort :operation}]
           :claims   [{:id "one-summing-path"
                       :about ["canvas.order/aggregate" "canvas.order/total"]
                       :statement "the aggregate is the only summing path"
                       :falsified-by "a caller that sums lines itself"
                       :evidence {:by :round}}]}})

(def ^:private aggregate-row {:id "canvas.order/aggregate" :sort :fukan.common.vocab.code.module/Module})
(def ^:private total-row {:id "canvas.order/total" :sort :fukan.common.vocab.code.operation/Operation})
(defn- listing [& rows] {:status :listed :elements (vec rows)})

(deftest a-subject-resolves-to-a-declared-element-of-its-recorded-sort
  (is (= [] (record/unresolved-subjects a-model-baseline (listing aggregate-row total-row))))
  (is (= ["canvas.order/total"]
         (record/unresolved-subjects a-model-baseline (listing aggregate-row)))
      "an element the declaration does not hold")
  (is (= ["canvas.order/total"]
         (record/unresolved-subjects
          a-model-baseline
          (listing aggregate-row (assoc total-row :sort :fukan.common.vocab.code.kind/Kind))))
      "one it holds under another sort — the record describes something else")
  (let [total-as-kind (assoc total-row :sort :fukan.common.vocab.code.kind/Kind)]
    (is (= [] (record/unresolved-subjects a-model-baseline
                                          (listing aggregate-row total-row total-as-kind)))
        "an id listed twice keeps the row of the recorded sort, whichever comes last")
    (is (= [] (record/unresolved-subjects a-model-baseline
                                          (listing aggregate-row total-as-kind total-row)))
        "and in either order"))
  (is (= ["canvas.order/total"]
         (record/unresolved-subjects
          a-model-baseline
          (listing aggregate-row
                   (assoc total-row :sort :fukan.common.vocab.code.kind/Kind)
                   (assoc total-row :sort :fukan.common.vocab.code.module/Module))))
      "an id listed twice under no recorded sort is still unresolved")
  (is (= ["canvas.order/aggregate" "canvas.order/total"]
         (record/unresolved-subjects a-model-baseline {:status :unmodelled}))
      "a project declaring no design resolves nothing")
  (is (= [] (record/unresolved-subjects a-baseline {:status :unmodelled}))
      "an older record's claims name no subject, so none is left unresolved"))

(def ^:private a-role-baseline
  (-> a-model-baseline
      (update-in [:model :elements] conj {:id "canvas.order/summers" :sort :role
                                          :plays ["canvas.order/aggregate"]})
      (update-in [:model :claims] conj {:id "summers-sum-once" :about ["canvas.order/summers"]
                                        :statement "whatever sums lines sums each once"
                                        :falsified-by "a summer that visits a line twice"
                                        :evidence {:by :round}})))

(defn- role-row [plays]
  {:id "canvas.order/summers" :sort :canvas.vocab.claim/Role :refs {:plays plays}})

(deftest a-role-is-played-by-whom-its-declaration-says
  (is (= [] (record/misplayed-roles a-role-baseline
                                    (listing aggregate-row total-row (role-row ["canvas.order/aggregate"])))))
  (is (= ["canvas.order/summers"]
         (record/misplayed-roles a-role-baseline
                                 (listing aggregate-row total-row
                                          (role-row ["canvas.order/aggregate" "canvas.order/total"]))))
      "a declared Role with another player binds a claim about it to something else")
  (is (= [] (record/misplayed-roles a-role-baseline (listing aggregate-row total-row)))
      "a role the declaration does not hold is unresolved, not misplayed")
  (is (= [] (record/misplayed-roles a-role-baseline {:status :unmodelled})))
  (is (= [] (record/misplayed-roles (update-in a-role-baseline [:model :elements 2] dissoc :plays)
                                    (listing aggregate-row total-row (role-row ["canvas.order/aggregate"]))))
      "a role recorded before players were authored has none to compare, not an empty membership")
  (is (str/includes? (record/settled-block {"canvas.order/summers" {}} a-role-baseline)
                     "played by: canvas.order/aggregate")
      "a role set apart as settled keeps its players in front of the judge")
  (testing "a round launches no judge while a role is played otherwise, and says which"
    (with-redefs [design-check/elements (fn [_ _] (listing aggregate-row total-row
                                                           (role-row ["canvas.order/total"])))]
      (let [r (#'record/undeclared-subjects :nido "/w" a-role-baseline nil)]
        (is (= :subjects-undeclared (:outcome r)))
        (is (str/includes? (:detail r) "declares other players for the roles: canvas.order/summers"))
        (is (not (str/includes? (:detail r) "holds no element")))))))

(deftest a-record-naming-only-strata-still-asks-the-declaration
  ;; Its claims name no subject, so nothing but the strata would send it to the declaration — and a
  ;; stratum the declaration lacks is one no seat could embody.
  (let [record {:strata ["canvas.order/levels"]
                :model  {:elements [{:id "canvas.order/levels" :sort :stratum}] :claims []}}]
    (with-redefs [design-check/elements (fn [_ _] (listing aggregate-row))]
      (let [r (#'record/undeclared-subjects :nido "/w" record nil)]
        (is (= :subjects-undeclared (:outcome r)))
        (is (str/includes? (:detail r) "canvas.order/levels"))))))

(deftest a-baseline-round-launches-no-judge-while-a-subject-is-undeclared
  (let [launched (atom 0)
        seen     (atom nil)
        run      (fn [baseline listed]
                   (reset! launched 0)
                   (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                 stages/read-stance (constantly nil)
                                 design-check/elements (fn [_ worktree] (reset! seen worktree) listed)
                                 record/run-round! (fn [_] (swap! launched inc)
                                                     {:outcome :no-output :detail "stub"})]
                     (record/baseline-review! {:cwd "/ledger" :code-cwd "/base" :run-id "r1"
                                               :baseline baseline})))]
    (let [out (run a-model-baseline (listing aggregate-row))]
      (is (= :subjects-undeclared (:outcome out)))
      (is (str/includes? (:detail out) "canvas.order/total") "which subject is the thing to act on")
      (is (= "/base" @seen) "resolved at the tree the judge would have read")
      (is (zero? @launched)))
    (let [out (run a-model-baseline {:status :undecidable :error "extraction could not read src/x.clj"})]
      (is (= :declaration-unreadable (:outcome out))
          "a listing nobody could read is not a record naming nothing declared")
      (is (str/includes? (:detail out) "src/x.clj"))
      (is (zero? @launched)))
    ;; The control: with every subject declared, the same call reaches the judge.
    (is (= :no-output (:outcome (run a-model-baseline (listing aggregate-row total-row)))))
    (is (= 1 @launched))
    (reset! seen nil)
    (is (= :no-output (:outcome (run a-baseline {:status :undecidable :error "never asked"}))))
    (is (nil? @seen) "an older record names no subject, so fukan is never asked")
    (testing "a project that declares no design gives its elements ids of its own, and nothing is
              resolved against a declaration that is not there"
      (is (= :no-output (:outcome (run a-model-baseline {:status :unmodelled}))))
      (is (= 1 @launched)))))

;; ── The amend stage ─────────────────────────────────────────────────────────

(defn- persisted-phase
  "`out`, a stage's finished ctx, folded into a run report as `phase` and read
   back as the report was sealed — what a reader of the finished run actually has, as against
   what the stage returned."
  [phase out]
  (-> (report/init {:run-id "r1" :cwd "/w" :base nil :started-at "t0"})
      (report/apply-event {:event :phase-started :iter 1 :phase phase :at "t1"} nil)
      (report/apply-event {:event :phase-finished :iter 1 :phase phase :at "t2" :ctx out} nil)
      json/generate-string
      (json/parse-string true)
      :rounds first :phases first))

(defn- tree
  "A working-copy reading holding `entries`, path to content."
  [entries]
  {:identity (str (hash entries)) :entries entries})

(defn- transcript!
  "Stand in for an amender's transcript at `path`: `calls` as the tool_use blocks claude streams."
  [path calls]
  (spit path (str/join "\n" (for [c calls]
                              (json/generate-string
                               {:type "assistant" :message {:content [(assoc c :type "tool_use")]}})))))

(defn- with-amend
  "Run amend-stage with every seam stubbed. `writes` is called with the out-path
   and stands in for the answer the amender did (or did not) leave behind;
   `tree-before` and `tree-after` are the code tree's readings either side of it,
   and `calls` the tool calls its transcript shows. The ledger refuses every
   append under `append-throws?`, or the first `refusals` of them; each prompt an
   amender is launched over is added to `prompts`. `launch` is what `agent/launch!`
   returns — a completed three-turn run unless given."
  [{:keys [prev writes tree-before tree-after calls append-throws? refusals prompts launch]
    :or {prev a-baseline tree-before (tree {}) refusals 0 launch {:exit-code 0 :num-turns 3}}} c]
  (let [state (atom tree-before)
        appended (atom nil)
        refused (atom 0)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] prev)
                  stages/working-copy-state (fn [_] @state)
                  ws/append-entry! (fn [_ _ _ payload]
                                     (when (or append-throws? (< @refused refusals))
                                       (swap! refused inc)
                                       (throw (ex-info "schema said no" {})))
                                     (reset! appended payload)
                                     2)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message out-file]}]
                                  (some-> prompts (swap! conj first-message))
                                  (when writes
                                    (writes (second (re-find #"Write EDN to:\n\n  (\S+)"
                                                             first-message))))
                                  (transcript! out-file calls)
                                  (reset! state (or tree-after @state))
                                  launch))]
      [(run record/amend-stage c) @appended])))

(deftest an-amender-repairs-the-baseline-its-judge-read
  ;; A baseline of another tree appended while the judge ran is the newest when the amend stage
  ;; starts: the amender must still be handed the one judged, in the tree produced for it.
  (let [judged  (assoc a-baseline :seq 5 :surveyed-at "aaa1111" :area "the judged area")
        other   (assoc a-baseline :seq 7 :surveyed-at "bbb2222" :area "another tree's area")
        prompts (atom [])]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] ({5 judged 7 other} n))]
      (let [[out appended]
            (with-amend {:prev other :prompts prompts
                         :writes (fn [p] (spit p (pr-str (-> judged (dissoc :seq :surveyed-at)
                                                             (assoc :composition "restated")))))}
                        (ctx :judged-seq 5 :findings [a-finding]
                             :config {:cwd "/w" :run-id "r1" :read-at {:rev "aaa1111"}}))]
        (is (not= :tree-switched (:status out)))
        (is (str/includes? (first @prompts) "the judged area"))
        (is (not (str/includes? (first @prompts) "another tree's area")))
        (is (str/includes? (str appended) ":supersedes {:seq 5")
            "the amendment corrects the judged baseline")))))

(deftest an-amender-is-not-launched-over-a-baseline-of-another-tree
  (let [other   (assoc a-baseline :seq 7 :surveyed-at "bbb2222")
        prompts (atom [])]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] ({7 other} n))]
      (let [[out appended] (with-amend {:prev other :prompts prompts}
                                       (ctx :judged-seq 7 :findings [a-finding]
                                            :config {:cwd "/w" :run-id "r1" :read-at {:rev "aaa1111"}}))]
        (is (= :tree-switched (:status out)))
        (is (empty? @prompts))
        (is (nil? appended))))))

(deftest an-amendment-names-the-subjects-it-moved
  ;; What the next judge re-reads is what the amendment moved, and until now that took diffing the
  ;; answer file against the entry it repaired.
  (let [amended (-> a-baseline
                    (assoc-in [:load-bearing 0 :property] "the aggregate sums; the invoice reads it")
                    (update :health conj {:id "new-obs" :axis :design :observation "o"
                                          :evidence ["src/x.clj:1"]}))
        [out _] (with-amend {:writes (fn [p] (spit p (pr-str amended)))}
                            (ctx :findings [a-finding]))]
    (is (= {:changed ["c1"] :added ["new-obs"]} (select-keys (:amend-delta out) [:changed :added])))
    (is (= {:property {:was "the aggregate is the only summing path"
                       :now "the aggregate sums; the invoice reads it"}}
           (get-in out [:amend-delta :fields "c1"]))
        "the clause a repair changed is read off the delta, not by diffing two answer files")
    (is (= ["c1"] (:changed (:delta (persisted-phase :amend out))))
        "and the report a reader has keeps it")
    (is (some? (get-in (persisted-phase :amend out) [:delta :fields :c1 :property :now])))))

(deftest a-dry-run-never-launches-an-amender
  (let [launched (atom false)]
    (with-redefs [agent/launch! (launches/as-answer (fn [_] (reset! launched true) {}))]
      (let [out (run record/amend-stage (ctx :config {:cwd "/w" :run-id "r1" :dry-run? true}))]
        (is (= :dry-run (:status out)))
        (is (false? @launched))))))

(deftest an-amender-that-wrote-code-is-terminal
  ;; No stage of a record loop may touch the working copy. Whatever it wrote is
  ;; left in place — this halts for a human rather than tidying up after it.
  (let [[out _] (with-amend {:tree-after (tree {"src/x.clj" "new"})
                             :calls [{:name "Edit" :input {:file_path "/w/src/x.clj"}}]}
                            (ctx :findings [a-finding]))]
    (is (= :amend-touched-code (:status out)))
    (is (= :stop (:control out)))))

(deftest an-already-dirty-worktree-is-not-blamed-on-the-amender
  ;; A session worktree routinely carries a human's uncommitted work, and it is
  ;; still there afterwards. Comparing readings rather than a dirty flag is what
  ;; lets that pass while an actual edit does not.
  (let [[out appended] (with-amend {:tree-before (tree {"src/human.clj" "work"})
                                    :writes (fn [p] (spit p (pr-str a-baseline)))}
                                   (ctx :findings [a-finding]))]
    (is (not= :amend-touched-code (:status out)))
    (is (some? appended))))

(deftest an-amender-that-writes-on-top-of-a-dirty-tree-is-caught
  ;; The hole a dirty flag left, and the one that mattered: it only fired on a
  ;; clean-to-dirty transition, so on an already-dirty tree — which is most real
  ;; sessions — an amender could write code and nothing noticed.
  (let [[out appended] (with-amend {:tree-before (tree {"src/human.clj" "work"})
                                    :tree-after (tree {"src/human.clj" "work" "src/x.clj" "new"})
                                    :calls [{:name "Write" :input {:file_path "/w/src/x.clj"}}]
                                    :writes (fn [p] (spit p (pr-str a-baseline)))}
                                   (ctx :findings [a-finding]))]
    (is (= :amend-touched-code (:status out)))
    (is (nil? appended) "and the record it returned never reaches the ledger")))

(deftest a-tree-moved-by-someone-else-keeps-the-amendment
  ;; Forty runs lost a correct amendment this way: the amender read the code and
  ;; wrote its answer into the run dir while the person working in the session
  ;; worktree went on editing it, and the guard blamed the amender for their
  ;; edits. What moved is still reported, so nothing about the tree goes unsaid.
  (let [[out appended] (with-amend {:tree-before (tree {"src/human.clj" "work"})
                                    :tree-after (tree {"src/human.clj" "more work"})
                                    :calls [{:name "Bash" :input {:command "sed -n 1,40p src/order/invoice.clj"}}]
                                    :writes (fn [p] (spit p (pr-str a-baseline)))}
                                   (ctx :findings [a-finding]))]
    (is (nil? (:status out)) "the round goes on to be judged")
    (is (some? appended) "the amendment reaches the ledger")
    (is (= ["src/human.clj"] (get-in out [:amend-tree :moved])))
    (is (= [] (get-in out [:amend-tree :attributed])))))

(deftest a-trespass-stop-names-the-paths-and-the-unappended-answer
  ;; A stop that said only its status sent every reader to the amender's
  ;; transcript and the reviewed repo's op log to learn what moved, and left the
  ;; amendment — the thing they then re-typed by hand — named by nothing.
  (let [[out appended] (with-amend {:tree-after (tree {"src/x.clj" "new" "src/human.clj" "work"})
                                    :calls [{:name "Write" :input {:file_path "/w/src/x.clj"}}]
                                    :writes (fn [p] (spit p (pr-str a-baseline)))}
                                   (ctx :findings [a-finding]))
        phase (persisted-phase :amend out)]
    (is (= :amend-touched-code (:status out)))
    (is (nil? appended))
    (is (str/includes? (:amend-error out) "src/x.clj"))
    (is (str/includes? (:amend-error out) "also moved, not by it: src/human.clj"))
    (is (str/includes? (:amend-error out) "amend-round-1.edn"))
    (is (= ["src/x.clj"] (get-in phase [:tree :attributed])) "and the report keeps what tripped it")
    (is (= "record" (get-in phase [:tree :amendment :state]))
        "and says the answer it did not append was a readable amendment")))

;; A test that does not launch the amender through the real `agent/launch!` pins the options it
;; is handed: those, not the prompt, are what keep its shell from writing.
(deftest the-amender-launches-confined-to-its-answer-file
  (let [launched (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  stages/working-copy-state (fn [_] (tree {}))
                  agent/launch! (launches/as-answer (fn [opts] (reset! launched opts) {:num-turns 1}))]
      (run record/amend-stage (ctx :findings [a-finding])))
    (let [{:keys [tools writable-files exact-commands first-message]} @launched]
      (is (= :confined tools) "a confined launch")
      (is (some #(str/ends-with? % "amend-round-1.edn") writable-files)
          "the one file it may write is this round's answer")
      (is (some #(str/includes? % "nido:review:amend:check") exact-commands)
          "and the check command it is told to run is one it can run")
      (is (str/includes? first-message "Read, Grep and Glob")
          "the prompt says how it reads, so its first shell read is not spent finding out"))))

(deftest a-stopped-answer-appends-as-its-amender-wrote-it
  ;; A round stopped :amend-touched-code set aside a correct amendment, and the caller re-typed
  ;; it by hand 39s later with its claims reworded — a record no round judged, whose weakenings
  ;; nothing measured. Appending the file itself is what makes a re-type the dearer path.
  (let [prev    (assoc a-baseline :seq 4)
        amended (update a-baseline :health (constantly []))
        answer  (str (fs/create-temp-file {:suffix ".edn"}))
        payload (atom nil)]
    (spit answer (pr-str {:record amended}))
    (with-redefs [ws/append-entry! (fn [_ _ _ p] (reset! payload p) 6)
                  ws/entry-at-seq  (fn [_ _ n] (case n 6 (assoc (read-string @payload) :seq 6) prev))]
      (let [{:keys [record retreats err]}
            (record/append-stopped-answer! {:project :nido :ws-id "ws-1" :kind :baseline :prev prev
                                            :answer answer :run-id "baseline-loop-r" :iter 2})
            written (read-string @payload)]
        (is (nil? err))
        (is (= (:health amended) (:health written)) "the record goes in as it was written")
        (is (= 4 (get-in written [:supersedes :seq])) "citing the record the stopped round amended")
        (is (str/includes? (get-in written [:supersedes :why]) "round 2 of run baseline-loop-r"))
        (is (= 6 (:seq record)) "and comes back stamped, so the round it re-enters can name it")
        (is (some #(str/includes? (str (:detail %)) "invoice-resums") retreats)
            "a dropped observation is still counted as the weakening it is")))
    (with-redefs [ws/append-entry! (fn [& _] (reset! payload :written))]
      (spit answer "{:disputes []}")
      (reset! payload nil)
      (is (some? (:err (record/append-stopped-answer! {:project :nido :ws-id "ws-1" :kind :baseline
                                                       :prev prev :answer answer :run-id "r" :iter 1}))))
      (is (nil? @payload) "an answer with no record appends nothing"))))

(deftest an-amender-that-wrote-nothing-leaves-the-ledger-alone
  (let [[out appended] (with-amend {} (ctx :findings [a-finding]))]
    (is (= :amend-noop (:status out)))
    (is (nil? appended))))

(deftest an-amender-that-never-completed-is-not-reported-as-declining
  ;; design-loop-351cd37a: the amender died after one thinking block with no result event, and the
  ;; run ended :amend-noop — the status of an amender that read the findings and declined. The two
  ;; want different things from a person: a re-run, or a ruling on the refusal.
  (doseq [[why launch] {"no result event" {:exit-code 0 :num-turns nil}
                        "a non-zero exit" {:exit-code 1 :num-turns 1}
                        "a budget kill"   {:exit-code 143 :timed-out? true :num-turns nil}}]
    (let [[out appended] (with-amend {:launch launch} (ctx :findings [a-finding]))]
      (is (= :amend-launch-failed (:status out)) (str why " is a launch that failed, not a decline"))
      (is (= :stop (:control out)))
      (is (nil? appended) "nothing was appended")
      (is (= (:exit-code launch) (get-in out [:amend-launch :exit-code]))
          "the exit code is kept: it is the one fact about why it died the run can hold")
      (is (str/includes? (:amend-error out) "amend-round-1.log")
          "the stop names the transcript, which is where the cause is"))))

(deftest an-amender-refused-by-the-usage-limit-says-when-it-can-answer
  ;; design-loop-e85454fa ended `did not complete — exit 1 · 1 turn` on an amender the account's
  ;; weekly limit turned away; the limit and its reset were in agent/launch!'s answer and dropped.
  (let [launch {:exit-code 1 :num-turns 1 :result-error? true
                :result-text "You've hit your weekly limit · resets Oct 11 at 8am"
                :usage-limit {:type "seven_day" :resets-at-ms 1791698400000}}
        [out appended] (with-amend {:launch launch} (ctx :findings [a-finding]))]
    (is (= :usage-limited (:status out))
        "not :amend-launch-failed, whose remedy is to read a transcript and re-run now")
    (is (nil? appended))
    (is (= {:agent "amender" :type "seven_day" :resets-at "2026-10-11T06:00:00Z"}
           (select-keys (:usage-limit out) [:agent :type :resets-at])))
    (is (str/includes? (:amend-error out) "resets 2026-10-11T06:00:00Z"))
    (is (str/includes? (record/amender-account (:amend-launch out)) "usage limit (seven_day)")
        "and the headline account says which limit, where it used to say only `exit 1`")))

(deftest an-amender-that-completed-and-wrote-nothing-still-declined
  (let [[out _] (with-amend {:launch {:exit-code 0 :num-turns 4}} (ctx :findings [a-finding]))]
    (is (= :amend-noop (:status out)))
    (is (= {:exit-code 0 :timed-out? false :num-turns 4}
           (select-keys (:amend-launch out) [:exit-code :timed-out? :num-turns]))
        "the launch is kept on a decline too, so the report can show it completed")
    (is (nil? (get-in out [:amend-launch :failed])))))

(deftest an-answer-written-before-the-agent-died-is-still-taken
  ;; The status reads the agent only when there is no answer. A complete record on disk is a
  ;; complete answer whatever happened to the process after it was written, and the ledger
  ;; validates it either way.
  (let [[out appended] (with-amend {:launch {:exit-code 143 :timed-out? true :num-turns nil}
                                    :writes (fn [p] (spit p (pr-str {:record a-baseline})))}
                                   (ctx :findings [a-finding]))]
    (is (not= :amend-launch-failed (:status out)))
    (is (some? appended) "the record it wrote reached the ledger")))

(deftest a-leftover-answer-is-not-mistaken-for-this-rounds
  ;; "The file is there" is the whole test for whether the amender answered, so
  ;; a leftover from an earlier run under this run-id would be appended to the
  ;; ledger as a superseding baseline nobody wrote this round.
  (let [dir  (cstate/run-dir "r1")
        _    (fs/create-dirs dir)
        _    (spit (str (fs/path dir "amend-round-1.edn"))
                   (pr-str {:record (assoc a-baseline :area "someone else's answer")}))
        [out appended] (with-amend {} (ctx :findings [a-finding]))]
    (is (= :amend-noop (:status out)))
    (is (nil? appended) "the stale record never reached the ledger")))

(deftest an-unreadable-answer-is-its-own-outcome
  (let [[out appended] (with-amend {:writes (fn [p] (spit p "{:not edn"))}
                                   (ctx :findings [a-finding]))]
    (is (= :amend-unreadable (:status out)))
    (is (nil? appended))))

(deftest a-record-the-ledger-refuses-is-its-own-outcome
  (let [[out _] (with-amend {:append-throws? true
                             :writes (fn [p] (spit p (pr-str a-baseline)))}
                            (ctx :findings [a-finding]))]
    (is (= :amend-invalid (:status out)))
    (is (= "schema said no" (:amend-error out)))
    (is (= "schema said no" (:amend-error (persisted-phase :amend out)))
        "and the report keeps it, since nothing was appended to say it")))

(deftest a-refused-amendment-is-handed-back-and-the-repair-appended
  ;; Seen live, twice on one brian workstream and once on nido: an amender demoted
  ;; a stratum's reading without the health observation the write contract ties to
  ;; it, and the round lost the whole amendment over one missing field.
  (let [prompts  (atom [])
        repaired (assoc a-baseline :area "repaired")
        [out appended] (with-amend {:refusals 1 :prompts prompts
                                    :writes (fn [p]
                                              (spit p (pr-str {:record (if (= 1 (count @prompts))
                                                                         a-baseline
                                                                         repaired)})))}
                                   (ctx :findings [a-finding]))]
    (is (nil? (:status out)) "the round goes on to be judged")
    (is (= 2 (count @prompts)))
    (is (str/includes? (second @prompts) "WHY IT WAS REFUSED:\n\n  schema said no"))
    (is (str/includes? (second @prompts) "THE RECORD THE LEDGER REFUSED"))
    (is (= "repaired" (:area (read-string appended))) "what the repair returned is what is appended")
    (is (= ["schema said no"] (:amend-refusals out)))
    (is (= ["schema said no"] (:refusals (persisted-phase :amend out)))
        "and the report says it took a repair")))

(deftest every-amender-prompt-is-kept-beside-its-answer
  ;; claude's transcript starts at system/init with no prompt text, so a run where the amender
  ;; broke a rule its prompt states could not show the prompt stated it. The repair is kept too:
  ;; its prompt is a different one, and it is the record that finally lands.
  (let [prompts (atom [])
        [out _] (with-amend {:refusals 1 :prompts prompts
                             :writes (fn [p] (spit p (pr-str {:record a-baseline})))}
                            (ctx :findings [a-finding]))
        dir     (cstate/run-dir "r1")]
    (is (nil? (:status out)))
    (is (= (first @prompts) (slurp (str (fs/path dir "amend-round-1-prompt.txt"))))
        "the round's prompt is readable from the run, word for word")
    (is (= (second @prompts) (slurp (str (fs/path dir "amend-round-1-reask-1-prompt.txt"))))
        "and so is the repair's, under its own label")))

(deftest an-amendment-taken-first-time-reports-no-refusals
  (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record a-baseline})))}
                            (ctx :findings [a-finding]))]
    (is (nil? (:status out)))
    (is (not (contains? (persisted-phase :amend out) :refusals)))))

(deftest a-refusal-the-amender-cannot-repair-ends-the-round
  (let [prompts (atom [])
        [out appended] (with-amend {:append-throws? true :prompts prompts
                                    :writes (fn [p] (spit p (pr-str a-baseline)))}
                                   (ctx :findings [a-finding]))]
    (is (= :amend-invalid (:status out)))
    (is (= 3 (count @prompts)) "the amendment, then two repairs")
    (is (= 2 (count (:amend-refusals out))) "the two handed back, not the one that ended the round")
    (is (nil? appended))))

(deftest a-repair-answered-with-nothing-ends-on-the-refusal
  (let [prompts (atom [])
        [out appended] (with-amend {:append-throws? true :prompts prompts
                                    :writes (fn [p] (when (= 1 (count @prompts))
                                                      (spit p (pr-str a-baseline))))}
                                   (ctx :findings [a-finding]))]
    (is (= :amend-invalid (:status out)))
    (is (= "schema said no" (:amend-error out)))
    (is (= 2 (count @prompts)))
    (is (nil? appended))))

(deftest a-repair-that-writes-code-is-caught
  (let [state    (atom (tree {}))
        launches (atom 0)
        out (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                          ws/latest-entry (fn [_ _ _] a-baseline)
                          stages/working-copy-state (fn [_] @state)
                          ws/append-entry! (fn [& _] (throw (ex-info "schema said no" {})))
                          agent/launch! (launches/as-answer (fn [{:keys [first-message out-file]}]
                                          (if (= 2 (swap! launches inc))
                                            (do (reset! state (tree {"src/x.clj" "new"}))
                                                (transcript! out-file [{:name "Edit" :input {:file_path "/w/src/x.clj"}}]))
                                            (transcript! out-file []))
                                          (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                                (pr-str a-baseline))
                                          {:num-turns 1}))]
              (run record/amend-stage (ctx :findings [a-finding])))]
    (is (= :amend-touched-code (:status out)))
    (is (= ["src/x.clj"] (get-in out [:amend-tree :attributed])))))

(deftest the-amender-is-told-which-edits-travel-together
  (let [p (record/amend-prompt {:baseline (assoc a-baseline :strata []) :findings [a-finding]
                                :out-path "/x"})]
    (is (str/includes? p "EDITS THAT TRAVEL TOGETHER"))
    (is (str/includes? p "named, under :about, by a :health observation")))
  (testing "and so is the repair of a refused one"
    (is (str/includes? (record/refusal-prompt {:kind :baseline :record (assoc a-baseline :strata [])
                                               :refusal "no" :out-path "/x"})
                       "named, under :about, by a :health observation")))
  (testing "a baseline from before strata is not told a rule it cannot break"
    (is (not (str/includes? (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                                  :out-path "/x"})
                            "EDITS THAT TRAVEL TOGETHER")))))

(deftest an-amender-answering-a-strata-finding-is-told-the-stratum-shape
  (let [gap {:blocks :stratified :cites ["STRATA — none declared"] :claim "no strata are declared"
             :needs "the levels this area is written in"}
        p   (record/amend-prompt {:baseline (assoc a-baseline :strata []) :findings [gap]
                                  :out-path "/x"})]
    (is (str/includes? p "STRATA, AS THE LEDGER TAKES THEM")
        "an amender adding the first stratum has no example in the record, and otherwise reads nido's source for one")
    (is (str/includes? p ":readings [{:lens :stratified/level :verdict :sound")
        "the level reading is owed on every stratum, so its fields are stated, not left to be guessed")
    (is (str/includes? p "A stratum names no members")
        "the membership field an amender goes looking for does not exist, and saying so ends the search"))
  (testing "a finding about a listed stratum concerns strata too"
    (is (str/includes? (record/amend-prompt {:baseline (assoc a-baseline :strata ["core"])
                                             :findings [(assoc a-finding :claim-id "core")]
                                             :out-path "/x"})
                       "STRATA, AS THE LEDGER TAKES THEM")))
  (testing "a round that found nothing about strata is not handed their shape"
    (is (not (str/includes? (record/amend-prompt {:baseline (assoc a-baseline :strata [])
                                                  :findings [a-finding] :out-path "/x"})
                            "STRATA, AS THE LEDGER TAKES THEM")))))

(deftest a-corrected-record-is-appended-and-the-loop-continues
  (let [corrected (assoc-in a-baseline [:load-bearing 0 :property]
                            "the invoice renderer sums independently of the aggregate")
        [out appended] (with-amend {:writes (fn [p] (spit p (pr-str corrected)))}
                                   (ctx :findings [a-finding]))]
    (is (nil? (:status out)) "a repair is not terminal")
    (is (= corrected (read-string appended)))
    (is (= [] (:retreats out)) "correcting a property in place gives nothing up")
    (is (= 1 (count (:history out))))))

(deftest a-record-amended-below-its-own-threshold-is-a-retreat-not-a-convergence
  ;; The failure the whole stage exists to catch: strip the record and the next
  ;; judge round would refuse to run, which reads as success from every angle
  ;; except this one.
  (let [gutted (assoc a-baseline :load-bearing [] :health [])
        [out _] (with-amend {:writes (fn [p] (spit p (pr-str gutted)))}
                            (ctx :findings [a-finding]))]
    (is (= :retreated (:status out)))
    (is (= :stop (:control out)))
    (is (seq (:retreats out)) "and it says what was given up")))

(deftest a-weakening-that-stays-above-the-threshold-is-reported-and-continues
  ;; Reported, never forbidden: dropping a property the code genuinely refutes
  ;; IS the honest repair. What must not happen is one passing silently.
  (let [thinner (update a-baseline :health empty)
        [out _] (with-amend {:writes (fn [p] (spit p (pr-str thinner)))}
                            (ctx :findings [a-finding]))]
    (is (nil? (:status out)))
    (is (contains? (set (map :what (:retreats out))) :health-dropped))
    (is (= [{:what :health-dropped
             :detail "observation invoice-resums is no longer recorded"}]
           (:retreats (first (:history out)))))))

;; ── Driven by the engine ────────────────────────────────────────────────────

(deftest the-pipeline-converges-when-the-code-stops-refuting-the-record
  (let [round (atom 0)]
    (with-redefs [record/baseline-review!
                  (fn [_] (if (= 1 (swap! round inc))
                            {:format :baseline-review :verdict :falsified
                             :findings [a-finding]}
                            {:format :baseline-review :verdict :sufficient :reason "ok"}))
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  stages/working-copy-state (fn [_] "")
                  ws/append-entry! (fn [_ _ _ _] 2)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                        (pr-str a-baseline))
                                  {:num-turns 3}))]
      (let [out (rloop/run-loop {:run-id "r-conv" :cwd "/w"
                                 :pipeline record/baseline-pipeline
                                 :finding-key record/baseline-finding-key})]
        (is (= :sufficient (:status out)))
        (is (= 3 (:iter out)) "the amendment's clean reading is read a second time before it stands")))))

(deftest a-nested-loop-launched-on-a-named-baseline-still-follows-its-amendments
  ;; This is the shape a re-survey runs in, and it could not converge. Given an
  ;; explicit :baseline, every round after the first fell back to it — the
  ;; amendment was never judged — so the run re-raised its findings and stalled
  ;; at round two. The design loop treats any non-:sufficient nested outcome as
  ;; terminal, so :resurvey could never once complete.
  ;;
  ;; The CLI hid it: it passes no :baseline, so the same fallthrough landed on
  ;; "the latest entry", which IS the amendment. Only the nested caller broke.
  (let [start  (assoc a-baseline :area "the baseline the design cites")
        fixed  (assoc a-baseline :area "corrected")
        judged (atom [])
        round  (atom 0)]
    (with-redefs [record/baseline-review!
                  (fn [{:keys [baseline]}]
                    (swap! judged conj (:area baseline))
                    (if (= 1 (swap! round inc))
                      {:format :baseline-review :verdict :falsified
                       :findings [a-finding]}
                      {:format :baseline-review :verdict :sufficient :reason "ok"}))
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] (throw (ex-info "must not be consulted" {})))
                  ws/entry-at-seq (fn [_ _ n] (assoc fixed :seq n :at "t"))
                  stages/working-copy-state (fn [_] "")
                  ws/append-entry! (fn [_ _ _ _] 7)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                        (pr-str fixed))
                                  {:num-turns 3}))]
      (let [out (rloop/run-loop {:run-id "r-nested" :cwd "/w"
                                 :baseline start
                                 :pipeline record/baseline-pipeline
                                 :finding-key record/baseline-finding-key})]
        (is (= ["the baseline the design cites" "corrected" "corrected"] @judged)
            "the amendment judged, and read a second time before it ends the run")
        (is (= :sufficient (:status out)))
        (testing "and the corrected baseline comes back carrying the seq a design must cite"
          (is (= 7 (:seq (:under-repair (:carry out))))))))))

(deftest an-amender-that-changes-nothing-stalls-instead-of-spinning
  ;; Uncapped. The only thing that ends this is the injected identity seeing the
  ;; same finding twice — which is what the diff review's key could never do
  ;; here, every record finding colliding on [nil nil nil].
  (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review
                                                 :verdict :falsified
                                                 :findings [a-finding]})
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] a-baseline)
                stages/working-copy-state (fn [_] "")
                ws/append-entry! (fn [_ _ _ _] 2)
                agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                      (pr-str a-baseline))
                                {:num-turns 3}))]
    (let [out (rloop/run-loop {:run-id "r-stall" :cwd "/w"
                               :pipeline record/baseline-pipeline
                               :finding-key record/baseline-finding-key})]
      (is (= :no-progress (:status out))))))

(defn- reworded-from
  "`baseline` at entry 5, superseding an entry 4 that worded c1 otherwise, and an `entry-at-seq`
   giving both: two refutations count running only when the second read a rewording of c1."
  [baseline]
  (let [now     (assoc baseline :seq 5 :supersedes {:seq 4})
        earlier (-> baseline
                    (assoc :seq 4)
                    (assoc-in [:load-bearing 0 :property] "the aggregate sums every line"))]
    [now (fn [_ _ n] (case n 5 now 4 earlier nil))]))

(deftest a-capped-round-owing-a-repair-on-a-spent-claim-ends-unfixable-and-records-it
  ;; Seven capped runs on one workstream each ended :max-iters on the same claim and were amended
  ;; by hand between them: the withdrawal offer lives in the amend stage, which a cap never reaches.
  (let [[baseline at] (reworded-from a-baseline)
        refuted  {:format :baseline-review :baseline-seq 4 :verdict :falsified :seq 6
                  :findings [(assoc a-finding :claim-id "c1")]}
        appended (atom [])]
    (with-redefs [record/baseline-review! (fn [_] (assoc (dissoc refuted :seq) :baseline-seq 5))
                  record/append! (fn [_ r] (swap! appended conj r) nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] baseline)
                  ws/entry-at-seq at
                  ws/entries-of (fn [_ _ k] (case k :baseline-review [refuted] :baseline [baseline] []))
                  stages/working-copy-state (fn [_] "")]
      (let [out (rloop/run-loop {:run-id "r-spent" :cwd "/w" :max-iters 1 :judged-after :judge
                                 :pipeline record/baseline-pipeline
                                 :finding-key record/baseline-finding-key
                                 :spent record/spent-at-cap})]
        (is (= :unfixable (:status out)) "a cap over a spent claim is not an ordinary cap")
        (is (= ["c1"] (:unfixable out)))
        (is (= {"c1" 2} (:spent (last @appended)))
            "the judgement on the ledger names the spent claim, where the hand amender reads next")))))

(def ^:private two-claims
  (update a-baseline :load-bearing conj {:id "c2" :property "an order's total is never negative"
                                         :evidence ["src/order/aggregate.clj:30"]}))

(def ^:private refutes-c2
  {:claim-id "c2" :cites ["an order's total is never negative"]
   :claim "a refund line drives the total below zero" :evidence ["src/order/refund.clj:9"]})

(deftest a-capped-round-amends-what-is-not-spent-and-names-what-is
  ;; A run capped over m-facade/m-variations ended at its judgement, and the round's two fresh
  ;; refutations — neither spent — reached no amender: the amend prompt holding their repairs was
  ;; never run, and a person reapplied it by hand between runs.
  (let [[baseline at] (reworded-from two-claims)
        refuted  {:format :baseline-review :baseline-seq 4 :verdict :falsified :seq 6
                  :findings [(assoc a-finding :claim-id "c1")]}
        prompt   (atom nil)]
    (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review :baseline-seq 5
                                                   :verdict :falsified
                                                   :findings [(assoc a-finding :claim-id "c1") refutes-c2]})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] baseline)
                  ws/entry-at-seq at
                  ws/entries-of (fn [_ _ k] (case k :baseline-review [refuted] :baseline [baseline] []))
                  ws/append-entry! (fn [_ _ _ _] 7)
                  stages/working-copy-state (fn [_] "")
                  design-check/design-of (fn [_ _] nil)
                  stages/read-stance (fn [_] nil)
                  agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                  (reset! prompt first-message)
                                  (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                        (pr-str (dissoc baseline :seq)))
                                  {:num-turns 3}))]
      (let [out (rloop/run-loop {:run-id "r-spent-rest" :cwd "/w" :max-iters 1 :judged-after :judge
                                 :pipeline record/baseline-pipeline
                                 :finding-key record/baseline-finding-key
                                 :spent record/spent-at-cap :unspent record/unspent-at-cap
                                 :repair-at-cap? true})]
        (is (= :unfixable (:status out)) "the spent claim still ends the run as a person's decision")
        (is (= ["c1"] (:unfixable out)) "naming only the spent claim")
        (is (str/includes? (str @prompt) "a refund line drives the total below zero")
            "the fresh refutation reaches the amender at the cap")
        (is (not (str/includes? (str @prompt) "A CLAIM NO REWORDING HAS SETTLED"))
            "the spent claim is not handed back for another rewording")
        (is (= ["c1"] (keep :claim-id (:spent-findings out)))
            "what was withheld is kept, for the prompt a person is left")))))

(deftest a-claim-the-last-judgement-confirmed-is-not-spent
  ;; Two runs ended :unfixable naming claims the final judge had just confirmed, and the headline
  ;; told the person rewording had not settled them: a first-reading confirmation does not end a
  ;; refutation run, so the running count still read 2 over a claim that currently holds.
  (let [[baseline at] (reworded-from two-claims)
        prior    [{:format :baseline-review :baseline-seq 4 :verdict :falsified :seq 6
                   :findings [(assoc a-finding :claim-id "c1")]}
                  {:format :baseline-review :baseline-seq 5 :verdict :falsified :seq 7
                   :findings [(assoc a-finding :claim-id "c1" :evidence ["src/order/invoice.clj:91"])]}]]
    (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review :baseline-seq 5
                                                   :verdict :falsified :confirmed ["c1"]
                                                   :first-reading ["c1"]
                                                   :findings [refutes-c2]})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] baseline)
                  ws/entry-at-seq at
                  ws/entries-of (fn [_ _ k] (case k :baseline-review prior :baseline [baseline] []))
                  stages/working-copy-state (fn [_] "")]
      (let [out (run record/judge-stage (ctx :config {:cwd "/w" :run-id "r-confirmed"}))]
        (is (= 2 (get-in out [:refuted-running "c1"]))
            "the run itself goes on until a second reading agrees")
        (is (not (contains? (:spent out) "c1"))
            "but a claim the judgement confirmed is not one to tell a person to weaken")))))

;; ── A narrowing claim is not a stall ────────────────────────────────────────

(defn- refuting [id evidence]
  {:claim-id id :cites ["the claim"] :claim "a counterexample" :evidence evidence})

(defn- after-an-amend [& {:keys [amended? now running] :or {amended? true}}]
  (record/baseline-round-changed?
   (cond-> {:iter 2 :findings [(refuting "shape" now)]}
     running (assoc :spent running))
   [{:iter 1 :amended? amended? :findings [(refuting "shape" ["src/rec.clj:1512"])]}]))

(deftest a-new-counterexample-to-an-amended-claim-is-movement
  ;; Keyed on the claim id, the second counterexample looks exactly like the first. Watched over
  ;; twenty runs: an amend fixed R1's counterexample, R2 refuted another sentence at code sharing
  ;; no line with R1's, and the run ended :no-progress at round two of the four unfixable allows.
  (is (true? (after-an-amend :now ["src/rec.clj:1153"])))
  (testing "the same code refuting it again is the old defect surviving its rewrite"
    (is (false? (after-an-amend :now ["src/rec.clj:1512" "src/rec.clj:1153"]))))
  (testing "a round that amended nothing moved nothing, whatever the judge cited"
    (is (false? (after-an-amend :amended? false :now ["src/rec.clj:1153"])))))

(deftest a-claim-no-rewording-settles-is-let-stop
  ;; Watched the other way: a claim refuted five times by five counterexamples, which nothing a
  ;; derivation needed, and whose right repair was removing it. Its amender is offered that at
  ;; two refutations running; refuted again after the offer, the veto has nothing left to protect.
  (is (true? (after-an-amend :now ["src/rec.clj:1153"] :running {"shape" 2}))
      "the round that first offers the withdrawal still runs, or the offer is never made")
  (is (false? (after-an-amend :now ["src/rec.clj:1153"] :running {"shape" 3}))))

(defn- refuted-at [iter evidence & {:keys [cites amended?] :or {cites ["the claim"] amended? true}}]
  {:iter iter :amended? amended?
   :findings [{:claim-id "chat-door" :cites cites :claim "a counterexample" :evidence evidence}]})

(deftest a-line-every-counterexample-cites-is-the-subject-not-the-defect
  ;; Watched five runs running: R5 and R6 found different true defects in one claim, sharing only
  ;; door.clj:16 — the door itself, which R3 cited too — and the run stopped :no-progress one
  ;; narrowing short; a hand amend 23 s later did it and the next run was sufficient.
  (let [prior [(refuted-at 3 ["door.clj:16" "dialogue.clj:378"])
               (refuted-at 5 ["door.clj:16" "chat/core.clj:395"])]
        now   (:findings (refuted-at 6 ["door.clj:16" "connection.clj:146"]))
        veto  (record/record-round-veto record/baseline-finding-base-key
                                        {:iter 6 :findings now} prior)]
    (is (true? (:changed? veto))
        "with the anchor out the two counterexamples share nothing, and the run goes on narrowing")
    (is (= ["door.clj:16"] (:anchors (first (:repeats veto))))
        "the anchor taken out is on the veto, so a reader can see why it held"))
  (testing "two rounds sharing a line are not enough to call it an anchor"
    (let [veto (record/record-round-veto
                record/baseline-finding-base-key
                {:iter 2 :findings (:findings (refuted-at 2 ["door.clj:16" "connection.clj:146"]))}
                [(refuted-at 1 ["door.clj:16" "chat/core.clj:395"])])]
      (is (false? (:changed? veto)))
      (is (= ["door.clj:16"] (:overlap (first (:repeats veto))))
          "the shared site is named, which is the input a :no-progress stop was decided on")))
  (testing "a defect citing nothing but the anchor is no evidence of movement"
    (is (false? (record/baseline-round-changed?
                 {:iter 6 :findings (:findings (refuted-at 6 ["door.clj:16"]))}
                 [(refuted-at 3 ["door.clj:16" "a.clj:1"]) (refuted-at 5 ["door.clj:16" "b.clj:2"])])))))

(deftest a-repeat-quoting-text-the-last-finding-did-not-is-movement
  ;; Watched: an amend added a universal about the function R2 cited, R3 refuted exactly that new
  ;; clause, and the sites overlapped because both were about the same function — read as a stall.
  (let [prior [(refuted-at 2 ["course.clj:570" "model.clj:858"] :cites ["commands persist through Persistence"])]
        now   (fn [cites] (:findings (refuted-at 3 ["course.clj:581" "model.clj:858"] :cites cites)))]
    (is (true? (record/baseline-round-changed?
                {:iter 3 :findings (now ["its timeframe access goes through the namespaces above"])}
                prior))
        "the finding reads the amend's new clause, which is the amend being read, not ignored")
    (is (false? (record/baseline-round-changed?
                 {:iter 3 :findings (now ["Commands persist through   persistence"])} prior))
        "the same text quoted again, at overlapping code, is the old defect standing")))

(deftest an-attempt-is-counted-on-the-defect-not-the-claim
  ;; Watched: four different defects in `shape`, each repaired the round after and none recurring,
  ;; were counted as four failed repairs of one, and the run stopped one phrase short of sufficient.
  (let [stamp   #'record/raised-since
        key-of  (record/attempt-key record/baseline-finding-key)
        finding (fn [evidence] {:claim-id "shape" :cites ["s"] :claim "c" :evidence evidence :disputed-n 0})
        r1      (stamp record/baseline-finding-base-key 1 [] [(finding ["rag.clj:467"])])
        r2      (stamp record/baseline-finding-base-key 2 [{:iter 1 :findings r1}]
                       [(finding ["session.clj:159"])])
        r3      (stamp record/baseline-finding-base-key 3 [{:iter 1 :findings r1} {:iter 2 :findings r2}]
                       [(finding ["session.clj:159" "session.clj:170"])])]
    (is (= [1 2 2] (map (comp :raised-since first) [r1 r2 r3]))
        "a counterexample at new code is a new defect; one at the same code is the old one again")
    (is (not= (key-of (first r1)) (key-of (first r2)))
        "so `unfixable` never counts two different repaired defects as one repair failing twice")
    (is (= (key-of (first r2)) (key-of (first r3))))))

(deftest a-question-held-for-a-person-keeps-the-round-it-was-first-asked
  ;; Watched: a person's question asked in every round of a run was stamped first raised in the
  ;; last, because the rounds before held it aside for the amender or read it once, and only the
  ;; previous round's :findings were searched.
  (let [stamp    #'record/raised-since
        question {:check :relation-honest :claim-ids ["ref"] :for-person true :disputed-n 0}
        r1       (stamp record/design-finding-base-key 1 [] [question])
        held     {:iter 1 :findings [] :asked r1}
        quiet    {:iter 2 :findings [] :quiet true}
        none     {:iter 2 :findings [{:check :goal-served :claim-ids ["other"] :raised-since 2}]}]
    (is (= 1 (:raised-since (first (stamp record/design-finding-base-key 3 [held quiet] [question]))))
        "a read-once round between them does not make the question new")
    (is (= 1 (:raised-since (first (stamp record/design-finding-base-key 3 [held none] [question]))))
        "nor does a round that filed it under nothing: the person has still not answered it")
    (is (= 3 (:raised-since (first (stamp record/design-finding-base-key 3 [{:iter 1 :findings []} none]
                                          [question]))))
        "a question no earlier round asked is raised in this one")))

(deftest an-objection-counts-against-the-defect-it-answered
  ;; Keyed on the claim alone, an objection to a false finding was inherited by a later, correct
  ;; one about the same claim — which the amender accepted and fixed — so two unrelated objections
  ;; would escalate a defect nobody disputed.
  (let [history [{:disputes [{:key [:claim-id "shape"] :sites ["src/rec.clj:1512"]
                              :claim "c" :because "b"}]}]]
    (is (= 1 (record/disputed-n history record/baseline-finding-base-key
                                (refuting "shape" ["src/rec.clj:1512" "src/rec.clj:9"])))
        "restated at the code it was objected to, it is the finding the objection answered")
    (is (= 0 (record/disputed-n history record/baseline-finding-base-key
                                (refuting "shape" ["src/rec.clj:1153"]))))
    (is (= 1 (record/disputed-n [{:disputes [{:key [:claim-id "shape"] :claim "c" :because "b"}]}]
                                record/baseline-finding-base-key (refuting "shape" ["src/rec.clj:1153"])))
        "an objection that says nothing of its site cannot be told apart, and still counts")))

(deftest the-loop-keeps-going-while-a-claim-narrows
  (let [round (atom 0)
        run!  (fn [changed?]
                (reset! round 0)
                (with-redefs [record/baseline-review!
                              (fn [_] (case (swap! round inc)
                                        1 {:format :baseline-review :verdict :falsified
                                           :findings [(refuting "c1" ["src/order/invoice.clj:88"])]}
                                        2 {:format :baseline-review :verdict :falsified
                                           :findings [(refuting "c1" ["src/order/csv.clj:4"])]}
                                        {:format :baseline-review :verdict :sufficient :reason "ok"}))
                              record/append! (fn [_ _] nil)
                              stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                              ws/latest-entry (fn [_ _ _] a-baseline)
                              stages/working-copy-state (fn [_] "")
                              ws/append-entry! (fn [_ _ _ _] 2)
                              agent/launch! (launches/as-answer (fn [{:keys [first-message]}]
                                              (spit (second (re-find #"Write EDN to:\n\n  (\S+)" first-message))
                                                    (pr-str (assoc a-baseline :area (str "amended " @round))))
                                              {:num-turns 3}))]
                  (rloop/run-loop (cond-> {:run-id "r-narrow" :cwd "/w"
                                           :pipeline record/baseline-pipeline
                                           :finding-key record/baseline-finding-key}
                                    changed? (assoc :changed? changed?)))))]
    (is (= :sufficient (:status (run! record/baseline-round-changed?)))
        "the second counterexample was repaired in round two and the third reading found none")
    (is (= :no-progress (:status (run! nil)))
        "the engine alone cannot tell it from a stall — the pipeline has to say")))

;; ── The prompt ──────────────────────────────────────────────────────────────

(deftest the-amend-prompt-names-the-job-and-the-cheap-wrong-answer
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                :out-path "/run/amend-round-1.edn"})]
    (testing "what it is for"
      (is (str/includes? p "make the baseline TRUE"))
      (is (str/includes? p "not the same job as making the")))
    (testing "the evidence the judge cited is in front of the amender"
      (is (str/includes? p "src/order/invoice.clj:88")))
    (testing "the weakening moves are named, with their consequence"
      (is (str/includes? p ":invisibly-incomplete?"))
      (is (str/includes? p "measured and reported to a human")))
    (testing "and it may not write code or append the record itself"
      (is (str/includes? p "Do NOT edit any source file"))
      (is (str/includes? p "Do not append it yourself")))))

(deftest the-amender-is-given-one-rule-for-an-elements-id
  ;; Told both to keep a module's id and to use canvas identities, an amender keeping the old id
  ;; stops the next round on an undeclared subject, and one renaming it reads to retreat as a
  ;; module lost.
  (testing "a project that declares its design names elements by canvas identity"
    (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                  :out-path "/x" :declared? true})]
      (is (str/includes? p "an element's id is its canvas identity"))
      (is (str/includes? p "never the id an\nolder record gave it"))
      (is (not (str/includes? p "keeps the id the record already")))))
  (testing "a project that declares none keeps the ids its record gave"
    (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
      (is (str/includes? p "an element keeps the id the record already\ngave it"))
      (is (not (str/includes? p "canvas identity"))))))

;; ── The appeal channel ──────────────────────────────────────────────────────

(deftest an-objection-is-made-by-number-so-nothing-has-to-match-text-to-text
  (let [answer (record/parse-amend-answer
                {:disputes [{:finding 1 :because "the renderer calls the aggregate"
                             :evidence ["src/order/invoice.clj:90"]}]}
                [a-finding] record/baseline-finding-base-key)]
    (is (nil? (:record answer)))
    (is (= [{:key (record/baseline-finding-base-key a-finding)
             :sites ["src/order/invoice.clj:88"]
             :claim (:claim a-finding)
             :because "the renderer calls the aggregate"
             :evidence ["src/order/invoice.clj:90"]}]
           (:disputes answer)))))

(deftest a-number-no-line-carries-is-named-for-the-answer-to-go-back-over
  (let [answer (record/parse-amend-answer
                {:disputes     [{:finding 7 :because "no"} {:finding 1 :because "yes"}]
                 :out-of-reach [{:finding 2 :because "a person's"} {:finding "1" :because "a string"}]}
                [a-finding] record/baseline-finding-base-key)]
    (is (= 1 (count (:disputes answer))) "the in-range objection is still read")
    (is (= [] (:out-of-reach answer)))
    (is (= [{:field :disputes :finding 7}
            {:field :out-of-reach :finding 2}
            {:field :out-of-reach :finding "1"}]
           (:out-of-range answer))))
  (is (= [] (:out-of-range (record/parse-amend-answer
                            {:disputes [{:finding 1 :because "yes"}]} [a-finding]
                            record/baseline-finding-base-key)))))

(deftest an-objection-that-cannot-be-answered-is-dropped
  (testing "no reason given — an objection with no reason is not an appeal"
    (is (= [] (:disputes (record/parse-amend-answer
                          {:disputes [{:finding 1 :because "  "}]} [a-finding]
                          record/baseline-finding-base-key))))
    (is (= [] (:disputes (record/parse-amend-answer
                          {:disputes [{:finding 1}]} [a-finding]
                          record/baseline-finding-base-key))))))

(deftest a-bare-record-is-still-a-valid-answer
  ;; The shape from before there was anything to say back. Records already
  ;; written must not stop being readable because the answer grew a wrapper.
  (let [answer (record/parse-amend-answer a-baseline [a-finding]
                                          record/baseline-finding-base-key)]
    (is (= a-baseline (:record answer)))
    (is (= [] (:disputes answer)))))

(deftest an-objection-round-trip-is-progress-not-a-stall
  ;; A dispute changes no record, so a judge that answers by RESTATING produces
  ;; a set identical to last round's. Without the dispute count in the identity
  ;; that reads as a stalled loop and ends before the channel completes even one
  ;; exchange.
  (let [f0 (assoc a-finding :disputed-n 0)
        f1 (assoc a-finding :disputed-n 1)]
    (is (not= (record/baseline-finding-key f0) (record/baseline-finding-key f1)))))

(deftest an-amender-that-only-objects-leaves-the-ledger-alone-and-keeps-going
  (let [[out appended]
        (with-amend {:writes (fn [p] (spit p (pr-str {:disputes [{:finding 1 :because "wrong"}]})))}
                    (ctx :findings [a-finding]))]
    (is (nil? (:status out)) "objecting is a complete answer, not an empty one")
    (is (nil? appended) "and it does not touch the record")
    (is (= 1 (count (:disputes out))))
    (is (= [] (:retreats out)))))

(deftest objections-and-an-amendment-can-arrive-together
  (let [corrected (assoc a-baseline :read ["src/order/aggregate.clj" "src/order/invoice.clj"])
        [out appended]
        (with-amend {:writes (fn [p] (spit p (pr-str {:record corrected
                                                      :disputes [{:finding 1 :because "wrong"}]})))}
                    (ctx :findings [a-finding]))]
    (is (nil? (:status out)))
    (is (= corrected (read-string appended)))
    (is (= 1 (count (:disputes out))))))

(deftest a-finding-restated-after-two-objections-goes-to-a-human
  ;; Neither side can settle it: the judge cannot be overruled by the pass it is
  ;; judging, and that pass may not amend a record it believes is already true.
  (let [disputed (fn [n] (vec (repeat n {:disputes [{:key (record/baseline-finding-base-key a-finding)
                                                     :claim "c" :because "b"}]})))]
    (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review
                                                   :verdict :falsified
                                                   :findings [a-finding]})
                  record/append! (fn [_ _] nil)]
      (testing "once objected to, the judge restating it is the answer we asked for"
        (let [out (run record/judge-stage (ctx :history (disputed 1)))]
          (is (nil? (:status out)))
          (is (= 1 (:disputed-n (first (:findings out)))))))
      (testing "twice objected to and stated again, it is a human's call"
        (let [out (run record/judge-stage (ctx :history (disputed 2)))]
          (is (= :disputed (:status out)))
          (is (= :escalate (:control out))))))))

(deftest a-withdrawn-finding-never-reaches-the-escalation
  (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review
                                                 :verdict :sufficient :reason "ok"})
                record/append! (fn [_ _] nil)]
    (let [out (run record/judge-stage
                   (ctx :history (vec (repeat 2 {:disputes [{:key (record/baseline-finding-base-key a-finding)
                                                             :claim "c" :because "b"}]}))))]
      (is (= :sufficient (:status out)) "withdrawing is the other honest answer"))))

(deftest standing-objections-reach-the-next-judge
  (let [seen (atom nil)]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                            {:format :baseline-review :verdict :sufficient})
                  record/append! (fn [_ _] nil)]
      (run record/judge-stage
           (ctx :iter 2 :history [{:iter 1 :disputes [{:key [:evidence ["x"]] :claim "c" :because "b"}]}]))
      (is (= 1 (count (:disputes @seen)))))))

(deftest the-judge-prompt-tells-the-judge-it-may-be-the-one-that-is-wrong
  (let [p (record/disputes-block [{:claim "the renderer sums independently"
                                   :because "it delegates to the aggregate"
                                   :evidence ["src/order/invoice.clj:90"]}])]
    (is (str/includes? p "may itself be mistaken")
        "the amender is not an authority — the judge is told to go look")
    (is (str/includes? p "withdraw the finding"))
    (is (str/includes? p "report it again with evidence"))
    (is (str/includes? p "src/order/invoice.clj:90"))))

(deftest no-objections-puts-nothing-in-the-prompt
  (is (nil? (record/disputes-block []))))

(def ^:private a-gap
  {:blocks :decomposable
   :cites ["the aggregate is the only summing path"]
   :claim "the aggregate is the only summing path"
   :needs "what the invoice renderer hides, so the two can be told apart"
   :evidence ["src/order/invoice.clj:88"]})

(deftest a-gap-is-not-shown-to-the-amender-as-a-refutation
  ;; :falsified and :insufficient are opposite repairs — one says a claim is
  ;; wrong, the other says every claim is right and something is missing — and
  ;; the two fields that say which, :blocks and :needs, were on the record and
  ;; printed nowhere. An amender shown a gap under the word "refutes" corrects a
  ;; claim that was already true.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-gap]
                                :out-path "/run/amend-round-1.edn"})]
    (testing "the round is described as what it was"
      (is (str/includes? p "found the baseline TRUE"))
      (is (str/includes? p "make the baseline SAY ENOUGH"))
      (is (not (str/includes? p "refuted part of it"))))
    (testing "the derivation it blocks and what it needs are both in front of it"
      (is (str/includes? p "blocks:  decomposable"))
      (is (str/includes? p "what the invoice renderer hides")))
    (testing "the bound is stated, because completeness has no fixed point"
      (is (str/includes? p "Add what the derivation needs and stop")))
    (testing "and the objection route is the one that fits a gap"
      (is (str/includes? p "IF A DERIVATION CAN BE MADE ALREADY")))))

(deftest a-refutation-round-is-worded-exactly-as-it-was
  ;; The falsified wording is the one that converged. The gap branch is additive.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                :out-path "/x"})]
    (is (str/includes? p "refuted part of it"))
    (is (str/includes? p "CHANGE ONLY WHAT WAS REFUTED"))
    (is (not (str/includes? p "blocks:")))))

(deftest a-refutations-repair-is-in-front-of-the-amender
  ;; Seen in seven runs: the judge's needs on a refutation never reached the amender, which then
  ;; answered half of what was asked, and the same claim came back refuted a round or two later.
  (let [p (record/amend-prompt {:baseline a-baseline
                                :findings [(assoc a-finding :needs "state the boundary's own contract")]
                                :out-path "/x"})]
    (is (str/includes? p "   needs:   state the boundary's own contract")
        "an amender never shown the requested repair can only guess at it")))

(deftest a-round-with-a-gap-beside-a-refutation-is-a-refutation-round
  ;; A record with one claim refuted is not a true one, so the round must not open by telling the
  ;; amender the judge found it true — but the gap keeps its own blocks and needs.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding a-gap] :out-path "/x"})]
    (is (str/includes? p "refuted part of it"))
    (is (not (str/includes? p "found the baseline TRUE")))
    (is (str/includes? p "WHAT THE JUDGE REFUTED, AND WHAT IT COULD NOT DERIVE"))
    (is (str/includes? p "2. blocks:  decomposable")
        "the gap is still shown as a gap, so the amender adds for it rather than correcting")
    (is (str/includes? p "what the invoice renderer hides"))))

(deftest the-amend-prompt-offers-the-objection-route-and-names-its-worst-abuse
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                :out-path "/run/a.edn"})]
    (is (str/includes? p "1. refutes:") "findings are numbered, and answered by number")
    (is (str/includes? p "IF A FINDING IS WRONG ABOUT THE CODE, SAY SO INSTEAD"))
    (is (str/includes? p "You do not settle it"))
    (is (str/includes? p "makes the record false AND ends the argument"))))

;; ── What the reader adds, the writer may not carry ──────────────────────────

(deftest a-record-read-from-the-ledger-can-be-written-back
  ;; The defect this catches took every amendment in both pipelines down, and no
  ;; fixture here had ever seen it: latest-entry stamps :seq and :at on the way
  ;; out, the write schema is closed against both, and the prompt shows the
  ;; amender exactly what it read. A faithful amender echoes them and the ledger
  ;; refuses the result.
  (let [stamped (assoc a-baseline :seq 11 :at "2026-08-24T17:27:18Z")]
    (testing "the amender is shown the record as it will be WRITTEN"
      (let [p (record/amend-prompt {:baseline stamped :findings [a-finding]
                                    :out-path "/run/a.edn"})]
        (is (not (str/includes? p ":seq 11")))
        (is (not (str/includes? p ":at \"2026-08-24")))))
    (testing "and an echoed stamp still does not reach the ledger"
      (let [[out appended]
            (with-amend {:prev stamped
                         :writes (fn [p] (spit p (pr-str {:record stamped})))}
                        (ctx :findings [a-finding]))]
        (is (nil? (:status out)) "not :amend-invalid")
        ;; Everything the amender wrote, minus the stamp — plus the correction
        ;; citation the round adds naming what it repaired, which is the one
        ;; field an amendment gains on the way to the ledger.
        (is (= a-baseline (dissoc (read-string appended) :supersedes)))
        (is (nil? (:seq (read-string appended))))
        (is (nil? (:at (read-string appended))))))))

(deftest unstamping-leaves-a-citation-alone
  ;; A design's :baseline :seq is an author's citation, not the reader's stamp,
  ;; and they are the same key one level apart.
  (is (= {:format :design :baseline {:seq 8 :relation :within}}
         (ws/unstamp {:format :design :seq 10 :at "t"
                      :baseline {:seq 8 :relation :within}}))))

;; ── Which record a run is repairing ─────────────────────────────────────────

(deftest a-loop-repairs-the-record-it-was-pointed-at-not-the-newest
  ;; The failure this catches ran for five rounds and could not have converged:
  ;; a workstream held two baselines of DIFFERENT areas — a narrow follow-up
  ;; written beside the broad one — and the loop re-read "the latest" every
  ;; round, so it repaired the follow-up while the design went on citing the
  ;; other. No amount of repair to one answers a design citing the other.
  (let [cited {:format :baseline :area "the one the design cites"
               :load-bearing [{:id "c2" :property "p" :evidence ["src/cited.clj:1"]}]
               :bounded-by "b" :shape "s" :read ["src/cited.clj"]}
        newest (assoc cited :area "a narrow follow-up, appended later")
        seen (atom [])]
    (with-redefs [record/baseline-review!
                  (fn [{:keys [baseline]}]
                    (swap! seen conj (:area baseline))
                    {:format :baseline-review :verdict :sufficient :reason "ok"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] newest)]
      (run record/judge-stage (ctx :config {:cwd "/w" :run-id "r1" :baseline cited}))
      (is (= ["the one the design cites"] @seen)))))

(deftest a-loop-follows-its-own-amendment-rather-than-re-reading-the-ledger
  ;; Same hazard one step later: another session appending a baseline mid-run
  ;; must not hijack the repair.
  (let [start {:format :baseline :area "round one" :bounded-by "b" :shape "s"
               :load-bearing [{:id "c3" :property "p" :evidence ["src/a.clj:1"]}] :read ["src/a.clj"]}
        mine  (assoc start :area "what I amended it to")
        other (assoc start :area "what someone else appended")
        seen  (atom [])]
    (with-redefs [record/baseline-review!
                  (fn [{:keys [baseline]}] (swap! seen conj (:area baseline))
                    {:format :baseline-review :verdict :sufficient :reason "ok"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] other)]
      (run record/judge-stage (ctx :carry {:under-repair mine}))
      (is (= ["what I amended it to"] @seen)))))

(deftest an-amendment-becomes-the-record-the-next-round-repairs
  (let [corrected (assoc a-baseline :area "corrected")
        [out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record corrected})))}
                            (ctx :findings [a-finding]))]
    ;; In :carry, because that is the only part of the ctx the engine hands to
    ;; the next round.
    (is (= corrected (:under-repair (:carry out))))))

(deftest the-record-carried-on-is-the-one-the-ledger-stamped
  ;; The amender cannot write a :seq and must not invent one, but everything
  ;; downstream identifies the record by exactly that number — the verdict is
  ;; labelled with it and a design cites its baseline by it. Carrying the record
  ;; as written leaves all of that pointing at nothing.
  (let [corrected (assoc a-baseline :area "corrected")]
    (with-redefs [ws/entry-at-seq (fn [_ _ n] (assoc corrected :seq n :at "t"))]
      (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record corrected})))}
                                (ctx :findings [a-finding]))]
        (is (= 2 (:seq (:under-repair (:carry out))))
            "the seq append-entry! answered with")))))

(deftest a-stamp-that-cannot-be-read-back-does-not-cost-the-round
  ;; Degrading beats throwing: the amendment is already committed to the ledger
  ;; by the time this runs, so a failed read-back must not turn a good round
  ;; into a terminal failure.
  (let [corrected (assoc a-baseline :area "corrected")]
    (with-redefs [ws/entry-at-seq (fn [_ _ _] nil)]
      (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record corrected})))}
                                (ctx :findings [a-finding]))]
        (is (nil? (:status out)))
        (is (= corrected (:under-repair (:carry out))))))))

(deftest the-amender-is-told-what-a-reading-may-say
  ;; It is the pass that WRITES readings and was the only one never shown the
  ;; vocabulary. Watched live: it invented a :tarpit/control verdict and a lens
  ;; outside the registry, the ledger refused the record, and a nineteen-reading
  ;; amendment was lost whole.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH"))
    (is (str/includes? p "imposed") "the verdicts themselves, not just the lens names")
    (is (str/includes? p "the whole record\nis lost with it")
        "and what it costs to guess"))
  (testing "a baseline that cannot carry readings is not handed a vocabulary it cannot use"
    (let [p (record/amend-prompt {:baseline (dissoc a-baseline :modules)
                                  :findings [a-finding] :out-path "/x"})]
      (is (not (str/includes? p "THE PERSPECTIVES THIS BASELINE IS READ THROUGH"))))))

(deftest the-vocabulary-says-which-subject-each-lens-reads
  ;; Watched live: an amender attached a claim lens to a module. Only
  ;; :ousterhout/depth reads a module, the registry has always known it, and the
  ;; prompt never said so — and the cost of guessing is not a bad field but an
  ;; invalid dispatch, which refuses the whole record.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "a MODULE (never a claim)"))
    (is (str/includes? p "a LOAD-BEARING CLAIM (never a module)"))))

(deftest a-refused-record-says-which-field-was-wrong
  ;; "Invalid event report" names nothing an amender could fix, and the explain
  ;; data was on the exception all along.
  (let [[out _] (with-amend {:append-throws? true
                             :writes (fn [p] (spit p (pr-str a-baseline)))}
                            (ctx :findings [a-finding]))]
    (is (= :amend-invalid (:status out)))
    (is (str/includes? (str (:amend-error out)) "schema said no"))))

(deftest the-amender-is-told-to-leave-unchallenged-claims-alone
  ;; The arms race this ends, watched across five rounds: each amendment wrote
  ;; sharper claims to satisfy the last finding, and a sharper claim is a bigger
  ;; target. Findings went 7, 4, 1, 1, 3 — never to zero, because every round
  ;; created new refutable surface nobody had asked for.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "CHANGE ONLY WHAT WAS REFUTED"))
    (is (str/includes? p "must come\nback unchanged"))
    (is (str/includes? p "A sharper claim is a bigger target")
        "the reason, because a rule without one gets reasoned around")
    (is (str/includes? p "stays true as the code moves")
        "and what to prefer when a claim does have to change")))

;; ── What the ledger already settled ─────────────────────────────────────────

(def ^:private settling-ledger
  "A ledger on which two reviews running, both reading tree-a, confirmed c1 of `a-baseline` — the
   two readings, by two judges, that settle it."
  {:reviews     [{:format :baseline-review :seq 0 :baseline-seq 1 :verdict :sufficient
                  :reason "ok" :confirmed ["c1"] :checked-at {"c1" ["src/order/aggregate.clj:12"]}
                  :code-identity "tree-a" :judged-by {:reviewer :codex}}
                 {:format :baseline-review :seq 2 :baseline-seq 1 :verdict :sufficient
                  :reason "ok" :confirmed ["c1"] :checked-at {"c1" ["src/order/aggregate.clj:12"]}
                  :code-identity "tree-a" :judged-by {:reviewer :claude}}]
   :baselines   [(assoc a-baseline :seq 1)]
   :retractions []})

(defn- judged-at
  "Run the judge stage with the tree reading as `tree` and `settling-ledger` on
   the workstream. Returns [what baseline-review! was handed, the stage's ctx]."
  [tree]
  (let [seen (atom nil)]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                            {:format :baseline-review :verdict :sufficient :reason "ok"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  settled/code-identity (fn [_] tree)
                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
      (let [out (run record/judge-stage (ctx))]
        [@seen out]))))

(deftest the-judge-is-handed-what-the-ledger-settled-at-this-tree
  ;; Not what earlier rounds of this run said: that channel keyed on the id alone,
  ;; and told the judge a confirmation stood for this same record after an
  ;; amendment had changed it. The ledger reading keys on content and tree, and
  ;; still covers the run's own earlier rounds, whose tree does not move.
  (let [[seen out] (judged-at "tree-a")]
    (is (= {"c1" {:ws-id "ws-1" :seq 2 :judged-by {:reviewer :claude}}} (:settled seen)))
    (is (= "tree-a" (:code-identity seen)) "with the reading the settling was made at")
    (is (= {"c1" {:ws-id "ws-1" :seq 2 :judged-by {:reviewer :claude}}} (:settled out))
        "and the report is told what was not asked, and where")))

(defn- judged-with
  "The judge stage's ctx over `baseline` (`a-baseline` unless named) when its judge returns
   `review`, starting from `c`."
  ([review c] (judged-with review c a-baseline))
  ([review c baseline]
  (with-redefs [record/baseline-review! (fn [_] review)
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] baseline)
                settled/code-identity (fn [_] "tree-a")
                settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
    (run record/judge-stage c))))

(deftest a-sufficient-verdict-over-unruled-checks-goes-to-the-next-round
  ;; A sufficient verdict ended the run while checks had no ruling, and nothing recorded them. What
  ;; the round did confirm is settled by then, so the next judge is handed only what was left.
  (let [review {:format :baseline-review :verdict :sufficient :reason "ok" :unruled ["shape"]}
        first  (judged-with review (ctx))]
    (is (= :next-round (:control first)) "no amendment, another judgement")
    (is (nil? (:status first)))
    (let [second (judged-with review (ctx :carry (:carry first)))]
      (is (= :next-round (:control second))))
    (is (= :sufficient (:status (judged-with (dissoc review :unruled) (ctx))))
        "a verdict that ruled on every check ends the run as it always did")))

(deftest a-subject-left-unruled-goes-to-the-next-round
  ;; Nothing is re-asked within a round; the next round's judge is the other one, and `stalled?`
  ;; ends a run whose rounds keep leaving the same subjects open.
  (let [out (judged-with {:format :baseline-review :verdict :sufficient :reason "ok"
                          :unruled ["mod-the-order-aggregate"]
                          :incomplete-clauses {"mod-the-order-aggregate" ["mod-the-order-aggregate#2"]}}
                         (ctx))]
    (is (nil? (:status out)))
    (is (= :next-round (:control out)))))

(deftest the-report-is-told-how-much-was-checked-and-whether-it-banks
  (let [out (judged-with {:format :baseline-review :verdict :sufficient :reason "ok"
                          :confirmed ["c2"] :checked-at {"c2" ["a.clj:1"]}} (ctx))]
    (is (= 4 (:claims out)) "the subjects left once c1 was settled")
    (is (str/includes? (:unbanked out) "the tree moved while the judge read it, under what they rest on, so the 1 subject(s)")
        "a review appended with no identity settles what it confirmed nowhere, and says why")))

(deftest a-moved-tree-loses-only-what-rests-on-what-moved
  ;; dd03c1: test files moved under the judge, and 27 confirmations were reported lost though no
  ;; confirmed subject's module had moved.
  (let [banking  #'record/banking
        grounds  {"a-claim" #{"canvas.a/a"} "b-claim" #{"canvas.a/b"} "health" nil}
        reading  {:code-identity "tree-a"}
        moved    {:code-identity-before "tree-a" :code-identity-after "tree-b"}
        record   (fn [confirmed kept] {:format :baseline-review :confirmed confirmed
                                       :subject-identities kept})]
    (is (nil? (:unbanked (banking #{} reading (record ["a-claim"] {"canvas.a/a" "x"}) moved grounds)))
        "a confirmation whose element held still banks")
    (is (str/includes? (:unbanked (banking #{} reading (record ["a-claim" "b-claim" "health"] {"canvas.a/a" "x"})
                                           moved grounds))
                       "so the 2 subject(s) this round confirmed cannot settle")
        "one whose element moved, and one resting on the whole tree, are lost")))

(deftest a-return-with-no-identity-is-not-a-move
  ;; A copy that went stale mid-read was reported as "the tree moved while the judge read it", when
  ;; nothing on disk had moved: only the read had failed.
  (let [confirmed {:format :baseline-review :verdict :sufficient :reason "ok"
                   :confirmed ["c2"] :checked-at {"c2" ["a.clj:1"]}}
        unread    (judged-with (assoc confirmed :tree-moved {:code-identity-before "tree-a"
                                                             :identity-after-unreadable "jj refused"})
                               (ctx))
        other-way (judged-with (assoc confirmed :tree-moved
                                      {:code-identity-before "tree-a" :code-identity-after "disk:b"
                                       :identity-after-incomparable "the working copy went stale while the judge read it, so the tree was read from its files"})
                               (ctx))]
    (is (str/includes? (:unbanked unread) "no identity could be read for this tree as the judge returned (jj refused)"))
    (is (not (str/includes? (:unbanked unread) "moved")))
    (is (str/includes? (:unbanked other-way) "went stale while the judge read it"))
    (is (str/includes? (:unbanked other-way) "the two readings cannot be compared"))))

(deftest what-a-return-read-decides-whether-the-tree-moved
  (let [moved #'record/tree-moved]
    (is (nil? (moved "a" "a" nil)))
    (is (nil? (moved nil "a" nil)) "no launch identity is banking's unreadable case")
    (is (= {:code-identity-before "a" :identity-after-unreadable "stale"} (moved "a" nil "stale")))
    (is (:identity-after-incomparable (moved "a" "disk:b" nil))
        "a jj listing and a stale copy's files hash one tree differently")
    (is (:identity-after-incomparable (moved "disk:a" "b" nil)))
    (is (= {:code-identity-before "disk:a" :code-identity-after "disk:b"} (moved "disk:a" "disk:b" nil))
        "two readings of the files are compared like any two")))

(deftest a-stale-copy-says-which-operation-rewrote-it
  ;; Five rounds said the copy was stale and never who kept rewriting it; the loop's agents ran no jj.
  (let [line "the working copy is stale, and healing it would rewrite 3 file(s) under the reviewed tree"
        out  (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review :verdict :sufficient :reason "ok"
                                                            :confirmed ["c2"] :checked-at {"c2" ["a.clj:1"]}})
                           record/append! (fn [_ _] nil)
                           stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                           ws/latest-entry (fn [_ _ _] a-baseline)
                           settled/code-identity (fn [_] nil)
                           tree/heal-stale! (fn [_] {:healed false :line line})
                           layers/staleness (fn [_] {:since-op "a57bcc3f91fa"
                                                     :moved-by [{:op "9f1e" :at "2026-10-16T18:00:00Z"
                                                                 :description "rebase" :args "jj rebase -d main"}]})
                           settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
               (run record/judge-stage (ctx)))]
    (is (= (str line "; moved by operation 9f1e at 2026-10-16T18:00:00Z: jj rebase -d main")
           (:identity-unreadable out)))))

(deftest a-tree-read-from-a-stale-copy-is-healed-when-it-can-be
  ;; An identity read from the files settles only against readings of the files; a copy that heals
  ;; without changing a file is read by jj again, so its rounds compare with every other's.
  (let [reads (atom ["disk:a" "tree-a"])
        seen  (atom nil)]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                            {:format :baseline-review :verdict :sufficient
                                             :reason "ok" :code-identity "tree-a"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  settled/code-identity (fn [_] (let [[r & more] @reads] (reset! reads more) r))
                  tree/heal-stale! (fn [_] {:healed true :line "healed"})
                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
      (run record/judge-stage (ctx)))
    (is (= "tree-a" (:code-identity @seen)))))

(deftest a-round-that-confirmed-nothing-lost-nothing
  ;; A design round whose every claim was owed reported confirmations lost to a moved tree, when it
  ;; had confirmed none — sending a reader after a loss that never happened.
  (let [out (judged-with {:format :baseline-review :verdict :sufficient :reason "ok"} (ctx))]
    (is (nil? (:unbanked out)))))

(deftest a-tree-with-no-identity-says-why-on-the-judge-phase
  ;; Runs of six to ten rounds banked nothing under "no identity could be read", while the reason —
  ;; a stale jj working copy — was on an amend phase or nowhere. The judge phase is where a reader
  ;; of the round looks.
  (let [why    "jj debug tree -r @ exited 1: Error: The working copy is stale"
        review {:format :baseline-review :verdict :sufficient :reason "ok"
                :confirmed ["c2"] :checked-at {"c2" ["a.clj:1"]}}
        out    (with-redefs [record/baseline-review! (fn [_] review)
                             record/append! (fn [_ _] nil)
                             stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                             ws/latest-entry (fn [_ _ _] a-baseline)
                             settled/code-identity (fn [_] nil)
                             settled/tree-reading (fn [_] {:unreadable why})
                             tree/heal-stale! (fn [_] nil)
                             settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                 (run record/judge-stage (ctx)))
        ph     (persisted-phase :judge out)]
    (is (= why (:identity-unreadable ph)) "the cause, as jj gave it")
    (is (str/includes? (:unbanked ph) why) "and in the sentence that says nothing could settle")
    (is (= [{:round 1 :why why}] (record/unreadable-rounds {:rounds [{:round 1 :phases [ph]}]}))
        "which is what the run's headline reads")))

(deftest a-stale-copy-nobody-may-heal-is-what-the-judge-phase-says
  (let [line   "the working copy is stale, and healing it would rewrite 3 file(s) under the reviewed tree"
        review {:format :baseline-review :verdict :sufficient :reason "ok"
                :confirmed ["c2"] :checked-at {"c2" ["a.clj:1"]}}
        out    (with-redefs [record/baseline-review! (fn [_] review)
                             record/append! (fn [_ _] nil)
                             stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                             ws/latest-entry (fn [_ _ _] a-baseline)
                             settled/code-identity (fn [_] nil)
                             tree/heal-stale! (fn [_] {:healed false :line line})
                             settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                 (run record/judge-stage (ctx)))]
    (is (= line (:identity-unreadable out)))))

(deftest a-healed-copy-is-read-again-before-the-judge
  (let [reads  (atom [nil "tree-a"])
        seen   (atom nil)
        out    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                                       {:format :baseline-review :verdict :sufficient
                                                        :reason "ok" :code-identity "tree-a"})
                             record/append! (fn [_ _] nil)
                             stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                             ws/latest-entry (fn [_ _ _] a-baseline)
                             settled/code-identity (fn [_] (let [[r & more] @reads] (reset! reads more) r))
                             tree/heal-stale! (fn [_] {:healed true :line "healed"})
                             settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                 (run record/judge-stage (ctx)))]
    (is (= "tree-a" (:code-identity @seen)) "the round reads the healed tree's identity")
    (is (nil? (:unbanked out)))))

(deftest a-tree-that-moved-under-the-judge-says-what-moved
  ;; Two unequal hashes cannot tell a person editing the live worktree from an agent the loop
  ;; launched. The paths are the report's; the ledger's schema is closed and holds none of them.
  (let [moved    {:code-identity-before "tree-a" :code-identity-after "tree-b"
                  :moved-paths ["src/a.clj"]}
        appended (atom nil)
        out      (with-redefs [record/baseline-review! (fn [_] {:format :baseline-review :verdict :sufficient
                                                                :reason "ok" :tree-moved moved})
                               record/append! (fn [_ r] (reset! appended r) nil)
                               stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                               ws/latest-entry (fn [_ _ _] a-baseline)
                               settled/code-identity (fn [_] "tree-a")
                               settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                   (run record/judge-stage (ctx)))
        ph       (persisted-phase :judge out)]
    (is (= "tree-a" (:code-identity-before ph)))
    (is (= "tree-b" (:code-identity-after ph)))
    (is (= ["src/a.clj"] (:moved-paths ph)))
    (is (not (contains? @appended :tree-moved)) "and none of it reaches the ledger")))

(deftest the-checks-count-only-what-the-judge-was-asked-to-rule-on
  ;; A bare kind is shown to the judge for what the claims are about and is never owed a ruling.
  ;; Counted among the checks, every round reads as if the judge left it unruled.
  (let [out (judged-with {:format :baseline-review :verdict :sufficient :reason "ok"} (ctx)
                        (assoc a-baseline :model {:elements [{:id "order" :sort :kind}] :claims []}))]
    (is (= 4 (:claims out))
        "the bare kind is not a check, so the count still matches the ids the prompt listed")))

;; ── A judgement already standing at the run's key ──────────────────────────

(def ^:private standing-review
  "An earlier run's review of baseline 1, read at tree-a, that found against c1 — what a run
   interrupted before its amendment leaves on the ledger."
  {:format :baseline-review :seq 3 :baseline-seq 1 :verdict :insufficient :reason "c1 is false"
   :findings [(assoc a-finding :claim-id "c1")] :code-identity "tree-a" :run-id "earlier"})

(defn- judged-over-ledger
  "The judge stage's ctx, and whether a judge was launched, at `tree`, from `c`, with `entries`
   (`{kind [entry]}`) on the workstream and `subject` as the record judged. `judge` is what
   `judge-fn` returns when one is launched; `stage` and `judge-fn` name the pipeline."
  [{:keys [tree entries subject stage judge-fn judge c answer seen]
    :or   {stage record/judge-stage judge-fn #'record/baseline-review! c (ctx) answer {:seq 99}}}]
  (let [launched (atom 0) appended (atom [])]
    (with-redefs-fn {judge-fn                    (fn [o] (some-> seen (reset! o)) (swap! launched inc) judge)
                     #'record/append!            (fn [_ r] (swap! appended conj r) answer)
                     #'stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                     #'stages/cited-baseline  (fn [_ _] a-baseline)
                     #'ws/latest-entry           (fn [_ _ _] subject)
                     #'ws/entries-of             (fn [_ _ kind] (get entries kind []))
                     #'settled/code-identity     (fn [_] tree)
                     #'settled/ledgers           (fn [_ _ _] nil)}
      (fn [] {:ctx (run stage c) :launched @launched :appended @appended}))))

(deftest a-review-standing-at-this-tree-is-handed-to-the-amender-unjudged
  ;; A restart re-judged a refutation already on the ledger for the identical record and tree:
  ;; the judge can only restate it or contradict it, and nothing tells the two apart. Round 1
  ;; takes it, so its findings go straight to the amender and the next judge is asked only what
  ;; the amendment leaves owed.
  (let [base {:tree "tree-a" :subject (assoc a-baseline :seq 1)
              :entries {:baseline [(assoc a-baseline :seq 1)] :baseline-review [standing-review]}
              :judge {:format :baseline-review :verdict :sufficient :reason "ok"}}
        {out :ctx :keys [launched appended]} (judged-over-ledger base)]
    (is (zero? launched) "no judge is asked what the ledger already answers at this tree")
    (is (empty? appended) "and the review is not written a second time")
    (is (= 3 (:reused-seq out)) "the round names the entry it took")
    (is (nil? (:appended-seq out)))
    (is (= ["c1"] (map :claim-id (:findings out))) "its findings are the amender's")
    (is (nil? (:status out)) "the run goes on to amend them, not to a stop")
    (is (= {"c1" 1} (:refuted-running out)) "the reused refutation is counted once, not twice")
    (testing "it stands only where the judge would read"
      (is (= 1 (:launched (judged-over-ledger (assoc base :tree "tree-b"))))
          "at another tree it is a different question, and is asked"))
    (testing "an amendment since answers it"
      (is (= 1 (:launched (judged-over-ledger
                           (update-in base [:entries :baseline] conj
                                      (assoc a-baseline :seq 4 :supersedes {:seq 1}))))))
      (is (= 1 (:launched (judged-over-ledger (assoc base :c (ctx :iter 2)))))
          "and after round 1 the run judges what it amended, which nobody has read"))
    (testing "a review that held, or found nothing, is not taken"
      (is (= 1 (:launched (judged-over-ledger
                           (assoc-in base [:entries :baseline-review]
                                     [(assoc standing-review :verdict :sufficient :findings [])])))))
      (is (= 1 (:launched (judged-over-ledger
                           (assoc-in base [:entries :baseline-review]
                                     [(assoc standing-review :read-once ["c1"])]))))
          "nor one resting on a first reading, which is owed another"))))

(deftest round-1-over-a-first-reading-asks-the-judge-that-did-not-give-it
  ;; Watched: round 1 rejudged codex's read-once :ask with codex, at the same tree, and got the same
  ;; question reworded; the second reading that could pair it came only in round 2, from claude.
  (let [seen (atom nil)
        once (assoc standing-review :read-once ["c1"] :judged-by {:reviewer :codex})
        base {:tree "tree-a" :subject (assoc a-baseline :seq 1) :seen seen
              :c (ctx :config {:cwd "/w" :run-id "r1" :reviewer :codex})
              :entries {:baseline [(assoc a-baseline :seq 1)] :baseline-review [once]}
              :judge {:format :baseline-review :verdict :sufficient :reason "ok"}}
        {out :ctx} (judged-over-ledger base)]
    (is (= "read-once" (get-in out [:rejudged :because])))
    (is (= :claude (:reviewer @seen)) "the first reading is put to the other judge, the one it pairs with")
    (judged-over-ledger (assoc base :tree "tree-b"))
    (is (= :codex (:reviewer @seen))
        "a judgement read at another tree is owed no second reading, so the run's own reviewer reads")))

(deftest a-design-holding-a-recut-at-this-tree-points-at-it-and-is-not-judged-again
  ;; A second design run started 26 s after one that appended a recut, at the same identity, and
  ;; its own judgement — the only thing it added — contradicted the first.
  (let [design   {:format :design :seq 35 :strata [] :baseline {:seq 1}}
        decision {:format :design-decision :seq 36 :design-seq 35 :recommend :recut
                  :reason "the first landing is not habitable" :code-identity "tree-a"
                  :run-id "design-loop-earlier"
                  :checks [{:check :stratified :status :broken}]
                  :findings [{:check :stratified :claim-id "writers-state-order"
                              :claim "the first landing leaves writers unordered"
                              :evidence ["src/a.clj:1"]}]}
        base     {:tree "tree-a" :subject design :stage record/design-judge-stage
                  :judge-fn #'record/design-decision!
                  :judge {:outcome :no-output :detail "stub"}
                  :entries {:design [design] :design-decision [decision]}}
        {:keys [ctx launched appended]} (judged-over-ledger base)]
    (is (zero? launched))
    (is (empty? appended))
    (is (= 36 (:reused-seq ctx)) "the round points at the decision that stands")
    (is (= :recut (get-in ctx [:record :recommend])) "and goes on as that decision sends it")
    (is (seq (:findings ctx)) "to the amender, with what it found")
    (testing "an ask with nothing derivable ends the run on that ask, written once"
      (let [ask {:format :design-decision :seq 36 :design-seq 35 :recommend :ask
                 :reason "a person decides" :asks "which phase lands first?" :code-identity "tree-a"
                 :checks [{:check :stratified :status :held}] :findings []}
            {:keys [ctx launched appended]}
            (judged-over-ledger (assoc-in base [:entries :design-decision] [ask]))]
        (is (zero? launched))
        (is (empty? appended))
        (is (= :asked (:status ctx)))
        (is (= 36 (:reused-seq ctx)))))
    (testing "a stop over a reused ask records what its reconciled set settled, and asks what it kept"
      ;; one-reconciled-ask: how the judgement was had does not decide whether the stop is recorded.
      (let [ask {:format :design-decision :seq 36 :design-seq 35 :recommend :ask
                 :reason "a person decides" :asks "Is the pool in scope?\n\nPhase it?" :code-identity "tree-a"
                 :questions [{:id "q1" :text "Is the pool in scope?"} {:id "q2" :text "Phase it?"}]
                 :checks [{:check :stratified :status :held}] :findings []}
            blockers (atom [])
            {:keys [ctx launched appended]}
            (with-redefs [record/run-round! (posing/posing (fn [r]
                                              (if (= :reconcile-asks (:kind r))
                                                {:ok (json/generate-string
                                                      {:settled [{:id "q2" :settled_by 26 :applied_in 0 :by "phase it"}]
                                                       :ordered [] :kept [{:questions ["q1"] :claim "" :text "Is the pool in scope?"}]})}
                                                {:outcome :no-output})))
                          record/answered (fn [& _] {:words [{:seq 26 :kind :note :why "phase it"}]})
                          ws/append-entry! (fn [_ _ _ payload] (swap! blockers conj (read-string payload)) 100)]
              (judged-over-ledger (assoc-in base [:entries :design-decision] [ask])))]
        (is (zero? launched))
        (is (= :asked (:status ctx)))
        (is (= [["q2" 26]] (mapv (juxt :id :settled-by) (:settled-questions (first appended))))
            "the settlement is written, as the round's own entry")
        (is (= [{:id "q1" :text "Is the pool in scope?" :posed true}] (:questions (first appended))))
        (is (= [99] (map #(get-in % [:design-ask :decision-seq]) @blockers))
            "and the one blocker asks what was kept, over that entry")))
    (testing "a blocker another run left over the reused ask does not stand in for this stop's"
      ;; one-reconciled-ask: two failed reads put every question to the person, :unreconciled.
      (let [ask {:format :design-decision :seq 36 :design-seq 35 :recommend :ask
                 :reason "a person decides" :asks "Is the pool in scope?\n\nPhase it?" :code-identity "tree-a"
                 :questions [{:id "q1" :text "Is the pool in scope?"} {:id "q2" :text "Phase it?"}]
                 :checks [{:check :stratified :status :held}] :findings []}
            old {:format :blocker :seq 37 :summary "s" :needs "Is the pool in scope?" :after "a"
                 :design-ask {:run-id "r0" :decision-seq 36 :questions [["q1"]]}}
            blockers (atom [])
            {:keys [ctx]}
            (with-redefs [record/run-round! (posing/posing (fn [_] {:outcome :no-output}))
                          record/answered (fn [& _] {})
                          ws/append-entry! (fn [_ _ _ payload] (swap! blockers conj (read-string payload)) 100)]
              (judged-over-ledger (-> base
                                      (assoc-in [:entries :design-decision] [ask])
                                      (assoc-in [:entries :blocker] [old]))))]
        (is (= :asked (:status ctx)))
        (is (= [[36 true]] (map (juxt #(get-in % [:design-ask :decision-seq]) :unreconciled) @blockers))
            "this run's stop puts its own :unreconciled blocker over the reused entry")))
    (testing "an ask the person approved the design over since is judged again, not taken"
      ;; answered-never-reposed: every entry `answered` reads as the person's is their word since.
      (let [ask {:format :design-decision :seq 36 :design-seq 35 :recommend :ask
                 :reason "a person decides" :asks "which phase lands first?" :code-identity "tree-a"
                 :checks [{:check :stratified :status :held}] :findings []}
            out (with-redefs [record/answered (fn [& _] {:words [{:seq 37 :kind :approval :why "phase 1 first"}]})]
                  (judged-over-ledger (assoc-in base [:entries :design-decision] [ask])))]
        (is (= 1 (:launched out)))
        (is (= "answered" (get-in out [:ctx :rejudged :because])))))
    (is (nil? (:rejudged ctx)) "a decision taken is not one judged again")
    (testing "a proceed is never taken: what it may clear is the judge's to decide afresh"
      (let [proceeded (assoc decision :recommend :proceed :findings []
                             :checks [{:check :stratified :status :held}])
            out       (judged-over-ledger (assoc-in base [:entries :design-decision] [proceeded]))]
        (is (= 1 (:launched out)))
        (is (= {:seq 36 :because "passed" :was "proceed"} (get-in out [:ctx :rejudged]))
            "and the round says why it asked again over a design already proceeded on")
        (is (= "tree-moved" (get-in (judged-over-ledger (assoc base :tree "tree-b"
                                                               :entries {:design [design]
                                                                         :design-decision [proceeded]}))
                                    [:ctx :rejudged :because]))
            "the first reason that applies is the one stamped")
        (is (= "unidentified" (get-in (judged-over-ledger
                                       (assoc-in base [:entries :design-decision]
                                                 [(dissoc proceeded :code-identity)]))
                                      [:ctx :rejudged :because]))
            "a judgement read at no identity is said to be one, not a base that moved since it")))))

(deftest a-stop-that-keeps-questions-records-no-proceeding-decision
  ;; one-reconciled-ask: a proceed over a question the stop keeps ends the run asking, so the
  ;; decision it records must not proceed — appended as a :proceed it cleared the design the run was
  ;; still asking about, and every later run over it was refused as judging a cleared design.
  (let [design   {:format :design :seq 35 :strata [] :baseline {:seq 1}}
        judged   {:format :design-decision :design-seq 35 :recommend :proceed
                  :reason "sound but for a question" :code-identity "tree-a"
                  :questions [{:id "q1" :text "Is the pool in scope?"}]
                  :checks [{:check :stratified :status :held}] :findings []}
        base     {:tree "tree-a" :subject design :stage record/design-judge-stage
                  :judge-fn #'record/design-decision! :judge judged
                  :entries {:design [design]}}
        reconcile (fn [body]
                    (posing/posing
                     (fn [r] (if (= :reconcile-asks (:kind r))
                               {:ok (json/generate-string body)}
                               {:outcome :no-output}))))]
    (testing "kept questions: the stop records an :ask, which clears nothing"
      (let [{:keys [ctx appended]}
            (with-redefs [record/run-round! (reconcile {:settled [] :ordered []
                                                        :kept [{:questions ["q1"] :claim ""
                                                                :text "Is the pool in scope?"}]})
                          record/answered (fn [& _] {})
                          ws/append-entry! (fn [& _] 100)]
              (judged-over-ledger base))]
        (is (= :asked (:status ctx)))
        (is (seq appended))
        (is (not-any? ledger-report/proceeds? appended) "no decision the stop recorded proceeds")
        (is (= :ask (:recommend (last appended))))))
    (testing "a refused decision parks no blocker, whatever entry an earlier round took"
      ;; one-reconciled-ask: a blocker over a decision that does not hold its questions asks what no
      ;; later run reads back.
      (let [parked (atom 0)
            {:keys [ctx]}
            (with-redefs [record/run-round! (reconcile {:settled [] :ordered []
                                                        :kept [{:questions ["q1"] :claim ""
                                                                :text "Is the pool in scope?"}]})
                          record/answered (fn [& _] {})
                          ws/append-entry! (fn [& _] (swap! parked inc) 100)]
              (judged-over-ledger (assoc base :answer {:refused {:reason :schema}}
                                         :c (ctx :reused-seq 5))))]
        (is (= :unrecorded (:status ctx)))
        (is (zero? @parked))))
    (testing "two reads yielding no set: the :unreconciled stop records no proceeding decision either"
      (let [{:keys [ctx appended]}
            (with-redefs [record/run-round! (posing/posing (fn [_] {:outcome :no-output}))
                          record/answered (fn [& _] {})
                          ws/append-entry! (fn [& _] 100)]
              (judged-over-ledger base))]
        (is (= :asked (:status ctx)))
        (is (not-any? ledger-report/proceeds? appended))))
    (testing "ordered questions deferred at the cap: the decision owes their amendment and clears nothing"
      (let [{:keys [ctx appended]}
            (with-redefs [record/run-round! (reconcile {:settled [] :kept []
                                                        :ordered [{:id "q1" :answer 26}]})
                          record/answered (fn [& _] {:words [{:seq 26 :kind :note :why "yes"}]})
                          ws/append-entry! (fn [& _] 100)]
              (judged-over-ledger (assoc base :c (ctx :config {:cwd "/w" :run-id "r1" :reviewer :codex
                                                               :max-iters 1}))))]
        (is (= [[{:id "q1" :answer 26}]]
               (mapv #(mapv (fn [o] (select-keys o [:id :answer])) (:ordered-questions %)) appended)))
        (is (not-any? ledger-report/proceeds? appended))
        (is (not= :cleared (:status ctx)))))
    (testing "a proceed going on to the amender over a drifted statement, questions in its chain, clears nothing"
      (let [{:keys [ctx appended]}
            (with-redefs [record/reading-for (fn [& _] {:listing "listing" :reading nil})
                          record/drifted-statements (fn [& _] [{:claim-id "c9" :claim "drifted"}])
                          record/answered (fn [& _] {})]
              (judged-over-ledger base))]
        (is (seq (:findings ctx)) "the drifted statement goes on to the amender")
        (is (seq appended))
        (is (not-any? ledger-report/proceeds? appended))))))

(deftest the-amend-stage-s-lines-stay-in-the-chain-until-a-decision-holds-them
  ;; one-reconciled-ask: a question the last amender raised leaves the chain only through a decision
  ;; that holds it. A judge that answered nothing — :no-output, :code-moved — appended none, and the
  ;; run's end reads the lines from the carry.
  (let [design {:format :design :seq 35 :strata [] :baseline {:seq 1}}
        lines  ["[c1] — out of reach"]
        base   {:tree "tree-a" :subject design :stage record/design-judge-stage
                :judge-fn #'record/design-decision!
                :c (ctx :iter 2 :carry {:amend-questions lines})
                :entries {:design [design]}}]
    (doseq [outcome [:no-output :code-moved]]
      (let [{:keys [ctx]} (judged-over-ledger (assoc base :judge {:outcome outcome :detail "stub"}
                                                     ;; as `append!` answers a record with no :format
                                                     :answer nil))]
        (is (= outcome (:status ctx)))
        (is (= lines (get-in ctx [:carry :amend-questions]))
            (str outcome ": the lines are still the run's"))))
    (testing "a decision its judge read them into, once appended, holds them"
      (let [{:keys [ctx appended]}
            (judged-over-ledger
             (assoc base :judge {:format :design-decision :design-seq 35 :recommend :amend
                                 :reason "r" :code-identity "tree-a"
                                 :checks [{:check :stratified :status :broken}]
                                 :findings [{:check :stratified :claim-id "c2" :claim "x" :evidence ["a.clj:1"]}]}))]
        (is (seq appended))
        (is (nil? (get-in ctx [:carry :amend-questions])))))))

(deftest a-reused-judgement-s-unweighed-person-finding-stops-the-run
  ;; person-findings-weighed: a person-bound finding the judge left unweighed is :invalidating, read
  ;; off the ledger as when freshly parsed — so a judgement a round takes from the ledger stops the
  ;; run there and hands nothing to an amender.
  (let [design   {:format :design :seq 35 :strata [] :baseline {:seq 1}}
        legacy   {:format :design-decision :seq 36 :design-seq 35 :recommend :amend
                  :reason "r" :code-identity "tree-a" :run-id "earlier"
                  :checks [{:check :goal-served :status :broken}]
                  :findings [{:check :goal-served :claim-id "c1" :claim "is this the goal?"
                              :evidence ["a.clj:1"] :for-person true}
                             {:check :goal-served :claim-id "c2" :claim "derivable" :evidence ["b.clj:1"]}]}
        {:keys [ctx launched]}
        (with-redefs [record/run-round! (fn [_] {:ok (json/generate-string {:settled [] :ordered [] :kept []})})
                      record/answered   (fn [& _] {})
                      ws/append-entry!  (fn [& _] 100)]
          (judged-over-ledger {:tree "tree-a" :subject design :stage record/design-judge-stage
                               :judge-fn #'record/design-decision!
                               :judge {:outcome :no-output :detail "stub"}
                               :entries {:design [design] :design-decision [legacy]}}))]
    (is (zero? launched) "the standing judgement is taken")
    (is (= 36 (:reused-seq ctx)))
    (is (= :invalidating (:stop-kind ctx)) "its unweighed person-bound finding is read :invalidating")
    (is (empty? (filter (complement :for-person) (:findings ctx)))
        "and no derivable finding goes on to an amender")))

(deftest nothing-is-settled-at-a-tree-no-review-read
  (let [[seen _] (judged-at "tree-b")]
    (is (= {} (:settled seen)))))

(deftest a-design-claim-about-a-role-it-kept-rests-on-that-roles-players
  ;; A design restates no role it keeps, so its own model names none of the
  ;; role's players — and a player moving must unsettle a claim about it anyway.
  (let [role     {:id "canvas.order/summers" :sort :role :plays ["canvas.order/aggregate"]}
        claim    {:id "summers-sum-once" :about ["canvas.order/summers"]
                  :statement "whatever sums lines sums each once"
                  :falsified-by "a summer that visits a line twice" :evidence {:by :round}}
        design   {:format :design :strata [] :seq 1 :baseline {:seq 0} :model {:elements [] :claims [claim]}}
        ids      {"canvas.order/aggregate" "agg-1" "canvas.order/summers" "role-1"}
        decided  (fn [n judge] {:format :design-decision :seq n :design-seq 1 :recommend :proceed
                                :confirmed ["summers-sum-once"]
                                :checked-at {"summers-sum-once" ["src/order/aggregate.clj:3"]}
                                :subject-identities ids :judged-by {:reviewer judge}})
        ledger   {:ws-id "ws-1" :reviews [] :baselines [] :retractions [] :designs [design]
                  :decisions [(decided 0 :codex) (decided 2 :claude)]}
        settled-at (fn [now]
                     (let [seen (atom nil)]
                       (with-redefs [record/design-decision! (fn [opts] (reset! seen opts)
                                                               {:outcome :no-output :detail "stub"})
                                     record/append! (fn [_ _] nil)
                                     stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                     ws/latest-entry (fn [_ _ _] design)
                                     stages/cited-baseline (fn [_ _] (update-in a-model-baseline [:model :elements]
                                                                                   conj role))
                                     design-check/elements (fn [_ _] (listing))
                                     settled/code-identity (fn [_] "tree-a")
                                     settled/subject-identities (fn [_ _] now)
                                     settled/ledgers (fn [_ _ _] [ledger])]
                         (run record/design-judge-stage (ctx))
                         (:settled @seen))))]
    (is (= {"summers-sum-once" {:ws-id "ws-1" :seq 2 :judged-by {:reviewer :claude}}} (settled-at ids)))
    (is (= {} (settled-at (assoc ids "canvas.order/aggregate" "agg-2")))
        "a player the design never restated moved, so the claim is a check again")))

(defn- reviewed
  "What `baseline-review!` appends for a judge answering `answer` over `a-baseline`, with c1 settled."
  [answer]
  (with-redefs [record/run-round! (fn [_] {:ok (json/generate-string answer)})
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                settled/code-identity (fn [_] "tree-a")]
    (record/baseline-review! {:cwd "/w" :run-id "r1" :baseline (assoc a-baseline :seq 3)
                              :settled {"c1" 2} :code-identity "tree-a"})))

(defn- read-at [id] {:id id :evidence ["src/order/aggregate.clj:12"]})

(defn- held
  "A clause ruling holding every clause `a-baseline` lists for `ids`, each read and searched."
  [& ids]
  (vec (for [[_ cs] (#'record/clauses-owed a-baseline ids)
             {:keys [key]} cs]
         {:clause key :ruling "held" :evidence ["src/order/aggregate.clj:12"] :search "rg -n sum ."})))

(deftest a-review-confirms-only-what-its-own-judge-checked
  ;; A subject outside the checks was not checked, so a judge listing it confirmed
  ;; nothing; nor does an id naming nothing — watched live, a judge answered with
  ;; health AXIS values. Either kept would let a later round settle on a check
  ;; that never happened.
  (let [r (reviewed {:verdict "sufficient" :reason "ok" :findings [] :unchecked []
                     :confirmed (mapv read-at ["c1" "mod-the-order-aggregate" "design" "shape" "shape"])
                     :clause_rulings (held "mod-the-order-aggregate" "shape")})]
    (is (= ["mod-the-order-aggregate" "shape"] (:confirmed r)))
    (is (= #{"mod-the-order-aggregate" "shape"} (set (keys (:checked-at r))))
        "and where each was read, which is what lets it settle")))

(deftest a-check-left-without-a-ruling-is-named
  ;; A sufficient verdict ended runs with checks nobody confirmed or refuted, and the ledger's
  ;; confirmed list read as the whole check.
  (let [r (reviewed {:verdict "sufficient" :reason "ok" :findings [] :unchecked []
                     :confirmed [(read-at "shape")] :clause_rulings (held "shape")})]
    (is (= ["composition" "invoice-resums" "mod-the-order-aggregate"] (:unruled r)))
    (is (not (ledger-report/review-holds? r)) "a sufficient verdict over an unruled check does not hold")))

(deftest a-confirmation-citing-nothing-it-read-is-no-ruling
  (let [r (reviewed {:verdict "sufficient" :reason "ok" :findings [] :unchecked []
                     :confirmed ["shape" {:id "composition" :evidence []}]})]
    (is (nil? (:confirmed r)) "the judge's word alone confirms nothing")
    (is (every? (set (:unruled r)) ["shape" "composition"]))))

(deftest a-subject-the-judge-could-not-check-is-ruled-and-not-confirmed
  (let [r (reviewed {:verdict "sufficient" :reason "ok" :findings []
                     :confirmed (mapv read-at ["shape" "composition" "mod-the-order-aggregate"])
                     :clause_rulings (held "shape" "composition" "mod-the-order-aggregate")
                     :unchecked [{:id "invoice-resums" :reason "its evidence is a production log"}]})]
    (is (nil? (:unruled r)))
    (is (= [{:id "invoice-resums" :reason "its evidence is a production log"}] (:unchecked r)))
    (is (ledger-report/review-holds? r) "a declared gap is a ruling, and visible where the review is read")))

(deftest a-gap-keeps-the-claim-it-names
  ;; An insufficient finding dropped its claim-id, so a judge that both filed a gap against an id and
  ;; confirmed it left the id settled by the very judgement that named it (`settled/names?` reads the
  ;; claim-id). A gap refutes nothing, so the confirmation itself stands beside it.
  (let [r (reviewed {:verdict "insufficient" :reason "gap" :unchecked []
                     :confirmed (mapv read-at ["shape" "composition" "mod-the-order-aggregate" "invoice-resums"])
                     :clause_rulings (held "shape" "composition" "mod-the-order-aggregate" "invoice-resums")
                     :findings [{:claim-id "[shape]" :blocks "relation-honest" :cites ["the shape"]
                                 :claim "c" :needs "n" :evidence []}]})]
    (is (= "shape" (:claim-id (first (:findings r)))))
    (is (some #{"shape"} (:confirmed r)) "a gap asks for more record and doubts no claim")
    (is (nil? (:unruled r)) "a finding is a ruling")))

;; ── a subject is ruled clause by clause ─────────────────────────────────────
;; A judge told in prose to rule every clause still stopped at the first false one, round after
;; round: one compound subject cost three amend rounds, each finding a clause the first judge read.
;; So the clauses are listed by key and every one needs a ruling the parse can count.

(deftest a-subject-with-an-unruled-clause-is-an-incomplete-judgment
  (let [one-short (butlast (held "mod-the-order-aggregate"))
        r (reviewed {:verdict "sufficient" :reason "ok" :findings [] :unchecked []
                     :confirmed (mapv read-at ["shape" "mod-the-order-aggregate"])
                     :clause_rulings (into (held "shape") one-short)})]
    (is (= ["shape"] (:confirmed r))
        "a confirmation that skipped a clause is not counted: the skipped clause is where the next round's finding was")
    (is (some #{"mod-the-order-aggregate"} (:unruled r))
        "unruled, so the sufficient verdict over it does not stand and the judge is asked again")
    (is (= {"mod-the-order-aggregate" ["mod-the-order-aggregate#2"]} (:incomplete-clauses r))
        "which clause was skipped is recorded, so whether the rule binds a judge can be read off the ledger")
    (is (nil? (:clause-rulings r)) "the answer's clause rulings are no ledger field")
    (is (m/validate ledger-report/BaselineReview (dissoc r :tree-moved))
        "the closed ledger schema admits what the round derives — an append it refuses is lost whole")))

(def ^:private every-subject
  "Every subject of `a-baseline`, settled."
  (into {} (map (fn [id] [id {:ws-id "ws-1" :seq 5}])) (keys (settled/subjects a-baseline))))

(defn- verified-ledger
  "A ledger on which `verified` was found sufficient, by the review at entry 5."
  [verified]
  {:ws-id       "ws-1"
   :baselines   [(assoc verified :seq 2)]
   :reviews     [{:format :baseline-review :seq 5 :baseline-seq 2 :verdict :sufficient :reason "ok"}]
   :retractions []})

(defn- all-settled
  "What `baseline-review!` returns for `record`, every subject settled, over `ledger` — and the
   options the judge was launched with, or nil when none was."
  [record ledger]
  (let [launched (atom nil)]
    (with-redefs [record/run-round! (fn [opts] (reset! launched opts)
                                      {:ok (json/generate-string {:verdict "sufficient" :reason "still derivable"
                                                                  :findings [] :unchecked [] :confirmed []})})
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  stages/read-stance (constantly nil)
                  settled/ledger (fn [_ _] ledger)
                  settled/code-identity (fn [_] "tree-a")]
      [(record/baseline-review! {:cwd "/w" :run-id "r1" :baseline (assoc record :seq 7)
                                 :settled every-subject :code-identity "tree-a"})
       @launched])))

(deftest a-record-reading-as-the-verified-one-is-answered-without-a-judge
  ;; A judge handed no check re-verified nineteen settled ids at 73k tokens, and every one of its
  ;; confirmations was discarded. Nothing it could say was asked of it.
  (let [[r launched] (all-settled (assoc a-baseline :supersedes {:seq 2 :why "restated"})
                                  (verified-ledger a-baseline))]
    (is (nil? launched) "no judge is launched")
    (is (= {:verdict :sufficient :baseline-seq 7 :carried-from 5}
           (select-keys r [:verdict :baseline-seq :carried-from]))
        "the verdict the verified record reached stands for this one, naming where it was reached")
    (is (ledger-report/review-holds? r) "so a design resting on it has a verified premise")
    (is (= r (ledger-report/validate-event :baseline-review r)) "and the ledger takes it")))

(deftest a-record-that-dropped-a-subject-is-asked-only-whether-the-derivations-hold
  ;; Settlement is computed over the subjects that survive, so a removal is invisible to it: the one
  ;; live question is whether the four derivations are still makeable without what was dropped.
  (let [verified (-> a-baseline
                     (update :load-bearing conj {:id "c2" :property "the invoice asks the aggregate"})
                     (assoc :area "order totalling and invoicing"))
        [r launched] (all-settled a-baseline (verified-ledger verified))
        p (:prompt launched)]
    (is (some? launched) "a judge is asked")
    (is (str/includes? p "dropped [c2] the invoice asks the aggregate") "named with what it said")
    (is (str/includes? p "- area reads differently") "and a field no id names, which settlement cannot see")
    (is (str/includes? p "can the four derivations still be made"))
    (is (not (str/includes? p "Populate confirmed")) "it is asked to confirm nothing")
    (is (not (str/includes? p "WHAT YOU ARE CHECKING")) "and handed no check")
    (is (str/includes? p "[c1] the aggregate is the only summing path")
        "while every subject is still in front of it, since the derivations are made against them")
    (is (= :sufficient (:verdict r)))
    (is (nil? (:carried-from r)))))

(deftest a-derivation-rounds-schema-owes-no-clause-its-prompt-never-lists
  ;; The schema once pinned clause_rulings to the record's across-shape clauses, which the prompt of a
  ;; round with every subject settled never shows: the judge answered each one held with no evidence,
  ;; and the report filed every one as an incomplete clause of a clean round.
  (let [verified     (update a-baseline :load-bearing conj {:id "c2" :property "the invoice asks the aggregate"})
        [r launched] (all-settled a-baseline (verified-ledger verified))
        schema       (json/parse-string (:schema launched) true)]
    (is (not (str/includes? (:prompt launched) "across-shape")) "the prompt lists no clause")
    (is (= [0 0] ((juxt :minItems :maxItems) (get-in schema [:properties :clause_rulings])))
        "so the schema admits no clause ruling")
    (is (= :sufficient (:verdict r)))
    (is (empty? (:incomplete-clauses r)) "and a clean answer leaves none open")))

(deftest an-all-settled-round-with-no-verified-record-asks-about-the-whole-record
  (let [[_ launched] (all-settled a-baseline (assoc (verified-ledger a-baseline) :reviews []))]
    (is (str/includes? (:prompt launched) "No verified record precedes this one"))
    (is (not (str/includes? (:prompt launched) "Populate confirmed")))))

(deftest a-carried-verdict-is-not-counted-as-a-judge
  (let [carried {:format :baseline-review :verdict :sufficient :reason "carried" :baseline-seq 1
                 :carried-from 5}
        out     (with-redefs [record/baseline-review! (fn [_] carried)
                              record/append! (fn [_ _] nil)
                              stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                              ws/latest-entry (fn [_ _ _] a-baseline)
                              settled/code-identity (fn [_] "tree-a")
                              settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                  (run record/judge-stage (ctx)))
        ph      (persisted-phase :judge out)]
    (is (= :sufficient (:status out)))
    (is (= 5 (:carried-from ph)) "the report says whose verdict it restated")
    (is (nil? (:unbanked ph)) "and does not blame a tree that never moved under a judge")
    (is (zero? (record/judges-launched {:rounds [{:phases [ph]}]}))
        "a run whose only round carried a verdict judged nothing")))

(deftest a-record-with-every-claim-settled-heads-no-empty-list
  ;; A header over nothing reads as a baseline that claims nothing, which is the
  ;; opposite of true: every claim is there, outside the checks.
  (let [all-claims (into {} (map (fn [c] [(:id c) 2])) (:load-bearing a-baseline))
        [_ checks] (str/split (record/baseline-prompt {:baseline a-baseline :settled all-claims})
                              #"WHAT YOU ARE CHECKING" 2)]
    ;; The header itself, not the word: the lens vocabulary above it says a claim
    ;; lens reads "a LOAD-BEARING CLAIM".
    (is (not (str/includes? checks "LOAD-BEARING — what is claimed"))))
  (testing "while a record with no claims at all keeps the header it always had"
    (is (str/includes? (record/baseline-prompt {:baseline {:format :baseline}})
                       "LOAD-BEARING — what is claimed"))))

(deftest the-judge-is-never-told-why-a-subject-is-outside-its-checks
  ;; The partition is all it learns. A judge told a subject was checked before, or
  ;; that the rest are what changed, is judging a delta.
  (let [p (record/baseline-prompt {:baseline a-baseline :settled {"c1" 2}})
        section (-> p (str/split #"OUTSIDE THIS ROUND'S CHECKS" 2) second
                    (str/split #"WHAT YOU ARE CHECKING" 2) first str/lower-case)]
    (doseq [w ["earlier" "before" "previous" "already" "amend" "chang" "settled" "entry" "round of"]]
      (is (not (str/includes? section w)) (str "the section says \"" w "\"")))))

(deftest a-gap-is-keyed-on-the-derivation-it-blocks
  ;; The one handle an amendment cannot move. A gap carries no :claim-id — the
  ;; schema has no room for one — so without this it falls back to the evidence
  ;; or the cited text, both of which the answer to the gap rewrites.
  (is (= [:blocks :decomposable] (record/baseline-finding-base-key a-gap)))
  (is (= (record/baseline-finding-base-key a-gap)
         (record/baseline-finding-base-key
          (assoc a-gap :cites ["something else entirely"]
                 :needs "worded differently" :evidence ["src/other.clj:3"])))))

(deftest a-gap-and-a-refutation-are-never-the-same-finding
  (is (not= (record/baseline-finding-base-key a-gap)
            (record/baseline-finding-base-key a-finding))))

;; ── The subjects a finding can name ─────────────────────────────────────────

(deftest every-subject-in-a-baseline-is-nameable
  ;; A finding keyed on the evidence it happens to cite is keyed on something
  ;; the amendment answering it moves — the identity-by-description failure this
  ;; loop has already paid for three times. :shape and :composition are not
  ;; items in a vector and so carry no :id of their own, and they are the two a
  ;; decomposition-level round challenges most.
  (let [ids (set (keys (settled/subjects a-baseline)))]
    (is (contains? ids "shape"))
    (is (contains? ids "composition"))
    (is (contains? ids "c1") "the claim ids are still there")
    (is (contains? ids "invoice-resums") "and the health observation ids")))

(deftest a-reserved-id-is-only-known-when-the-baseline-fills-it-in
  (is (not (contains? (settled/subjects (dissoc a-baseline :composition))
                      "composition"))))

(deftest a-model-baseline-names-its-claims-and-elements-as-subjects
  (let [ids (settled/subjects {:format :baseline :strata [] :shape "s"
                               :model {:elements [{:id "canvas.x/m" :sort :module}]
                                       :claims   [{:id "k1" :about ["canvas.x/m"] :statement "s"
                                                   :falsified-by "f" :evidence {:by :round}}]}})]
    (is (contains? ids "k1") "a claim is confirmed by its id")
    (is (contains? ids "canvas.x/m") "and so is an element")
    (is (contains? ids "shape"))))

(deftest the-judge-is-shown-the-ids-it-is-asked-to-cite
  ;; An id in the record and not in the prompt cannot be cited back. Health
  ;; observations carried one all along and it was the one subject never
  ;; printed, so a judge could not confirm one by id.
  (let [p (record/baseline-prompt {:baseline a-baseline})]
    (is (str/includes? p "[shape]"))
    (is (str/includes? p "[composition]"))
    (is (str/includes? p "[invoice-resums]"))
    (is (str/includes? p "[c1]"))))

(deftest the-amender-is-told-to-replace-a-claim-not-annotate-it
  ;; "Change only what was refuted" says WHICH statements to touch; it never
  ;; said how. Measured over six rounds on one baseline: the composition went 405
  ;; characters to 4091 because every correction was hung off the sentence that
  ;; was wrong, and each added clause became the next round's finding — the same
  ;; field refuted three rounds running for three different reasons.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                :out-path "/x"})]
    (is (str/includes? p "REPLACE IT"))
    (is (str/includes? p "cannot converge"))
    (is (str/includes? p "about the length it was"))))

(deftest the-record-a-run-started-from-is-kept-for-the-whole-run
  ;; Growth is a property of the RUN, not of one amendment: 400 characters to
  ;; 800 is a correction and six of those in a row is a claim nobody can check,
  ;; so the comparison has to be against what was there at the start.
  (let [first-amend (assoc a-baseline :area "round one")
        second-amend (assoc a-baseline :area "round two")]
    (with-redefs [ws/entry-at-seq (fn [_ _ _] nil)]
      (let [[out1 _] (with-amend {:writes (fn [p] (spit p (pr-str {:record first-amend})))}
                                 (ctx :findings [a-finding]))
            ;; the next round, carrying what the first one left
            [out2 _] (with-amend {:prev first-amend
                                  :writes (fn [p] (spit p (pr-str {:record second-amend})))}
                                 (assoc (ctx :findings [a-finding])
                                        :carry (:carry out1)))]
        (is (= a-baseline (:as-authored (:carry out1))))
        (is (= a-baseline (:as-authored (:carry out2)))
            "still the record the run began with, not the previous round's")
        (is (= second-amend (:under-repair (:carry out2))))))))

(deftest each-amendment-reports-growth-since-the-record-as-authored
  ;; Seen live: a record grew 2.4× across a lineage of amends, each round reporting retreats [] and
  ;; nothing else, so the arc could not be read off the report at all.
  (let [grown (assoc a-baseline :composition (apply str (repeat 50 "and one more clause ")))]
    (with-redefs [ws/entry-at-seq (fn [_ _ _] nil)]
      (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record grown})))}
                                (ctx :findings [a-finding]))]
        (is (= [:composition] (map :field (:growth out)))
            "measured against the record the run began with")
        (is (= (:growth out) (:growth (:carry out)))
            "and carried, so a run that ends on a later judgement still reports it")
        (is (pos-int? (:record-size out)) "and the record's size after the amendment is kept")))))

;; ── Naming what a correction corrects ───────────────────────────────────────

(deftest a-corrected-baseline-names-the-baseline-it-corrects
  ;; The round is the only thing that knows the pair, and the edge is written
  ;; rather than derived: taking the newest baseline instead is exactly the
  ;; recency the ledger's citations exist to refuse.
  (let [corrected (assoc a-baseline :area "corrected")
        [_ appended] (with-amend {:prev (assoc a-baseline :seq 7 :at "t")
                                  :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                 (ctx :findings [a-finding]))]
    (is (= 7 (get-in (read-string appended) [:supersedes :seq])))
    (is (str/includes? (get-in (read-string appended) [:supersedes :why]) "round 1"))))

(deftest an-amender-that-named-its-own-correction-is-left-alone
  ;; A citation is the author's, and nothing here overrules one.
  (let [corrected (assoc a-baseline :area "corrected"
                         :supersedes {:seq 3 :why "the narrow follow-up, not the broad one"})
        [_ appended] (with-amend {:prev (assoc a-baseline :seq 7 :at "t")
                                  :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                 (ctx :findings [a-finding]))]
    (is (= 3 (get-in (read-string appended) [:supersedes :seq])))))

(deftest a-citation-naming-something-that-is-not-a-baseline-is-replaced
  ;; The guess an amender actually makes is the entry the findings came from —
  ;; the review — and a baseline may only supersede a baseline, so honouring it
  ;; loses the whole amendment to a ledger refusal. Nine rounds of one run were
  ;; lost exactly this way before the citation was checked rather than trusted.
  (let [corrected (assoc a-baseline :area "corrected"
                         :supersedes {:seq 3 :why "the entry I read the findings from"})
        [_ appended] (with-redefs [ws/entry-at-seq (fn [_ _ n]
                                                     (when (= 3 n)
                                                       {:format :baseline-review :seq 3}))]
                       (with-amend {:prev (assoc a-baseline :seq 7 :at "t")
                                    :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                   (ctx :findings [a-finding])))]
    (is (= 7 (get-in (read-string appended) [:supersedes :seq]))
        "replaced with the record the round was asked to repair")))

(deftest a-citation-naming-another-baseline-is-still-the-authors
  ;; The capability the check must not cost: a workstream can hold baselines of
  ;; DIFFERENT areas, and an amender may deliberately supersede the narrow
  ;; follow-up rather than the broad survey it sits beside.
  (let [corrected (assoc a-baseline :area "corrected"
                         :supersedes {:seq 3 :why "the narrow follow-up, not the broad one"})
        [_ appended] (with-redefs [ws/entry-at-seq (fn [_ _ n]
                                                     (when (= 3 n)
                                                       {:format :baseline :seq 3}))]
                       (with-amend {:prev (assoc a-baseline :seq 7 :at "t")
                                    :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                   (ctx :findings [a-finding])))]
    (is (= 3 (get-in (read-string appended) [:supersedes :seq])))))

(deftest a-baseline-corrected-twice-keeps-the-reason-its-author-gave
  ;; The author's :why pinned the base revision the survey was read at, and the
  ;; first amendment's boilerplate erased the only mention of it.
  (let [corrected (assoc a-baseline :area "corrected")
        [_ appended] (with-amend {:prev (assoc a-baseline :seq 7 :at "t"
                                               :supersedes {:seq 3 :why "surveyed at d045c958"})
                                  :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                 (ctx :findings [a-finding]))]
    (is (= 7 (get-in (read-string appended) [:supersedes :seq])))
    (is (str/includes? (get-in (read-string appended) [:supersedes :why]) "surveyed at d045c958"))))

(deftest the-baseline-amender-is-told-what-every-stratum-owes
  ;; A new stratum declared without a reading, and a reading demoted without the
  ;; health observation naming it, each cost a whole amendment at the ledger.
  (let [p (record/amend-prompt {:baseline (assoc a-baseline :strata [] :model {:elements [] :claims []})
                                :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "must be named, under :about, by a :health observation"))
    (is (str/includes? p "carries a :stratified/level reading. A stratum you add\nneeds all four"))))

(deftest a-refusal-says-where-in-the-record-the-slip-is
  ;; `{:removed ["disallowed key"]}` read, to an amender shown a record whose
  ;; :model legally holds :removed, as a contradiction of what it was shown.
  (let [explain (m/explain [:map {:closed true} [:model [:map [:a int?]]]]
                           {:removed 1 :model {:a "x"}})
        msg     (#'record/ledger-refusal (ex-info "Invalid event report" {:explain explain}))]
    (is (str/includes? msg "[:removed]: disallowed key"))
    (is (str/includes? msg "[:model :a]: should be an int"))))

(deftest a-baseline-with-no-seq-to-name-gains-no-citation
  ;; The run was pointed at a record that is not in this ledger — a nested
  ;; loop's value, or a fixture. Inventing a number would be worse than none.
  (let [corrected (assoc a-baseline :area "corrected")
        [_ appended] (with-amend {:prev a-baseline
                                  :writes (fn [p] (spit p (pr-str {:record corrected})))}
                                 (ctx :findings [a-finding]))]
    (is (nil? (:supersedes (read-string appended))))))

;; ── Two clean readings, and what a confirmation overturns ───────────────────

(defn- judged-over
  "The judge stage's ctx over `a-baseline` at seq 1, its judge answering `review` and the
   workstream holding `reviews`, at `tree`. Everything it appends lands in `appended`; what the
   judge was handed in `seen`. The answer names the reviewer it was asked of, as a launched judge's
   does."
  [{:keys [review reviews tree appended seen] :or {tree "tree-a"}} c]
  (with-redefs [record/baseline-review! (fn [opts]
                                          (some-> seen (reset! opts))
                                          (cond-> review
                                            (and (:format review) (not (:judged-by review)))
                                            (assoc :judged-by {:reviewer (or (:reviewer opts) :codex)})))
                record/append! (fn [_ r] (some-> appended (swap! conj r)) nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] (assoc a-baseline :seq 1))
                settled/code-identity (fn [_] tree)
                settled/ledgers (fn [_ _ _] [{:ws-id "ws-1" :reviews (vec reviews)
                                              :baselines [(assoc a-baseline :seq 1)]
                                              :decisions [] :designs [] :retractions []}])]
    (run record/judge-stage c)))

(def ^:private confirming
  {:format :baseline-review :baseline-seq 1 :verdict :sufficient :reason "ok"
   :confirmed ["invoice-resums"] :checked-at {"invoice-resums" ["src/order/invoice.clj:88"]}
   :code-identity "tree-a"})

(deftest a-sufficient-verdict-on-a-first-reading-is-read-again
  ;; A baseline loop ended :sufficient on one clean reading, and the same judge refuted a claim a
  ;; round later on text nobody touched. The first reading is kept and holds nothing; the second
  ;; ends the run.
  (let [appended (atom [])
        seen     (atom nil)
        r1       (judged-over {:review confirming :appended appended} (ctx))
        reading  (first @appended)]
    (is (= :next-round (:control r1)) "another judgement, with nothing amended")
    (is (nil? (:status r1)))
    (is (= ["invoice-resums"] (:read-once reading)) "the ledger says which subjects were read once")
    (is (not (ledger-report/review-holds? reading))
        "and no reader takes the baseline as verified on it")
    (let [r2 (judged-over {:review confirming :appended appended :seen seen
                               :reviews [(assoc reading :seq 2)]}
                              (ctx :carry (:carry r1)))]
      (is (not (contains? (:settled @seen) "invoice-resums"))
          "the subject read once is put to the next judge again, not skipped")
      (is (= :claude (:reviewer @seen))
          "by the other judge: one judge confirming twice is that judge's sample taken twice")
      (is (= :sufficient (:status r2)) "the second consecutive clean reading ends the run")
      (is (nil? (:read-once (last @appended)))))))

(deftest every-round-is-read-by-the-judge-that-did-not-answer-the-last
  ;; Watched: a baseline run judged by codex in rounds 1-4 and by claude only in a fifth, quiet
  ;; round, which overturned ten of codex's confirmations at the cap — its amendment never read.
  (let [appended (atom [])
        seen     (atom nil)
        refuting (assoc confirming :verdict :falsified :reason "two summing paths"
                        :findings [a-finding])
        config   {:cwd "/w" :run-id "r1" :reviewer :codex}
        r1       (judged-over {:review refuting :appended appended :seen seen} (ctx :config config))
        _        (is (= :codex (:reviewer @seen)) "the run's own reviewer reads first")
        r2       (judged-over {:review confirming :appended appended :seen seen
                               :reviews [(assoc (first @appended) :seq 2)]}
                              (ctx :config config :iter 2 :carry (:carry r1)))]
    (is (nil? (get-in r1 [:history 0 :quiet])) "round 1 was no quiet round")
    (is (= :claude (:reviewer @seen))
        "a round after one that found something is the other judge's too, or its confirmations pair with nothing")
    (is (= [{:id "invoice-resums" :seq 2 :ws-id "ws-1" :run-id "r1"}] (:paired-with (second @appended)))
        "so a confirmation of what the amendment left alone settles in round 2, not at the cap")
    (judged-over {:review refuting :seen seen} (ctx :config config :iter 3 :carry (:carry r2)))
    (is (= :codex (:reviewer @seen)) "and the judges keep alternating")))

(deftest a-subject-whose-confirmation-was-refuted-is-read-next-by-its-refuter
  ;; Watched: claude refuted, in every round it read, text codex had confirmed; alternation gave each
  ;; amendment's first reading to codex, and the run ended at the cap on one of them.
  (let [appended (atom [])
        seen     (atom nil)
        once     (assoc confirming :seq 2 :run-id "r0" :judged-by {:reviewer :codex})
        refuting (assoc confirming :verdict :falsified :reason "two summing paths" :confirmed []
                        :findings [(assoc a-finding :claim-id "invoice-resums")])
        config   {:cwd "/w" :run-id "r1" :reviewer :claude}
        r1       (judged-over {:review refuting :reviews [once] :appended appended}
                              (ctx :config config))
        _        (is (= ["invoice-resums"] (map :id (:contradicts-read-once (first @appended)))))
        r2       (judged-over {:review refuting :seen seen} (ctx :config config :iter 2 :carry (:carry r1)))]
    (is (= :claude (:reviewer @seen)) "the refuter reads the amended subject, not the judge it refuted")
    (judged-over {:review confirming :seen seen} (ctx :config config :iter 3 :carry (:carry r2)))
    (is (= :claude (:reviewer @seen)) "and goes on reading it while it still finds against it")
    (let [r3 (judged-over {:review confirming} (ctx :config config :iter 3 :carry (:carry r2)))]
      (is (nil? (get-in r3 [:carry :refuted-by])) "until it finds nothing against it")
      (judged-over {:review confirming :seen seen} (ctx :config config :iter 4 :carry (:carry r3)))
      (is (= :codex (:reviewer @seen)) "when the other judge reads it again, the reading that pairs"))))

(deftest a-stand-in-answer-hands-the-next-round-to-the-reviewer-it-stood-in-for
  ;; Pairing counts who was asked (`settled/independent?`), so the stand-in's claude reading pairs
  ;; with a codex one — asking claude next would read it with the same judge twice.
  (let [seen     (atom nil)
        stood-in (assoc confirming :verdict :falsified :reason "two summing paths"
                        :findings [a-finding]
                        :judged-by {:reviewer :claude :instead-of :codex :because "usage limit"})
        r1       (judged-over {:review stood-in} (ctx))]
    (judged-over {:review confirming :seen seen} (ctx :iter 2 :carry (:carry r1)))
    (is (= :codex (:reviewer @seen))
        "the reading after a stand-in's is asked of the reviewer it stood in for, the one it pairs with")))

(deftest a-tree-with-no-identity-pairs-its-readings-within-the-run
  ;; Nothing banks on the ledger without an identity, so a rule paired only there would read such a
  ;; record for ever.
  (let [review (dissoc confirming :code-identity)
        r1     (judged-over {:review review :tree nil} (ctx))]
    (is (= :next-round (:control r1)))
    (is (= :sufficient (:status (judged-over {:review review :tree nil} (ctx :carry (:carry r1))))))))

(deftest a-sufficient-verdict-on-a-baseline-this-run-amended-is-read-again
  ;; An amendment that moved no subject leaves every one settled, so the judge after it confirms
  ;; nothing and would end the run on one reading of a record no judge had read before.
  (let [appended (atom [])
        quiet    (dissoc confirming :confirmed :checked-at)
        amended  [{:iter 1 :amended? true}]
        r1       (judged-over {:review quiet :appended appended} (ctx :iter 2 :history amended))]
    (is (= :next-round (:control r1)) "another judgement, with nothing amended")
    (is (true? (:amendment-read-once (first @appended))))
    (is (not (ledger-report/review-holds? (first @appended)))
        "and no reader takes the baseline as verified on it")
    (is (= :sufficient (:status (judged-over {:review quiet :appended appended}
                                             (ctx :iter 3 :history amended :carry (:carry r1)))))
        "the second reading of the amendment ends the run")
    (testing "a run that amended nothing ends on the reading"
      (is (= :sufficient (:status (judged-over {:review quiet} (ctx))))))))

(deftest an-earlier-runs-refutation-is-put-to-the-judge-and-its-reversal-recorded
  ;; A falsified->sufficient flip on an unchanged record rested on one uninformed reading, and was
  ;; recorded with no word of what it overturned.
  (let [refuted  {:format :baseline-review :seq 2 :baseline-seq 1 :verdict :falsified :reason "no"
                  :run-id "r0" :code-identity "tree-a"
                  :findings [{:claim-id "invoice-resums" :cites ["two summing paths"]
                              :claim "the invoice no longer sums on its own"}]}
        appended (atom [])
        seen     (atom nil)]
    (judged-over {:review confirming :reviews [refuted] :appended appended :seen seen} (ctx))
    (is (= 2 (get-in @seen [:prior "invoice-resums" :seq])) "the judge is handed the finding")
    (is (= [{:id "invoice-resums" :seq 2 :ws-id "ws-1" :restated? false}] (:overturns (first @appended)))
        "and the confirmation says what it overturns")
    (let [p (record/baseline-prompt {:baseline a-baseline :prior (:prior @seen)})]
      (is (str/includes? p "FOUND AGAINST BEFORE"))
      (is (str/includes? p "the invoice no longer sums on its own"))
      (is (str/includes? p "the record reads the same now") "an unchanged record makes a confirmation a pure reversal"))))

;; ── Known staleness: a route out of settlement ──────────────────────────────

(deftest a-finding-against-a-settled-id-is-recorded-as-overriding-the-settlement
  ;; A false confirmation stayed settled for eight rounds and, when a judge finally found against it,
  ;; the figures read it as an ordinary refutation — so how often settlement shields a false claim
  ;; could not be counted.
  (let [appended (atom [])
        refuting {:format :baseline-review :verdict :falsified :reason "no"
                  :findings [{:claim-id "c1" :cites ["[c1] only the aggregate sums"] :claim "a second path"}]}]
    (with-redefs [record/baseline-review! (fn [_] refuting)
                  record/append! (fn [_ r] (swap! appended conj r) nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  settled/code-identity (fn [_] "tree-a")
                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
      (run record/judge-stage (ctx)))
    (is (= [{:id "c1" :seq 2 :ws-id "ws-1"}] (:overrides-settled (first @appended)))
        "the finding names the confirmation it overrides, where it was made")
    (is (= {"c1" 1} (:settled-then-found (record/run-figures [(first @appended)])))
        "and the figures tally it apart from an ordinary refutation")))

(deftest an-amender-can-name-a-sibling-it-believes-stale
  (is (= #{"c1"} (:stale (record/parse-amend-answer {:record a-baseline :stale ["c1" " "]}
                                                    [a-finding] record/baseline-finding-base-key)))
      "a blank id names nothing")
  (is (= #{} (:stale (record/parse-amend-answer a-baseline [a-finding] record/baseline-finding-base-key)))
      "a bare record says nothing is stale")
  (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record a-baseline :stale ["c1"]})))}
                            (ctx :findings [a-finding]))]
    (is (= #{"c1"} (get-in out [:carry :stale])) "carried to the next round's judge")
    (is (= ["c1"] (:stale (persisted-phase :amend out))) "and the report says it was named")))

(deftest a-subject-named-stale-is-put-to-the-next-judge-once
  ;; The amender that saw a confirmed sibling become false was forbidden to touch it, and unchanged
  ;; it stayed settled on a confirmation older than the finding that contradicted it.
  (let [seen (atom nil)]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                            {:format :baseline-review :verdict :sufficient :reason "ok"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  settled/code-identity (fn [_] "tree-a")
                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
      (let [out (run record/judge-stage (ctx :carry {:stale #{"c1"}}))]
        (is (not (contains? (:settled @seen) "c1")) "the judge is asked to check it")
        (is (nil? (get-in out [:carry :stale]))
            "and only once: the round after reads the ledger's settlement as it then stands")))))

(deftest a-claim-a-re-survey-was-ordered-over-is-put-to-a-judge
  ;; Three design runs on one workstream refuted c1-shaped baseline claims and ordered a re-survey,
  ;; and each nested loop found every subject settled, carried an earlier review with no judge, and
  ;; came back :sufficient — so the refutation that ordered it was never read by anyone.
  (let [refuted {"c1" {:ws-id "ws-1" :seq 9 :restated? false
                       :finding {:claim-id "c1" :claim "a second summing path exists"}}}
        judge   (fn [c]
                  (let [seen (atom nil)]
                    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                                            {:format :baseline-review :verdict :sufficient :reason "ok"})
                                  record/append! (fn [_ _] nil)
                                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                                  ws/latest-entry (fn [_ _ _] a-baseline)
                                  settled/code-identity (fn [_] "tree-a")
                                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
                      (run record/judge-stage c)
                      @seen)))
        seen    (judge (ctx :config {:cwd "/w" :run-id "r1-resurvey-1" :refuted refuted}))]
    (is (not (contains? (:settled seen) "c1"))
        "a settled confirmation cannot answer the refutation the re-survey exists to read")
    (is (= "a second summing path exists" (get-in seen [:prior "c1" :finding :claim]))
        "and the judge is shown what was found, so a confirmation is one that answers it")
    (testing "once the run has amended the record, the refutation was about another record"
      (let [seen (judge (ctx :config {:cwd "/w" :run-id "r1-resurvey-1" :refuted refuted}
                             :carry {:under-repair (assoc a-baseline :seq 12)}))]
        (is (not= "a second summing path exists" (get-in seen [:prior "c1" :finding :claim])))))))

(deftest the-amenders-are-told-how-to-name-a-stale-sibling
  (is (str/includes? (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})
                     ":stale"))
  (is (str/includes? (record/design-amend-prompt {:design {:format :design} :raised [] :findings []
                                                  :out-path "/x"})
                     ":stale")))

;; ── A sweep of the class, and the question it leaves the next judge ───────

(deftest a-stale-sibling-carries-its-reason-and-the-sweep-is-recorded
  ;; A bare :stale id only unsettled the subject; the next judge re-read it cold and confirmed what
  ;; the amender had said, with a reason, was false.
  (let [answer {:record a-baseline
                :stale [{:id "c1" :because "finding 1 shows the merge writes the log too"} "c2" {:id " "}]
                :swept [{:finding 1 :amended ["c1"] :unaffected ["c3"]} {:finding 9 :amended ["x"]}]}
        parsed (record/parse-amend-answer answer [a-finding] record/baseline-finding-base-key)]
    (is (= #{"c1" "c2"} (:stale parsed)) "a bare id still names a subject, as answers did before reasons")
    (is (= {"c1" "finding 1 shows the merge writes the log too"} (:stale-because parsed)))
    (is (= [{:finding 1 :amended ["c1"] :unaffected ["c3"]}] (:swept parsed))
        "a sweep of a finding the amender was never shown names nothing")
    (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str answer)))} (ctx :findings [a-finding]))
          phase   (persisted-phase :amend out)]
      (is (= "finding 1 shows the merge writes the log too" (get-in out [:carry :stale-because "c1"]))
          "carried to the next round's judge")
      (is (= [{:finding 1 :amended ["c1"] :unaffected ["c3"]}] (:swept phase))
          "and the report keeps what the sweep found, which is recorded nowhere else"))))

(deftest the-next-judge-is-asked-the-stale-question
  (let [seen (atom nil)]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen opts)
                                            {:format :baseline-review :verdict :sufficient :reason "ok"})
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] a-baseline)
                  settled/code-identity (fn [_] "tree-a")
                  settled/ledgers (fn [_ _ _] [(assoc settling-ledger :ws-id "ws-1")])]
      (run record/judge-stage (ctx :carry {:stale #{"c1" "c2"} :stale-because {"c1" "the merge writes it"}}))
      (is (= {"c1" "the merge writes it" "c2" nil} (:stale @seen)))))
  (let [p (record/baseline-prompt {:baseline a-baseline :stale {"c1" "the merge writes it"}})]
    (is (str/includes? p "QUESTIONED BY THE LAST AMENDMENT"))
    (is (str/includes? p "- [c1] the merge writes it")
        "the judge rules on the amender's reason, not on a cold re-read")))

(deftest refutations-gather-every-counterexample-a-lineage-found
  (let [refutations #'record/refutations]
    (is (= {"c1" [{:seq 3 :claim "the merge writes it" :cites ["a"]}
                  {:seq 5 :claim "the sweep writes it" :cites ["b"]}]}
           (refutations [{:seq 3 :findings [{:claim-id "c1" :claim "the merge writes it" :cites ["a"]}
                                            {:claim-id "c2" :claim "gap" :blocks :goal-served :cites ["x"]}]}
                         {:seq 5 :findings [{:claim-id "c1" :claim "the merge writes it" :cites ["a"]}
                                            {:claim-id "c1" :claim "the sweep writes it" :cites ["b"]}]}]))
        "distinct by what was found, oldest first, and a gap refutes nothing")))

(deftest the-baseline-amender-is-shown-earlier-refutations-and-held-to-them
  ;; A rewrite answering round five brought back the clause round one refuted, and round seven
  ;; refuted it again with round one's counterexample: the amender saw only this round's findings.
  (let [f (assoc a-finding :claim-id "c1")
        p (record/amend-prompt {:baseline a-baseline :findings [f] :out-path "/x"
                                :refuted-with {"c1" [{:seq 2 :claim "release happens before the write"
                                                      :cites ["src/order/aggregate.clj:30"]}]}})]
    (is (str/includes? p "WHAT THESE SUBJECTS HAVE BEEN REFUTED WITH BEFORE"))
    (is (str/includes? p "entry 2: release happens before the write"))
    (is (str/includes? p "A rewrite must not bring one back"))))

(deftest the-baseline-amender-sweeps-the-class-and-narrows-to-the-finding
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "SWEEP THE RECORD FOR EVERY FINDING YOU ACCEPT"))
    (is (str/includes? p "repair it in this amendment")
        "a sibling it names stale is repaired, not left for the next round to re-find")
    (is (str/includes? p "NARROW TO THE FINDING, NOT PAST IT"))
    (is (str/includes? p "a judge's counterexample is one reading of one site")
        "wording taken from a finding is held to the universal check like the amender's own")
    (is (str/includes? p "or on\nthe element whose :interface or :hides it establishes")
        "an element's :interface has somewhere to name its search")
    (is (str/includes? p "money amounts on an order") "the :bounded-by it may not extend past")
    (is (str/includes? p "or by widening :bounded-by and reading"))
    (is (str/includes? p "or name it under :unknowns"))))

(deftest the-loop-writes-why-an-amendment-superseded-from-what-it-answered
  (let [other (assoc a-finding :claim "the export re-sums" :cites ["the export"] :evidence ["src/x.clj:3"])
        [_ appended] (with-amend {:prev (assoc a-baseline :seq 7 :at "t")
                                  :writes (fn [p] (spit p (pr-str {:record (assoc a-baseline :area "corrected"
                                                                                  :supersedes {:why "as the person asked"})
                                                                   :disputes [{:finding 2 :because "no it does not"}]})))}
                                 (ctx :findings [a-finding other]))
        why (get-in (read-string appended) [:supersedes :why])]
    (is (str/includes? why "answering the invoice renderer sums independently"))
    (is (not (str/includes? why "the export re-sums")) "a finding the amender disputed was not answered")
    (is (not (str/includes? why "as the person asked")) "and the amender's own account is not kept"))
  (is (= "[c1] x" (#'record/answered-line {:claim-id "c1" :claim "x"}))))

(deftest an-element-may-name-where-its-interface-was-read
  (is (m/validate ledger-report/Element {:id "m" :sort :module :interface "only f"
                                         :read-at ["rg -n 'm/f' src"]})))

;; ── What an amendment has to stay true beside ───────────────────────────────

(def ^:private an-audit-baseline
  {:format :baseline :strata [] :area "adoption" :bounded-by "the audit table"
   :model {:elements [{:id "adoption-audit-persistence" :sort :module
                       :hides "the org_adoption_audit table"
                       :interface "record-adoption!"}
                      {:id "org-model" :sort :module :hides "organization rows"}
                      {:id "billing" :sort :module :hides "invoices"}]
           :claims   [{:id "composition"
                       :about ["adoption-audit-persistence" "org-model"]
                       :statement "the adoption audit is stored by adoption-audit-persistence alone"
                       :falsified-by "a write to org_adoption_audit outside it"
                       :evidence {:by :round}
                       :read-at ["src/org/adopt.clj:175"]}
                      {:id "audit-append-only" :about ["adoption-audit-persistence"]
                       :statement "an audit row is never updated"
                       :falsified-by "an UPDATE on org_adoption_audit"
                       :evidence {:by :round}}
                      {:id "user-writes" :about ["billing"]
                       :statement "user.clj writes no organization row"
                       :falsified-by "an insert from user.clj"
                       :evidence {:by :round}
                       :read-at ["src/model/user.clj:775"]}
                      {:id "invoices-numbered" :about ["billing"]
                       :statement "every invoice has a number"
                       :falsified-by "an invoice with no number"
                       :evidence {:by :round}}]}})

(def ^:private an-audit-finding
  {:claim-id "composition"
   :cites ["[composition] stored by adoption-audit-persistence alone"]
   :claim "model/user.clj also writes the table"
   :evidence ["src/model/user.clj:775"]})

(deftest an-amender-is-shown-what-the-claim-it-rewrites-must-agree-with
  ;; An amender wrote a composition sentence contradicting a module claim settled in the same
  ;; record, and the only check it had was its memory of a long record. The listing is the set
  ;; it checks against: the modules the claim is about, the claims about them, and the claims read
  ;; at the code the finding cites.
  (let [rows (#'record/bearing-subjects {:record an-audit-baseline :findings [an-audit-finding]
                                       :settled {"audit-append-only" {:ws-id "ws-1" :seq 3}}})
        ids  (set (map :id rows))]
    (is (contains? ids "adoption-audit-persistence")
        "the module the refuted claim is about states what it hides — the thing a rewrite contradicts")
    (is (contains? ids "audit-append-only") "a claim about the same module bears on the rewrite")
    (is (contains? ids "user-writes")
        "a claim read at the very line the counterexample cites bears on it, whatever it is about")
    (is (not (contains? ids "composition")) "the claim being rewritten is not its own constraint")
    (is (not (contains? ids "invoices-numbered"))
        "a claim sharing nothing with the finding is noise that buries the ones that matter")
    (is (not (contains? ids "billing")) "a module the claim is not about is not listed")
    (is (= {:ws-id "ws-1" :seq 3} (:settled (first (filter #(= "audit-append-only" (:id %)) rows))))
        "a settled claim says so, because the amender may not move it and must fit beside it")))

(deftest the-baseline-amend-prompt-lists-what-a-rewrite-must-agree-with
  (let [p (record/amend-prompt {:baseline an-audit-baseline :findings [an-audit-finding]
                                :out-path "/x" :settled {"audit-append-only" {:seq 3}}})]
    (is (str/includes? p "WHAT YOUR REWRITE MUST STAY TRUE BESIDE"))
    (is (str/includes? p "- [audit-append-only] (settled by entry 3) an audit row is never updated")
        "a settled claim is named with the entry that settled it")
    (is (str/includes? p "hides:      the org_adoption_audit table")
        "a module is listed by what it hides, which is what a responsibility sentence can contradict")
    (is (not (str/includes? p "[invoices-numbered] every")))))

(deftest a-round-with-nothing-bearing-lists-nothing
  ;; A heading over an empty list reads as a record with nothing to agree with.
  (is (not (str/includes? (record/amend-prompt {:baseline a-baseline :findings [a-finding]
                                                :out-path "/x"})
                          "WHAT YOUR REWRITE MUST STAY TRUE BESIDE."))))

(deftest the-baseline-amender-holds-what-it-writes-beside-a-repair-to-the-code
  ;; A rewritten module interface left a sibling claim :about that module stating the old one word
  ;; for word; the bearing list printed it under "they stand as written", and the next round
  ;; refuted it.
  (let [p (record/amend-prompt {:baseline an-audit-baseline :findings [an-audit-finding] :out-path "/x"})]
    (is (str/includes? p "HOLD EVERY CLAUSE YOU WRITE TO THE CODE, NOT ONLY THE REPAIR"))
    (is (str/includes? p "\"unverified: <the clause>\""))
    (is (str/includes? p "is removed in the same amendment"))
    (is (str/includes? p "WHAT YOUR REWRITE MUST STAY TRUE BESIDE"))
    (is (str/includes? p "The exception is a claim :about an element whose :hides or\n:interface you change")
        "a listed sibling the amendment makes false is restated, not held to its old words")
    (is (str/includes? p ":amended if restated, :unaffected if affirmed")
        "each sibling of a changed element is reported, so one passed over is visible")))

(deftest the-baseline-amender-keeps-live-state-out-of-checkable-clauses
  ;; A clause only host state can show — a ledger census, a file under ~/.nido — read unchecked
  ;; round after round, and the two judges split on it.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "WRITE AS A CHECKABLE CLAUSE ONLY WHAT THE TREE SHOWS"))
    (is (str/includes? p "under :unknowns, or as context in :area or :bounded-by"))))

(deftest the-next-judge-reads-an-unverified-clause-first
  (let [p (record/baseline-prompt {:baseline a-baseline
                                   :stale {"c1" "unverified: the poller stays on its own thread"}})]
    (is (str/includes? p "could not verify against the\ncode, quoted after `unverified:`")
        "the judge is told why the subject is in question, so it checks the added clause and not only the old ones")
    (is (str/includes? p "- [c1] unverified: the poller stays on its own thread"))))

(deftest the-baseline-amender-is-told-how-a-rewrite-stays-true
  ;; Each rule answers a rewrite that was the next round's finding: a cited site repaired while
  ;; its siblings stayed false, an `alone` nobody searched for, a new closed list false over code
  ;; just read, a :falsified-by narrower than its statement or satisfied by the record itself.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "REPAIR THE CLASS, NOT THE INSTANCE"))
    (is (str/includes? p "NO UNIVERSAL YOU HAVE NOT CHECKED"))
    (is (str/includes? p "name that search in :read-at")
        "an exclusivity is only as good as the search behind it, and the next reader must re-run it")
    (is (str/includes? p "do not write a new list"))
    (is (str/includes? p ":falsified-by COVERS EVERY UNIVERSAL THE STATEMENT MAKES"))
    (is (str/includes? p "a counterexample the record itself states is a contradiction"))
    (is (not (str/includes? p "a quantifier you widen must not"))
        "a baseline amender has no baseline beneath it to cross")))

(deftest an-amender-holds-a-summary-to-naming-the-claims-it-summarises
  ;; Seen live: [shape] restated clauses of load-bearing claims, so each refutation of such a claim
  ;; was found again on [shape] in the same round on the same counterexample. Shape is never offered
  ;; withdrawal, so its count climbed across runs with only the cap acting on it; an amender told it
  ;; MAY cite by id still copied a finding's detail into the shape.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "A SUMMARY NAMES WHAT IT SUMMARISES; IT NEVER RESTATES IT")
        "a summary citing a claim by id is refuted once, on the claim, instead of twice")
    (is (str/includes? p "replace the restatement with the id in this same amendment, whether\nor not the summary was refuted")
        "a restatement left standing when its owning claim is amended is next round's duplicate finding")
    (is (str/includes? p "Never copy a\nfinding's detail into the summary")
        "a finding's detail copied into the summary is how the duplicate was made")
    (is (not (str/includes? p "and may\ncite them by id"))
        "a permissive rule is what the run it was written for ignored")))

;; ── A claim no rewording settles ────────────────────────────────────────────

(defn- review [& {:keys [confirmed refuted gaps]}]
  {:format :baseline-review :verdict :falsified
   :confirmed (vec confirmed)
   :findings (into (mapv #(hash-map :claim-id % :cites ["x"] :claim "y") refuted)
                   (map #(hash-map :claim-id % :blocks :goal-served :cites ["x"] :claim "y" :needs "z") gaps))})

(deftest refutations-are-counted-per-claim-across-the-readings-that-ruled-on-it
  (is (= {"c1" 2} (record/refuted-running nil [(review :refuted ["c1"]) (review :refuted ["c1"])])))
  (is (= {"c1" 1} (record/refuted-running nil [(review :refuted ["c1"]) (review :confirmed ["c1"])
                                               (review :refuted ["c1"])]))
      "a confirmation ends a run: the claim was true at some rewording")
  (is (= {"c1" 2} (record/refuted-running nil [(review :refuted ["c1"]) (review :confirmed ["c2"])
                                               (review :refuted ["c1"])]))
      "a review that did not rule on the claim is no reading of it, and neither breaks nor extends")
  (is (= {} (record/refuted-running nil [(review :refuted ["c1"]) (review :confirmed ["c1"])]))
      "a claim whose newest reading held has no run at all")
  (is (= {"c1" 1} (record/refuted-running nil [(review :gaps ["c1"]) (review :refuted ["c1"])]))
      "a gap refutes nothing"))

(deftest a-refutation-of-the-text-the-last-one-read-does-not-extend-the-run
  ;; design-loop-8c788e50 and -bf1b7630: claims the grant guard put back verbatim, and a paired
  ;; second reading of one entry, read "refuted 2 readings running — not reword again" though no
  ;; rewording was ever refuted.
  (let [at     (fn [n] (assoc (review :refuted ["c1"]) :design-seq n))
        texts  (fn [words] (fn [r] {"c1" [{:id "c1" :statement (get words (:design-seq r))}]}))
        same   (texts {1 "a" 2 "a" 3 "a"})
        moved  (texts {1 "a" 2 "b" 3 "a"})]
    (is (= {"c1" 1} (record/refuted-running nil [(at 1) (at 1)] same))
        "a paired second reading of one entry")
    (is (= {"c1" 1} (record/refuted-running nil [(at 1) (at 2) (at 3)] same))
        "a claim put back to the text its last refutation read")
    (is (= {"c1" 3} (record/refuted-running nil [(at 1) (at 2) (at 3)] moved))
        "each reading of a new wording refuted extends it")
    (is (= {"c1" 2} (record/refuted-running nil [(at 1) (at 2) (at 2)] moved))
        "a held reading neither extends the run nor resets it")
    (is (= {"c1" 2} (record/refuted-running nil [(at 1) (at 1)] (constantly nil)))
        "a text no ledger gives counts as reworded")))

(deftest a-finding-naming-several-claims-counts-against-none-of-them
  ;; design-loop-fdb891b0: a contradiction charged to both halves read use-case-start-shape spent
  ;; at 3 while every judge said to keep it.
  (let [pair {:format :design-decision :findings [{:claim-ids ["keep" "fix"] :claim "they contradict"}]}]
    (is (= {} (record/refuted-running nil [pair pair pair])))
    (is (= {"fix" 2} (record/refuted-running nil [pair (review :refuted ["fix"]) (review :refuted ["fix"])])))))

(deftest a-claim-held-for-a-person-awaits-them-rather-than-a-rewording
  (testing "an :ask on the ledger holding the claim, as a guard's put-back writes one"
    (is (= ["c1"] (#'record/awaiting-person {"c1" 2 "c2" 2} {} [{:claim-id "c1" :claim "y"}] ["c1"]))))
  (testing "a claim the run's own amend stage held"
    (is (= ["c2" "c1"] (record/awaiting-at-end {:spent {"c1" 2 "c2" 3} :spent-awaiting ["c2"]
                                                :held-for-person [{:id "c1" :held :granted}]})))
    (is (nil? (record/awaiting-at-end {:spent {"c1" 2} :held-for-person [{:id "c3" :held :granted}]}))
        "a held claim that is not spent is not named spent")))

(deftest a-run-counts-only-subjects-the-judged-record-carries
  (is (= {"c1" 2} (record/refuted-running a-baseline [(review :refuted ["c1" "gone"])
                                                      (review :refuted ["c1" "gone"])]))
      "a claim the record no longer makes is never confirmed again, so its count would read as an
       open refutation of the record forever"))

(deftest an-owed-ruling-ends-a-run-unless-the-design-breaks-it
  (let [design {:model {:claims [{:id "kept"} {:id "broken"}]} :baseline {:breaks ["[broken]"]}}
        owed   {:format :design-decision :owed ["kept" "broken"]}]
    (is (= {"broken" 1}
           (record/refuted-running design [(review :refuted ["kept" "broken"]) owed]))
        "a design claim is held :owed before its code exists, so a judge that held it has read it;
         a held id the design breaks was read at the tree the design says stops being true")))

(deftest a-relation-ruling-on-an-id-ends-its-run
  (is (= {} (record/refuted-running nil [(review :refuted ["line"])
                                         {:format :design-decision
                                          :relation-rulings [{:id "line" :ruling :breaks}]}]))
      "a baseline line the design now declares it breaks has been ruled on, honestly"))

(deftest a-question-for-a-person-refutes-nothing
  (is (= {} (record/refuted-running nil [{:confirmed ["c1"]
                                          :findings [{:claim-id "c1" :for-person true
                                                      :cites ["x"] :claim "is this what they want?"}]}]))
      "a goal question confirmed in the same judgement would otherwise license withdrawing a claim
       that was never reworded"))

(deftest a-broken-check-counts-against-the-check-not-the-claim-it-was-anchored-to
  (let [decision (fn [id] {:format :design-decision
                           :checks [{:check :goal-served :status :broken :note "n"}]
                           :findings [{:claim-id id :check :goal-served :cites ["x"] :claim "q"}]})]
    (is (= {":goal-served" 2} (record/refuted-running nil [(decision "c1") (decision "c1")]))
        "distinct scope questions anchored to one claim are not that claim refuted twice")
    (is (= {} (record/refuted-running nil [(decision "c1")
                                           {:format :design-decision
                                            :checks [{:check :goal-served :status :held :note "n"}]}]))
        "the check ruled held ends its run")
    (is (= {"c1" 1} (record/refuted-running nil [(assoc (decision "c1") :checks
                                                        [{:check :goal-served :status :held :note "n"}])]))
        "a finding filed under a check the judgement held broke no check, and is the claim's")))

(deftest a-first-reading-confirmation-ends-a-run-only-when-the-second-agrees
  (let [once (assoc (review :confirmed ["c1"]) :read-once ["c1"])]
    (is (= {"c1" 2} (record/refuted-running nil [(review :refuted ["c1"]) once (review :refuted ["c1"])]))
        "a claim refuted on every second reading would otherwise never accrue a run")
    (is (= {} (record/refuted-running nil [(review :refuted ["c1"]) once (review :confirmed ["c1"])]))
        "the paired confirmation is the one that ends it")))

(deftest a-broken-check-never-yields-the-stall-veto
  ;; Watched: a check broken by two different, each-repaired claim refutations and then held open by
  ;; a person's question ended a run :unfixable — the right end was :asked. A check is never spent
  ;; (`spent`), so what bounds one is `unfixable` on the defect, not the yield.
  (let [broken  (fn [ev] {:check :goal-served :status :broken :note "n" :claim-ids ["c1"]
                          :cites ["x"] :claim "q" :evidence ev})
        changed (fn [spent]
                  (record/design-round-changed?
                   {:iter 2 :findings [(broken ["src/a.clj:2"])] :spent spent}
                   [{:iter 1 :amended? true :findings [(broken ["src/a.clj:1"])]}]))]
    (is (true? (changed {"c1" 3}))
        "the claim the check was anchored to was not what kept breaking")))

(deftest a-lineage-is-the-supersedes-chain-and-the-same-intent
  (let [entries {:baseline        [{:seq 3 :intent {:seq 2}} {:seq 5 :intent {:seq 2} :supersedes {:seq 3}}
                                   {:seq 9 :intent {:seq 8}} {:seq 11 :supersedes {:seq 5}}]
                 :baseline-review [{:seq 4 :baseline-seq 3} {:seq 6 :baseline-seq 5}
                                   {:seq 10 :baseline-seq 9} {:seq 12 :baseline-seq 11}]}]
    (with-redefs [ws/entries-of  (fn [_ _ kind] (get entries kind))
                  ws/entry-at-seq (fn [_ _ n] (some #(when (= n (:seq %)) %) (:baseline entries)))]
      (is (= [4 6 12] (map :seq (#'record/lineage-of :nido "ws" :baseline-review :baseline-seq
                                                     {:seq 11 :supersedes {:seq 5}}))))
      (is (= [4 6] (map :seq (#'record/lineage-of :nido "ws" :baseline-review :baseline-seq
                                                  {:seq 13 :intent {:seq 2}})))
          "another goal's reviews are another area, whatever ids it shares"))))

(def ^:private a-claim-finding (assoc a-finding :claim-id "c1"))

(deftest a-claim-refuted-two-readings-running-is-offered-removal-with-a-reason
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-claim-finding] :out-path "/x"
                                :refuted-running {"c1" 2}})]
    (is (str/includes? p "A CLAIM NO REWORDING HAS SETTLED. [c1] has been refuted 2 readings running"))
    (is (str/includes? p "Restating it at the same strength is off the\ntable")
        "a third rewording at the same strength is what the claim's history says will fail")
    (is (str/includes? p "WEAKEN it to what the cited code guarantees, including on its failure path"))
    (is (str/includes? p "give the reason under :withdrawn"))
    (is (str/includes? p ":withdrawn [{:id \"c1\" :because \"...\"}]")
        "the answer shape names the field the removal's reason travels in")
    (is (str/includes? p "running: refuted 2 readings in a row")
        "the finding itself says it is one of them"))
  (testing "one refutation is an ordinary round: the amender is not invited to give up on a claim"
    (let [p (record/amend-prompt {:baseline a-baseline :findings [a-claim-finding] :out-path "/x"
                                  :refuted-running {"c1" 1}})]
      (is (not (str/includes? p "A CLAIM NO REWORDING HAS SETTLED")))
      (is (not (str/includes? p ":withdrawn")))))
  (testing "a refuted health observation is not a claim, and no withdrawal of it would be reported"
    (let [p (record/amend-prompt {:baseline a-baseline
                                  :findings [(assoc a-finding :claim-id "invoice-resums")]
                                  :out-path "/x" :refuted-running {"invoice-resums" 3}})]
      (is (not (str/includes? p "A CLAIM NO REWORDING HAS SETTLED"))))))

(deftest a-spent-claim-is-offered-a-split-at-the-granularity-the-code-supports
  ;; Watched: a claim that gained one conditional per counterexample across four refutations, and
  ;; a universal over readers refuted by a new reader each round while its core never was.
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-claim-finding] :out-path "/x"
                                :refuted-running {"c1" 2}})]
    (is (str/includes? p "SPLIT it. Keep under its id the core no reading has refuted")
        "the part every refutation left standing is a claim the code supports; withdrawing it with the rest loses it")
    (is (str/includes? p "listing the paths it covers, each one you\n    read")
        "a remainder restated as another universal is the next reading's finding")
    (is (str/includes? p "adding a\nconditional for this round's counterexample")
        "a conditional per counterexample is a rewording at the same strength")))

(deftest a-refutation-is-repaired-to-what-its-needs-asks-and-no-further
  ;; Watched: :needs asked that the first registered derivative is served; the amender also wrote
  ;; that only the first is kept, and the next reading refuted exactly that clause — counted
  ;; toward spending a claim whose asked-for repair had held.
  (let [p (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                :findings [(assoc a-claim-finding :needs "say the first one is served")]})]
    (is (str/includes? p "   needs:   say the first one is served"))
    (is (str/includes? p "WRITE WHAT IT ASKS FOR AND NOTHING STRONGER")
        "a clause beyond :needs is checked by no reading, and its refutation counts against the claim"))
  (testing "a gap's :needs is an addition the amender is asked to make, not a bound on a repair"
    (let [p (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                  :findings [(assoc a-finding :blocks :stratified :needs "name the strata")]})]
      (is (not (str/includes? p "NOTHING STRONGER"))))))

(deftest a-judge-of-a-spent-claim-is-held-to-narrowing-it
  ;; Watched: on a claim refuted twice running, the judge's :needs prescribed a stronger universal;
  ;; the amender wrote it in and the next reading refuted exactly the added clause.
  (let [seen (atom nil)
        reviews [{:seq 2 :baseline-seq 1 :verdict :falsified :findings [a-claim-finding]}
                 {:seq 4 :baseline-seq 3 :verdict :falsified :findings [a-claim-finding]}]
        subject (assoc a-baseline :seq 3 :supersedes {:seq 1})]
    (with-redefs [record/baseline-review! (fn [opts] (reset! seen (:running opts))
                                            {:outcome :no-record :detail "d"})
                  record/append!          (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry         (fn [_ _ _] subject)
                  ws/entries-of           (fn [_ _ kind] (if (= kind :baseline-review) reviews []))
                  ws/entry-at-seq         (fn [_ _ n] (when (= 1 n) (assoc a-baseline :seq 1)))]
      (run record/judge-stage (ctx))
      (is (= 2 (get @seen "c1"))
          "the judge is handed the refutation run its own ruling extends, read before it rules"))))

(deftest an-interface-refuted-member-by-member-is-offered-a-restatement-by-category
  ;; Watched: a baseline element refuted twice for different missing members, appended to each time;
  ;; the restatement a design amender is offered for exactly this never reached the baseline's.
  (let [f (assoc a-finding :claim-id "mod-the-order-aggregate" :refutes-interface true)
        p (record/amend-prompt {:baseline a-baseline :findings [f] :out-path "/x"
                                :interface-running {"mod-the-order-aggregate" 2}})]
    (is (str/includes? p "AN INTERFACE NO ENUMERATION HAS SETTLED. [mod-the-order-aggregate] has been refuted 2 readings running"))
    (is (str/includes? p "RESTATE it by the WIDEST kind its members share"))
    (is (str/includes? p "running: refuted 2 readings in a row — see AN INTERFACE NO ENUMERATION HAS SETTLED")
        "the finding says which block answers it")
    (is (not (str/includes? p "A CLAIM NO REWORDING HAS SETTLED")))
    (is (not (str/includes? p ":withdrawn"))
        "an element is no claim: its removal would be reported as a retreat, never a withdrawal"))
  (testing "one refutation is an ordinary round"
    (is (not (str/includes? (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                                  :findings [(assoc a-finding :claim-id "mod-the-order-aggregate"
                                                                    :refutes-interface true)]
                                                  :interface-running {"mod-the-order-aggregate" 1}})
                            "NO ENUMERATION HAS SETTLED")))))

;; Watched (212a8c): an element's count of 3 was a level reading, an interface, and a level
;; reading again; the amender was told to cut back an :interface no finding had refuted.
(def ^:private an-interface-finding
  {:claim-id "mod-the-order-aggregate" :cites ["interface: an order's total"]
   :claim "the aggregate also publishes a rounding helper"
   :evidence ["src/order/aggregate.clj:40"]})

(def ^:private a-reading-finding
  {:claim-id "mod-the-order-aggregate" :cites ["read as stratified/level = sound — it is the floor"]
   :claim "the aggregate requires the invoice namespace"
   :evidence ["src/order/aggregate.clj:3"]})

(deftest a-finding-is-an-interface-refutation-only-when-it-quotes-the-interface
  (let [marked (:findings (#'record/interface-marked
                           {:format :baseline-review
                            :findings [an-interface-finding a-reading-finding
                                       (assoc a-reading-finding :cites ["an order's total"])
                                       (assoc a-claim-finding :cites ["an order's total"])]}
                           a-baseline))]
    (is (= [true nil true nil] (mapv :refutes-interface marked))
        "a reading refuted, or a claim citing the same words, is no evidence about the members")))

(deftest an-element-s-interface-run-counts-only-refutations-of-its-interface
  (let [review   (fn [& fs] {:format :baseline-review :verdict :falsified
                             :findings (mapv #(if (= % an-interface-finding)
                                                (assoc % :refutes-interface true) %)
                                             fs)})
        reviews  [(review a-reading-finding) (review an-interface-finding) (review a-reading-finding)]
        id       "mod-the-order-aggregate"]
    (is (= 3 (get (record/refuted-running a-baseline reviews) id))
        "the element itself has been refuted three readings running")
    (is (= 1 (get (#'record/interface-running a-baseline reviews) id))
        "its :interface once: a reading refuted between does not extend the run, nor end it")
    (is (= 2 (get (#'record/interface-running a-baseline (conj reviews (review an-interface-finding))) id))))
  (testing "an element refuted only on its readings is offered nothing for its :interface"
    (let [p (record/amend-prompt {:baseline a-baseline :findings [a-reading-finding] :out-path "/x"
                                  :refuted-running {"mod-the-order-aggregate" 3}
                                  :interface-running {}})]
      (is (not (str/includes? p "NO ENUMERATION HAS SETTLED")))))
  (testing "a reading refuted beside a spent :interface is not pointed at the interface's block"
    (let [p (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                  :findings [(assoc an-interface-finding :refutes-interface true)
                                             a-reading-finding]
                                  :interface-running {"mod-the-order-aggregate" 2}})]
      (is (= 1 (count (re-seq #"see AN INTERFACE NO ENUMERATION HAS SETTLED" p)))))))

(deftest a-restated-interface-takes-the-widest-kind-its-members-share
  ;; Watched (212a8c): chat-lifecycle restated as `the plain helper fns of lifecycle_hooks` was
  ;; refuted by a published map value; `public vars of lifecycle_hooks` held.
  (let [p (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                :findings [(assoc an-interface-finding :refutes-interface true)]
                                :interface-running {"mod-the-order-aggregate" 2}})]
    (is (str/includes? p "`the public vars of ns X\n    that callers in scope use`"))
    (is (str/includes? p "only where a claim of the\n    record rests on that narrower kind"))))

(deftest an-interface-is-judged-and-amended-by-one-rule
  ;; Watched: the judge ruled a category restatement member by member over every requirer, tests'
  ;; private-var access included, while the amender was told to restate by category — a remedy
  ;; the judge refuted, so no wording settled.
  (let [judge (record/baseline-prompt {:baseline a-baseline})
        amend (record/amend-prompt {:baseline a-baseline :out-path "/x"
                                    :findings [(assoc a-finding :claim-id "mod-the-order-aggregate")]})]
    (doseq [[who p] [["judge" judge] ["amender" amend]]]
      (is (str/includes? p "WHAT AN :interface STATES, AND HOW IT IS JUDGED")
          (str "the " who " must hold an :interface to the rule the other side holds it to"))
      (is (str/includes? p "A CATEGORY IS RULED BY ITS CATEGORY")
          (str "a category restatement the " who " does not read as one is refuted member by member"))
      (is (str/includes? p "is test coupling, not a member")
          (str "a test reaching a private var widened the interface for the " who " until a person said otherwise")))
    (is (not (str/includes? judge "every one missing that something outside depends on"))
        "completeness is judged within the record's scope, not over every requirer in the tree"))
  (is (not (str/includes? (record/amend-prompt {:baseline (dissoc a-baseline :modules)
                                                :out-path "/x" :findings [a-finding]})
                          "WHAT AN :interface STATES"))
      "a record stating no :interface has nothing to hold to the rule"))

(deftest a-restated-interface-may-not-claim-past-what-was-read
  ;; Watched: restatements quantified `each with a page range` over members nobody checked, named
  ;; composers no search found, and transcribed a judge's `passes it the row` to every delivery
  ;; path — each the next round's refutation.
  (let [f      (assoc a-finding :claim-id "mod-the-order-aggregate" :refutes-interface true)
        amend  #(record/amend-prompt (merge {:baseline a-baseline :findings [f] :out-path "/x"} %))
        p      (amend {:interface-running {"mod-the-order-aggregate" 2}})]
    (is (str/includes? p "quantifies (`each`, `every`, `all`) only over members you\n    checked"))
    (is (str/includes? p "only when you read\n    every path that produces it")
        "one delivery path read is not every delivery path")
    (is (str/includes? p "Callers are named only from a search you ran and recorded")
        "a caller named from no search is the next finding")
    (is (str/includes? p "A finding's :claim is a refutation, not wording to transcribe"))
    (is (not (str/includes? p "by a member its :interface did not list"))
        "a refutation of a restatement is as often a member mis-stated as one omitted")
    (is (str/includes? p "CUT IT BACK: keep only what a search recorded in :read-at")
        "a second refutation of an enumeration is the cut-or-restate trigger, not a third")
    (is (not (str/includes? p "was written by hand")))
    (is (str/includes? (amend {:interface-running {"mod-the-order-aggregate" 2} :by-hand 25})
                       "The last enumeration was not this loop's: entry 25 was written by hand")
        "a person's scoping is not an enumeration the loop extended")))

(deftest an-omitted-interface-member-is-swept-by-its-namespace
  ;; Watched: lists completed one named member per round, and a sibling element listing the same
  ;; namespace declared unaffected by the finding that showed the omission.
  (let [p (record/amend-prompt {:baseline a-baseline :out-path "/x" :findings [a-finding]})]
    (is (str/includes? p "A FINDING THAT AN :interface OMITS A MEMBER IS ABOUT ITS NAMESPACE"))
    (is (str/includes? p "Never repair it by adding the one member\nthe finding named"))))

(deftest an-interface-count-survives-a-confirmation-a-later-reading-split
  ;; Watched: an inventory read C,C,F,C,F — the round-4 confirmation reset the count, the round-5
  ;; judge refuted it again on another member, and the run never saw the inventory as spent.
  (let [refute  {:findings [{:claim-id "mod-the-order-aggregate"}]}
        confirm {:confirmed ["mod-the-order-aggregate"]}
        split   (assoc refute :splits [{:id "mod-the-order-aggregate" :was :holds}])]
    (is (= {"mod-the-order-aggregate" 2} (record/refuted-running a-baseline [refute confirm split]))
        "a confirmation the next reading split was a sample that missed a member, not a reading that held")
    (is (= {"mod-the-order-aggregate" 2}
           (record/refuted-running a-baseline [refute confirm
                                               (assoc refute :contradicts-read-once
                                                      [{:id "mod-the-order-aggregate" :seq 4 :ws-id "w"}])])))
    (is (= {"mod-the-order-aggregate" 1} (record/refuted-running a-baseline [refute confirm refute]))
        "a refutation that splits nothing starts a new run")
    (is (= {"mod-the-order-aggregate" 1} (record/refuted-running a-baseline [refute confirm confirm split]))
        "two confirmations running did end it")
    (is (= {"c1" 1} (record/refuted-running a-baseline [{:findings [{:claim-id "c1"}]} {:confirmed ["c1"]}
                                                        {:findings [{:claim-id "c1"}]
                                                         :splits [{:id "c1" :was :holds}]}]))
        "a claim is not an enumeration, and its run is ended by a confirmation as before")))

(def ^:private model-a-baseline
  {:format :baseline :seq 5
   :model {:elements [{:id "order.aggregate" :sort :module :hides "summing order"
                       :interface "total, line-sum" :read-at ["src/order/aggregate.clj:1-40"]}
                      {:id "order.invoice" :sort :module :interface "render"}]
           :claims []}})

(deftest a-refuted-interface-is-rewritten-only-on-a-new-search
  ;; Watched: refuted for two missing vars, the amender added exactly those two after one sed of the
  ;; cited ranges; the next run refuted the same list for two more.
  (let [appended (assoc-in model-a-baseline [:model :elements 0 :interface] "total, line-sum, rounding")
        refusal  #(#'record/interface-refusal model-a-baseline % ["order.aggregate"])]
    (is (str/includes? (str (refusal appended)) "[order.aggregate]")
        "a list patched at the members the judge named is refused")
    (is (str/includes? (str (refusal (update-in appended [:model :elements 0 :read-at] conj
                                                "src/order/aggregate.clj:41")))
                       "no new search")
        "a further site read is not a search")
    (is (nil? (refusal (update-in appended [:model :elements 0 :read-at] conj
                                  "rg -n '^\\(defn [^-]' src/order/aggregate.clj; rg -l 'order\\.aggregate' src test")))
        "taken once the element names the search its list was written from")
    (is (nil? (#'record/interface-refusal model-a-baseline appended ["order.invoice"]))
        "an :interface no finding refuted is not this refusal's to judge")
    (is (nil? (refusal (update-in model-a-baseline [:model :elements 0] dissoc :interface)))
        "nor one removed, which is measured as what it is")))

(def ^:private slot-baseline
  {:format :baseline :seq 5
   :model {:elements [{:id "executor" :sort :module :hides "turn slots"}]
           :claims [{:id "slot" :about ["executor"]
                     :statement "Every turn the core starts is counted in an executor slot."
                     :read-at ["rg -n 'launch' src/nido/launcher"]}]}})

(deftest a-refuted-claim-over-calls-is-rewritten-only-on-a-new-search
  ;; Watched: "every turn is counted in an executor slot" was refuted five rounds running, each time
  ;; by a different caller of the launching fn, while the claim's :read-at named only a grep of the
  ;; launcher directory.
  (let [rewrite  #(assoc-in slot-baseline [:model :claims 0 :statement] %)
        appended (rewrite "Every turn the core or the UI starts is counted in an executor slot.")
        refusal  #(#'record/search-refusal slot-baseline % ["slot"])]
    (is (str/includes? (str (refusal appended)) "[slot]")
        "a universal over turns patched at the launch path the judge named is refused")
    (is (str/includes? (str (refusal appended)) "every caller")
        "the refusal names the search the rewrite has to stand on")
    (is (nil? (refusal (update-in appended [:model :claims 0 :read-at] conj
                                  "rg -n 'agent/launch!' src test")))
        "taken once the claim names a search over the callers")
    (is (nil? (refusal (rewrite "The core counts the turns it starts from its tick in an executor slot.")))
        "a statement bounded to one caller quantifies over none")
    (is (nil? (#'record/search-refusal slot-baseline appended ["other"]))
        "a claim no finding refuted is not this refusal's to judge")))

(deftest a-summary-keeps-a-clause-no-claim-it-names-carries
  ;; Watched: a shape clause promising a briefing paragraph was stripped to `[one-launch-baseline]
  ;; states`, and that claim did not carry the paragraph; no claim did, so the commitment was lost.
  (is (str/includes? (record/amend-prompt {:baseline a-baseline :findings [a-claim-finding] :out-path "/x"})
                     "only a clause that claim states")))

(deftest the-amend-check-holds-a-baseline-to-the-same-refusal
  (let [appended (assoc-in model-a-baseline [:model :elements 0 :interface] "total, line-sum, rounding")]
    (with-redefs [ws/latest-entry (fn [_ _ kind]
                                    (case kind
                                      :baseline        model-a-baseline
                                      :baseline-review {:seq 6 :baseline-seq 5
                                                        :findings [{:claim-id "order.aggregate"}]}))
                  ws/check-entry  (fn [& _] nil)]
      (is (str/includes? (str (record/amendment-refusal :nido "ws-1" :baseline appended)) "[order.aggregate]")
          "an amender told `ok` by the check would be refused by the append it was checking for"))
    (with-redefs [ws/latest-entry (fn [_ _ kind]
                                    (case kind
                                      :baseline        model-a-baseline
                                      :baseline-review {:seq 4 :baseline-seq 3
                                                        :findings [{:claim-id "order.aggregate"}]}))
                  ws/check-entry  (fn [& _] nil)]
      (is (nil? (record/amendment-refusal :nido "ws-1" :baseline appended))
          "a review of an older record says nothing about what this amendment answers"))))

(deftest a-rewording-made-by-hand-is-not-charged-to-the-amender
  ;; Watched: the amender was told a claim had been refuted twice "each time after a rewording of
  ;; it", but the last rewording was a person's edit that introduced the contradiction; an amender
  ;; obeying the block would have weakened a claim the code supports.
  (let [offer #(record/amend-prompt {:baseline a-baseline :findings [a-claim-finding] :out-path "/x"
                                     :refuted-running {"c1" 2} :by-hand %})]
    (is (str/includes? (offer 20) "entry 20 was written by\nhand")
        "the amender is told a precise restatement has not been tried by one")
    (is (not (str/includes? (offer nil) "written by\nhand")))))

(deftest the-judge-counts-this-round-once-beside-the-ledgers-readings
  (with-redefs [record/baseline-review! (fn [_] (review :refuted ["c1"]))
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] (assoc a-baseline :seq 3))
                ws/entries-of (fn [_ _ kind] (if (= :baseline-review kind)
                                               [(assoc (review :refuted ["c1"]) :baseline-seq 3)
                                                (assoc (review :refuted ["c1"]) :baseline-seq 1)]
                                               []))]
    (is (= {"c1" 2} (:refuted-running (run record/judge-stage (ctx))))
        "a review of another record on the workstream is no reading of this one")))

(defn- without-c1 [b] (assoc b :load-bearing []))

(deftest a-withdrawal-the-round-offered-is-reported-with-its-reason
  (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record (without-c1 a-baseline)
                                                               :withdrawn [{:id "c1" :because "nothing rests on it"}]})))}
                            (ctx :findings [a-claim-finding] :refuted-running {"c1" 2}))]
    (is (nil? (:status out)) "a withdrawal is a repair; the loop goes on to judge it")
    (is (= [{:what :claim-withdrawn :id "c1" :ordered true :finding ["the invoice renderer sums independently"]
             :detail "claim c1 was removed: nothing rests on it"}]
           (:retreats out))
        "the human reads why the claim went, not three weakenings with no reason")))

(deftest a-reason-for-a-removal-the-round-did-not-offer-is-not-a-withdrawal
  (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record (without-c1 a-baseline)
                                                               :withdrawn [{:id "c1" :because "nothing rests on it"}]})))}
                            (ctx :findings [a-claim-finding] :refuted-running {"c1" 1}))]
    (is (contains? (set (map :what (:retreats out))) :claim-dropped)
        "a claim refuted once has not been shown unfixable by rewording, so its removal stays a drop")
    (is (not (contains? (set (map :what (:retreats out))) :claim-withdrawn)))))

;; ── A subject no reading can rule on ────────────────────────────────────────

(defn- unchecked [id reason & {:keys [verdict] :or {verdict :sufficient}}]
  {:format :baseline-review :verdict verdict :confirmed [] :findings []
   :unchecked [{:id id :reason reason}]})

(deftest a-subject-left-unchecked-is-counted-across-the-readings-that-ruled-on-it
  (is (= {"c1" {:n 2 :reasons ["needs production history" "deploy history, not code"]}}
         (record/unchecked-running [(unchecked "c1" "needs production history")
                                    (unchecked "c1" "deploy history, not code")]))
      "two judges never word one reason alike, so the run is of the subject and both reasons are kept")
  (is (= {"c1" {:n 2 :reasons ["a" "b"]}}
         (record/unchecked-running [(unchecked "c1" "a") (review :confirmed ["c1"]) (unchecked "c1" "b")]))
      "watched: a subject alternating confirmed and unchecked reached neither a pair nor the amender — a confirmation between does not reset the count")
  (is (= {} (record/unchecked-running [(unchecked "c1" "a") (review :confirmed ["c1"])]))
      "a subject whose newest reading confirmed it is not unchecked")
  (is (= {} (record/unchecked-running [(unchecked "c1" "a") (review :refuted ["c1"])]))
      "a refutation is a ruling too")
  (is (= {"c1" {:n 1 :reasons ["b"]}}
         (record/unchecked-running [(unchecked "c1" "a") (review :refuted ["c1"]) (unchecked "c1" "b")]))
      "and the count starts again after one: the amender has had the subject since")
  (is (= {"c1" {:n 1 :reasons ["a"]}}
         (record/unchecked-running [(unchecked "c1" "a")
                                    (assoc-in (unchecked "c1" "sandbox denied the eval") [:unchecked 0 :tool-failure] true)]))
      "a tool failing says nothing about the claim, and no amender repairs a sandbox")
  (is (= {"c1" {:n 2 :reasons ["a" "b"]}}
         (record/unchecked-running [(unchecked "c1" "a") (review :confirmed ["c2"]) (unchecked "c1" "b")]))
      "a judgement that did not rule on the subject — settled, or unruled — neither breaks nor extends")
  (is (= {"c1" {:n 1 :reasons ["b"]}}
         (record/unchecked-running [(unchecked "c1" "a") (assoc (review) :owed ["c1"]) (unchecked "c1" "b")]))
      "an :owed ruling ends the count: the evidence it names is the build's, not missing from the record")
  (is (= {} (record/unchecked-running [(unchecked "c1" "a")
                                       (assoc (unchecked "c1" "only running the build shows it") :owed ["c1"])]))
      "watched (ws-20261119-4be784): a judgement owing a claim and listing it unchecked has owed it"))

(deftest a-subject-unchecked-two-readings-running-goes-to-the-amender-not-past-a-sufficient-verdict
  ;; Watched: a claim only production history could settle was unchecked in all four rounds of a
  ;; run that ended sufficient, and was never handed to the amender.
  (with-redefs [record/baseline-review! (fn [_] (unchecked "c1" "deploy history, not code"))
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] a-baseline)
                ws/entries-of (fn [_ _ kind]
                                (if (= :baseline-review kind) [(unchecked "c1" "needs production history")] []))]
    (let [out (run record/judge-stage (ctx))]
      (is (nil? (:status out)) "a sufficient verdict over a subject nobody can rule on does not end the run")
      (is (not= :stop (:control out)))
      (is (= [{:claim-id "c1" :unsettled 2
               :reasons ["needs production history" "deploy history, not code"]}]
             (map #(select-keys % [:claim-id :unsettled :reasons]) (:findings out)))
          "the amender is handed it with every reason the judges gave"))))

(deftest a-subject-unchecked-once-is-a-judge-that-could-not-reach-it-this-time
  (with-redefs [record/baseline-review! (fn [_] (unchecked "c1" "needs production history"))
                record/append! (fn [_ _] nil)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] a-baseline)
                ws/entries-of (fn [_ _ _] [])]
    (is (= :sufficient (:status (run record/judge-stage (ctx))))
        "one declared gap is a ruling the record may hold over")))

(def ^:private an-unsettled-finding
  {:claim-id "c1" :claim "[c1] has come back unchecked 2 readings running" :unsettled 2
   :reasons ["needs production history" "deploy history, not code"] :cites []})

(deftest an-unsettled-subject-is-a-different-finding-from-a-refutation-of-it
  (is (not= (record/baseline-finding-base-key an-unsettled-finding)
            (record/baseline-finding-base-key a-claim-finding))
      "the round after the amender reworded it may refute it, and that is not this finding repeating"))

(deftest the-amender-is-asked-to-rule-on-what-no-judge-could
  (let [p (record/amend-prompt {:baseline a-baseline :findings [an-unsettled-finding] :out-path "/x"})]
    (is (str/includes? p "It found true everything it could check")
        "the judge refuted nothing, and an amender told it did corrects a claim nobody found wrong")
    (is (not (str/includes? p "refuted part of it")))
    (is (str/includes? p "unruled: [c1] — unchecked 2 readings running, because:\n     - needs production history"))
    (is (str/includes? p "A SUBJECT NO READING CAN RULE ON. [c1]"))
    (is (str/includes? p "REWORD it to what the code shows"))
    (is (str/includes? p "MOVE what the code cannot show into :unknowns"))
    (is (str/includes? p "DROP it"))
    (is (str/includes? p ":withdrawn [{:id \"c1\" :because \"...\"}]")
        "a claim removed for having no evidence in the code is reported with why")
    (is (not (str/includes? p "A CLAIM NO REWORDING HAS SETTLED"))
        "it was never refuted, so it is not offered as one that no rewording settles")))

(deftest a-withdrawal-of-a-subject-no-reading-could-rule-on-is-reported-with-its-reason
  (let [[out _] (with-amend {:writes (fn [p] (spit p (pr-str {:record (without-c1 a-baseline)
                                                               :withdrawn [{:id "c1" :because "only deploy history shows it"}]})))}
                            (ctx :findings [an-unsettled-finding]))]
    (is (= [{:what :claim-withdrawn :id "c1" :ordered true :finding ["[c1] has come back unchecked 2 readings running"]
             :detail "claim c1 was removed: only deploy history shows it"}]
           (:retreats out))
        "moved to :unknowns or dropped, the human reads why it went rather than a claim dropped")))

;; ── What a capped run owes ──────────────────────────────────────────────────

(deftest a-cap-of-one-still-gives-a-first-reading-its-second
  ;; Run f48e319a, :max-iters 1: zero findings, a sufficient verdict read once, ended :max-iters
  ;; under 'the findings below were still open' — and a second run 45 s later did nothing but the
  ;; second reading the first one owed.
  (let [review (dissoc confirming :code-identity)
        judged (atom 0)]
    (with-redefs [record/baseline-review! (fn [opts]
                                            (swap! judged inc)
                                            (assoc review :judged-by {:reviewer (or (:reviewer opts) :codex)}))
                  record/append! (fn [_ _] nil)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/latest-entry (fn [_ _ _] (assoc a-baseline :seq 1))
                  settled/code-identity (fn [_] nil)
                  settled/ledgers (fn [_ _ _] [{:ws-id "ws-1" :reviews []
                                                :baselines [(assoc a-baseline :seq 1)]
                                                :decisions [] :designs [] :retractions []}])]
      (let [out (rloop/run-loop {:run-id "r-once" :cwd "/w" :max-iters 1 :judged-after :judge
                                 :pipeline record/baseline-pipeline
                                 :finding-key record/baseline-finding-key
                                 :owes-reading record/owed-reading
                                 :repair-at-cap? true})]
        (is (= :sufficient (:status out)) "the second reading is not what the cap bounds")
        (is (= 2 @judged))))))

(deftest a-round-sent-on-to-its-second-reading-names-what-it-owes
  (let [r1 (judged-over {:review confirming} (ctx))]
    (is (= {:seq 1 :read-once ["invoice-resums"]} (record/owed-reading r1)))
    (is (nil? (record/owed-reading (assoc r1 :control :stop)))
        "only a round going on to another reading owes one")))

(deftest a-cap-says-what-it-ended-the-run-between
  ;; 'the findings below were still open' was printed over runs that ended with no findings and a
  ;; sufficient verdict owed one reading, and over runs whose last round was a second reading that
  ;; had just overturned a sufficient verdict — the round most likely to, and the one a reader most
  ;; needs to hear about.
  (testing "a reading owed is not a finding open"
    (let [s (record/cap-account {:status :owed-second-reading
                                 :record {:format :baseline-review :verdict :sufficient}
                                 :owed-reading {:seq 26 :read-once ["cache-keyed-by-course"]}})]
      (is (str/includes? s "entry 26 is sufficient on one reading — second reading owed of cache-keyed-by-course"))
      (is (not (str/includes? s "still open")))))
  (testing "a split over a person's question is theirs to decide, not a re-run's"
    ;; rag-raptor-index: entry 42 refuted absent-summaries-are-today for a person, entry 43 confirmed
    ;; it, and the remedy said re-run — rereading cannot settle what only a person can.
    (let [final {:status :owed-second-reading
                 :record {:format :design-decision :recommend :proceed}
                 :owed-reading {:seq 41 :read-once ["absent-summaries-are-today"]}
                 :carry {:quiet {:seq 41 :ask {:seq 42 :asks "Do degraded trees get summaries?"
                                               :about ["absent-summaries-are-today" "other"]}}}}
          s     (record/cap-account final)]
      (is (= {:seq 42 :asks "Do degraded trees get summaries?" :about ["absent-summaries-are-today"]}
             (record/owed-split-ask final))
          "only the owed claims are the split; the rest of the ask is not what the cap left owed")
      (is (str/includes? s "a reading (entry 42) refuted absent-summaries-are-today as a question for a person"))
      (is (str/includes? s "the split is a person's decision"))
      (is (not (str/includes? s "re-run with no amendment between")))
      (is (nil? (record/owed-split-ask (assoc-in final [:carry :quiet :seq] 39)))
          "an ask of another record is not a reading of the one owed")
      (is (nil? (record/owed-split-ask (assoc-in final [:carry :quiet :ask :about] ["other"])))
          "an ask about other claims leaves the owed reading a reading")))
  (testing "a second reading that overturned a sufficient verdict says so, with the count"
    (let [s (record/cap-account {:status :max-iters :iter 3 :findings [a-finding a-finding]
                                 :amended? true
                                 :carry {:quiet {:iter 2} :under-repair {:seq 31}}})]
      (is (str/includes? s "round 3 was the second reading of round 2's sufficient verdict and overturned it, 2 findings open"))
      (is (str/includes? s "round 3's amendment (entry 31)"))
      (is (str/includes? s "has not been read"))))
  (testing "an unread amendment of a design counts its refutations and names their claims"
    ;; ffb221: four findings across three claims, all under goal-served, headlined as one.
    (let [filed  (fn [id] {:check :goal-served :claim-id id :claim "q" :cites [id]})
          made   (mapv filed ["deploy-once" "deploy-once" "last-life" "bystander"])
          handed [{:check :goal-served :status :broken :note "n"
                   :claim-ids ["deploy-once" "last-life" "bystander"]}]
          s      (record/cap-account {:status :max-iters :iter 3 :findings handed :amended? true
                                      :record {:format :design-decision :recommend :amend
                                               :findings made}
                                      :carry {:under-repair {:seq 12}}})]
      (is (str/includes? s "round 3's amendment (entry 12) answers the 4 findings below (on deploy-once, last-life, bystander) and has not been read"))))
  (testing "findings left with no amendment name the prompt written for them"
    (is (str/includes? (record/cap-account {:status :max-iters :iter 1 :findings [a-finding]
                                            :amend-prompt "/runs/r/amend-prompt-round-1.md"})
                       "1 finding below was still open with no amendment — the amend prompt is /runs/r/amend-prompt-round-1.md")))
  (is (nil? (record/cap-account {:status :sufficient}))))

(deftest a-capped-run-that-could-not-amend-leaves-the-amenders-prompt
  ;; A spent claim at the cap ends :unfixable at the judgement, so no amender ran, and the person
  ;; who restated it by hand did so without the withdrawal offer the amender would have had —
  ;; keeping the clause that was refuted twice more by the same counterexample.
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/latest-entry (fn [_ _ _] (assoc a-baseline :seq 5))
                design-check/design-of (fn [_ _] nil)
                stages/read-stance (fn [_] nil)]
    (let [final {:status :unfixable :iter 2 :findings [(assoc a-finding :claim-id "c1")]
                 :spent {"c1" 3}
                 :record {:format :baseline-review :verdict :falsified}
                 :config {:cwd "/w" :run-id "r-cap"}}
          path  (record/write-owed-amend-prompt! final)]
      (is (str/ends-with? path "amend-prompt-round-2.md"))
      (is (str/includes? (slurp path) "the invoice renderer sums independently")
          "the prompt carries the findings the round would have handed its amender")
      (is (nil? (record/write-owed-amend-prompt! (assoc final :amended? true)))
          "a round that amended owes no prompt")
      (let [rest-amended (assoc final :amended? true :findings [refutes-c2]
                                :spent-findings [(assoc a-finding :claim-id "c1")])
            path         (record/write-owed-amend-prompt! rest-amended)]
        (is (str/includes? (slurp path) "the invoice renderer sums independently")
            "a round that amended only what was not spent leaves the person the spent claim's prompt")
        (is (not (str/includes? (slurp path) "a refund line drives the total below zero"))
            "and not the findings its amender already answered"))
      (is (nil? (record/write-owed-amend-prompt! (assoc final :spent {})))
          "an ordinary :unfixable was amended round after round and owes none"))))

;; ── A run stopped mid-amend ─────────────────────────────────────────────────

(defn- amendment-of [seq-n]
  (-> a-baseline
      (assoc-in [:load-bearing 0 :property] "the aggregate sums; the invoice reads it")
      (assoc :supersedes {:seq seq-n :why "round 7 of run r1"})))

(defn- with-ledger
  "Run `f` over a ledger holding `rows` — index rows, `{:seq :kind :amended-by?}` — whose entries
   are `by-seq`."
  [rows by-seq f]
  (with-redefs [ws/read-ws      (fn [_ _] {:entries rows})
                ws/entry-at-seq (fn [_ _ n] (some-> (by-seq n) (assoc :seq n)))]
    (f)))

(deftest a-stopped-amend-reports-the-amendment-it-had-already-appended
  ;; The phase writes its delta only when it finishes, so a run stopped after its amendment was
  ;; on the ledger read as an amend that moved nothing — while the next run judged what it moved.
  (let [ledger [:nido "ws-1"]
        judged {:seq 1 :kind :baseline}]
    (with-ledger [judged] {1 a-baseline}
      #(is (nil? (record/appended-amendment-delta ledger "r1" 1))
           "before the amender appends, there is nothing to report"))
    (with-ledger [judged {:seq 2 :kind :baseline :amended-by "r1"}]
                 {1 a-baseline 2 (amendment-of 1)}
      (fn []
        (is (= ["c1"] (:changed (record/appended-amendment-delta ledger "r1" 1)))
            "the appended amendment's delta is read back against the entry it supersedes")
        (is (nil? (record/appended-amendment-delta ledger "r2" 1))
            "another run's amendment is not this run's: a run that appended nothing reports nothing")
        (is (nil? (record/appended-amendment-delta ledger "r1" 3))
            "nor is an amendment of a different entry than the one this round judged")))
    (with-ledger [judged {:seq 2 :kind :baseline :amended-by "r1"} {:seq 3 :kind :baseline :amended-by "r1"}]
                 {1 a-baseline 2 (amendment-of 1)
                  3 (-> (amendment-of 1) (update :health conj {:id "new-obs" :axis :design
                                                                :observation "o" :evidence ["src/x.clj:1"]}))}
      #(is (= ["new-obs"] (:added (record/appended-amendment-delta ledger "r1" 1)))
           "of two amendments of one entry, the one appended last is what the stopped round left"))))

;; ── A judgement the ledger would not take ──────────────────────────────────

(def ^:private a-ledger-baseline
  "A baseline the ledger takes today, scoped for the intent at entry 1."
  {:format     :baseline :strata []
   :intent     {:seq 1}
   :area       "order totalling"
   :bounded-by "money amounts on an order"
   :shape      "The aggregate is the only thing that sums lines."
   :model      {:elements [{:id "mod-the-order-aggregate" :sort :module
                            :hides "the order in which lines are summed"
                            :interface "an order's total"}]
                :claims   [{:id "c1" :about ["mod-the-order-aggregate"]
                            :statement "the aggregate is the only summing path"
                            :falsified-by "a caller outside the aggregate that sums lines"
                            :evidence {:by :round}}]}
   :read       ["src/order/aggregate.clj"]})

(def ^:private a-ledger-intent
  {:format :intent :goal "Totals match the invoice." :done-when ["totals equal invoice sums"]})

(def ^:private a-ledger-review
  {:format :baseline-review :baseline-seq 2 :verdict :sufficient :reason "c1 holds"})

(defn- surveyed-ledger!
  "A fresh ledger holding an intent at 1 and the baseline scoped for it at 2."
  []
  (let [id (:id (ws/create! :brian {:external-refs []}))]
    (ws/append-entry! :brian id {:kind :intent} (pr-str a-ledger-intent))
    (ws/append-entry! :brian id {:kind :baseline} (pr-str a-ledger-baseline))
    [:brian id]))

(defn- interrupting-the-index
  "Run `f` with the reply to its first append lost after the core committed the entry — what an
   append whose connection dropped on the way back leaves."
  [f]
  (let [real client/command! failed? (atom false)]
    (with-redefs [client/command! (fn [k key command]
                                    (let [o (real k key command)]
                                      (if (and (= :append-entry (:command command))
                                               (compare-and-set! failed? false true))
                                        (throw (ex-info "connection reset" {}))
                                        o)))]
      (f))))

(deftest a-refused-judgement-says-why-rather-than-vanishing
  ;; A round's review refused by the ledger left no :appended-seq and no reason anywhere: the figures
  ;; counted one review fewer than the run judged, and nothing said which or why.
  (let [[_ id :as ledger] (surveyed-ledger!)]
    (is (= {:seq 3} (record/append! ledger a-ledger-review)))
    (let [answer (record/append! ledger (assoc a-ledger-review :verdict :not-a-verdict))]
      (is (nil? (:seq answer)))
      (is (= "Invalid event report" (get-in answer [:refused :message]))
          "the refusal is answered, not swallowed, so the round can keep it")
      (is (nil? (get-in answer [:refused :data :explain]))
          "a schema's explanation is the whole schema — the row is read for why, not for that")
      (is (nil? (get-in answer [:refused :reason]))
          "a malformed record is not a moved goal: the run may go on and write again"))
    (ws/append-entry! :brian id {:kind :intent}
                      (pr-str (assoc a-ledger-intent :goal "a wider goal" :supersedes {:seq 1 :why "moved"})))
    (let [answer (record/append! ledger a-ledger-review)]
      (is (= :goal-superseded (get-in answer [:refused :reason]))
          "a review of a baseline whose goal was replaced mid-round is told apart from other refusals")
      (is (str/includes? (get-in answer [:refused :message]) "a later intent has replaced")))))

(deftest an-interrupted-append-is-completed-rather-than-lost
  ;; Watched: a round's review was written and its writer never learned so, the throw was
  ;; swallowed, and the next run started on a lineage missing it.
  (let [[_ id :as ledger] (surveyed-ledger!)
        answer (interrupting-the-index #(record/append! ledger a-ledger-review))]
    (is (= {:seq 3} answer) "the round names the entry it wrote, as if the index had not failed")
    (is (= [3] (map :seq (ws/entries-of :brian id :baseline-review)))
        "and only once: completing an append never writes a second copy")))

(deftest a-judgement-an-earlier-run-left-unindexed-is-read
  ;; Watched: entry 19, the previous run's last review, was written but its writer saw a throw;
  ;; the run after it counted one refutation too few. A read holds what the core committed.
  (let [[_ id] (surveyed-ledger!)]
    (interrupting-the-index #(try (ws/append-entry! :brian id {:kind :baseline-review} (pr-str a-ledger-review))
                                  (catch Exception _ nil)))
    (is (= [3] (map :seq (ws/entries-of :brian id :baseline-review)))
        "so the judge inputs read the judgement")))

(deftest a-round-whose-goal-moved-ends-saying-so
  ;; A sufficient judgement the ledger refused because its intent was superseded mid-round was
  ;; reported as the round's verdict, and the run carried on as if it were banked.
  (let [refused {:refused {:message "Baseline-review stands on the goal at entry 1, which a later intent has replaced"
                           :reason  :goal-superseded}}
        base    {:tree "tree-a" :subject (assoc a-baseline :seq 1)
                 :entries {:baseline [(assoc a-baseline :seq 1)]}
                 :judge {:format :baseline-review :verdict :sufficient :reason "ok"}}
        out     (:ctx (judged-over-ledger (assoc base :answer refused)))]
    (is (= :goal-superseded (:status out))
        "the run ends where standing would send it, not on a verdict no ledger holds")
    (is (= (:refused refused) (:append-refused out)) "and the round keeps what the ledger said")
    (is (nil? (:appended-seq out)))
    (testing "any other refusal is kept and the round goes on as it would"
      (let [out (:ctx (judged-over-ledger
                       (assoc base :answer {:refused {:message "disk full"}}
                              :judge {:format :baseline-review :verdict :insufficient :reason "no"
                                      :findings [(assoc a-finding :claim-id "c1")]})))]
        (is (= {:message "disk full"} (:append-refused out)))
        (is (nil? (:status out)) "a later round writes again")))))

(deftest a-judged-round-on-no-ledger-entry-is-counted
  ;; The headline's `refused by the ledger` covered amendments only, so a refused review was
  ;; invisible in the very summary that counted it as judged.
  (let [judge  (fn [n & {:as kvs}] {:round n :phases [(merge {:phase "judge" :status "ok" :verdict "sufficient"} kvs)]})
        report {:rounds [(judge 1 :appended-seq 3)
                         (judge 2 :append-refused {:message "stands on a replaced goal"})
                         (judge 3 :reused-seq 3)
                         (judge 4)
                         {:round 5 :phases [{:phase "judge" :outcome "codex-failed"}]}]}]
    (is (= [{:round 2 :why "stands on a replaced goal"} {:round 4}]
           (record/judgements-unappended report))
        "a judged round with no entry is counted, with the ledger's reason when the round kept it")))

(deftest an-amender-repairs-the-class-a-finding-names-not-its-instance
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})]
    (is (str/includes? p "namespace it is about, that namespace's test namespace, and every namespace\nthat requires it")
        "a closed list swept over its namespace alone loses a round to the member its tests held")
    (is (str/includes? p "A RULE AT THE WRONG LEVEL IS WRONG WHEREVER IT IS USED")
        "a placement conflict moved for the cited site alone is refuted at the next use")
    (is (str/includes? p "A CLAIM AGREES WITH ITSELF")
        "a reading rewritten to contradict its own statement is the next round's finding")
    (is (str/includes? p ":bounded-by, :area, :drift and\n:unknowns")
        "a refuted proposition left in a field no id names is read by no judge")
    (is (str/includes? p "A SUBJECT IS AFFECTED UNTIL YOU HAVE SHOWN IT IS NOT")
        "a sibling restating the refuted reason was swept unaffected and refuted on the same counterexample")
    (is (str/includes? p ":because \"unaffected?: finding <n> narrowed")
        "a sibling of a scope-narrowing finding goes to the next judge as a question, not :unaffected")))

(deftest a-run-hands-its-first-judge-what-the-run-before-it-left-unread
  ;; The run before is read off its loop stream in the core, as a reader outside its process
  ;; holds it (`frontend/sealed`), never off a report.json in its run dir — new loops write none.
  (let [streams (atom {})
        k0      (records/loop-key :nido "r0")
        report! (fn [rounds]
                  (swap! streams assoc k0 [{:seq 1 :kind :report-final
                                            :report (frontend/sealed {:rounds rounds})}]))
        amend   {:phase "amend" :stale ["c1" "gone"]
                 :stale-because {"c1" "finding 2: the repair hands it a second summing path"}}
        inherit (fn [ctx]
                  (with-redefs [records/loop-records (fn [k & _] (get @streams k []))
                                ws/entries-of        (fn [_ _ _] [{:run-id "r0"} {:run-id "r1"}])]
                    (#'record/inherited-stale ctx [:nido "ws"] :baseline-review a-baseline)))]
    (report! [{:phases [{:phase "judge"} amend]}])
    (is (= {"c1" "finding 2: the repair hands it a second summing path"} (inherit (ctx)))
        "an amendment a run ended on is put to the next run's judge, keyed on the ids the record still holds")
    (is (= {} (inherit (ctx :iter 2))) "past round 1 the run's own carry speaks")
    (report! [{:phases [{:phase "judge"} amend]} {:phases [{:phase "judge"}]}])
    (is (= {} (inherit (ctx))) "a question a judge of that run already read is not asked again")
    (reset! streams {})
    (is (= {} (inherit (ctx))) "a run the core holds no loop of carries nothing")))

(deftest a-re-survey-hands-the-next-run-what-it-left-unread
  ;; A baseline re-survey inside a design review opens no stream: what it did is its :within-run
  ;; records on the design review's stream, and the next run's judge is still put its questions.
  (let [kd     (records/loop-key :nido "design-loop-d")
        nested "design-loop-d-resurvey-1"
        within (fn [event] {:kind :within-run :run-id nested :record (frontend/event->record event)})
        rs     [{:kind :report-opened :report {:run-id "design-loop-d"}}
                (within {:event :run-started :run-id nested :cwd "/w" :at "2026-11-30T00:00:00Z"})
                (within {:event :phase-started :iter 1 :phase :judge :at "2026-11-30T00:00:01Z"})
                (within {:event :phase-finished :iter 1 :phase :judge :ctx {} :at "2026-11-30T00:00:02Z"})
                (within {:event :phase-started :iter 1 :phase :amend :at "2026-11-30T00:00:03Z"})
                (within {:event :phase-finished :iter 1 :phase :amend :at "2026-11-30T00:00:04Z"
                         :ctx {:stale ["c1"] :stale-because {"c1" "finding 1: moved"}}})]
        inherit (fn []
                  (with-redefs [records/loop-records (fn [k & _] (if (= k kd) rs []))
                                ws/entries-of        (fn [_ _ _] [{:run-id nested :within-run "design-loop-d"}
                                                                  {:run-id "r1"}])]
                    (#'record/inherited-stale (ctx) [:nido "ws"] :baseline-review a-baseline)))]
    (is (= {"c1" "finding 1: moved"} (inherit))
        "the re-survey's amendment is read off the design review's stream, not off a stream of its own")))

(deftest an-amender-is-told-what-the-run-before-it-questioned
  (let [p (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"
                                :inherited-stale {"c1" "finding 2: a second summing path"}})]
    (is (str/includes? p "QUESTIONED BY THE LAST RUN'S AMENDER"))
    (is (str/includes? p "- [c1] finding 2: a second summing path")))
  (is (not (str/includes? (record/amend-prompt {:baseline a-baseline :findings [a-finding] :out-path "/x"})
                          "QUESTIONED BY THE LAST RUN'S AMENDER"))))
