(ns nido.coordinator.report-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [malli.core :as m]
            [nido.coordinator.report :as report]))

(def ^:private valid-report
  {:format :triage-report
   :ticket-key "BR-7"
   :determination :bug
   :title "Checkout off by a cent"
   :summary "Rounding applied per-line instead of on the total."
   :confidence {:level :high :reason "reproduced in the calc fn"}
   :routing {:owner :jaap :app-domain "Teacher" :depth :deep}
   :questions [{:question "Where should the order total be rounded?"
                :context "Each line is rounded before summing, so totals drift by a cent."
                :recommendation "A — one rounding on the total is the whole fix."
                :after "The ticket moves to Not started with the chosen direction."
                :directions [{:label "A" :shape "round once on the total"
                              :effort :M :confidence {:level :medium :reason "touches money math"}}]}]
   :notion-writes {:type "bug" :effort :M
                   :status-transition ["Needs verification" "Not started"]
                   :title "Checkout off by a cent"
                   :description-prepend "Rounding bug in order totals."}
   :trail [{:ref "src/order.clj:88" :note "per-line round here"}]})

(deftest validate-accepts-a-well-formed-report
  (is (= valid-report (report/validate valid-report))))

(deftest validate-rejects-bad-enum
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate (assoc valid-report :determination :maybe)))))

(deftest validate-rejects-extra-key
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate (assoc valid-report :dismiss-reason "x")))))

(deftest validate-allows-nil-notion-writes-for-slack
  (is (report/validate (assoc valid-report :notion-writes nil))))

(deftest validate-accepts-a-pre-routing-report-missing-routing
  ;; Backward-compat: reports written before the routing arc have NO :routing key.
  ;; :routing is {:optional true} so they still validate — else entry->report falls
  ;; back to dumping the raw EDN into the pane (regression).
  (is (report/validate (dissoc valid-report :routing))))

(deftest report->markdown-triage-has-sections-and-trail-last
  (let [md (report/report->markdown valid-report)]
    (is (str/includes? md "Checkout off by a cent"))
    (is (str/includes? md "## Where should the order total be rounded?")
        "each question is its own section, headed by the question")
    (is (str/includes? md "round once on the total"))
    (is (str/includes? md "Investigation trail"))
    (is (< (str/index-of md "## Where should the order total be rounded?")
           (str/index-of md "Investigation trail"))
        "trail (§5) renders last")
    (is (not (str/includes? md "dismiss instead")) "§4 is gone")))

(deftest report->markdown-passthrough-for-markdown-payload
  (is (= "# hi\n\nbody"
         (report/report->markdown {:format :markdown :markdown "# hi\n\nbody"}))))

(deftest report->markdown-nil-is-blank
  (is (= "" (report/report->markdown nil))))

(deftest report->markdown-notion-writes-without-status-transition
  (let [md (report/report->markdown
            (update valid-report :notion-writes dissoc :status-transition))]
    (is (not (str/includes? md "Status:")) "no Status line when transition absent")
    (is (str/includes? md "- Effort:"))
    (is (str/includes? md "- Title:"))
    (is (not (re-find #"- Effort:[^\n]*\n\n- Title:" md))
        "no spurious blank line between Effort and Title")))

(def ^:private frame
  {:defect-layer :design
   :governing    ["two registers of data — values in motion vs state at rest"]
   :violated     [{:rule "closed maps for domain entities"
                   :source "docs/reference/malli.md"
                   :evidence "src/order/calc.clj:88"}]
   :note "the row shape reaches domain logic unparsed"})

(deftest triage-accepts-a-design-frame
  (is (report/validate (assoc valid-report :design-frame frame))))

(deftest triage-without-a-design-frame-still-validates
  (is (report/validate valid-report)
      "pre-spine reports must keep reading as typed events"))

(deftest triage-rejects-an-unknown-defect-layer
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate (assoc valid-report :design-frame
                                       (assoc frame :defect-layer :architectural))))))

(deftest triage-design-frame-renders-with-its-citations
  (let [md (report/report->markdown (assoc valid-report :design-frame frame))]
    (is (str/includes? md "## Design frame"))
    (is (str/includes? md "**Defect layer:** design"))
    (is (str/includes? md "the row shape reaches domain logic unparsed"))
    (is (str/includes? md "Governed by:"))
    (is (str/includes? md "Violates:"))
    (is (str/includes? md "docs/reference/malli.md"))
    (is (str/includes? md "src/order/calc.clj:88"))))

(deftest triage-without-a-frame-renders-no-frame-section
  (is (not (str/includes? (report/report->markdown valid-report) "Design frame"))))

(deftest triage-shallow-frame-needs-only-the-layer
  (is (report/validate (assoc valid-report :design-frame {:defect-layer :unknown}))
      "a shallow route does not root-cause, so it cites nothing"))

(def ^:private valid-design
  {:format     :design
   :summary    "Rounding moves to a single point on the order total."
   :shape      "One rounding boundary at the order aggregate; line items stay exact."
   :model      {:elements [{:id "canvas.order/aggregate" :sort :module}]
                :claims   [{:id "rounded-once" :about ["canvas.order/aggregate"]
                            :statement "a total is rounded exactly once"
                            :falsified-by "two rounding calls reached for one total"
                            :evidence {:by :round}}
                           {:id "lines-exact" :about ["canvas.order/aggregate"]
                            :statement "no line item carries a rounded amount"
                            :falsified-by "a line amount read back rounded"
                            :evidence {:by :round}}]}
   :standing   {:relation :conforms :principles ["shape of the data is the design"]}
   :baseline   {:seq 1 :relation :within}
   :intent     {:seq 2}
   :rejected   [{:alternative "round at render time"
                 :why-not     "moves money math into the view layer"}]
   ;; The levels the change touches, in the model — here none is declared. A design names these
   ;; and no cut; `layered-design` is the shape that stated its layers.
   :strata     []
   :seams      [{:what "the legacy per-line path stays for invoices"
                 :visible-how "old fn kept, marked deprecated, both callers listed"
                 :closed-by :spun-out :ref "FU-12"}]
   :open       ["whether invoices should follow in the same arc"]
   :effort     :M})

(def ^:private layered-design
  "`valid-design` as a design wrote it before strata: the shared model, no :strata, and the cut it
   intended as :layers. Refused on write and read through DesignVisionAny."
  (-> valid-design
      (dissoc :strata)
      (assoc :layers [{:claim "extract the total aggregate" :mode :judgment}
                      {:claim "drop per-line rounding at all 12 call sites" :mode :mechanical}])))

(def ^:private invariants-design
  "`layered-design` as the invariants shape wrote it: plain-string invariants where the model is.
   Refused on write and read through DesignVisionAny, so it is what the tests of reading and
   rendering that era's records use."
  (-> layered-design
      (dissoc :model)
      (assoc :invariants ["a total is rounded exactly once"
                          "no line item carries a rounded amount"])))

(def ^:private legacy-design
  "A :design record from before the baseline event: no :baseline, carrying the
   :assumes it replaced. Not writable any more; must stay readable forever."
  {:format     :design
   :summary    "Rounding moves to a single point on the order total."
   :shape      "One rounding boundary at the order aggregate."
   :invariants ["a total is rounded exactly once"]
   :standing   {:relation :conforms}
   :assumes    [{:about "line totals are computed per-item in order/calc"
                 :read  ["src/order/calc.clj"]
                 :drift "rounding is applied per line — copied, never decided"}]
   :seams      [{:what "the legacy per-line path stays for invoices"
                 :visible-how "old fn kept, marked deprecated"}]
   :effort     :M})

(def ^:private phased-design
  "A change that reaches production in three landings. The middle one is the
   reason :holds exists: while it is live there are two writers, so the record's
   own `one-writer` claim is false ON PURPOSE."
  {:format     :design
   :summary    "The order address moves to its own column."
   :shape      "Two writers during the migration; one reader throughout."
   :model      {:elements [{:id "canvas.order/address" :sort :module
                            :hides "which column holds an order's address"}]
                :claims   [{:id "no-orphan-read" :about ["canvas.order/address"]
                            :statement "no request reads a column no writer maintains"
                            :falsified-by "a read path selecting a column that no write path updates"
                            :evidence {:by :round}}
                           {:id "one-writer" :about ["canvas.order/address"]
                            :statement "exactly one writer maintains the address"
                            :falsified-by "two write paths that both update the address"
                            :evidence {:by :round}}]}
   :strata     []
   :holds      {"no-orphan-read" :always
                "one-writer"     :on-completion}
   :standing   {:relation :conforms}
   :intent     {:seq 2}
   :baseline   {:seq 1 :relation :within}
   :phases     [{:claim     "both writers maintain the new column; nothing reads it"
                 :habitable "readers are unchanged; the new column is write-only and unobserved"
                 :exit      {:kind :observation
                             :criterion "shadow-read discrepancy counter flat at zero for 7 days"}
                 :undo      {:how :revert :by "stop dual-writing; nothing reads the new column"}}
                {:claim     "reads move to the new column"
                 :habitable "the old column is still written, so a revert is a config flip"
                 :exit      {:kind :soak :criterion "one full billing cycle with no incident"}
                 :undo      {:how :revert :by "flip the read path back"}}
                {:claim     "the old column is dropped"
                 :habitable "one writer, one reader — the end state"
                 :exit      {:kind :completion :criterion "nothing follows; the migration is done"}
                 :undo      {:how :none :why "the column and its data are gone; no backup past 30 days"}}]
   :seams      [{:what "the old column is still written through phases 1 and 2"
                 :visible-how "both writers sit side by side in one namespace"
                 :closed-by :phase :phase "the old column is dropped"}]
   :effort     :L})

(def ^:private invariants-phased-design
  "`phased-design` as the invariants shape wrote it: each invariant a map carrying its own :holds,
   where the model design keeps one :holds map beside its claims. Refused on write; read and
   rendered as that era's records are."
  (-> phased-design
      (dissoc :model :holds)
      (assoc :invariants [{:invariant "no request reads a column no writer maintains" :holds :always}
                          {:invariant "exactly one writer maintains the address"      :holds :on-completion}])))

(deftest validate-event-accepts-a-design
  (is (= valid-design (report/validate-event :design valid-design)))
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design invariants-design))
      "the invariants shape reads and is never written"))

(deftest a-design-lists-the-claims-a-person-accepted-as-unchecked
  ;; BR-7085: the person accepted four claims as unchecked until the landing gate, and the record
  ;; said so only in :open prose, which no review machinery reads.
  (let [accepted (assoc valid-design :accepted-unchecked
                        [{:id "rounded-once" :until :landing
                          :because "\"Proceed, with the test run owed before landing.\""}])]
    (is (= accepted (report/validate-event :design accepted)))
    (is (= #{"rounded-once"} (report/accepted-unchecked-ids accepted)))
    (is (= #{} (report/accepted-unchecked-ids valid-design)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (assoc-in accepted [:accepted-unchecked 0 :id] "never-made")))
        "an acceptance names a claim the model makes")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (update accepted :accepted-unchecked
                                                        #(conj % (first %)))))
        "and names it once")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (assoc-in accepted [:accepted-unchecked 0 :until] :someday)))
        "owed to the build or the landing, nothing vaguer")))

(deftest a-design-may-be-written-in-the-shared-model
  (is (= valid-design (report/validate-event :design valid-design)))
  (is (= valid-design (report/parse-event :design valid-design)) "and it reads back as written"))

(deftest a-model-design-states-its-invariants-once
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :invariants (:invariants invariants-design))))
      "an invariant beside the model is a claim stated twice"))

(deftest a-decision-may-record-the-claims-its-judge-confirmed
  (is (report/validate-event :design-decision
                             {:format :design-decision :recommend :proceed :design-seq 3
                              :reason "r" :asks "worth it?" :confirmed ["rounded-once"]
                              :checks [{:check :relation-honest :status :held :note "n"}]})))

(deftest a-phased-model-design-says-when-every-claim-holds
  (let [phased (assoc valid-design
                      :phases (:phases phased-design)
                      :seams  (:seams phased-design)
                      :holds  {"rounded-once" :always "lines-exact" :on-completion})]
    (is (= phased (report/validate-event :design phased)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (update phased :holds dissoc "lines-exact")))
        "a claim with no moment named is a plan whose author has not said what survives it")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (assoc-in phased [:holds "never-made"] :always)))
        "and a moment for a claim the design does not make names nothing")
    (is (re-find #"holds on completion" (report/report->markdown phased))
        "the rendering says which claims are false on purpose mid-plan")))

(deftest report->markdown-renders-a-model
  (let [md (report/report->markdown valid-design)]
    (is (re-find #"## Claims" md))
    (is (re-find #"`rounded-once` a total is rounded exactly once" md))
    (is (re-find #"about: `canvas.order/aggregate`" md))
    (is (not (re-find #"## Invariants" md)) "a model design has no invariants section to leave empty")))

(deftest design-requires-at-least-one-invariant
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc-in valid-design [:model :claims] [])))
      "a model design's invariants are its claims"))

(deftest design-conforms-needs-no-note
  (is (report/validate-event :design (assoc valid-design :standing {:relation :conforms}))))

(deftest design-extends-and-challenges-require-a-note
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :standing {:relation :extends}))))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :standing {:relation :challenges}))))
  (is (report/validate-event
       :design (assoc valid-design :standing {:relation :challenges
                                              :note "money math needs a mutable accumulator here"}))))

(deftest design-rejects-a-step-list
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :steps ["do the thing"])))
      "steps are working memory — the ledger holds what survives the session"))

(deftest design-rejects-squirrel-effort
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :effort :squirrel)))
      "the design is where a triage :squirrel resolves into a concrete size"))

(deftest report->markdown-design-has-its-sections
  (let [md (report/report->markdown invariants-design)]
    (is (str/includes? md "# Design"))
    (is (str/includes? md "**Stance:** conforms"))
    (is (str/includes? md "## Invariants"))
    (is (str/includes? md "a total is rounded exactly once"))
    (is (str/includes? md "**Against the baseline:** within (entry 1)"))
    (is (str/includes? md "## Rejected"))
    (is (str/includes? md "## Intended layers"))
    (is (str/includes? md "*(mechanical)*"))
    (is (str/includes? md "## Seams"))
    (is (str/includes? md "## Open"))))

(deftest report->markdown-design-omits-empty-optional-sections
  (let [md (report/report->markdown
            (dissoc invariants-design :rejected :layers :seams :open))]
    (is (str/includes? md "## Invariants"))
    (is (not (str/includes? md "## Rejected")))
    (is (not (str/includes? md "## Intended layers")))
    (is (not (str/includes? md "## Seams")))
    (is (not (str/includes? md "## Open")))))

(deftest report->markdown-design-shows-note-and-supersedes
  (let [md (report/report->markdown
            (assoc valid-design
                   :standing {:relation :extends :note "adds a rounding boundary"}
                   :supersedes {:seq 4 :why "review showed line-level rounding is load-bearing"}))]
    (is (str/includes? md "> adds a rounding boundary"))
    (is (str/includes? md "Supersedes entry 4"))))

(deftest report-title-for-design-is-the-shape
  (is (= "One rounding boundary at the order aggregate; line items stay exact."
         (report/report-title valid-design))))

(deftest entry-payload-accepts-design
  (let [[ext payload] (report/entry-payload :design (pr-str valid-design))]
    (is (= "edn" ext))
    (is (str/includes? payload ":design"))
    (is (= valid-design (edn/read-string payload))))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/entry-payload :design (pr-str invariants-design)))
      "an append in the invariants shape is refused before it reaches the ledger"))

;; ---------------------------------------------------------------------------
;; Phasing — the temporal cut. A phase plan makes the record claim things about
;; a RUNNING system across several landings, which is why two fields tighten.

