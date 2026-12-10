(ns canvas.claims.trail-record
  "The claims the trail-record design commits nido to: trail records name the design claims they
   bear on, a record round's decision says what it skipped as settled, and a design check says
   which fukan answered it — recorded now because none of it can be rebuilt later.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.record.workstream :refer [append-entry!]]
            [canvas.coordinator.record.standing :refer [record-standing]]
            [canvas.review.passes :refer [review-pass review-stages review-verdict]]
            [canvas.review.core :refer [review-prompts]]
            [canvas.review.record :refer [review-record]]
            [canvas.review.settled :refer [review-settled]]
            [canvas.tasks.nido-workstream :refer [layer-complete*]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.design.check :as design-check]
            [canvas.tasks.nido-design :as nido-design]))

(Claim trail-claims-optional
  "A review finding row, a finished layer, a finished implementation and a QA plan step may carry :claims, a vector of one or more claim ids; absent means not said, and an empty vector is refused at write. Every record written before the field existed still validates."
  {:about [coordinator-report] :evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim trail-claims-name-cited-design
  "The ledger refuses a record whose :claims, on the record itself or on any of its rows or steps, names an id that is not a claim id of the effective model (report-model/effective) of the design the record cites; a record citing no design, or a design whose model has no claim ids, may name none."
  {:about [append-entry!] :evidence "round" :owner append-entry! :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim review-rows-claims-filtered
  "A diff reviewer is asked, in its answer schema and its prompt, for the ids, among the claims the design itself displays in its yardstick, of the claims each finding contradicts or puts at risk; before an entry holding review finding rows (a :review, or the :review-settled a stopped run is settled with) is written, every row's :claims, inherited and carried rows' included, is cut to the claim ids of the effective model of the design the entry cites, and a row left with none carries no :claims, so a row's claims never cause the entry to be refused."
  {:about [review-pass review-stages review-verdict review-prompts] :evidence "round" :reads [review-pass review-stages review-verdict review-prompts] :kind "guarantee" :source "judged"})

(Claim layer-claims-from-builder
  "layer:complete records the claim ids the builder names for the layer as the record's :claims, and /stack asks the builder for the claims the layer works toward."
  {:about [layer-complete*] :evidence "round" :owner layer-complete* :reads [layer-complete*] :kind "guarantee" :source "judged"})

(Claim qa-step-claims-asked
  "The instruction that asks for a QA plan, and the QA brief it points at, ask for each step's :claims: the ids of the design's claims the step exercises."
  {:about [core-buffer] :evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})

(Claim implementation-claims-derived
  "An :implementation-completed's :claims is derived and never authored: the ledger refuses one supplied, and stamps the union of the :claims of the :layer-completed entries citing the same design when there is at least one and every one of them names some; otherwise the record carries none."
  {:about [append-entry!] :evidence "round" :owner append-entry! :reads [append-entry!] :kind "guarantee" :source "judged"})

(Claim decision-records-skips
  "A :design-decision or :baseline-review whose judge ran in the round carries :settled-skips: one {:id :settled-by} per subject the round withheld from its judge as settled, with :ws-id when the settling judgement is on another ledger, taken from the same skip set the run report's phase lists under :settled; it is [] when settlement ran and skipped nothing and absent when settlement did not run, and a decision reused from the ledger is not rewritten to carry it. A :settled-skips entry that is not such a map is refused at write."
  {:about [review-record coordinator-report] :evidence "round" :reads [review-record coordinator-report] :kind "guarantee" :source "judged"})

(Claim check-reports-fukan
  "Every modelled check result carries :fukan, read as the check starts: the root its configured command resolves fukan from and, where that root is a jj workspace, the commit its working copy sits on, whether the copy holds edits, and whether the root is the fukan project's registered checkout; design:check prints it. A revision that cannot be read is said under :unread and never changes the check's status."
  {:about [design-check/check design-check/fukan-revision nido-design/check] :evidence "round" :reads [design-check/check design-check/fukan-revision nido-design/check] :kind "guarantee" :source "judged"})

(Claim nido-never-moves-fukan
  "nido reads the revision of the root fukan resolves to and never moves the pinned fukan workspace — the jj workspace the documented recipe keeps for the pin: no nido code moves its working copy, so the pin advances only when a person runs that recipe. Fukan roots that are not the pin are outside this claim; a check run against fukan's registered checkout reports :working-copy true."
  {:about [design-check/fukan-revision] :evidence "round" :owner design-check/fukan-revision :reads [design-check/fukan-revision] :kind "guarantee" :source "judged"})

(Claim new-fields-unread
  "Nothing reads :claims or :settled-skips beyond the ledger's append checks and the code that writes them, so settlement, carrying and clearance decide exactly as before."
  {:about [review-settled record-standing] :evidence "round" :reads [review-settled record-standing] :kind "guarantee" :source "judged"})

(Claim fukan-pinned-on-mothership
  "On the mothership the host's :fukan alias resolves to a jj workspace of fukan kept for the pin, not fukan's registered checkout, so a check there reports :working-copy false and a commit made in fukan's working copy leaves the :fukan a check reports unchanged, as one check before and one after such a commit show; nido's docs give the recipe for advancing the pin."
  {:about [design-check/fukan-revision] :evidence "round" :owner design-check/fukan-revision :reads [design-check/fukan-revision] :kind "guarantee" :source "judged"})

(Claim attribution-seen-on-a-run
  "After the change lands, one workstream run on the mothership leaves :claims on at least one :review row, one :layer-completed and one :qa-plan step, each written by the producer asked for it."
  {:about [review-verdict layer-complete* core-buffer] :evidence "round" :reads [review-verdict layer-complete* core-buffer] :kind "guarantee" :source "judged"})

(Claim change-gates-green
  "With the change, bb nido:test passes and bb nido:design:check reports nido's design :satisfied."
  {:about [nido-design/check] :evidence "round" :owner nido-design/check :reads [nido-design/check] :kind "guarantee" :source "judged"})