(deftest validate-event-accepts-a-phased-design
  (is (= phased-design (report/validate-event :design phased-design)))
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design invariants-phased-design))
      "the phased invariants shape reads and is never written"))

(deftest a-phase-plan-forces-every-invariant-to-say-when-it-holds
  ;; The whole point: without :holds the verdict pass judges the middle of a
  ;; migration against the end of it, and reports the plan working as a defect.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (dissoc phased-design :holds)))))

(deftest an-unphased-design-says-nothing-about-when-its-claims-hold
  ;; One landing has exactly one moment for a claim to hold at, so :holds there
  ;; is ceremony with one legal answer.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design
                               :holds {"rounded-once" :always "lines-exact" :always})))))

(deftest one-phase-is-not-a-plan
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (update phased-design :phases (comp vec (partial take 1)))))))

(deftest a-phase-must-carry-its-gate-and-its-undo
  (doseq [missing [:exit :undo :habitable :claim]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event
                  :design (update phased-design :phases
                                  (fn [ps] (vec (cons (dissoc (first ps) missing) (rest ps)))))))
        (str "a phase missing " missing " must be refused"))))

(deftest a-seam-must-name-what-closes-it
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design
                               :seams [{:what "the legacy path stays"
                                        :visible-how "old fn kept, marked deprecated"}])))))

(deftest every-closure-kind-carries-its-own-justification
  (doseq [seam [{:closed-by :phase     :phase "the old column is dropped"}
                {:closed-by :spun-out  :ref   "FU-12"}
                {:closed-by :permanent :why   "the old path is a supported mode, not debt"}]]
    (is (report/validate-event
         :design (assoc phased-design
                        :seams [(merge {:what "w" :visible-how "v"} seam)]))))
  ;; …and a bare :closed-by with nothing behind it is not one of them.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc phased-design
                               :seams [{:what "w" :visible-how "v" :closed-by :permanent}])))))

(deftest a-two-field-seam-fails-on-write-and-survives-on-read
  ;; Strict on write, wide on read: the tightening has teeth going forward and
  ;; costs no history. A record written before :closed-by must never become
  ;; invalid — read validation swallows failures, so it would silently vanish
  ;; from the panes and from the verdict pass rather than being contradicted.
  (let [old-shape (assoc invariants-design
                         :seams [{:what "the legacy path stays"
                                  :visible-how "old fn kept, marked deprecated"}])]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design old-shape)))
    (is (= old-shape (report/parse-event :design old-shape)))))

(deftest a-string-invariant-survives-on-read
  (is (= invariants-design (report/parse-event :design invariants-design))))

(deftest invariant-normalises-both-shapes
  (is (= {:invariant "x" :holds :always} (report/invariant "x")))
  (is (= {:invariant "x" :holds :on-completion}
         (report/invariant {:invariant "x" :holds :on-completion}))))

(deftest seam-closure-renders-each-kind-and-nothing-for-a-legacy-seam
  (is (= "closed by phase — drop the old column"
         (report/seam-closure {:closed-by :phase :phase "drop the old column"})))
  (is (= "spun out as FU-12" (report/seam-closure {:closed-by :spun-out :ref "FU-12"})))
  (is (= "permanent — supported mode" (report/seam-closure {:closed-by :permanent :why "supported mode"})))
  (is (nil? (report/seam-closure {:what "w" :visible-how "v"}))))

(deftest report->markdown-phased-design-shows-the-plan
  (let [md (report/report->markdown invariants-phased-design)]
    (is (str/includes? md "## Phases"))
    (is (str/includes? md "1. both writers maintain the new column; nothing reads it"))
    (is (str/includes? md "exit (observation): shadow-read discrepancy counter flat at zero for 7 days"))
    (is (str/includes? md "live meanwhile: the old column is still written"))
    (is (str/includes? md "**point of no return**"))
    ;; the marker a reader needs to know an invariant is not expected to hold yet
    (is (str/includes? md "*(holds on completion — not at every phase boundary)*"))
    ;; and the always-invariant carries no marker
    (is (str/includes? md "- no request reads a column no writer maintains\n"))))

(deftest report->markdown-unphased-design-has-no-phases-section
  (is (not (str/includes? (report/report->markdown valid-design) "## Phases"))))

(def ^:private valid-plan
  {:format :implementation-plan :summary "Round on the total."
   :direction "Round once on the order total" :effort :M
   :steps ["add a render test" "fix the calc"]})

(deftest implementation-plan-stays-readable-after-the-cutover
  (is (= valid-plan (report/validate-event :implementation-plan valid-plan))
      "legacy ledgers must still read as typed events"))

(def ^:private valid-completed
  {:format :implementation-completed :summary "Shipped the fix."
   :artifacts [{:kind :pr :ref "org/repo#42" :url "https://github.com/org/repo/pull/42"}]
   :open ["mark PR ready"]})

(deftest completed-accepts-a-design-delta-that-held
  (is (report/validate-event
       :implementation-completed
       (assoc valid-completed :design-delta {:held? true}))
      "the honest default must be free — one word, no ceremony"))

(deftest a-design-that-did-not-hold-must-name-what-deviated
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :implementation-completed
                (assoc valid-completed :design-delta {:held? false})))
      "held? false with nothing named records only that someone felt uneasy")
  (is (report/validate-event
       :implementation-completed
       (assoc valid-completed :design-delta
              {:held? false :deviations ["the rounding boundary moved to the line item"]}))))

(deftest completed-without-a-delta-still-validates
  (is (= valid-completed (report/validate-event :implementation-completed valid-completed))
      "pre-spine completions, and workstreams with no design record, stay valid"))

(deftest design-delta-is-a-field-not-a-ledger-kind
  (is (nil? (get report/event-schemas :design-delta))
      "ship/classify-outcome routes on latest-ledger-kind — a separate :design-delta
       entry would become the latest entry and misroute shipping branches to :blocked")
  (is (some? (get report/event-schemas :implementation-completed))))

(deftest completed-renders-the-delta-both-ways
  (let [held (report/report->markdown
              (assoc valid-completed :design-delta
                     {:held? true :note "boundary landed where the record said"}))
        broke (report/report->markdown
               (assoc valid-completed :design-delta
                      {:held? false :deviations ["rounding moved to the line item"]}))]
    (is (str/includes? held "## Design held"))
    (is (str/includes? held "boundary landed where the record said"))
    (is (str/includes? broke "## Design did NOT hold"))
    (is (str/includes? broke "Deviations from the record:"))
    (is (str/includes? broke "rounding moved to the line item"))))

(def ^:private valid-blocker
  {:format :blocker :summary "Waiting on a Stripe test key." :needs "Can ops send the Stripe test key?" :after "The work resumes once you answer."})

(def ^:private valid-pr
  {:format :pr-opened :url "https://github.com/org/repo/pull/42" :title "Fix rounding"})

(deftest validate-event-accepts-each-typed-event
  (is (= valid-plan      (report/validate-event :implementation-plan valid-plan)))
  (is (= valid-completed (report/validate-event :implementation-completed valid-completed)))
  (is (= valid-blocker   (report/validate-event :blocker valid-blocker)))
  (is (= valid-pr        (report/validate-event :pr-opened valid-pr))))

(deftest validate-event-rejects-wrong-format-tag
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :blocker (assoc valid-blocker :format :implementation-plan)))))

(deftest validate-event-rejects-extra-key
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :implementation-plan (assoc valid-plan :extra 1)))))

(deftest validate-event-rejects-unknown-kind
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :nope valid-plan))))

(deftest triage-accepts-squirrel-and-defer-note
  (is (report/validate
       (-> valid-report
           (assoc :defer-note "Direction depends on whether we refactor the totals pipeline.")
           (assoc-in [:notion-writes :effort] :squirrel)))
      "the REPORT may defer its size — that is what :squirrel is for"))

;; ── What a branch a human may pick has to carry ────────────────────────────
;; A letter to answer it by, and nothing else. A branch may defer its own size:
;; the click settles the DIRECTION, and the size is downstream of that choice —
;; a report that deferred its sizing is precisely the one whose direction is the
;; live question, so refusing to offer it there answers nothing.

(deftest a-direction-may-defer-its-own-size
  (is (report/validate (assoc-in valid-report [:questions 0 :directions 0 :effort] :squirrel)))
  (is (report/answerable? (get-in (assoc-in valid-report [:questions 0 :directions 0 :effort] :squirrel)
                                  [:questions 0 :directions]))
      "and it stays pickable — the choice is recorded and /continue-ticket sizes
       it when it writes the design record, which is what :squirrel has always meant"))

(deftest a-report-may-not-be-written-with-more-branches-than-the-authoring-cap
  (let [dir (get-in valid-report [:questions 0 :directions 0])
        n   report/authoring-branch-cap]
    (is (report/validate (assoc-in valid-report [:questions 0 :directions] (vec (repeat n dir)))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate (assoc-in valid-report [:questions 0 :directions] (vec (repeat (inc n) dir)))))
        "a question with seven branches is a conversation, not a question with an
         answer — and that is a judgement about what may be WRITTEN")))

(deftest the-authoring-cap-does-not-reach-back-into-stored-reports
  ;; The conflation this pair was split to end. Holding one number for both meant
  ;; a tightening of the authoring rule silently made already-written records
  ;; unanswerable, with their branches still described on the card and no button
  ;; under any of them — which is exactly the failure that shipped.
  (let [dir   (first (:directions valid-report))
        overs (vec (repeat (inc report/authoring-branch-cap) dir))]
    (is (report/parse-event :triage (assoc valid-report :directions overs))
        "a report written before the cap still reads")
    (is (report/answerable? overs)
        "and is still answerable — there are letters enough to reach every branch")))

(deftest answerable?-asks-only-whether-every-branch-has-a-letter
  (let [dir (first (:directions valid-report))]
    (is (report/answerable? [dir]))
    (is (report/answerable? []))
    (is (report/answerable? (vec (repeat (count report/option-letters) dir))))
    (is (not (report/answerable? (vec (repeat (inc (count report/option-letters)) dir))))
        "past the alphabet the card would letter some and leave the rest described
         and unpickable, so it letters none of them")))

(deftest effort-label-spells-out-the-joker
  (is (= "M" (report/effort-label :M)))
  (is (= "size deferred" (report/effort-label :squirrel))
      ":squirrel is nido jargon, and a reader of a ticket has no reason to know it"))

(deftest report->markdown-implementation-plan-has-headings
  (let [md (report/report->markdown valid-plan)]
    (is (str/includes? md "Implementation plan"))
    (is (str/includes? md "Round once on the order total"))
    (is (str/includes? md "Steps"))
    (is (str/includes? md "fix the calc"))))

(deftest a-blocker-s-stop-is-a-dialog-or-a-dead-turn
  (doseq [kind [:dialog :dead-turn]]
    (let [b (assoc valid-blocker :stop {:kind kind :session "worker" :since "2026-11-17T09:39:34Z"})]
      (is (= b (report/validate-event :blocker b)) (str kind))))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :blocker (assoc valid-blocker :stop {:kind :stall :session "worker"
                                                                           :since "2026-11-17T09:39:34Z"})))
      "a stop of any other kind is refused"))

(deftest report->markdown-completed-blocker-pr
  (is (str/includes? (report/report->markdown valid-completed) "Artifacts"))
  (is (str/includes? (report/report->markdown valid-completed) "org/repo#42"))
  (is (str/includes? (report/report->markdown valid-blocker) "Needs"))
  (is (str/includes? (report/report->markdown valid-blocker) "Can ops send the Stripe test key?"))
  (is (str/includes? (report/report->markdown valid-pr) "Fix rounding")))

(deftest report-title-per-event
  (is (= "Round once on the order total" (report/report-title valid-plan)))
  (is (= "Shipped the fix." (report/report-title valid-completed)))
  (is (= "Can ops send the Stripe test key?" (report/report-title valid-blocker)))
  (is (nil? (report/report-title valid-report)) "triage falls through to (:title) at the call site")
  (is (nil? (report/report-title valid-pr))      "pr-opened falls through to (:title) at the call site"))

(deftest entry-payload-validates-typed-and-passes-markdown
  (let [[ext payload] (report/entry-payload :implementation-plan (pr-str valid-plan))]
    (is (= "edn" ext))
    (is (str/includes? payload ":implementation-plan"))
    (is (str/includes? payload "Round once on the order total")))
  (let [[ext payload] (report/entry-payload :note "# free\nform")]
    (is (= "md" ext))
    (is (= "# free\nform" payload))))

(deftest entry-payload-rejects-malformed-typed
  (is (thrown? clojure.lang.ExceptionInfo (report/entry-payload :blocker "not-an-edn-map"))))

(deftest validate-merged-and-ship-submitted
  (let [merged {:format :merged :pr "org/repo#42" :url "https://gh/42"
                :title "Fix rounding" :merged-at "2026-08-20T10:00:00Z"}]
    (is (= merged (report/validate-event :merged merged)))
    (is (= (dissoc merged :merged-at) (report/validate-event :merged (dissoc merged :merged-at)))
        ":merged-at is optional — gh can report it nil")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :merged (dissoc merged :pr)))
        "a landing names what it landed as — a pull request or a commit")
    (let [landed (-> merged (dissoc :pr :merged-at) (assoc :commit "0123abc"))]
      (is (= landed (report/validate-event :merged landed))
          "a landing with no pull request names the commit main was fast-forwarded to")
      (is (thrown? clojure.lang.ExceptionInfo
                   (report/validate-event :merged (assoc landed :pr "org/repo#42")))
          "and never both")))
  (let [ship {:format :ship-submitted :session "impl-br-42"}]
    (is (= ship (report/validate-event :ship-submitted ship)))))

(deftest merged-and-ship-submitted-render
  (let [md (report/report->markdown {:format :merged :pr "org/repo#42" :url "https://gh/42"
                                     :title "Fix rounding" :merged-at "2026-08-20T10:00:00Z"})]
    (is (str/includes? md "# Merged"))
    (is (str/includes? md "org/repo#42")))
  (is (str/includes? (report/report->markdown {:format :merged :commit "0123abc" :url "u" :title "t"})
                     "`0123abc`")
      "a landing with no pull request shows the commit it landed as")
  ;; :merged carries a usable :title, so report-title leaves it to the caller;
  ;; :ship-submitted carries none, so it must name itself in the index.
  (is (nil? (report/report-title {:format :merged :pr "org/repo#42" :url "u" :title "t"})))
  (is (= "Ship submitted" (report/report-title {:format :ship-submitted :session "s"}))))

(deftest a-landing-step-carries-its-own-fields
  (let [q {:format :landing :step :queued :pr "org/repo#42" :event-id "AQE_1" :event-at "2026-11-24T10:00:00Z"}]
    (is (= q (report/validate-event :landing q)))
    (is (= (assoc q :step :ejected :reason "CI failed")
           (report/validate-event :landing (assoc q :step :ejected :reason "CI failed"))))
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :landing (dissoc q :event-id)))
        "a queue step names the GitHub event it was read from")
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :landing (assoc q :step :granted)))
        "the grant is the core's, never a ledger step"))
  (let [s {:format :landing :step :submitted :pr "org/repo#42" :via :queue}]
    (is (= s (report/validate-event :landing s)))
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :landing (dissoc s :via))))
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :landing (assoc s :words "x")))
        "each step is closed over its own fields"))
  (is (= {:format :landing :step :refused :pr "org/repo#42" :words "checks failing"}
         (report/validate-event :landing {:format :landing :step :refused :pr "org/repo#42" :words "checks failing"}))))

(deftest a-landing-step-renders
  (is (str/includes? (report/report->markdown {:format :landing :step :ejected :pr "org/repo#42"
                                               :event-id "E" :event-at "t" :reason "CI failed"})
                     "ejected from the merge queue (CI failed)"))
  (is (= "Landing: Submitted `org/repo#42` to its merge queue"
         (report/report-title {:format :landing :step :submitted :pr "org/repo#42" :via :queue}))))

(deftest entry-payload-accepts-pr-opened
  (let [edn (pr-str {:format :pr-opened
                     :url "https://github.com/brian-study/brian/pull/412"
                     :title "fix(ui): firefox modal close"
                     :summary "Draft PR for BR-4659."})
        [ext payload] (report/entry-payload :pr-opened edn)]
    (is (= "edn" ext))
    (is (= :pr-opened (:format (edn/read-string payload))))))

(deftest entry-payload-accepts-implementation-plan
  (let [edn (pr-str {:format :implementation-plan
                     :summary "Guard the close handler against a nil node."
                     :direction "Null-check in close-modal!"
                     :effort :S
                     :steps ["repro test" "guard" "regression test"]})
        [ext _] (report/entry-payload :implementation-plan edn)]
    (is (= "edn" ext))))

(deftest entry-payload-accepts-implementation-completed
  (let [edn (pr-str {:format :implementation-completed
                     :summary "Fixed; CI green; on the merge queue."
                     :artifacts [{:kind :pr :ref "brian-study/brian#412"
                                  :url "https://github.com/brian-study/brian/pull/412"}]})
        [ext _] (report/entry-payload :implementation-completed edn)]
    (is (= "edn" ext))))

(deftest entry-payload-accepts-blocker
  (let [edn (pr-str {:format :blocker
                     :summary "Root cause is in the statechart, not the UI."
                     :needs "Should the scope widen, or the ticket be re-triaged?" :after "The work resumes once you answer."})
        [ext _] (report/entry-payload :blocker edn)]
    (is (= "edn" ext))))

(def ^:private valid-review
  {:format :review-report
   :status :converged
   :base "main"
   :base-rev "a1b2c3d"
   :rounds 2
   :fix-attempts 3
   :defects-settled 2
   :findings-remaining 0
   :targets-reviewed 3
   :targets-skipped 5
   :report-path "/Users/x/.nido/runs/review-abc/report.json"})

;; A :review entry as it was written while the dispatch count was called
;; `:findings-fixed` — the shape of every review the loop recorded before the
;; rename.
(def ^:private pre-settled-review
  (-> valid-review
      (dissoc :fix-attempts :defects-settled :targets-reviewed :targets-skipped)
      (assoc :findings-fixed 3)))

(deftest validate-event-accepts-review
  (is (= valid-review (report/validate-event :review valid-review))))

(deftest validate-event-rejects-bad-review-status
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :review (assoc valid-review :status :bogus)))))

(deftest validate-event-rejects-review-extra-key
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :review (assoc valid-review :extra 1)))))

(deftest review-allows-nil-base-rev-and-report-path
  (is (report/validate-event :review (assoc valid-review :base-rev nil :report-path nil))))

(deftest a-review-written-before-the-rename-still-reads
  (is (= pre-settled-review (report/parse-event :review pre-settled-review))
      "every review the loop has ever recorded is in this shape; a read contract
       that refuses it deletes the run history of every branch from the panes")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :review pre-settled-review))
      "readable is not writable — a new entry must carry the count that says
       what the run removed"))

(deftest a-review-entry-splits-out-what-the-loop-made
  (let [e (assoc valid-review :defects-introduced 1)]
    (is (= e (report/validate-event :review e)))
    (is (str/includes? (report/report->markdown e)
                       "2 defects settled (1 made by the loop's own repairs; 3 repairs dispatched)")
        "a settled defect a fixer created is the loop's cost, not its yield")))

(deftest report->markdown-review-has-verdict-and-counts
  (let [md (report/report->markdown valid-review)]
    (is (str/includes? md "Review"))
    (is (str/includes? md "converged"))
    (is (str/includes? md "2 defects settled")
        "what the run removed leads; it is what a reader takes the headline to mean")
    (is (str/includes? md "3 repairs dispatched")
        "the work dispatched is kept, in parentheses, because it is what the
         remainder count overlaps")
    (is (str/includes? md "3 of 8 targets read this run")
        "a clean verdict over three of eight targets is mostly a memory, and the
         entry is where that has to survive the run dir being reclaimed")
    (is (str/includes? md "bb nido:runs:show review-abc :json true")
        "an entry from before entries named their loop is pointed at the loop by the run id in
         its path's name")
    (is (not (str/includes? md "report.json")) "and never at the file")
    (is (str/includes? (report/report->markdown (-> valid-review (dissoc :report-path)
                                                    (assoc :run-id "review-new")))
                       "bb nido:runs:show review-new :json true"))))

(deftest report->markdown-review-says-when-the-whole-stack-was-read
  (is (str/includes? (report/report->markdown
                      (assoc valid-review :targets-reviewed 4 :targets-skipped 0))
                     "all 4 targets read this run")
      "0 skipped is a claim worth making, not a number worth hiding"))

(deftest report->markdown-review-from-before-the-rename-invents-nothing
  (let [md (report/report->markdown pre-settled-review)]
    (is (str/includes? md "3 dispatched")
        "the old entry holds a dispatch count and nothing else; rendering it as
         defects settled would be the reader asserting what the record does not say")
    (is (not (str/includes? md "settled")))
    (is (not (str/includes? md "targets read this run")))))

(deftest report-title-review
  (is (= "Review: converged" (report/report-title valid-review))))

(deftest entry-payload-accepts-review
  (let [[ext payload] (report/entry-payload :review (pr-str valid-review))]
    (is (= "edn" ext))
    (is (= :review-report (:format (edn/read-string payload))))))

(def ^:private a-product
  "A conclusion every fixture proposal carries, so the write contract accepts it."
  {:where           "The pricing page, on a phone."
   :what-happens    "The logo is missing from the header."
   :expected        "The logo shows as it does on a desktop."
   :who-is-affected "Every visitor on a phone."})

(def ^:private valid-proposed-ticket
  {:format :proposed-ticket
   :app-domain "Misc"
   :product a-product
   :title "Logo bug on the pricing page"
   :ticket-type "bug"
   :priority "2 - Should"
   :source-url "https://myco.slack.com/archives/C123/p456"
   :problem "The logo disappears on mobile Safari."
   :root-cause "A media query hides the header on narrow viewports."
   :fix "Scope the media query to exclude the logo. header.css:42."
   :watch-out "src/order.clj:88 — grounded here"})

(deftest validate-event-accepts-proposed-ticket
  (is (= valid-proposed-ticket (report/validate-event :proposed-ticket valid-proposed-ticket))))

(deftest validate-event-accepts-proposed-ticket-without-optional-keys
  (let [minimal (dissoc valid-proposed-ticket :priority :watch-out)]
    (is (= minimal (report/validate-event :proposed-ticket minimal)))))

(deftest validate-event-accepts-proposed-ticket-with-nil-priority-and-watch-out
  (is (report/validate-event :proposed-ticket
        (assoc valid-proposed-ticket :priority nil :watch-out nil))))

(deftest validate-event-rejects-proposed-ticket-missing-required-key
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :proposed-ticket (dissoc valid-proposed-ticket :source-url)))))

(deftest validate-event-rejects-proposed-ticket-extra-key
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :proposed-ticket (assoc valid-proposed-ticket :extra 1)))))

(deftest validate-event-rejects-proposed-ticket-wrong-format-tag
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :proposed-ticket (assoc valid-proposed-ticket :format :triage-report)))))

(deftest entry-payload-accepts-proposed-ticket
  (let [[ext payload] (report/entry-payload :proposed-ticket (pr-str valid-proposed-ticket))]
    (is (= "edn" ext))
    (is (= :proposed-ticket (:format (edn/read-string payload))))))

;; ── how a proposal concludes ────────────────────────────────────────────────

(deftest proposed-ticket-concludes-exactly-one-way
  (let [bare (dissoc valid-proposed-ticket :product :app-domain)]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :proposed-ticket bare))
        "a proposal must conclude")
    (is (report/validate-event :proposed-ticket (assoc bare :doubt "Works as designed.")))
    (is (thrown? clojure.lang.ExceptionInfo
          (report/validate-event :proposed-ticket (assoc valid-proposed-ticket :doubt "x")))
        "not both")
    (is (thrown? clojure.lang.ExceptionInfo
          (report/validate-event :proposed-ticket (dissoc valid-proposed-ticket :app-domain)))
        "a ticket says which app domain it concerns")
    (is (thrown? clojure.lang.ExceptionInfo
          (report/validate-event :proposed-ticket (assoc bare :doubt "x" :app-domain "Misc")))
        "a doubt files nothing, so it has no app domain")))

(deftest product-text-refuses-code-references
  (doseq [bad ["see `header`" "fix in header.css" "the bug is at header.clj:42" "views/header:12"]]
    (is (thrown? clojure.lang.ExceptionInfo
          (report/validate-event :proposed-ticket
            (assoc-in valid-proposed-ticket [:product :what-happens] bad)))
        bad))
  (doseq [ok ["It breaks at 10:30 every morning." "Version 2.4 shows it too." "Step 1: open the page."]]
    (is (report/validate-event :proposed-ticket
          (assoc-in valid-proposed-ticket [:product :what-happens] ok))
        ok)))

(deftest a-proposal-written-before-conclusions-still-reads
  (let [old (dissoc valid-proposed-ticket :product :app-domain)]
    (is (= old (report/parse-event :proposed-ticket old)))))

(deftest product-page-carries-sections-and-the-source-not-properties
  (let [page (report/product-page (assoc valid-proposed-ticket
                                         :product (assoc a-product :steps ["Open the page."])))]
    (is (= "🐞" (:icon page)))
    (is (= ["Where" "What happens" "Expected" "Steps to reproduce" "Who is affected"]
           (map :heading (:sections page))))
    (is (= {:text "Reported in Slack" :url "https://myco.slack.com/archives/C123/p456"} (:link page)))
    (is (not (str/includes? (pr-str page) "2 - Should")) "priority is a property, not body text")
    (is (not (str/includes? (pr-str page) "media query")) "the cause stays out of the page")))

(deftest gate-card-shows-both-texts
  (let [md (report/report->markdown valid-proposed-ticket)]
    (is (str/includes? md "## Ticket text"))
    (is (str/includes? md "The logo is missing from the header."))
    (is (str/includes? md "## Technical analysis"))
    (is (str/includes? md "**Root cause**")))
  (let [md (report/report->markdown (-> valid-proposed-ticket (dissoc :product :app-domain)
                                        (assoc :doubt "Works as designed.")))]
    (is (str/includes? md "## Doubt"))
    (is (not (str/includes? md "## Ticket text")))))

(deftest slack-mention-resolves-through-the-owner-map
  (is (= "<@U08720YNAT1>" (report/slack-mention :jaap))))

(deftest report->markdown-proposed-ticket-has-title-and-source
  (let [md (report/report->markdown valid-proposed-ticket)]
    (is (str/includes? md "Logo bug on the pricing page"))
    (is (str/includes? md "bug"))
    (is (str/includes? md "https://myco.slack.com/archives/C123/p456"))
    (is (str/includes? md "disappears on mobile Safari"))))

(def ^:private compact-proposal
  {:format :proposed-ticket
   :title "Restore active-students count on admin courses tab"
   :ticket-type "bug" :priority "2 - Should"
   :source-url "https://slack/x"
   :problem "Admin courses tab lost the per-course active-students count."
   :root-cause "Collateral from PR #3802 (bea3fac); verified live in REPL."
   :fix "Restore the column on the admin tab only. courses.clj:913, admin.clj:684."
   :watch-out "Confirm the reporter means the admin tab, not the Org detail page."
   :app-domain "Backend"
   :product a-product})

(deftest proposed-ticket-compact-schema
  (is (= compact-proposal (report/validate-event :proposed-ticket compact-proposal)))
  ;; optional fields absent is fine
  (is (report/validate-event :proposed-ticket (dissoc compact-proposal :priority :watch-out)))
  ;; missing a required field is rejected
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket (dissoc compact-proposal :root-cause))))
  ;; the old essay key is rejected (closed schema)
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket (assoc compact-proposal :description "essay")))))

(deftest proposed-ticket-compact-markdown
  (let [md (report/report->markdown compact-proposal)]
    (is (str/includes? md "Restore active-students count on admin courses tab"))
    (is (str/includes? md "**Problem**"))
    (is (str/includes? md "**Root cause**"))
    (is (str/includes? md "**Fix**"))
    (is (str/includes? md "**Watch out**"))
    (is (str/includes? md "2 - Should")))
  ;; Watch-out line omitted when nil; Priority clause omitted when nil
  (let [md (report/report->markdown (dissoc compact-proposal :watch-out :priority))]
    (is (not (str/includes? md "**Watch out**")))
    (is (not (str/includes? md "Priority")))))

(def ^:private improvement-proposal
  {:format :proposed-ticket
   :title "Bulk-export button on the admin courses tab"
   :ticket-type "improvement" :priority "3 - Could"
   :source-url "https://slack/x"
   :request "No way to export the admin courses list; staff copy rows by hand."
   :proposed-change "Add an Export CSV toolbar action reusing export/csv. admin.clj:684, handlers/export.clj:20."
   :rationale "Recurring manual toil for ops; data + CSV helper already exist."
   :watch-out "Confirm filtered view vs all courses."
   :app-domain "Backend"
   :product {:where     "The admin courses tab, as staff."
             :today     "Staff copy course rows into a spreadsheet by hand."
             :asked-for "One button that exports the listed courses as a spreadsheet."
             :why       "Saves operations staff a recurring manual chore."}})

(deftest proposed-ticket-multi-schema-dispatches-on-type
  ;; improvement validates against ChangeProposal
  (is (= improvement-proposal (report/validate-event :proposed-ticket improvement-proposal)))
  (is (report/validate-event :proposed-ticket (dissoc improvement-proposal :priority :watch-out)))
  ;; bug still validates (compact-proposal defined earlier in this file)
  (is (= compact-proposal (report/validate-event :proposed-ticket compact-proposal)))
  ;; wrong body for the type is rejected: bug fields under "improvement"
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket
          (assoc compact-proposal :ticket-type "improvement"))))
  ;; improvement fields under "bug" is rejected
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket
          (assoc improvement-proposal :ticket-type "bug"))))
  ;; an unlisted type (no default) is rejected
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket (assoc improvement-proposal :ticket-type "chore"))))
  ;; a required change field missing is rejected
  (is (thrown? clojure.lang.ExceptionInfo
        (report/validate-event :proposed-ticket (dissoc improvement-proposal :rationale)))))

(deftest an-improvement-is-written-with-its-own-product-sections
  (let [bug-shaped (assoc improvement-proposal :product a-product)]
    (testing "an improvement may not be written with the bug's sections"
      (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :proposed-ticket bug-shaped))))
    (testing "but one written that way before still reads, alone or in a thread's verdict"
      (is (= bug-shaped (report/parse-event :proposed-ticket bug-shaped)))
      (let [verdict {:format :proposed-tickets :title "t" :source-url "https://slack/x"
                     :tickets [{:key "export" :ticket bug-shaped}]}]
        (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :proposed-tickets verdict)))
        (is (= verdict (report/parse-event :proposed-tickets verdict)))))
    (testing "a bug may not carry the improvement's sections"
      (is (thrown? clojure.lang.ExceptionInfo
            (report/validate-event :proposed-ticket
              (assoc compact-proposal :product (:product improvement-proposal))))))))

(deftest an-improvement-page-reads-as-a-request
  (let [page (report/product-page improvement-proposal)]
    (is (= "Improvement request" (:title page)))
    (is (= ["Where" "How it works today" "What's asked for" "Why it matters"]
           (map :heading (:sections page)))))
  (testing "an improvement filed before it had its own sections renders as written"
    (is (= ["Where" "What happens" "Expected" "Who is affected"]
           (map :heading (report/product-sections (assoc improvement-proposal :product a-product))))))
  (is (= ["Where" "What happens" "Expected" "Who is affected"]
         (map :heading (:sections (report/product-page compact-proposal))))))

(deftest proposed-ticket-improvement-markdown
  (let [md (report/report->markdown improvement-proposal)]
    (is (str/includes? md "Bulk-export button on the admin courses tab"))
    (is (str/includes? md "**Request**"))
    (is (str/includes? md "**Proposed change**"))
    (is (str/includes? md "**Rationale**"))
    (is (str/includes? md "**Watch out**"))
    (is (str/includes? md "3 - Could"))
    (is (not (str/includes? md "**Root cause**"))))
  ;; bug still renders the bug card (regression guard)
  (let [md (report/report->markdown compact-proposal)]
    (is (str/includes? md "**Root cause**"))
    (is (not (str/includes? md "**Request**")))))

(def ^:private shallow-report
  {:format :triage-report :ticket-key "BR-8" :determination :needs-info
   :title "Login loops on SSO" :summary "Looks like auth — Eric's area; not investigated."
   :confidence {:level :low :reason "routed without root-causing"}
   :routing {:owner :eric :app-domain "Backend" :depth :shallow}
   :questions [] :notion-writes nil :trail []})

(deftest validate-accepts-a-shallow-routed-report
  (is (= shallow-report (report/validate shallow-report))))

(deftest validate-accepts-nil-routing-for-slack
  (is (report/validate (assoc valid-report :routing nil :notion-writes nil :questions []))))

(deftest validate-rejects-bad-owner
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate (assoc-in valid-report [:routing :owner] :bob)))))

(deftest validate-rejects-bad-app-domain
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate (assoc-in valid-report [:routing :app-domain] "Mobile")))))

(deftest report->markdown-deep-shows-routing
  (is (str/includes? (report/report->markdown valid-report) "Routing:")))

(deftest report->markdown-shallow-has-routing-no-directions-no-writes
  (let [md (report/report->markdown shallow-report)]
    (is (str/includes? md "Routing:"))
    (is (str/includes? md "Eric"))
    (is (str/includes? md "Backend"))
    (is (not (str/includes? md "Solution directions")) "shallow omits the directions section")
    (is (not (str/includes? md "Proposed Notion writes")) "shallow has no notion-writes")))

(deftest owner->user-id-covers-the-owner-enum
  (doseq [o [:ataberk :eric :jaap]]
    (is (string? (report/owner->user-id o)) (str o " maps to a user-id"))
    (is (not (clojure.string/blank? (report/owner->user-id o)))))
  (is (= "955b4c25-7bce-4ca2-ab5e-d99acbcd423a" (report/owner->user-id :eric))))

;; ── Baseline ────────────────────────────────────────────────────────────────
;; The area's design as it IS, authored before the change design and independent
;; of it. The schema's job is to keep it descriptive: every field has to be
;; fillable without knowing the change, which is what stops the inference being
;; bent toward the fix someone already has in mind.

(def ^:private valid-baseline
  {:format       :baseline
   ;; The goal this survey was scoped FOR. Required to write and absent from the
   ;; pre-intent read shape, so a baseline written before the citation still reads.
   :intent       {:seq 1}
   :area         "order totalling — calc, the aggregate, and the invoice reader"
   :bounded-by   "everything that reads or writes a money amount on an order; the
                  render layer is out, it only formats what it is handed"
   :shape        "Line items hold exact amounts; the order aggregate is the only
                  thing that sums them; invoices read the aggregate, never lines."
   :model
   {:elements [{:id "mod-calc" :sort :module
                :hides "how a money amount is represented and rounded"
                :interface "exact amounts in, exact amounts out"}
               {:id "mod-the-order-aggregate" :sort :module
                :hides "the order in which lines are summed"
                :interface "an order's total"}
               {:id "mod-the-invoice-reader" :sort :module
                :hides "the invoice document's layout"
                :interface "renders a total it is handed"}]
    :claims   [{:id "c1" :about ["mod-calc"]
                :statement "a line item's amount is never rounded in place"
                :falsified-by "a write path that stores a rounded amount back onto a line"
                :evidence {:by :round}
                :readings [{:lens :tarpit/state :verdict :essential
                            :because "the amount a customer was charged cannot be recomputed"}]
                :read-at ["src/order/calc.clj:41"]}
               {:id "c2" :about ["mod-the-order-aggregate" "mod-the-invoice-reader"]
                :statement "the aggregate is the only summing path"
                :falsified-by "a caller outside the aggregate that reads lines and sums them"
                :evidence {:by :round}
                :readings [{:lens :parnas/dependency :verdict :on-interface
                            :because "the invoice reader takes the total; nothing reads lines"}]
                :read-at ["src/order/aggregate.clj:12" "src/order/invoice.clj:88"]
                :drift "invoice.clj re-sums defensively — copied, never decided"}
               {:id "c3" :about ["mod-the-order-aggregate"]
                :statement "an order total is derived, never stored"
                :falsified-by "a column or cache holding a total that is edited independently"
                :evidence {:by :round}
                :readings [{:lens :tarpit/state :verdict :derived
                            :because "computable from the lines by summation"}]}
               {:id "composition"
                :about ["mod-calc" "mod-the-order-aggregate" "mod-the-invoice-reader"]
                :statement "The aggregate is the only reader of lines and the only writer of
                            a total; the invoice reader consumes that total. One summing
                            path exists because only one module can see the lines."
                :falsified-by "a module other than the aggregate that reads lines or writes a total"
                :evidence {:by :round}}]}
   :extension-points [{:at "the aggregate's reducer"
                       :how "a new money kind adds a case; nothing else changes"}]
   :governing    ["two registers of data — values in motion vs state at rest"]
   :drift        ["most of this area parses at the DB edge; order/invoice re-parses"]
   :read         ["src/order/calc.clj" "src/order/aggregate.clj" "src/order/invoice.clj"]
   :unknowns     ["whether the legacy CSV importer bypasses the aggregate"]
   ;; No stratum is declared over this area; a baseline says so rather than leaving it unsaid.
   :strata       []})

(def ^:private survey-baseline
  "`valid-baseline` as the survey shape wrote it: modules, a composition and load-bearing
   properties where the model is. Refused on write and read through BaselineAny, so it is what the
   tests of reading and rendering that era's records use."
  (-> valid-baseline
      (dissoc :model :strata)
      (assoc :modules      [{:id "mod-calc" :module "calc"
                             :hides "how a money amount is represented and rounded"
                             :interface "exact amounts in, exact amounts out"}
                            {:id "mod-the-order-aggregate" :module "the order aggregate"
                             :hides "the order in which lines are summed"
                             :interface "an order's total"}
                            {:id "mod-the-invoice-reader" :module "the invoice reader"
                             :hides "the invoice document's layout"
                             :interface "renders a total it is handed"}]
             :composition  "The aggregate is the only reader of lines and the only writer of
                            a total; the invoice reader consumes that total. One summing
                            path exists because only one module can see the lines."
             :load-bearing [{:id "c1" :property "a line item's amount is never rounded in place"
                             :falsified-by "a write path that stores a rounded amount back onto a line"
                             :readings [{:lens :tarpit/state :verdict :essential
                                         :because "the amount a customer was charged cannot be recomputed"}]
                             :evidence ["src/order/calc.clj:41"]}
                            {:id "c2" :property "the aggregate is the only summing path"
                             :falsified-by "a caller outside the aggregate that reads lines and sums them"
                             :readings [{:lens :parnas/dependency :verdict :on-interface
                                         :because "the invoice reader takes the total; nothing reads lines"}]
                             :evidence ["src/order/aggregate.clj:12" "src/order/invoice.clj:88"]
                             :drift    "invoice.clj re-sums defensively — copied, never decided"}
                            {:id "c3" :property "an order total is derived, never stored"
                             :falsified-by "a column or cache holding a total that is edited independently"
                             :readings [{:lens :tarpit/state :verdict :derived
                                         :because "computable from the lines by summation"}]}])))

(deftest validate-event-accepts-a-baseline
  (is (= valid-baseline (report/validate-event :baseline valid-baseline)))
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline survey-baseline))
      "the survey shape reads and is never written"))

;; ── the shared model ────────────────────────────────────────────────────────

(def ^:private model-baseline
  "A smaller model over `valid-baseline`'s area: elements named by their canvas identity, and one
   claim checked by named tests rather than by a round."
  (-> valid-baseline
      (assoc :model
             {:elements [{:id "canvas.order/calc" :sort :module
                          :hides "how a money amount is represented and rounded"
                          :interface "exact amounts in, exact amounts out"}
                         {:id "canvas.order/aggregate" :sort :module
                          :hides "the order in which lines are summed"
                          :interface "an order's total"}]
              :claims   [{:id "c1" :about ["canvas.order/calc"]
                          :statement "a line item's amount is never rounded in place"
                          :falsified-by "a write path that stores a rounded amount back onto a line"
                          :evidence {:by :round}
                          :read-at ["src/order/calc.clj:41"]}
                         {:id "c2" :about ["canvas.order/aggregate"]
                          :statement "the aggregate is the only summing path"
                          :falsified-by "a caller outside the aggregate that reads lines and sums them"
                          :evidence {:by :test :tests ["order.aggregate-test/one-summing-path"]}}]})))

(defn- refused? [kind record]
  (try (report/validate-event kind record) false
       (catch clojure.lang.ExceptionInfo _ true)))

(deftest a-baseline-may-be-written-in-the-shared-model
  (is (= model-baseline (report/validate-event :baseline model-baseline)))
  (is (= model-baseline (dissoc (report/parse-event :baseline model-baseline) :seq :at))
      "and it reads back as written"))

(deftest a-claim-is-about-something-the-model-declares
  (is (refused? :baseline (assoc-in model-baseline [:model :claims 0 :about] []))
      "a claim about nothing is prose")
  (is (refused? :baseline (assoc-in model-baseline [:model :claims 0 :about] ["canvas.order/nowhere"]))
      "a claim about an element the model does not list names nothing"))

(deftest claim-and-element-ids-are-unique-within-a-model
  (is (refused? :baseline (assoc-in model-baseline [:model :claims 1 :id] "c1")))
  (is (refused? :baseline (assoc-in model-baseline [:model :elements 1 :id] "canvas.order/calc"))))

(deftest a-role-recorded-without-players-still-reads
  ;; The rule that a role names its players is a tightening, so it binds what is written from here on
  ;; and never what a ledger already holds.
  (let [older (update-in model-baseline [:model :elements] conj {:id "canvas.order/summers" :sort :role})]
    (is (refused? :baseline older) "it is refused on write")
    (is (= older (dissoc (report/parse-event :baseline older) :seq :at))
        "and a record written before membership was authored reads as it was written")))

(deftest a-role-names-who-plays-it
  (let [with-role #(update-in model-baseline [:model :elements] conj
                              (merge {:id "canvas.order/summers" :sort :role} %))]
    (is (not (refused? :baseline (with-role {:plays ["canvas.order/aggregate"]}))))
    (is (str/includes? (report/report->markdown (assoc (with-role {:plays ["canvas.order/aggregate"]})
                                                       :format :baseline))
                       "`canvas.order/summers` *(role)* played by `canvas.order/aggregate`")
        "and the ledger shows who plays it")
    (is (refused? :baseline (with-role {}))
        "a role with no players binds a claim about it to nothing")
    (is (refused? :baseline (with-role {:plays ["canvas.order/nowhere"]}))
        "a player the model does not list names nothing")
    (is (refused? :baseline (-> (with-role {:plays ["canvas.order/aggregate"]})
                                (update-in [:model :elements] conj
                                           {:id "canvas.order/other" :sort :role
                                            :plays ["canvas.order/summers"]})))
        "a role is played by modules, operations or kinds, never by another role")
    (is (refused? :baseline (assoc-in model-baseline [:model :elements 0 :plays] ["canvas.order/aggregate"]))
        "and only a role names players")))

(deftest a-design-says-what-it-removes-and-a-baseline-removes-nothing
  (let [model (:model model-baseline)]
    (is (m/validate report/Model (assoc model :removed {:claims ["gone"]})))
    (is (not (m/validate report/Model (assoc model :removed {:claims ["c1"]})))
        "a model never states an id it also states as removed")
    (is (refused? :baseline (assoc-in model-baseline [:model :removed] {:claims ["gone"]}))
        "a baseline is laid over nothing, so it removes nothing")))

(deftest a-fork-names-its-parent-and-the-design-it-came-from
  (let [a-fork {:format :fork :parent {:ws-id "ws-1" :design {:seq 4}}}
        older  (assoc-in a-fork [:parent :baseline] {:seq 2})]
    (is (= a-fork (report/validate-event :fork a-fork)))
    (is (refused? :fork (update a-fork :parent dissoc :design)) "a fork names the design it came from")
    (is (refused? :fork older) "a fork no longer cites a baseline")
    (is (= older (report/parse-event :fork older)) "and one that did still reads"))
  (is (not (refused? :baseline (assoc model-baseline :fork {:seq 2})))))

(deftest evidence-names-what-checks-the-claim
  (is (refused? :baseline (assoc-in model-baseline [:model :claims 0 :evidence] {:by :test}))
      "a claim covered by tests names them")
  (is (refused? :baseline (assoc-in model-baseline [:model :claims 0 :evidence] {:by :law}))
      "a claim checked by a law names it")
  (is (not (refused? :baseline (assoc-in model-baseline [:model :claims 0 :evidence]
                                         {:by :law :law ":correspondence/module-ambiguous"})))))

(deftest a-model-baseline-states-its-structure-once
  (testing "the survey shape's structural fields are refused beside a model, so a module or a
            property cannot be stated twice and come to disagree"
    (is (refused? :baseline (assoc model-baseline :load-bearing (:load-bearing survey-baseline))))
    (is (refused? :baseline (assoc model-baseline :modules (:modules survey-baseline))))
    (is (refused? :baseline (assoc model-baseline :composition "the aggregate sums")))))

(deftest baseline-requires-at-least-one-load-bearing-property
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc-in valid-baseline [:model :claims] [])))
      "a baseline naming nothing load-bearing cannot answer whether a defect is
       implementation or design — which is the only reason it exists"))

(deftest baseline-requires-a-counterexample-for-every-load-bearing-property
  ;; The anti-theatre rule, moved. A required file:line meant only claims WITH a
  ;; coordinate could be made, which excluded every claim about the decomposition
  ;; — a composition property is true of no single line — and admitted
  ;; implementation archaeology in their place.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in valid-baseline [:model :claims]
                                    [{:id "c4" :about ["mod-calc"] :statement "totals are exact"
                                      :evidence {:by :round}}])))
      "a property nothing could refute is a guess"))

;; ── Readings — borrowed perspectives, each with a closed vocabulary ─────────

(defn- with-reading [r]
  (assoc-in valid-baseline [:model :claims]
            [{:id "c5" :about ["mod-calc"] :statement "totals are exact"
              :falsified-by "a rounded total" :evidence {:by :round}
              :readings [r]}]))

(deftest a-reading-must-use-a-verdict-its-own-lens-defines
  ;; The whole point of a closed vocabulary per perspective: `accidental` means
  ;; something in Out of the Tar Pit's view of state and nothing at all in
  ;; Ousterhout's view of a module.
  (is (report/validate-event :baseline
                             (with-reading {:lens :tarpit/state :verdict :accidental
                                            :because "a cache of the line sum"})))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline
                                      (with-reading {:lens :tarpit/state :verdict :shallow
                                                     :because "borrowed from another lens"})))))

(deftest a-verdict-without-a-reason-is-a-label
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline
                                      (with-reading {:lens :tarpit/state :verdict :derived})))))

(deftest a-lens-only-reads-the-subject-it-is-about
  ;; Module depth says nothing about a claim, and state says nothing about a
  ;; module. Attaching either to the wrong subject is refused rather than ignored.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline
                                      (with-reading {:lens :ousterhout/depth :verdict :deep
                                                     :because "wrong subject"}))))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in valid-baseline [:model :elements 0 :readings]
                                    [{:lens :tarpit/state :verdict :essential
                                      :because "wrong subject"}])))))

(deftest a-module-reads-through-its-own-lenses
  (is (report/validate-event
       :baseline (assoc-in valid-baseline [:model :elements 0 :readings]
                           [{:lens :ousterhout/depth :verdict :deep
                             :because "one entry point over all the money rules"}]))))

(deftest readings-are-optional-and-plural
  (is (report/validate-event :baseline valid-baseline))
  (is (report/validate-event
       :baseline (assoc-in valid-baseline [:model :claims]
                           [{:id "c6" :about ["mod-calc"] :statement "p" :falsified-by "q"
                             :evidence {:by :round}
                             :readings [{:lens :tarpit/state :verdict :derived
                                         :because "computable from lines"}
                                        {:lens :parnas/dependency :verdict :on-interface
                                         :because "callers take the total"}]}]))))

(deftest every-registered-lens-declares-what-it-reads-and-where-it-came-from
  (doseq [[lens spec] report/lenses]
    (is (qualified-keyword? lens) "a lens names its source in its namespace")
    (is (contains? #{:claim :module :stratum} (:applies-to spec)))
    (is (string? (:source spec)) (str lens " must say where it was borrowed from"))
    (is (seq (:verdicts spec)) (str lens " must close its vocabulary"))))

(deftest baseline-requires-the-decomposition-and-what-it-buys
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (dissoc valid-baseline :model)))
      ":model is the level this record exists to operate at")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc-in valid-baseline [:model :elements] [])))
      "a baseline with no modules has described an implementation")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc-in valid-baseline [:model :claims] [])))
      "and one with no claims has not said what its elements buy"))

(deftest a-module-must-say-what-it-hides
  ;; A module is what it hides; one that hides nothing is a file, and a survey of files has
  ;; described the implementation. A baseline holds every module it lists to that. An operation, a
  ;; kind and a role hide nothing of their own, and a design names modules without re-describing them.
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in valid-baseline [:model :elements 0]
                                    {:id "mod-calc" :sort :module :interface "amounts"})))
      "a module that hides nothing is a file")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in valid-baseline [:model :elements 0]
                                    {:id "mod-calc" :sort :module :hides "rounding"})))
      "nor is one that says nothing of what the rest may assume of it")
  (is (report/validate-event :design valid-design)
      "a design names the module it is about without re-describing it")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/parse-event
                :baseline (assoc survey-baseline
                                 :modules [{:id "mod-calc" :module "calc" :interface "amounts"}])))
      "and a survey-era record read back is held to the same rule"))

(deftest a-baseline-from-the-kind-era-still-reads
  ;; Its era lasted hours and a record was written in it. A schema tightened
  ;; without a read shape does not error — latest-entry swallows the parse
  ;; failure, so the record stops being there.
  (let [kind-era (assoc (dissoc survey-baseline :intent)
                        :modules (mapv #(dissoc % :id) (:modules survey-baseline))
                        :load-bearing [{:property "the aggregate is the only summing path"
                                        :kind :module-boundary
                                        :falsified-by "an outside caller that sums lines"
                                        :evidence ["src/order/aggregate.clj:12"]}])]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline kind-era))
        "not writable any more")
    (is (= kind-era (report/parse-event :baseline kind-era))
        "but still readable")
    (is (str/includes? (report/report->markdown kind-era)
                       "the aggregate is the only summing path"))))

(deftest a-baseline-from-the-kind-era-still-reads
  ;; Its era lasted hours and a record was written in it — by someone else, on a
  ;; live workstream, minutes before the schema moved under them. A tightening
  ;; without a read shape does not error: latest-entry swallows the parse
  ;; failure, so the record stops being there.
  (let [kind-era (assoc (dissoc survey-baseline :intent)
                        :modules (mapv #(dissoc % :id) (:modules survey-baseline))
                        :load-bearing [{:property "the aggregate is the only summing path"
                                        :kind :module-boundary
                                        :falsified-by "an outside caller that sums lines"
                                        :evidence ["src/order/aggregate.clj:12"]}])]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline kind-era))
        "not writable any more")
    (is (= kind-era (report/parse-event :baseline kind-era))
        "but still readable")
    (is (str/includes? (report/report->markdown kind-era)
                       "the aggregate is the only summing path"))))

(deftest the-four-eras-are-told-apart-by-what-the-record-carries
  (let [pre-intent (dissoc survey-baseline :intent)
        kind-era (assoc (dissoc survey-baseline :intent)
                        :modules (mapv #(dissoc % :id) (:modules survey-baseline))
                        :load-bearing [{:property "p" :kind :derived :falsified-by "q"}])
        legacy   (-> survey-baseline
                     (dissoc :modules :composition :intent)
                     (assoc :load-bearing [{:property "p" :evidence ["src/x.clj:1"]}]))]
    (doseq [[label rec] {"current"    survey-baseline
                         "pre-intent" pre-intent
                         "kind-era"   kind-era
                         "legacy"     legacy}]
      (is (some? (report/parse-event :baseline rec)) (str label " must read")))
    ;; The dispatch order is what this pins: a legacy record has no :intent
    ;; either, so testing for that field before the decomposition would read
    ;; every legacy baseline as merely pre-intent and then fail it.
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline pre-intent))
        "pre-intent reads but no longer writes")))

(deftest a-baseline-written-before-the-level-moved-still-reads
  ;; Entries are immutable, so the question is whether it was valid when written.
  (let [legacy (-> survey-baseline
                   (dissoc :modules :composition :intent)
                   (assoc :load-bearing [{:property "the aggregate is the only summing path"
                                          :evidence ["src/order/aggregate.clj:12"]}]))]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline legacy))
        "not writable any more")
    (is (= legacy (report/parse-event :baseline legacy))
        "but still readable")
    (is (str/includes? (report/report->markdown legacy) "the aggregate is the only summing path"))))

(deftest baseline-requires-what-was-read
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc valid-baseline :read [])))
      "an inference with no sources cannot be checked, only believed"))

(deftest baseline-requires-its-bound
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (dissoc valid-baseline :bounded-by)))
      "scoping is the first claim the record makes, and the guard against both
       reading everything and reading three files"))

(deftest baseline-refuses-to-carry-the-change
  ;; The authoring test, enforced: a field that needs to know the change has
  ;; crossed from `is` to `ought` and belongs on the design record.
  (doseq [k [:effort :invariants :standing :summary :relation]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :baseline (assoc valid-baseline k :anything)))
        (str "closed map rejects " k))))

(deftest report->markdown-baseline-has-its-sections
  (let [md (report/report->markdown survey-baseline)]
    (is (str/includes? md "# Baseline — the current design"))
    (is (str/includes? md "**Area:** order totalling"))
    (is (str/includes? md "*Bounded by:"))
    (is (str/includes? md "**Governed by:** two registers"))
    (is (str/includes? md "## Modules — what each one hides"))
    (is (str/includes? md "**calc** hides how a money amount is represented"))
    (is (str/includes? md "interface: an order's total"))
    (is (str/includes? md "## Composition — how they produce the behaviour"))
    (is (str/includes? md "## Load-bearing"))
    (is (str/includes? md "the aggregate is the only summing path"))
    (is (str/includes? md "falsified by: a caller outside the aggregate"))
    (is (str/includes? md "parnas/dependency → **on-interface** — the invoice reader takes the total"))
    (is (str/includes? md "`src/order/aggregate.clj:12`"))
    (is (str/includes? md "drift from the stance: invoice.clj re-sums"))
    (is (str/includes? md "## Extension points"))
    (is (str/includes? md "## Drift from the stance"))
    (is (str/includes? md "## Not determined"))
    (is (str/includes? md "## Read"))))

(deftest report->markdown-baseline-omits-empty-optional-sections
  (let [md (report/report->markdown
            (dissoc survey-baseline :extension-points :governing :drift :unknowns))]
    (is (str/includes? md "## Load-bearing"))
    (is (not (str/includes? md "**Governed by:**")))
    (is (not (str/includes? md "## Extension points")))
    (is (not (str/includes? md "## Drift from the stance")))
    (is (not (str/includes? md "## Not determined")))
    (is (not (str/includes? md "\n\n\n"))
        "an absent optional leaves no blank hole where its line would have been")))

;; ── Health — what the baseline ran into ───────────────────────────────────────
;; The one field of the baseline that is a judgement rather than a reading, and
;; still an `is`. Its job is to make "leave the place cleaner than you found it"
;; a record rather than a virtue, without letting the baseline start routing.

(def ^:private healthy-baseline
  (assoc valid-baseline
         :health
         [{:id          "invoice-resums"
           :observation "invoice.clj re-sums line items instead of reading the
                         aggregate, so there are two summing paths where the
                         design claims one"
           :axis        :design
           :evidence    ["src/order/invoice.clj:88"]}
          {:id          "csv-importer-untested"
           :observation "the CSV importer writes amounts with no test covering
                         rounding"
           :axis        :implementation
           :evidence    ["src/order/import.clj:14"]
           :invisibly-incomplete? true}]))

(deftest validate-event-accepts-a-baseline-with-health
  (is (= healthy-baseline (report/validate-event :baseline healthy-baseline)))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc survey-baseline :health (:health healthy-baseline))))
      "health does not make the survey shape writable"))

(deftest health-is-optional
  (is (= valid-baseline (report/validate-event :baseline valid-baseline))
      "a baseline that ran into nothing worth recording is legitimate; the smell
       lives in the skill, not in the schema"))

(deftest health-observation-requires-an-axis
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc valid-baseline
                                 :health [{:id "x" :observation "messy"
                                           :evidence ["src/a.clj:1"]}])))
      "design health and implementation health route differently — an
       unaxed observation is the useless 'a bit messy' output"))

(deftest health-observation-requires-evidence
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc valid-baseline
                                 :health [{:id "x" :observation "shaky"
                                           :axis :design :evidence []}])))
      "same rule as a load-bearing property: nothing to point at is a guess"))

(deftest health-observation-rejects-an-unknown-axis
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc valid-baseline
                                 :health [{:id "x" :observation "shaky"
                                           :axis :process
                                           :evidence ["src/a.clj:1"]}])))))

(deftest health-observation-cannot-carry-a-destination
  (doseq [k [:route :destination :spin-out :fix-here]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event
                  :baseline (assoc valid-baseline
                                   :health [{:id "x" :observation "shaky"
                                             :axis :design
                                             :evidence ["src/a.clj:1"]
                                             k :anything}])))
        (str "the baseline never routes — closed map rejects " k))))

(deftest health-ids-must-be-unique-within-a-baseline
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc valid-baseline
                                 :health [{:id "dup" :observation "a" :axis :design
                                           :evidence ["src/a.clj:1"]}
                                          {:id "dup" :observation "b" :axis :design
                                           :evidence ["src/b.clj:1"]}])))
      "a duplicate id makes 'routed exactly once' unanswerable for the design
       record that cites this baseline"))

(deftest report->markdown-baseline-groups-health-by-axis
  (let [md (report/report->markdown healthy-baseline)]
    (is (str/includes? md "## Health — what the baseline ran into"))
    (is (str/includes? md "### Design health"))
    (is (str/includes? md "### Implementation health"))
    (is (str/includes? md "`invoice-resums`"))
    (is (str/includes? md "`src/order/invoice.clj:88`"))
    (is (str/includes? md "invisibly incomplete"))
    (is (< (str/index-of md "### Design health")
           (str/index-of md "### Implementation health"))
        "design health first — it is the half that can change the declared
         relation, so it is what a reader is scanning for")))

(deftest report->markdown-baseline-omits-health-when-absent
  (is (not (str/includes? (report/report->markdown valid-baseline) "## Health"))))

(deftest an-index-title-is-bounded
  ;; first-line is not enough on its own: a paragraph written without newlines
  ;; is one line, and it is the whole paragraph. Every design record in this
  ;; project has a :shape like that.
  (let [long-shape (apply str (repeat 40 "one rounding boundary at the aggregate "))
        t (report/report-title (assoc valid-design :shape long-shape))]
    (is (<= (count t) 110))
    (is (str/ends-with? t "…") "cut is visible, so a reader does not read the
                                truncation as the record being terse"))
  (is (= (report/report-title valid-design)
         (report/report-title valid-design))
      "a short title is returned unchanged")
  (is (not (str/ends-with? (report/report-title valid-design) "…"))))

(deftest baseline-titles-itself-by-area
  (is (= "Baseline: order totalling — calc, the aggregate, and the invoice reader"
         (report/report-title valid-baseline))
      "the ledger index shows what was baselined, not the first line of its shape")
  (is (= "Baseline: order totalling"
         (report/report-title (assoc valid-baseline :area "order totalling\nand its readers")))
      "one line per entry — the index is a table, and :area is prose that wraps"))

(def ^:private valid-intent
  {:format    :intent
   :goal      "Checkout totals match the invoice to the cent."
   :done-when ["a multi-line order's total equals the sum of its invoice lines"
               "no support ticket about a one-cent discrepancy for a full month"]
   :context   "Reported three times this quarter; each was closed as unreproducible."})

(deftest validate-event-accepts-an-intent
  (is (= valid-intent (report/validate-event :intent valid-intent))))

(deftest intent-requires-something-that-would-make-it-done
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :intent (assoc valid-intent :done-when [])))
      "a goal nobody can fail to meet cannot tell an over-serving design from a
       right-sized one, which is the whole job of the goal-served check"))

(deftest intent-refuses-to-carry-the-answer
  (doseq [k [:shape :effort :layers :direction :invariants]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :intent (assoc valid-intent k :anything)))
        (str "a field that needs the change belongs on the design record — " k))))

(deftest report->markdown-intent-has-its-sections
  (let [md (report/report->markdown valid-intent)]
    (is (str/includes? md "# Intent — what this is for"))
    (is (str/includes? md "## Done when"))
    (is (str/includes? md "no support ticket"))
    (is (str/includes? md "## Context"))))

(deftest design-requires-an-intent-citation
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (dissoc valid-design :intent)))
      "the last yardstick that was not written down is now required, the same
       way :baseline is"))

(deftest a-pre-intent-design-is-unwritable-but-still-readable
  (let [pre (dissoc invariants-design :intent)]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design pre))
        "strict on write")
    (is (= pre (report/parse-event :design pre))
        "wide on read — without this era every existing design would fail
         validation, and ws/latest-entry swallows that, so they would not be
         contradicted, they would simply stop being there")))

(deftest all-three-design-eras-read
  (doseq [[label r] {"current"    invariants-design
                     "pre-intent" (dissoc invariants-design :intent)
                     "pre-baseline" legacy-design}]
    (is (= r (report/parse-event :design r)) label)))

;; ── Routes — the other half of "the baseline never routes" ──────────────────
;; The baseline observes and cannot route; the design routes and cannot observe.
;; The schema's job here is the asymmetry: doing the work needs no defence,
;; every form of not-doing-it-here does.

(deftest design-accepts-routes-for-each-destination
  (let [routed (assoc valid-design
                      :routes [{:health-id "a" :to :fix-here}
                               {:health-id "b" :to :constrains
                                :why "this change may not leave it half-applied"}
                               {:health-id "c" :to :spin-out
                                :why "revealed, not created; cheap to resume cold"
                                :ref "FU-88"}
                               {:health-id "d" :to :declined
                                :why "cold corner, nothing walks through here"}])]
    (is (= routed (report/validate-event :design routed)))))

(deftest fix-here-needs-no-reason
  (is (report/validate-event :design (assoc valid-design
                                            :routes [{:health-id "a" :to :fix-here}]))
      "the conservative default defends itself — you are doing the work"))

(deftest not-doing-it-here-always-needs-a-reason
  (doseq [to [:constrains :declined]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :design (assoc valid-design
                                                       :routes [{:health-id "a" :to to}])))
        (str (name to) " without a why is a shrug, not a decision"))))

(deftest a-spin-out-needs-a-ref
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design
                               :routes [{:health-id "a" :to :spin-out
                                         :why "cheap to resume cold"}])))
      "no spin-out without a ref — 'later' in a PR comment is a wish"))

(deftest routes-reject-an-unknown-destination
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design
                               :routes [{:health-id "a" :to :maybe-someday}])))))

(deftest report->markdown-design-renders-its-routes
  (let [md (report/report->markdown
            (assoc valid-design
                   :routes [{:health-id "invoice-resums" :to :spin-out
                             :why "revealed, not created" :ref "FU-88"}]))]
    (is (str/includes? md "## Routed from the baseline's health"))
    (is (str/includes? md "`invoice-resums`"))
    (is (str/includes? md "**spin-out**"))
    (is (str/includes? md "(FU-88)"))))

(deftest report->markdown-design-omits-routes-when-absent
  (is (not (str/includes? (report/report->markdown valid-design)
                          "Routed from the baseline's health"))))

;; ── The baseline relation, and the write/read split ─────────────────────────

(deftest design-requires-a-baseline-relation
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (dissoc valid-design :baseline)))
      "the requirement is the teeth: a session that skips the baseline cannot
       file the design record that was supposed to be judged against it"))

(deftest design-no-longer-accepts-assumes
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design :assumes [{:about "x" :read ["y"]}])))
      "the inference has exactly one home now, and it is not inside the record
       that also states the commitment"))

(deftest baseline-revisit-must-name-what-it-breaks
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design
                               :baseline {:seq 1 :relation :revisit
                                          :note "the aggregate has to go"})))
      "without :breaks, \"the design needs revisiting\" is a feeling")
  (is (report/validate-event
       :design (assoc valid-design
                      :baseline {:seq 1 :relation :revisit
                                 :breaks ["the aggregate is the only summing path"]
                                 :note "invoices need their own total"}))))

(deftest baseline-extends-requires-a-note-and-within-does-not
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :design (assoc valid-design :baseline {:seq 1 :relation :extends})))
      "adding a commitment without saying why is the silent-erosion case")
  (is (report/validate-event
       :design (assoc valid-design
                      :baseline {:seq 1 :relation :extends
                                 :at "the aggregate's reducer"
                                 :note "a new money kind adds a case"})))
  (is (report/validate-event
       :design (assoc valid-design :baseline {:seq 1 :relation :within}))
      ":within is the normal case and carries no obligation"))

(deftest baseline-relation-is-not-standing
  ;; The two questions are independent: this change conforms to the stance and
  ;; still tears up the current design. A schema that let one stand in for the
  ;; other would collapse exactly the distinction the field was added for.
  (is (report/validate-event
       :design (assoc valid-design
                      :standing {:relation :conforms}
                      :baseline {:seq 1 :relation :revisit
                                 :breaks ["the aggregate is the only summing path"]
                                 :note "conforming to the stance says nothing about this"}))))

(deftest legacy-design-is-unwritable-but-still-readable
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design legacy-design))
      "the write contract tightened")
  (is (= legacy-design (report/parse-event :design legacy-design))
      "the read contract did not — an entry is immutable, so the question is
       whether it was valid when written")
  (is (= valid-design (report/parse-event :design valid-design))
      "a record satisfying both is read as current"))

(deftest read-contract-still-refuses-what-was-never-valid
  (is (thrown? clojure.lang.ExceptionInfo
               (report/parse-event :design (dissoc legacy-design :invariants)))
      "wider is not lax: no era of this schema allowed a design with no invariants"))

(deftest read-contract-ignores-keys-added-after-the-reader
  ;; The reader is routinely older than the writer — the daemon loads src/ once
  ;; and reads what sessions on newer code append — so a key it does not know,
  ;; at any depth, is one it does not read rather than a reason to refuse it.
  (let [newer (-> valid-design
                  (assoc :added-later "r-1")
                  (assoc-in [:model :elements 0 :added-later] true))]
    (is (= newer (report/parse-event :design newer)) "read back whole, unknown keys and all")
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design newer))
        "writes stay closed: nothing unknown is recorded")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/parse-event :design (dissoc newer :summary)))
        "open is not lax: a missing required key still refuses")))

(deftest report->markdown-renders-a-revisit-with-its-breaks
  (let [md (report/report->markdown
            (assoc valid-design
                   :baseline {:seq 2 :relation :revisit
                              :breaks ["the aggregate is the only summing path"]
                              :note "invoices need their own total"}))]
    (is (str/includes? md "**Against the baseline:** revisit (entry 2)"))
    (is (str/includes? md "Breaks: the aggregate is the only summing path"))
    (is (str/includes? md "invoices need their own total"))))

(deftest report->markdown-still-renders-a-legacy-design
  (let [md (report/report->markdown legacy-design)]
    (is (str/includes? md "# Design"))
    (is (str/includes? md "## Assumes"))
    (is (not (str/includes? md "Against the baseline")))))

;; ── A blocker that is a choice ─────────────────────────────────────────────
;; The gate can only offer buttons for branches the record actually names, so
;; the write contract is where prose-shaped choices get turned back.

(def ^:private blocker-with-options
  {:format  :blocker
   :summary "The modal offers a branch nothing implements."
   :needs   "What should happen to the Keep Old branch?"
   :after   "The modal is built to the branch you choose."
   :options [{:label "Drop Keep Old" :summary "Collapse the modal to Continue/Cancel."
              :consequence "Retires the /keep-old route." :recommended? true}
             {:label "Implement archive-and-clone" :summary "Build the archive path."
              :consequence "Needs a prior product call on what archived means."}]})

(deftest a-blocker-may-name-the-branches-it-is-asking-between
  (is (= blocker-with-options (report/validate-event :blocker blocker-with-options)))
  (is (= {:format :blocker :summary "s" :needs "Can ops send the Stripe test key?" :after "The work resumes once you answer."}
         (report/validate-event :blocker {:format :blocker :summary "s"
                                          :needs "Can ops send the Stripe test key?" :after "The work resumes once you answer."}))
      ":options stays optional — not every halt is a choice"))

(deftest one-option-is-not-a-choice-and-seven-is-not-a-gate
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :blocker (assoc blocker-with-options
                                :options [{:label "Only way" :summary "x"}]))))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :blocker (assoc blocker-with-options
                                :options (vec (repeat (inc (count report/option-letters))
                                                      {:label "a" :summary "b"})))))))

(deftest a-choice-written-as-prose-is-refused-on-write
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #":options"
       (report/validate-event
        :blocker {:format :blocker :summary "The modal offers a branch nothing implements."
                  :needs "Option A: drop Keep Old. Option B: implement archive-and-clone."}))
      "a choice recorded as prose can only be answered by typing an essay back")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :blocker {:format :blocker
                          :summary "The modal offers a branch nothing implements."
                          :needs "Option 1 archives the question; option 2 clones it."}))
      "the markers are what matter, not the words around them")
  (is (some? (report/validate-event
              :blocker {:format :blocker
                        :summary "Option A and Option B both fail without the test key."
                        :needs   "Can ops send the Stripe test key?" :after "The work resumes once you answer."}))
      ":needs is the question and :summary is the narrative around it — a halt
       that asks for a credential while DISCUSSING branches is not a choice, and
       refusing it would lose the halt entirely")
  (is (some? (report/validate-event
              :blocker {:format :blocker :summary "The optional callback is never invoked."
                        :needs "Should it be kept at all?" :after "The work resumes once you answer."}))
      "narrow by design: 'optional' is not an enumeration, and a false positive
       here refuses to record a halt at all")
  (is (some? (report/validate-event
              :blocker {:format :blocker
                        :summary "The checkout path under option A is unreachable."
                        :needs "Can ops send the Stripe test key for Option A?" :after "The work resumes once you answer."}))
      "ONE distinct marker names a branch; it takes two to enumerate a choice —
       this halt asks for a key, and refusing it would lose the halt entirely")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :blocker {:format :blocker :summary "Students run AI dialogues in brian-mobile."
                          :needs "Decide the student surface: (a) web only, through the Preview tab, or (b) brian-mobile too."}))
      "a parenthesised enumeration is the same choice as 'Option A … Option B'")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :blocker {:format :blocker :summary "Two ways out."
                          :needs "Pick one: 1) keep the flag, 2) drop it."}))
      "so is a bare 'n)' opening each branch")
  (is (some? (report/validate-event
              :blocker {:format :blocker :summary "The request handler (a) is slow."
                        :needs "Should the handler (a) be profiled before it changes?" :after "The work resumes once you answer."}))
      "one distinct marker, however often repeated, is not an enumeration")
  (is (some? (report/validate-event
              :blocker {:format :blocker :summary "x"
                        :needs "Is the formula f(a) or f(b)?" :after "The work resumes once you answer."}))
      "a marker glued to a word is a call, not a branch")
  (let [prose {:format :blocker
               :summary "The modal offers a branch nothing implements."
               :needs   "Option A: drop Keep Old. Option B: implement archive-and-clone."}]
    (is (= prose (report/parse-event :blocker prose))
        "READ is untouched — blockers written before the rule stay readable")))

(deftest blocker-markdown-letters-the-options
  (let [md (report/report->markdown blocker-with-options)]
    (is (str/includes? md "## Options"))
    (is (str/includes? md "**A — Drop Keep Old**"))
    (is (str/includes? md "· recommended"))
    (is (str/includes? md "**B — Implement archive-and-clone**"))
    (is (str/includes? md "Needs a prior product call"))))

;; ── A looped decision's trajectory ──────────────────────────────────────────

(def ^:private a-decision
  {:format :design-decision
   :design-seq 7
   :recommend :proceed
   :reason "nothing derivable blocks it"
   :checks [{:check :relation-honest :status :held :note "n"}]
   :asks "is this worth doing now, at this cost?"})

(deftest a-decision-may-carry-how-it-was-arrived-at
  (let [with-t (assoc a-decision
                      :trajectory [{:round 1 :found ["relation-honest"] :amended true
                                    :weakened ["effort-lowered — :L → :M"]}
                                   {:round 2 :amended false :disputed ["the renderer sums"]}])]
    (is (report/validate-event :design-decision with-t) "the field is writable")
    (is (report/validate-event :design-decision a-decision)
        "and optional — a one-shot round has no trajectory")))

(deftest a-decision-may-say-who-judged-it-and-at-which-revision
  (is (report/validate-event :design-decision
                             (assoc a-decision
                                    :judged-by {:reviewer :claude :instead-of :codex :because "quota"}
                                    :tree {:rev "abc" :overlay ["canvas"] :ahead :unknown}))
      "a stand-in's decision can clear a design, so the ledger has to be able to say whose it was")
  (is (thrown? Exception (report/validate-event :design-decision
                                                (assoc a-decision :judged-by {:reviewer "claude"})))
      "closed, like the rest of the entry"))

(deftest the-trajectory-reaches-the-reader-before-the-question
  ;; A weakening discovered after you have answered is discovered too late.
  (let [md (report/report->markdown
            (assoc a-decision
                   :trajectory [{:round 1 :found ["relation-honest"] :amended true
                                 :weakened ["effort-lowered — :L → :M"]}]))]
    (is (str/includes? md "How this was arrived at"))
    (is (str/includes? md "⚠ weakened: effort-lowered — :L → :M"))
    (is (< (str/index-of md "How this was arrived at")
           (str/index-of md "For you to decide")))))

;; Watched (ws-20261013-20d821): rounds 3 and 4 asked and proceeded, and both read "would have ended
;; on a first reading; read again", so the person could not see the judges split 2-1 on the very
;; question they were asked.
(deftest a-quiet-round-says-what-it-recommended
  (let [t   [{:round 3 :quiet true :recommend "ask" :asks "Is that\n  maintenance worth it?"}
             {:round 4 :quiet true :recommend "proceed"}
             {:round 5 :quiet true}]
        d   (assoc a-decision :trajectory t)
        md  (report/report->markdown d)]
    (is (report/validate-event :design-decision d) "the ledger takes what a quiet round recommended")
    (is (str/includes? md "**round 3** — asked: Is that maintenance worth it?; read again")
        "an ask a later reading did not repeat is still visible as asked")
    (is (str/includes? md "**round 4** — proceeded; read again")
        "a proceed reads differently from an ask, so a split shows")
    (is (str/includes? md "**round 5** — would have ended on a first reading; read again")
        "an entry from before rounds carried a recommendation still reads")))

(deftest a-decision-with-no-trajectory-renders-no-section
  (let [md (report/report->markdown a-decision)]
    (is (not (str/includes? md "How this was arrived at")))))

(deftest the-depth-lens-says-what-an-interface-is
  ;; Two consecutive live rounds disagreed on nothing else: the baseline counted
  ;; what callers depend on, the judge counted what the namespace publishes, and
  ;; both were right about different things.
  (let [q (:question (:ousterhout/depth report/lenses))]
    (is (str/includes? q "DEPENDED ON FROM OUTSIDE"))
    (is (str/includes? q "not what the namespace happens to"))))

;; ── The shapes standing needs ───────────────────────────────────────────────

(deftest a-retraction-must-carry-its-counterexample
  ;; The guard against this becoming noise. A retraction cascades — everything
  ;; standing on the record stops being decidable and work citing it cannot
  ;; land — and a judgement with that reach must carry what earned it. An
  ;; assertion should not be able to stop a branch.
  (let [ok {:format :retraction :retracts {:seq 13}
            :because "the aggregate is not the only summing path"
            :evidence ["src/order/invoice.clj:88"]}]
    (is (some? (report/entry-payload :retraction (pr-str ok))))
    (is (thrown? Exception (report/entry-payload :retraction (pr-str (assoc ok :evidence [])))))
    (is (thrown? Exception (report/entry-payload :retraction (pr-str (dissoc ok :evidence)))))
    (is (thrown? Exception (report/entry-payload :retraction (pr-str (dissoc ok :because)))))))

(deftest an-approval-is-never-appended
  ;; A design is built when its decision round proceeds; no grant is written.
  (let [ok {:format :design-approved :design {:seq 34} :at-seq 35}]
    (is (re-find #"no longer written"
                 (try (report/entry-payload :design-approved (pr-str ok)) ""
                      (catch clojure.lang.ExceptionInfo e (pr-str (:explain (ex-data e))))))
        "refused with the reason, which the writer is shown")
    (is (thrown? Exception (report/validate-event :design-approved ok)))))

(deftest a-stored-approval-reads-as-the-design-and-the-position-it-was-read-at
  ;; :at-seq is what made a grant honest rather than merely durable — a decision
  ;; made against a stale page is not a decision about what is there.
  (let [ok {:format :design-approved :design {:seq 34} :at-seq 35}]
    (is (= ok (report/parse-event :design-approved ok)))
    (is (thrown? Exception (report/parse-event :design-approved (dissoc ok :at-seq))))
    (is (thrown? Exception (report/parse-event :design-approved (dissoc ok :design))))))

(deftest a-baseline-may-name-the-baseline-it-corrects-and-need-not
  ;; Optional is the load-bearing half: every baseline already written carries
  ;; none, and that absence is what stops a reader inferring the edge from
  ;; append order.
  (let [b {:format :baseline :intent {:seq 1} :area "a" :bounded-by "b" :shape "s"
           :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
                   :claims   [{:id "c1" :about ["m"] :statement "p" :falsified-by "f"
                               :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
           :read ["src/a.clj"] :strata []}]
    (is (some? (report/entry-payload :baseline (pr-str b))))
    (is (some? (report/entry-payload
                :baseline (pr-str (assoc b :supersedes {:seq 9 :why "corrected"})))))
    (is (thrown? Exception (report/entry-payload
                            :baseline (pr-str (assoc b :supersedes {:seq 9})))))))

;; ── A halt says what was already tried ──────────────────────────────────────

(def ^:private a-driven-halt
  {:format :blocker
   :summary "the decision round could not settle the decomposition"
   :needs   "Which way should phase three be cut?"
   :after   "The driver resumes the decide-design stage on the cut you choose."
   :tried   [{:stage :verify-baseline :outcome :sufficient :rounds 7}
             {:stage :decide-design :outcome :disputed :rounds 4
              :detail "decomposable, raised three rounds running"}]
   :options [{:label "recut" :summary "split the layer"}
             {:label "ship as is" :summary "accept the cut"}]})

(deftest a-halt-may-carry-what-was-already-attempted
  (is (= a-driven-halt (report/validate-event :blocker a-driven-halt))))

(deftest a-halt-that-tried-nothing-is-still-valid
  ;; A blocker raised at hour zero has attempted nothing and must not have to
  ;; claim otherwise — the field distinguishes the two, so requiring it would
  ;; destroy the distinction it exists to make.
  (is (report/validate-event :blocker
                             {:format :blocker :summary "no stripe key"
                              :needs "Can ops send the sandbox's STRIPE_SECRET?" :after "The work resumes once you answer."})))

(deftest an-attempt-names-the-terminal-itself-not-a-paraphrase
  ;; So the record a human reads and the value the driver classified are the
  ;; same thing, and a reader can look the outcome up rather than guess at it.
  (is (thrown? Exception
               (report/validate-event
                :blocker (assoc a-driven-halt
                                :tried [{:stage :decide-design
                                         :outcome "it got stuck"}])))))

(deftest what-was-tried-renders-above-the-choice
  ;; Context for the answer rather than a footnote to it — a reader who has
  ;; already been asked the question is answering it.
  (let [md (report/report->markdown a-driven-halt)]
    (is (str/includes? md "## Already tried"))
    (is (str/includes? md "**decide-design** → `disputed` after 4 rounds"))
    (is (str/includes? md "decomposable, raised three rounds running"))
    (is (str/includes? md "after 7 rounds"))
    (is (< (str/index-of md "## Already tried") (str/index-of md "## Options"))
        "before the branches, not after them")))

(deftest a-single-round-is-not-pluralised
  (let [md (report/report->markdown
            (assoc a-driven-halt :tried [{:stage :design :outcome :recut :rounds 1}]))]
    (is (str/includes? md "after 1 round"))
    (is (not (str/includes? md "after 1 rounds")))))

(deftest a-baseline-may-record-the-scope-it-settled-on
  ;; The same boundary decision as :bounded-by, made runnable. The baseline round is the one
  ;; round that reads before it decides, which is why the scope is established here rather than
  ;; configured somewhere upstream.
  (is (report/validate-event
       :baseline (assoc valid-baseline :scope '[(Band ?n) (named ?n "Lane")]))))

(deftest a-baseline-without-a-scope-is-not-deficient
  ;; Most projects declare no design at all — there is nothing to select from, and a required
  ;; field would have made every one of their baselines invalid.
  (is (report/validate-event :baseline (dissoc valid-baseline :scope))))

;; ── The kinds the improvement sweep writes ──────────────────────────────────

(def ^:private a-plan
  {:format   :improvement-plan
   :date     "2026-09-04"
   :frontier {:proposals [{:ws-id "ws-a" :at-seq 3}]
              :attempts  [{:ws-id "ws-claim" :closed? false}]}
   :claims   [{:statement   "Make the answered-cache actually skip"
               :disposition :land
               :addresses   ["ws-a/1.1" "ws-b/1.2"]}
              {:statement "Already on main; recorded as confirmation"
               :disposition :no-op
               :addresses   ["ws-c/1.3"]}]})

(defn- plan-valid? [p]
  (try (report/parse-event :improvement-plan p) true
       (catch clojure.lang.ExceptionInfo _ false)))

(deftest a-plan-carries-its-claims-and-the-frontier-it-was-derived-at
  (is (plan-valid? a-plan)))

(deftest a-file-claim-without-a-ref-is-not-a-disposition
  ;; It is a drop: an address out of the owed set with the work it named held
  ;; nowhere. The schema refuses it so no verb has to remember to.
  (is (not (plan-valid? (assoc a-plan :claims
                               [{:statement "real, and not the sweep's to make"
                                 :disposition :file :addresses ["ws-a/1.1"]}]))))
  (is (plan-valid? (assoc a-plan :claims
                          [{:statement "real, and not the sweep's to make"
                            :disposition :file :addresses ["ws-a/1.1"] :ref "FU-99"}]))))

(deftest an-address-may-appear-in-only-one-claim-of-a-plan
  ;; Half of "covers the owed set exactly once" is a property of the record
  ;; alone. The other half needs the ledger and belongs to the appending verb.
  (is (not (plan-valid? (update a-plan :claims conj
                                {:statement "again" :disposition :land
                                 :addresses ["ws-a/1.1"]})))))

(deftest a-frontier-carries-attempts-as-well-as-proposals
  ;; Owedness is a join over both, and attempt state comes from a claim
  ;; workstream's mutable :closed — so positions alone cannot replay it.
  (is (not (plan-valid? (update a-plan :frontier dissoc :attempts)))))

(deftest a-plan-renders-every-claim-with-its-disposition
  (let [md (report/report->markdown a-plan)]
    (is (str/includes? md "Improvement plan 2026-09-04"))
    (is (str/includes? md "**land**"))
    (is (str/includes? md "**no-op**"))
    (is (str/includes? md "ws-b/1.2"))))

(deftest a-plan-has-an-index-title-naming-its-day-and-size
  ;; Registering a kind is what STOPS it being degraded, so a kind that lands
  ;; without a renderer and a title renders blank rather than visibly missing.
  (is (= "Improvement plan 2026-09-04 (2 claims)" (report/report-title a-plan))))

(def ^:private a-reservation
  {:format :improvement-claim-reserved :plan-seq 12 :claim 0
   :addresses ["ws-a/1.1" "ws-b/1.2"]})

(deftest a-reservation-names-the-claim-and-what-it-covered
  (is (= a-reservation (report/parse-event :improvement-claim-reserved a-reservation)))
  (is (str/includes? (report/report->markdown a-reservation) "ws-b/1.2"))
  (is (= "Claim 1 of plan 12 reserved" (report/report-title a-reservation))))

(defn- verdict-md [verdict]
  (report/report->markdown
   {:format :design-verdict :verdict verdict :round 3
    :reason "the findings were details"
    :needs "re-baseline the attach record before landing"}))

(deftest a-verdicts-needs-is-headed-by-what-it-asks-of-the-reader
  ;; The heading was fixed at "Needs a decision", so a `sound` verdict rendered
  ;; a block telling a reader to rule on something under an entry saying nothing
  ;; needs ruling on — and, since the run counts that same :needs as KEPT, under
  ;; a number saying it is already decided.
  (is (str/includes? (verdict-md :invalidated) "## Needs a decision"))
  (is (str/includes? (verdict-md :standing-challenged) "## Needs a decision"))
  (is (str/includes? (verdict-md :sound) "## Advice — no defect")
      "on a standing design :needs is advice, and headed as a defect it read as
       one — which is what the kept count took it for")
  (is (str/includes? (verdict-md :strained) "## Advice — no defect"))
  (is (not (str/includes? (verdict-md :sound) "Needs a decision"))))

(deftest a-verdicts-unraised-defects-are-headed-as-what-no-reviewer-raised
  (let [md (report/report->markdown
            {:format :design-verdict :verdict :sound :round 3 :reason "details"
             :unraised [{:where "nido_attach.clj:139" :what "an unreachable :claimed branch"}]})]
    (is (str/includes? md "## What no reviewer raised\n- nido_attach.clj:139 — an unreachable :claimed branch"))
    (is (not (str/includes? md "Advice")) "no advice was given, so none is headed")))

(deftest a-carried-verdict-renders-as-carried
  ;; Rendered as `after round 2` over a reason about round 3, a carried verdict
  ;; read as a fresh judgment of code no judge had read.
  (let [md (report/report->markdown
            {:format :design-verdict :verdict :sound :round 5 :reason "r"
             :carried-from 18})]
    (is (str/includes? md "after round 5 · carried from entry 18"))))

(deftest a-verdict-holding-nothing-outstanding-renders-no-block-at-all
  (is (not (str/includes?
            (report/report->markdown {:format :design-verdict :verdict :sound
                                      :round 1 :reason "clean"})
            "no reviewer raised"))))

(deftest a-proceed-after-a-reading-that-asked-does-not-proceed
  ;; The earlier reading's question is still a person's; the round ends asking it.
  (let [d {:format :design-decision :recommend :proceed
           :checks [{:check :goal-served :status :held}]}]
    (is (true? (report/proceeds? d)))
    (is (false? (report/proceeds? (assoc d :unpaired-recommend {:was :ask :seq 12 :asks "Worth it now?"}))))))

(deftest only-the-cut-is-waived
  (let [d {:format :design-decision :recommend :amend
           :checks [{:check :decomposable :status :broken} {:check :goal-served :status :held}]
           :findings [{:check :decomposable :cites ["c"] :claim "the layers do not cut cleanly"}]}]
    (is (true? (report/proceeds? d)) "a complaint about the cut alone does not hold a design")
    (is (false? (report/proceeds? (assoc-in d [:checks 0 :check] :data-shaped)))
        "a data-shape complaint holds it for the amend")
    (is (false? (report/proceeds? (update d :findings conj
                                          {:claim-id "agg-sums" :cites ["c"] :claim "refuted"})))
        "a claim refuted under no check holds it, whatever else broke beside it")
    (is (false? (report/proceeds? (assoc d :recommend :ask)))
        "an :ask is a person's question, never waived")))

(deftest a-refuted-premise-is-not-proceeded-past-on-an-advisory-check
  ;; A survey the design rests on is wrong there: the re-survey comes first, whatever else broke.
  (let [d {:format :design-decision :recommend :resurvey
           :checks [{:check :decomposable :status :broken}]
           :premise-rulings [{:id "agg-sums" :ruling :refuted :reason "r"}]}]
    (is (false? (report/proceeds? d)))
    (is (true? (report/proceeds? (assoc d :premise-rulings [{:id "agg-sums" :ruling :confirmed}])))
        "a confirmed premise leaves the advisory reading as it was")
    (is (= :resurvey (report/repair-before-asking d)))))

;; ── Strata ──────────────────────────────────────────────────────────────────
;; A record written since strata entered the model names the levels it touches in :strata, and a
;; design states no cut. The field is also the era marker: a record without it is read and judged
;; as it was when written.

(def ^:private a-stratum
  {:id "canvas.order.strata/totals" :sort :stratum
   :interface "an order's total, summed from exact lines"
   :readings [{:lens :stratified/level :verdict :sound
               :because "the aggregate is the only module, and the invoice uses the total alone"}]})

(def ^:private stratified-baseline
  (-> valid-baseline
      (update-in [:model :elements] conj a-stratum)
      (assoc :strata ["canvas.order.strata/totals"])))

(deftest a-design-states-no-cut
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design layered-design))
      "the shape that stated layers is refused on write")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :design (assoc valid-design :layers (:layers layered-design))))
      "and so is a design naming strata that also states its cut")
  (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :design (dissoc valid-design :strata)))
      "a design names its strata, even when there are none"))

(deftest a-design-written-before-strata-still-reads
  (is (= layered-design (report/parse-event :design layered-design))
      "the cut it stated is read back as it was written"))

(deftest the-strata-a-record-names-are-the-strata-its-model-lists
  (is (report/validate-event :baseline stratified-baseline))
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc stratified-baseline :strata [])))
      "a stratum the model lists but :strata leaves out")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event :baseline (assoc valid-baseline :strata ["canvas.order.strata/totals"])))
      "a stratum :strata names but the model does not list"))

(deftest a-survey-reads-every-stratum-it-lists
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in stratified-baseline [:model :elements 3] (dissoc a-stratum :readings))))
      "a stratum with no reading of its level")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in stratified-baseline [:model :elements 3] (dissoc a-stratum :interface))))
      "a stratum that does not say what it provides")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in stratified-baseline [:model :elements 3 :readings 0 :verdict] :fine)))
      "a verdict outside the lens's closed vocabulary")
  (is (thrown? clojure.lang.ExceptionInfo
               (report/validate-event
                :baseline (assoc-in stratified-baseline [:model :elements 0 :readings]
                                    [{:lens :stratified/level :verdict :sound :because "b"}])))
      "a module read as though it were a level"))

(deftest a-health-observation-names-a-stratum-the-baseline-lists
  (let [h {:id "h1" :axis :design :observation "the invoice reaches past the total"
           :evidence ["src/order/invoice.clj:88"]}]
    (is (report/validate-event :baseline (assoc stratified-baseline :health
                                                [(assoc h :about ["canvas.order.strata/totals"])])))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :baseline (assoc stratified-baseline :health
                                                         [(assoc h :about ["canvas.order.strata/other"])]))))))

(deftest a-tension-a-reading-finds-reaches-health
  (let [mixed (assoc-in stratified-baseline [:model :elements 3 :readings 0 :verdict] :mixed)
        h     {:id "h-mixed" :axis :design :observation "the aggregate and the reader are two levels"
               :evidence ["src/order/invoice.clj:88"]}]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline mixed))
        "a tension left in a reading alone is seen and never decided")
    (is (report/validate-event :baseline (assoc mixed :health [(assoc h :about ["canvas.order.strata/totals"])]))
        "named by a health observation, the design has to route it")))

(deftest a-stratum-read-as-no-level-reaches-health
  (let [none (assoc-in stratified-baseline [:model :elements 3 :readings 0 :verdict] :not-a-level)
        h    {:id "h-none" :axis :design :observation "nothing is written in it" :evidence ["canvas/strata.clj"]}]
    (is (thrown? clojure.lang.ExceptionInfo (report/validate-event :baseline none))
        "a stratum that is no level is a tension, and a tension is routed")
    (is (report/validate-event :baseline (assoc none :health [(assoc h :about ["canvas.order.strata/totals"])])))))

(deftest the-derivations-a-record-is-judged-by-are-read-off-the-record
  (is (= report/strata-derivations (report/derivations-of valid-design)))
  (is (= report/derivations (report/derivations-of layered-design)))
  (is (some #{:stratified} (report/derivations-of stratified-baseline)))
  (is (not-any? #{:decomposable} (report/derivations-of stratified-baseline))))

(deftest report->markdown-names-the-strata
  (is (str/includes? (report/report->markdown stratified-baseline)
                     "**Strata:** `canvas.order.strata/totals`"))
  (is (str/includes? (report/report->markdown valid-design) "**Strata:** touches no declared stratum")))

(deftest a-baseline-review-held-on-one-reading-is-not-titled-plain-sufficient
  ;; Entry 34 was titled 'Baseline review: sufficient' over a reading owed its second, and a design
  ;; was appended citing the baseline 'which a round found sufficient' seven seconds later.
  (let [once {:format :baseline-review :verdict :sufficient :baseline-seq 33 :reason "ok"
              :read-once ["registry"]}]
    (is (= "Baseline review: sufficient on one reading — second reading owed" (report/report-title once)))
    (is (str/starts-with? (report/report->markdown once)
                          "# Baseline review: sufficient on one reading — second reading owed"))
    (is (= "Baseline review: sufficient on one reading — second reading owed"
           (report/report-title (-> once (dissoc :read-once) (assoc :amendment-read-once true))))
        "the first reading of an amendment is one reading too")
    (is (= "Baseline review: sufficient" (report/report-title (dissoc once :read-once))))))

(deftest a-judgement-that-left-subjects-unruled-says-so-in-its-title
  ;; baseline-loop-0d4c0bf2 and baseline-loop-601b6cf1: every round the loop read as unruled was
  ;; titled 'Baseline review: sufficient', and the run's terminal :unruled read as judges that said
  ;; nothing — the cause was recoverable only from each round's out.json.
  (let [review {:format :baseline-review :verdict :sufficient :baseline-seq 3 :reason "ok"
                :unruled ["p" "q"] :unchecked-over-held ["p"]}
        md     (report/report->markdown review)]
    (is (= "Baseline review: sufficient — 2 not ruled on" (report/report-title review)))
    (is (str/starts-with? md "# Baseline review: sufficient — 2 not ruled on"))
    (is (str/includes? md "- p — every clause held, yet called unchecked for a tool failure")
        "the subject held clause by clause is told from one the judge said nothing of")
    (is (str/ends-with? md "\n- q") "an unruled id the judge said nothing of stays bare")
    (is (= "Design decision: proceed — 1 not ruled on"
           (report/report-title {:format :design-decision :recommend :proceed :design-seq 4
                                 :reason "ok" :checks [] :asks "nothing" :unruled ["p"]})))))

(deftest a-design-decision-proceeding-on-one-reading-is-not-titled-plain-proceed
  ;; Entry 41 on brian's ws-20261003-259a1f recommended :proceed over eight claims read once and an
  ;; amendment's first reading; it was listed 'Design decision: proceed' beside entry 42, the second
  ;; reading that actually cleared the design, so the index showed two clearances where one stood.
  (let [once {:format :design-decision :recommend :proceed :design-seq 40 :reason "ok"
              :checks [] :asks "nothing" :read-once ["queries-are-total"]}]
    (is (= "Design decision: proceed on one reading — second reading owed" (report/report-title once))
        "a decision appended as a reading clears nothing, and its title must not read as the one that does")
    (is (str/starts-with? (report/report->markdown once)
                          "# Design decision: proceed on one reading — second reading owed"))
    (is (= "Design decision: proceed on one reading — second reading owed"
           (report/report-title (-> once (dissoc :read-once) (assoc :amendment-read-once true))))
        "the first reading of an amendment is one reading too")
    (is (= "Design decision: proceed" (report/report-title (dissoc once :read-once)))
        "a second reading that proceeds is the clearing decision, titled as before")
    (is (= "Design decision: ask on one reading — second reading owed"
           (report/report-title (assoc once :recommend :ask)))
        "a read-once :ask is read again before it reaches anyone; titled plain, the next round
         called it 'entry 38 remains unanswered'")
    (is (= "Design decision: ask" (report/report-title (-> once (assoc :recommend :ask) (dissoc :read-once)))))))

(deftest a-judgement-whose-reads-were-refused-says-so-in-its-title-and-at-its-top
  ;; Entry 225 on brian's ws-20261116-325d89 was titled 'Design decision: proceed on one reading'
  ;; while its judge had been refused every read of the second repo the design changes; the six
  ;; claims resting on it were mentioned only in the reason and under 'Not checkable here'.
  (let [refused ["/home/me/Code/document-service-br-7085/src/document_service/html_math.clj"
                 "/home/me/Code/document-service-br-7085"]
        d {:format :design-decision :recommend :proceed :design-seq 224 :reason "ok"
           :checks [] :asks "nothing" :refused-reads refused}
        b {:format :baseline-review :verdict :sufficient :baseline-seq 33 :reason "ok"
           :refused-reads (subvec refused 0 1)}]
    (is (= "Design decision: proceed — 2 reads refused" (report/report-title d)))
    (is (= "Baseline review: sufficient — 1 read refused" (report/report-title b)))
    (let [md (report/report->markdown d)]
      (is (str/starts-with? md "# Design decision: proceed — 2 reads refused"))
      (is (< (str/index-of md "Refused reads") (str/index-of md "ok"))
          "named before the reason, so nothing under it reads as a judgement over everything")
      (is (every? #(str/includes? md (str "- " %)) refused)))
    (is (str/includes? (report/report->markdown b) (str "- " (first refused))))
    (is (= "Design decision: proceed" (report/report-title (dissoc d :refused-reads))))))

(deftest a-decisions-asks-waits-on-the-repair-it-recommends
  ;; A capped run's :amend decision asked "after the corrections, do you grant…", and every surface
  ;; showed it as a gate open now over corrections the cap had stopped anyone making.
  (let [d (fn [recommend & checks]
            {:format :design-decision :recommend recommend :asks "q?"
             :checks (vec (or (seq checks) [{:check :goal-served :status :broken}]))})]
    (is (= :amend (report/repair-before-asking (d :amend))))
    (is (= :recut (report/repair-before-asking (d :recut {:check :stratified :status :broken}))))
    (is (= :resurvey (report/repair-before-asking (d :resurvey))))
    (is (nil? (report/repair-before-asking (d :ask))) "an :ask is the person's question, open now")
    (is (nil? (report/repair-before-asking (d :proceed {:check :goal-served :status :held}))))
    (is (nil? (report/repair-before-asking (d :amend {:check :decomposable :status :broken})))
        "an :amend that proceeds anyway — only the advisory check broken — repairs nothing first")
    (is (nil? (report/repair-before-asking nil)) "no decision, nothing to wait on")))

(deftest a-breaks-entry-is-read-by-the-id-it-names
  ;; The :revisit schema admits any string, and authors attach the reason to the id; a reader
  ;; comparing whole entries finds none of the ids an `id — reason` :breaks lists.
  (is (= "turn-is-a-process" (report/break-id "turn-is-a-process — a turn is now a session")))
  (is (= "turn-is-a-process" (report/break-id "turn-is-a-process—a turn")) "an unspaced em dash too")
  (is (= "canvas.order/aggregate" (report/break-id "[canvas.order/aggregate] its interface moves"))
      "bracketed as a prompt renders ids")
  (is (= "p" (report/break-id " p "))))

;; ── Questions in their parts ────────────────────────────────────────────────

(deftest a-new-triage-may-not-be-written-as-one-directions-list
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"asks :questions now"
                        (report/validate (-> valid-report (dissoc :questions)
                                             (assoc :directions (get-in valid-report [:questions 0 :directions])))))
      "the refusal says how to write it")
  (let [legacy (-> valid-report (dissoc :questions)
                   (assoc :directions (get-in valid-report [:questions 0 :directions])))]
    (is (= legacy (report/parse-event :triage legacy)) "but one already stored still reads")
    (is (= [{:question nil :directions (:directions legacy)}] (report/triage-questions legacy))
        "as one question with no words of its own")))

(deftest a-triage-question-needs-no-recommendation
  (is (report/validate (update-in valid-report [:questions 0] dissoc :recommendation))
      "a recommendation is given only when it is a genuine one"))

(deftest triage-questions-reads-either-era
  (is (= (:questions valid-report) (report/triage-questions valid-report)))
  (is (= [] (report/triage-questions (assoc valid-report :questions []))))
  (is (= [] (report/triage-questions nil))))

(deftest accepted-answers-reads-either-era
  (let [d {:letter "A" :label "l" :shape "s" :effort :M}]
    (is (= [{:direction d}] (report/accepted-answers {:format :triage-accepted :direction d})))
    (is (= [{:question "q?"} {:question "r?" :direction d}]
           (report/accepted-answers {:format :triage-accepted
                                     :answers [{:question "q?"} {:question "r?" :direction d}]})))
    (is (= [] (report/accepted-answers {:format :triage-accepted})))))

(deftest blocker-parts-reads-either-era
  (is (= {:question "Can ops send the Stripe test key?" :context ["Waiting on a Stripe test key."]
          :after "The work resumes once you answer."}
         (report/blocker-parts valid-blocker)))
  (is (= {:question report/legacy-blocker-question
          :context ["Stripe test key from ops, for the sandbox run" "Waiting."]}
         (report/blocker-parts {:format :blocker :summary "Waiting."
                                :needs "Stripe test key from ops, for the sandbox run"}))
      "a legacy blocker's needs is body text under a fixed question")
  (is (= [] (:context (report/blocker-parts {:format :blocker :needs "Go?" :after "a"
                                             :summary "the conductor escalated a hand-back"})))
      "where a blocker came from is not context"))

(deftest a-blocker-out-of-its-parts-is-refused-with-the-instruction
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not written in its parts.*one sentence"
                        (report/validate-event :blocker {:format :blocker :summary "s" :needs "a key"
                                                         :after "a"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":after says what happens"
                        (report/validate-event :blocker {:format :blocker :summary "s" :needs "A key?"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"never where the blocker came from"
                        (report/validate-event :blocker {:format :blocker :needs "A key?" :after "a"
                                                         :summary "the conductor escalated a hand-back"}))))

(def ^:private two-question-blocker
  {:format    :blocker
   :summary   "The design round stopped on two things only you can decide."
   :after     "The seat amends the design with your answers and runs the round again."
   :questions [{:id "q1" :question "Should the card ask the general question?"
                :context "Every question the review wrote is too long."
                :options [{:label "General" :summary "Ask the general question."}
                          {:label "As written" :summary "Show the long question."}]}
               {:id "q2" :question "May alternatives show as their own questions?"
                :recommendation "Yes, for now."}]})

(deftest a-blocker-asks-in-one-form-or-the-other
  (is (= two-question-blocker (report/validate-event :blocker two-question-blocker)))
  (testing "never both forms, and never fewer than two :questions"
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :blocker (assoc two-question-blocker :needs "Go?"))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :blocker (update two-question-blocker :questions (comp vec butlast))))))
  (testing "top-level :options belong to a :needs blocker only"
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :blocker (assoc two-question-blocker :options
                                                        [{:label "a" :summary "a"} {:label "b" :summary "b"}])))))
  (testing "ids run q1, q2… in order"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"numbered q1, q2"
                          (report/validate-event :blocker (assoc-in two-question-blocker [:questions 1 :id] "q3")))))
  (testing "the first question that is not one question is named"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":questions q2 is not one question"
                          (report/validate-event :blocker (assoc-in two-question-blocker [:questions 1 :question]
                                                                    "First line?\nSecond line?"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":questions q1 is not one question"
                          (report/validate-event :blocker (assoc-in two-question-blocker [:questions 0 :question]
                                                                    (str (apply str (repeat 240 "x")) "?"))))))
  (testing "no option of a question approves a design"
    (is (thrown? clojure.lang.ExceptionInfo
                          (report/validate-event :blocker (assoc-in two-question-blocker
                                                                    [:questions 0 :options 0 :approves-design] 7))))))

(deftest blocker-questions-reads-either-form
  (is (= [{:id "q1" :question "Can ops send the Stripe test key?" :context ["Waiting on a Stripe test key."]
           :after "The work resumes once you answer." :options []}]
         (report/blocker-questions valid-blocker)))
  (let [[q1 q2] (report/blocker-questions two-question-blocker)]
    (is (= ["The design round stopped on two things only you can decide."
            "Every question the review wrote is too long."]
           (:context q1))
        "the blocker's summary leads the first question's context")
    (is (= 2 (count (:options q1))))
    (is (= {:id "q2" :question "May alternatives show as their own questions?" :context []
            :options [] :recommendation "Yes, for now."}
           q2)))
  (is (= [] (report/blocker-questions nil)))
  (is (= "Should the card ask the general question? (+1 more)"
         (report/blocker-question-text two-question-blocker))))

(deftest an-escalation-asks-in-a-blockers-forms
  (let [e {:format :conduct-decision :hand-back "m" :position :design-decided :by :conductor
           :decision [:escalate (dissoc two-question-blocker :format)]}]
    (is (= e (report/validate-event :conduct-decision e)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"q2 is not one question"
                          (report/validate-event :conduct-decision
                                                 (-> e (assoc :next {:stage :approve-design :mode :human})
                                                     (assoc-in [:decision 1 :questions 1 :question] "no question"))))
        "a note's :questions are still questions")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :conduct-decision (assoc-in e [:decision 1 :needs] "Go?"))))))

(deftest a-multi-question-answer-records-each-answer
  (let [a {:format :blocker-answered :blocker-seq 4 :grants [:intent]
           :answers [{:question-id "q1" :letter "A" :label "General" :summary "Ask the general question."}
                     {:question-id "q2" :summary "Yes"}
                     {:question-id "q3"}]}]
    (is (= a (report/validate-event :blocker-answered a)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :blocker-answered (assoc a :summary "all of it")))
        ":answers stand in place of a summary derived from them")
    (is (thrown? clojure.lang.ExceptionInfo
                 (report/validate-event :blocker-answered (assoc-in a [:answers 0 :label] nil))))
    (is (str/includes? (report/report->markdown a) "**Q3** — _left open_"))))

(deftest an-escalation-at-a-persons-move-is-a-note
  (let [e {:format :conduct-decision :hand-back "m" :position :triage-awaiting :by :conductor
           :next {:stage :accept-triage :mode :human}
           :decision [:escalate {:needs "Weigh the second path."}]}]
    (is (= e (report/validate-event :conduct-decision e))
        "it parks nothing and rides on the owed card, so it is not held to a question's parts")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"escalation is not written in its parts"
                          (report/validate-event :conduct-decision (dissoc e :next)))
        "one that parks is the blocker's question, and is")))

(deftest merge-is-grantable-and-closing-is-not
  (is (= #{:intent :merge} report/grantable-kinds))
  (is (report/validate-event :blocker-answered {:format :blocker-answered :blocker-seq 1 :summary "s" :grants [:merge]}))
  (is (thrown? Exception (report/validate-event :blocker-answered {:format :blocker-answered :blocker-seq 1 :summary "s"
                                                                   :grants [:closed]}))
      "closing stays the person's own")
  (is (thrown? Exception (report/validate-event :blocker-answered {:format :blocker-answered :blocker-seq 1 :summary "s"
                                                                   :grants [:design-approved]}))
      "and so does approving a design")
  (is (report/validate-event :grant {:format :grant :grants [:merge] :words "/land" :session "chat"}))
  (is (thrown? Exception (report/validate-event :grant {:format :grant :grants [:merge] :words ""}))
      "a grant keeps the person's words"))

(deftest a-refusal-is-quoted-in-one-reading
  (is (= "conflicts over 8 files"
         (report/landing-refusal-words {:format :landing :step :refused :words "conflicts over 8 files"})))
  (is (= "The merge queue removed o/r#5 without merging it. GitHub's reason: CI failed"
         (report/landing-refusal-words {:format :landing :step :ejected :pr "o/r#5" :reason "CI failed"
                                        :event-id "e" :event-at "t"})))
  (is (= "The merge queue removed o/r#5 without merging it. GitHub gave no reason."
         (report/landing-refusal-words {:format :landing :step :ejected :pr "o/r#5" :event-id "e" :event-at "t"})))
  (is (nil? (report/landing-refusal-words {:format :landing :step :submitted :pr "o/r#5" :via :auto})))
  (is (m/validate report/Landing {:format :landing :step :renewed}) "Try again is a landing step"))

(deftest an-envisioned-design-renders-as-markdown
  ;; Its record shares no field with the shapes before it but :summary; read as one of them it threw.
  (let [md (report/report->markdown
            {:format :design :envisioned true :intent {:seq 1} :summary "one reader" :scope ["a.b"]
             :serves {"e" [1]} :argue [{:element "e" :part 1 :premises ["c"] :because "b"}]
             :design {:claims {"c" {:doc "one" :owner "e" :reads ["e"]}}}})]
    (is (str/includes? md "# Design (envisioned)"))
    (is (str/includes? md "- `e` meets part 1 on `c` — b"))
    (is (str/includes? md "- `c` (owner `e`) — one")))
  (is (= "one reader" (report/report-title {:format :design :envisioned true :summary "one reader"}))))
