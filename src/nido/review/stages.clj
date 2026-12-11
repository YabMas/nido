;; src/nido/review/stages.clj
(ns nido.review.stages
  "The review loop's three stages (review/warden/fix) as {:name :run} maps,
   plus the warden-decision parser. Stages only transform the iteration
   context; the engine owns flow."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.review.launch :as launch]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as claim-model]
   [nido.platform.core :as core]
   [nido.review.cache :as cache]
   [nido.review.pass :as pass]
   [nido.review.conformance :as conformance]
   [nido.review.digest :as digest]
   [nido.review.envision :as envision]
   [nido.review.layers :as layers]
   [nido.review.loop :as loop]
   [nido.review.prompts :as prompts]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as state]
   [nido.platform.jj :as jj]
   [nido.platform.process :as proc]
   [nido.platform.project :as project]))

(def stage-statuses
  "Every status these stages end a run on themselves, beside the ones the engine
   assigns (`nido.review.loop/engine-statuses`).

   The two sets together are the diff loop's whole terminal vocabulary, and the
   ledger's ReviewReport enum has to admit all of it — that enum is closed, and
   an append it refuses is swallowed. See `engine-statuses` for why the check
   lives in a test rather than in the enum itself.

   `:unfixable` is in both: the engine's give-up counter reaches it, and so does
   the review stage, before a round reads anything, when a park has stood too
   long.
   `:unresolved` is in both for the same shape of reason — the engine reaches it
   when a round stops holding something, and the review stage reaches it over a
   round that found nothing while the last run's `:open` list still names a
   layer nobody answered for. `:stack-unmovable` is reached by a throw — see
   `terminal-reasons` — and returned by the fix stage when every layer owed a
   repair is one jj will not rewrite (`layers/read-only`). `:usage-limited` is the warden's or a
   fixer's launch refused by the account — see `usage-limited`.
   `:stratum-undeclared` is a layer naming a stratum the governing design does
   not declare, refused before a reviewer reads it — see `undeclared-strata`."
  #{:stack-conflicted :nothing-to-review :clean :warden-indeterminate :unfixable
    :dry-run :workspace-drifted :fix-unrouted :fix-conflicted :fix-rolled-back
    :fix-declined :fix-timed-out :fix-launch-failed :unresolved :stack-unmovable
    :usage-limited :stratum-undeclared})

(def terminal-reasons
  "The `:reason`s a diff stage throws with that end the run on that status
   rather than crash it, beside the engine's own two about the judge. Passed to
   `nido.review.loop/run-loop` as :terminal-reasons.

   `:stack-unmovable` is jj refusing a step the loop needed on the stack AFTER
   the reviewers had read it and the warden had ruled — see
   `nido.review.layers/refusal`. A layer that is immutable is not such a step:
   the fix stage reads it first and routes only that layer's rulings to
   `:unattempted`. That round's review stands; filed under
   `:review-failed` it would read as one that never happened, and send its
   reader to check a quota first. It is thrown rather than returned because the
   throw is what records the phase that met the refusal as errored, with jj's
   words."
  #{:stack-unmovable})

(defn ^{:malli/schema [:=> [:cat :Finding] :any]}
  default-finding-key
  "How the DIFF review tells one finding from another: the handle the warden
   filed it under.

   Not the place in the code plus the title, which is what a reviewer reports
   and therefore what a fresh reviewer rewrites. A fix moves the code, so the
   file and line move with it; the title is prose, and the same defect described
   again next round is described in different words. Identity derived from any
   of the three is stable only while nothing is happening — and a defect the loop
   cannot move is exactly the one that gets restated, so the check that exists to
   notice it was blind in the one case it was for.

   The handle is assigned once per round, by the only reader that can tell two
   findings are the same defect, and carried forward. The triple survives as the
   fallback for a finding that never reached that reader — an unrecognised repeat
   costs a round, which is the cheaper failure.

   Still wrong for a pass that judges a RECORD: those findings carry no file, no
   line and no handle, and the text they do carry is the very text their fixer
   rewrites — so a record pipeline injects its own, keyed on something its
   amender cannot move. See `nido.review.loop/run-loop`'s :finding-key."
  [f]
  (or (:handle f) [(:file f) (:line-start f) (:title f)]))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  default-attempt-key
  "How the engine's give-up counter tells one ATTEMPT at a diff finding from
   another: its identity paired with the layer the last ruling aimed the repair
   at.

   The counter counts how many times the loop has tried and failed, and a
   finding re-attributed to a different layer has not been tried there yet: the
   three prior rounds worked on the wrong code. Counting bare appearances gave up
   on exactly the round that first routed a finding correctly — the run ended one
   round before the fix it was set up to make.

   The record loops route nothing, pass no attempt key, and are counted by their
   finding identity alone, which is the right reading where nothing is routed."
  [finding-key]
  (fn [f] [(finding-key f) (:owner-layer f)]))

(def ^:private fenced-json-re #"(?s)```json\s*(\{.*?\})\s*```")

(def ^:private dispositions
  "What the parser accepts, read off the same list the warden is told.

   Derived rather than restated: a word offered to the warden that no consumer
   recognises, or accepted here and never offered, is a drift neither side
   fails on. See `prompts/disposition-vocabulary`."
  (into #{} (map :disposition) prompts/disposition-vocabulary))

(def ^:private settling-dispositions
  "The dispositions that END a finding — decided, nothing further owed.

   Read off the same list, so convergence and the carried answers cannot come to
   different views about whether a finding is still open. A finding that is NOT
   settled is one somebody still owes something on, whether that is a fixer, a
   human, or a destination this loop does not have yet."
  (into #{} (comp (filter :settles?) (map :disposition))
        prompts/disposition-vocabulary))

(defn ^{:malli/schema [:=> [:cat :Finding] :boolean]}
  settled?
  "Has this finding been decided? See `settling-dispositions`."
  [f]
  (contains? settling-dispositions (:disposition f)))

(def ^:private kept-dispositions
  "The settled dispositions whose finding is still TRUE of the branch — the
   decision was to live with it rather than that it was never ours.

   Read off the same list, for the same reason as `settling-dispositions`. What
   it separates is what a record must carry: a close is a duplicate, an
   out-of-scope or a false positive and there is nothing left of it once it is
   decided, while a decline is a real defect this branch is shipping and a
   deviation is a layer's own claim it has stopped meeting. Dropping those two
   out of the record along with the closes deletes the only trace that anyone
   agreed to them."
  (into #{} (comp (filter :kept?) (map :disposition))
        prompts/disposition-vocabulary))

(defn ^{:malli/schema [:=> [:cat :Finding] :boolean]}
  kept?
  "Was this finding decided and left standing in the branch? See
   `kept-dispositions`."
  [f]
  (contains? kept-dispositions (:disposition f)))

(defn ^{:malli/schema [:=> [:cat :Finding] :boolean]}
  repair-attempted?
  "Did the round that ruled this finding aim a repair at it?

   `park` is the one ruling that answers a finding by putting it to a human, so
   it launches no fixer and orders no reshape: nothing was tried, and the round
   is no evidence that the loop cannot move the defect. Every other ruling
   either dispatches work or ends the finding.

   And a dispatch is a repair only if a fixer RAN. The fix stage stamps
   `:fixer-ran?` on every finding it handed to a launch, off the same reading
   that files the launch (see `record-launch`), so a finding whose fixer claude
   refused at the door reads false here exactly as it is left out of
   `nido.review.report/fix-attempts`. Unstamped is a round the fix stage has not
   reached yet — the counter is asked after the warden, before any fixer runs —
   and there the ruling is all there is.

   Read by `nido.review.loop/run-loop`'s give-up counter, which asks how many
   repairs were tried and failed. It counted a parked round as a failure, so a
   defect repaired once and parked in the three rounds after it hit the counter
   at four — a round ahead of `park-persists-for`, and through a door
   `park-blocks?` does not gate, which is where the question of whether a
   standing park should stop a run was decided. A launch that never started is
   bounded by `launch-failure-limit` instead, which ends the run on the
   machinery rather than on the defect."
  [f]
  (and (not= :park (:disposition f))
       (not (false? (:fixer-ran? f)))))

(def ^:private requirements
  "Per disposition, the field it is not a decision without and the values that
   field may take — read off the same list the warden is told.

   Derived for the same reason `dispositions` is: a requirement stated to the
   warden and not checked here is prompt text, and one checked here and not
   stated is a rule the warden is failed by without being told."
  (into {}
        (comp (filter :requires)
              (map (juxt :disposition #(select-keys % [:requires :one-of :and-requires]))))
        prompts/disposition-vocabulary))

(defn- unmet-requirement
  "Why disposition `d` is not a decision on ruling `r`, as a sentence for the
   fixer, or nil when it is one.

   The field has to be PROSE — a non-blank string — because that is what the
   next round reads: the answered block hands a close's authority back to the
   reviewer verbatim, and the fix prompt hands a `because` to the fixer. A JSON
   `true` there says nothing to either, and one run returned exactly that.

   A settling disposition is the loop deciding a finding is owed to nobody, so
   the cost of accepting a bad one is a defect that leaves the run looking
   answered. That is the asymmetry the demotion trades on.

   The field a value goes on to require is held to a non-blank string and
   nothing more. Whether a `duplicate_of` names a finding the round holds is
   asked where the round is in scope — see `owed-by` — and not here, where one
   ruling is."
  [d r]
  (when-let [{:keys [requires one-of and-requires]} (get requirements d)]
    (let [v     (get r requires)
          ruled (str "ruled `" (name d) "` ")
          field (str "`" (name requires) "`")
          then  (get and-requires v)
          w     (when then (get r then))]
      (cond
        (or (nil? v) (and (string? v) (str/blank? v)))
        (str ruled "with no " field)

        (not (string? v))
        (str ruled "with " (pr-str v) " where " field " wants a sentence")

        (and one-of (not (some #{v} one-of)))
        (str ruled "on an " field " of \"" v "\", which is not one of "
             (str/join ", " one-of))

        (and then (or (not (string? w)) (str/blank? w)))
        (str ruled "as `" v "` with "
             (if (or (nil? w) (string? w)) "no " (str (pr-str w) " in "))
             "`" (name then) "`")))))

(def ^:private min-citation-chars
  "How much of an invariant a delimited span has to be before it counts as a
   citation of one.

   A citation is a CLAUSE. Below about four words a span is a word or an
   identifier — `sweep`, `same_as` — and those occur inside almost any
   invariant, so a lower threshold would let a `because` quoting its own
   vocabulary pass as a citation of the design. Deliberately not published to
   the warden: a warden told a character count pads to it."
  20)

(defn- citation-text
  "One string reduced to what a substring test should compare on: case, run
   lengths of whitespace and the typographic variants a model emits for quotes,
   apostrophes and dashes it is copying are differences nobody intended."
  [s]
  (-> (str s)
      (str/replace #"[‘’ʼ]" "'")
      (str/replace #"[“”]" "\"")
      (str/replace #"[‐-―]" "-")
      str/lower-case
      (str/replace #"\s+" " ")
      str/trim))

(defn- quoted-spans
  "The delimited spans of `s`, as `citation-text` compares them.

   Double quotes and backticks both delimit: the warden is writing JSON, where
   the first has to be escaped, and reaches for the second when it would rather
   not. `cites?` is what keeps the backtick spelling from turning every mention
   of a field name into a citation."
  [s]
  (map (comp str/trim second) (re-seq #"[\"`]([^\"`]+)[\"`]" s)))

(defn- cites?
  "What the quoted span `q` cites among `invariants`, as `design-invariants` gives
   them — the claim's id in the shared model, the clause before it — or nil.

   A clause-sized span cites the clause it sits inside. In the shared model a
   span also cites a claim by being its whole id, whatever its length; part of
   an id cites nothing. Wording copied out of a claim's statement resolves to
   that claim, because the warden is shown the statement beside its id and a
   copy of it is the same text the id names — refusing it would prefix a correct
   ground with \"not a licence\" and teach the fixer to disregard true refusals.
   A paraphrase still matches nothing; that is the restatement this exists for."
  [{:keys [ids statements clauses]} q]
  (or (when ids
        (some #(when (= (citation-text %) q) %) ids))
      (when (>= (count q) min-citation-chars)
        (if statements
          (some (fn [[id statement]] (when (str/includes? statement q) id)) statements)
          (some #(when (str/includes? % q) %) clauses)))))

(defn- design-invariants
  "What a citation of `design` may name. For a design whose claims are named by id — the shared
   model, or an envisioned design (`report.model/by-id?`) —
   `{:ids :statements}`: its claims' ids as the record spells them, and each id's
   statement as `citation-text` compares it, so `cites?` can resolve copied
   wording to the claim it came from. Before it, `{:clauses}`, every invariant
   clause compared the same way. Empty for a workstream with no record.

   `:clauses` never accompanies `:ids`: `cite-invariants` reads `:ids` alone, and
   a reviewer's `contradicts` on a claim has to be its id exactly, since it goes
   on as that claim's name."
  [design]
  (let [claims (claim-model/claims design)]
    (if (claim-model/by-id? design)
      {:ids        (into #{} (keep :id) claims)
       :statements (into {}
                         (comp (filter :id)
                               (map (juxt :id (comp citation-text :statement)))
                               (remove (comp str/blank? second)))
                         claims)}
      {:clauses (into []
                      (comp (map :statement) (map citation-text) (remove str/blank?))
                      claims)})))

(defn- cite-invariants
  "Hold each finding's `:contradicts` against the design's own clauses, and keep
   only the ones that are actually there.

   The reviewer prompt tells a reviewer the field is checked against the list, so
   this is what makes that sentence true. A promise of a check that no code
   performs is worse than no promise: it buys the compliance of whoever believed
   it and none of the guarantee.

   The same rule and the same reason as `uncited-invariant` one reader
   downstream: an invariant is a text inside the prompt that quoted it, which
   makes this the one claim in the loop a string comparison settles at no agent
   cost. And the same failure it exists for — a clause restated slightly wider is
   a DIFFERENT rule, and everything after here acts on the words the citation
   carries. A design in the shared model is cited by a claim's id, so there the
   field has to BE one exactly: it goes on as that claim's name. Before it, the
   field has to sit inside a clause, through the same normalisation.

   A citation that matches nothing is MOVED rather than dropped, to
   `:miscited`. The reviewer's reading may be right even where its quoting was
   sloppy, and the warden is the reader that can tell; deleting it would take
   away the finding's whole account of why it thought the design was in question.
   What it must not do is keep counting as a citation, because ground (a) turns
   on one."
  [findings design]
  (let [{:keys [ids clauses]} (design-invariants design)]
    (mapv (fn [f]
            (if-let [c (:contradicts f)]
              (if (if ids
                    (contains? ids c)
                    (some #(str/includes? % (citation-text c)) clauses))
                f
                (-> f (dissoc :contradicts) (assoc :miscited c)))
              f))
          findings)))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :map]] [:vector :string]]}
  swept-claims
  "The design's claims a warden ruled a SWEEP for earlier in this run — cited in
   a swept `fix` ruling's `because`, or in its finding's `contradicts` — each
   rendered as the reviewer is shown claims: `[id] statement` in the shared
   model, the clause before it. In the design's order, each once.

   Read from what was quoted rather than from a field, because a quote is the
   one part of a ruling the loop has already checked against the record (see
   `uncited-invariant`); a sweep whose `because` cites no claim contributes
   nothing, which is the cheap direction — a lens missed costs a round, a lens
   invented points every reviewer at a claim nothing broke."
  [history design]
  (if-not design
    []
    (let [inv   (design-invariants design)
          cited (into #{}
                      (comp (mapcat :findings)
                            (filter #(and (:sweep %) (= :fix (:disposition %))))
                            (mapcat (fn [f]
                                      (cond-> (vec (quoted-spans (citation-text (:because f))))
                                        (:contradicts f) (conj (citation-text (:contradicts f))))))
                            (keep #(cites? inv %)))
                      history)
          model? (claim-model/by-id? design)]
      (into []
            (keep (fn [{:keys [id statement]}]
                    (when (if model?
                            (contains? cited id)
                            (contains? cited (citation-text statement)))
                      (if model? (str "[" id "] " statement) (str statement)))))
            (claim-model/claims design)))))

(defn- appeals-to-invariant?
  "Whether `text` uses the citation cue as a word of its prose. A token holding
   `/` or `.clj` is a path, and a file named for an invariant is no appeal to
   one."
  [text]
  (let [prose (->> (str/split text #" ")
                   (remove #(or (str/includes? % "/") (str/includes? % ".clj")))
                   (str/join " "))]
    (boolean (re-find (re-pattern (str "\\b" prompts/invariant-citation-cue "s?\\b")) prose))))

(defn- uncited-invariant
  "Why this `because` does not establish the design invariant it appeals to, as
   a sentence for the fixer, or nil when it appeals to none.

   The word is the trigger and a verbatim quote is the discharge. A warden is
   report-only and holds no tools, so almost nothing it asserts is falsifiable
   by the loop — but an invariant is a text inside its own prompt, which makes
   this the one claim a string comparison settles at no agent cost.

   What it is for: a `because` is the only sentence the loop carries from the
   warden to the fixer, and `fix-prompt` renders it as the reviewer of the whole
   stack speaking. A warden restated the invariant it was holding in a weaker
   form there — an edge traced to a call inside a method's own FORM became every
   candidate call being in the FILE that writes the method — the fixer took the
   licence explicitly, and the post-loop verdict found the repair broke the very
   invariant the ruling claimed to satisfy.

   It fires on a MENTION rather than on a claim, so a `because` saying no
   invariant is in play is refused too. That costs one sentence in front of a
   sentence and the warden can avoid it by quoting or by not reaching for the
   word; the alternative — a citation field the warden may simply omit — leaves
   the paraphrase exactly as unchecked as it was."
  [because invariants]
  (when (string? because)
    (let [text (citation-text because)]
      (when (appeals-to-invariant? text)
        (cond
          (empty? (or (:ids invariants) (:clauses invariants)))
          "the warden leaned on a design invariant and this workstream records none"

          (not-any? #(cites? invariants %) (quoted-spans text))
          (str "the warden leaned on a design invariant without quoting one the "
               "record contains, so that ground is not a licence"))))))

(defn- ruling
  "One per-finding ruling from the warden's JSON.

   A disposition outside the vocabulary is read as :fix rather than dropped —
   the fail-safe direction, and the one that keeps \"nothing is dropped\" true
   of a malformed answer. A disposition INSIDE it that omits what the
   vocabulary says it requires goes the same way, and for the stronger reason:
   an unknown word settles nothing, while a close on an authority nobody named
   ends a finding while appearing to have grounds, and rides into the next
   round as an answer the reviewer is told not to re-argue.

   The rejected field is dropped rather than carried, so no reader downstream
   renders a ground the loop refused; `:because` says what was rejected, in
   front of whatever the warden wrote, because that is the one channel that
   reaches both the report and the fixer.

   An unquoted appeal to a design invariant is refused through that same
   channel and leaves the DISPOSITION alone. Demotion is the fail-safe for a
   missing field because a settling ruling with one is a shrug, but the ruling
   an unchecked invariant most often licenses is already `fix`, and demoting the
   others would hand a design question to a fixer — which is the one move the
   warden is told never to make about one. It is the ground that fails here,
   not the ruling; see `uncited-invariant`."
  [r invariants]
  (let [d       (some-> (:disposition r) keyword)
        d       (if (contains? dispositions d) d :fix)
        unmet   (unmet-requirement d r)
        uncited (uncited-invariant (:because r) invariants)
        refused (str/join "; and " (remove nil?
                                          [(when unmet
                                             (str "the warden " unmet
                                                  ", so this is being fixed rather than settled"))
                                           uncited]))
        base    {:id          (:id r)
                 :same-as     (:same_as r)
                 ;; A class link, not an identity: never beside a `same_as`,
                 ;; which already files the finding under the earlier handle and
                 ;; so already carries its class.
                 :sibling-of  (when-not (:same_as r) (:sibling_of r))
                 :owner-layer (:owner_layer r)
                 :disposition d
                 :authority   (:authority r)
                 :of          (:of r)
                 ;; Only on the ground that asks for it. The answer shape offers
                 ;; the field on every ruling, and a pointer filled in beside
                 ;; any other authority would have `owed-by` hold a layer open
                 ;; over the template.
                 :duplicate-of (when (= :duplicate_of
                                        (get-in requirements [d :and-requires (:authority r)]))
                                 (:duplicate_of r))
                 ;; Whether this finding is one instance of a class the fixer
                 ;; should sweep. The warden recognises a recurring family
                 ;; unprompted — it says so in `because`, in prose, every time —
                 ;; and had no field to say it in.
                 :sweep       (boolean (:sweep r))
                 ;; Which earlier round's repair created this defect. Only a
                 ;; positive integer is a round; anything else is no attribution.
                 ;; Whether it names a round BEFORE this one is `attributed-before`.
                 :introduced-by-round (let [n (:introduced_by_round r)]
                                        (when (and (integer? n) (pos? n)) n))
                 ;; Where the repair is written, when the warden read that it is
                 ;; not only the finding's file. `within-the-fence` places by it.
                 :repair-files (not-empty (pass/repair-files (:repair_files r)))
                 :because     (:because r)}]
    ;; The demotion runs FIRST: the field it clears is sometimes `because`
    ;; itself — a decline is not one without a reason — and clearing it after
    ;; the refusal was written would drop the sentence explaining the demotion.
    (cond-> base
      unmet
      (-> (assoc (get-in requirements [d :requires]) nil)
          (assoc :duplicate-of nil)
          (assoc :disposition :fix))

      (seq refused)
      (assoc :because (str refused
                           (let [b (:because r)]
                             (when (and (string? b) (not (str/blank? b)))
                               (str " — it said: " b))))))))

(defn- standing-items
  "The warden's `standing` entries, normalised — what it says is open and is
   handing to nobody this round.

   Settled here rather than downstream, unlike `:promote`: a promotion becomes a
   finding and so has to be weighed against the ids and layers the round holds,
   while a standing item is a report about the branch and is answerable from its
   own two fields. Nothing in the loop acts on one, which is what it is saying.

   An entry with an empty `what` names nothing and is dropped; two entries
   naming the same thing are one. Both are what a warden restating its list
   whole every round will produce, and neither is worth a round-trip to ask
   about."
  [xs]
  (into []
        (comp (map (fn [s]
                     (cond-> {:what (str/trim (str (:what s)))}
                       (not (str/blank? (str (:why_no_finding s))))
                       (assoc :why-no-finding (str/trim (str (:why_no_finding s)))))))
              (remove #(str/blank? (:what %)))
              (distinct))
        xs))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  wrote-tool-calls?
  "Whether an answer from a launch that holds no tools has a tool call written
   out as text anywhere OUTSIDE its fenced json block.

   Such an answer is degenerate whatever its json says. The call ran nothing, so
   whatever follows it — a ruling that a higher layer repairs the defect, a
   standing item quoting `12: [brian.chatbot-creation.sessions ...]` — rests on
   output the model wrote for itself, and one warden reported exactly that
   invented grep as fact. The json block itself is not searched: a `because`
   may quote the markup when the code under review is about it."
  [text]
  (boolean
   (when (string? text)
     (let [outside (if-let [[whole] (last (re-seq fenced-json-re text))]
                     (str/replace text whole "")
                     text)]
       (re-find #"<invoke\b|<function_result" outside)))))

(defn ^{:malli/schema [:function
                       [:=> [:cat :string] :map]
                       [:=> [:cat :string [:maybe :map]] :map]]}
  parse-warden-decision
  "Last fenced ```json block in `text` -> {:decision :reason :rulings :promote
   :standing}. Unparseable -> indeterminate.

   `:promote` is carried raw, exactly as the warden wrote it. A ruling names a
   finding this round already holds, so the parser can decide on its own whether
   it is a decision; a promotion names a defect that is not a finding yet, and
   whether it can become one turns on what else the round holds — the ids
   already raised, the layers in the stack. `promoted-findings` asks that, where
   both are in scope.

   `:standing` is neither, and `standing-items` settles it here: it is what the
   round is NOT acting on, so no other part of the round can contradict it.

   `design` is the record the warden was SHOWN, and it is an argument rather
   than a read so that `uncited-invariant` compares a quote against the very
   text the prompt rendered. Re-reading the ledger here would let the two
   diverge, and a quote failing to match would then mean either a restatement or
   an amendment landing mid-run. Omitted, every appeal to an invariant is
   refused — which is the answer for a workstream that records none.

   An answer that `wrote-tool-calls?` is indeterminate before its json is read."
  ([text] (parse-warden-decision text nil))
  ([text design]
   (let [invariants (design-invariants design)
         block      (when (string? text) (last (re-seq fenced-json-re text)))]
     (cond
       (wrote-tool-calls? text)
       {:decision :indeterminate
        :reason   "the answer wrote tool calls as text — they ran nothing, so its rulings may rest on output it invented"}

       (second block)
       (try
         (let [m (json/parse-string (second block) true)
               d (keyword (:decision m))]
           (if (contains? #{:continue :stop :escalate} d)
             {:decision d
              :reason   (:reason m)
              :rulings  (into [] (comp (filter :id) (map #(ruling % invariants)))
                              (:findings m))
              :promote  (vec (:promote m))
              :standing (standing-items (:standing m))}
             {:decision :indeterminate :reason (str "unknown decision: " (:decision m))}))
         (catch Exception e
           {:decision :indeterminate :reason (str "unparseable: " (ex-message e))}))

       :else
       {:decision :indeterminate :reason "no json decision block"}))))

(def ^:dynamic *claimed-ws*
  "The [project ws-id] whose review claim the running loop holds, bound by the loop verb for as
   long as it holds it, or nil outside a loop. While bound it is the workstream every round
   resolves: a loop's rounds read and append only where its claim is, whatever the session's
   association says by then."
  nil)

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  project+ws-from-cwd
  "The workstream a verb run at `cwd` works on, as [project ws-id], or nil: the one a loop holds
   the claim of (`*claimed-ws*`), else the core turn's it runs in (`ws/turn-ws`), else the open one
   a unit of which has the session `cwd` is the worktree of (`ws/of-session`). A person's own
   session is no workstream's, so a verb run there names its workstream itself. Every verb that
   writes to or reads from \"its\" workstream finds it here."
  [cwd]
  (try
    (or *claimed-ws*
        (ws/turn-ws)
        (when-let [{:keys [project session]} (lifecycle/session-from-cwd cwd)]
          (when-let [ws-id (ws/of-session (keyword project) session)]
            [(keyword project) ws-id])))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  session-stack
  "This session's layers, bottom→top, or [] when cwd resolves to no session (a
   review run outside a nido worktree still has to work — it just has no stack
   to land on)."
  [cwd base]
  (try
    (if-let [session (:session (lifecycle/session-from-cwd cwd))]
      (layers/stack cwd session (or base "main"))
      [])
    (catch Throwable _ [])))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  in-parallel
  "Run every thunk at once, preserving order.

   UNBOUNDED, and that is the point. These are codex processes that spend their
   life waiting on an API, so the machine is not what a bound would protect —
   and the bound that was here (six) cost more than it saved. It chunked with
   `partition-all`, so chunk N+1 waited on the SLOWEST member of chunk N rather
   than on a free slot: measured across the runs on disk, a round of nine
   reviewed targets took 822s against a slowest single review of 442s, while a
   round of six took 600s against a slowest of 599s. A stack pays that penalty
   exactly when it is wide, which is when the parallelism was the whole reason
   to cut it into layers.

   An exception in any thunk propagates carrying its ORIGINAL ex-data: a bare
   future deref wraps it in ExecutionException, which would hide the `:reason` a
   caller branches on and turn a handled failure into an unhandled crash.

   The review fan-out deliberately does NOT lean on that. A throw here abandons
   the results after it, and for a fan-out of codex reviews those are results
   that have already been paid for — so `review-target!` returns its failure as
   a value and the stage decides what to do with it."
  [thunks]
  (let [futs (mapv #(future (%)) thunks)]
    (mapv (fn [f]
            (try @f
                 (catch java.util.concurrent.ExecutionException e
                   (throw (or (.getCause e) e)))))
          futs)))

(def ^:private stack-label
  "The composition target's label — what its findings are stamped :from-layer
   with, and so how they are told apart from a layer's own."
  "stack")

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  composition-of
  "What the composition pass is told about the stack it is composing: one entry
   per layer, in stack order, carrying the range that layer contributes, the rev
   of the tree its own PR would merge, what it claims, what it declared out of
   scope, and what it touches.

   Built here rather than from the round's results, because the composition pass
   runs IN that round: `build-toc` reads each target's manifest once its review
   has returned, which is exactly too late to prime one with.

   The revisions are the point. The warden gets `toc-block` — a map with no
   coordinates — precisely so it cannot re-derive the layers around it. The
   composition pass gets the coordinates for the opposite reason: it is asked
   whether each piece holds together where it sits, and a layer's own tip is the
   only place that can be looked at rather than guessed."
  [cwd targets]
  (into []
        (map (fn [{:keys [label index from to brief]}]
               {:label        label
                :index        index
                :from         from
                :tip          to
                :claim        (:claims brief)
                :out-of-scope (:out-of-scope brief)
                :files        (pass/changed-files cwd from to)}))
        targets))

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  review-targets
  "What this round reviews: one target per layer, bounded by that layer's brief,
   plus one over the whole stack.

   Each layer target carries its :index — its 1-based place in the stack, which
   is known here and nowhere else downstream: `layers/ranges` hands them over
   bottom→top, and after this the order is just the order of a vector. The
   whole-stack target deliberately has none, because it is not a layer.

   The whole-stack target is what finds a defect that exists only in the
   COMPOSITION of two layers — something no layer reviewer can see, since each
   one is shown a diff in which the other layer does not appear. It is therefore
   only worth running when there are at least two layers to compose; below that
   it is the same diff twice, and the stack target is the only one.

   With layers to compose it also carries :composition, and that is what makes
   it a composition pass rather than a second, wider layer review. Without it
   the target is the flat-branch reviewer pointed at the whole branch and never
   told a stack exists — so it re-derives every layer it was supposed to trust,
   and the findings that are genuinely its own come back indistinguishable from
   the ones the layer reviews already hold."
  [cwd base]
  (let [base-rev (pass/merge-base cwd base)
        stack    (session-stack cwd base)
        whole    {:label stack-label :from base-rev :to "@" :brief nil :stack? true}]
    (if (< (count stack) 2)
      [whole]
      (let [per-layer (into []
                            (map-indexed
                             (fn [i r] (let [b (layers/brief cwd (:from r) (:to r))]
                                         {:label  (or (:slug r) (:bookmark r))
                                          :index  (inc i)
                                          :layer  r
                                          :from   (:from r)
                                          :to     (:to r)
                                          :brief  b
                                          :brief? (layers/carries-brief? b)})))
                            (layers/ranges stack base-rev))]
        (conj per-layer
              (assoc whole :composition
                     {:layers (composition-of cwd per-layer)}))))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  with-composition-memory
  "Hand the composition target the composition findings this run already made.

   It is the only reader that can see across layers, and it starts cold every
   round: nothing tells it what it reported last time. So a pass that finds one
   cut reports it, sees the same stack next round, and reports it again — three
   rounds of a full fan-out to say one thing once. Its own prior findings cost
   nothing to recognise and are the cheapest possible way to make it look
   somewhere else.

   Nothing it adds reaches the target's cache key: `with-patch-hashes` builds
   that from the layers and their patches, so a value that changes every round
   cannot switch the cache off by living here."
  [targets history]
  (let [prior (into []
                    (comp (mapcat (fn [h]
                                    (map #(assoc % :round (:iter h)) (:findings h))))
                          (filter #(= stack-label (:from-layer %)))
                          (map #(select-keys % [:round :title :kind])))
                    history)]
    (if (empty? prior)
      targets
      (mapv (fn [t]
              (cond-> t
                (:composition t) (assoc-in [:composition :already-reported] prior)))
            targets))))

(defn- fix-label
  "The label a fix stage records against this target, which is not always the
   label the review stage gave it.

   A branch with no layers is reviewed by one whole-stack target labelled
   `stack`, and `fix-plan` groups the same branch under nil — it has no layer to
   name. The two vocabularies meet only here, and matching them on the review
   label alone silently loses the memory in exactly the flat case, which is most
   sessions. A whole-stack target with no `:composition` is by construction the
   flat one: `review-targets` attaches that key only when there are layers to
   compose."
  [t]
  (if (and (:stack? t) (not (:composition t))) nil (:label t)))

;; Defined below, beside the other readings of the carry.
(declare unstarted-fixers)

(defn ^{:malli/schema [:=> [:cat :any :any] [:sequential :map]]}
  fix-outcomes
  "What the fix stage has recorded of its fixers this run, one row per outcome,
   oldest round first. `:outcome` is one of four:

     :landed    — a repair in the branch, at `:commit`
     :refused   — a repair the stack put back; `:conflicted` is what the rebase
                  collided with, and `:commit` names an edit that is not in the
                  branch, reachable only through the operation log
     :declined  — findings a fixer answered instead of repairing, and its words:
                  with no edit, its argument for writing none; with `:commit`,
                  what it left partial, residual or disputed beside the edit
                  it landed there
     :unstarted — a launch that never took a turn; `:exit-code` where it left one

   Every row carries `:layer` (nil on a branch with no layers), `:round`, and the
   `:findings` it was handed as `{:id :title :sweep}`, named by handle where the
   warden gave one, as `:handed` is. A landed row carries the fixer's
   `:verified` where it has one — see `fixer-verified`. On a landed row, a finding the fixer
   answered rather than repaired carries `:answer` — :absent, :refuted,
   :rerouted, :partial, :residual or :disputed — because a commit beside a
   handed id is not a repair of it; one it left as repaired carries
   `:unverified` where the fixer ran nothing to check the repair, since the
   next reviewer of those lines is then the first reader to check it at all.
   `:account` is what the fixer said, where it
   said anything. An unstarted row's findings have ids only: the launch record
   holds nothing else.

   ONE derivation for every reader of these — the next reviewer of a layer, the
   warden, the design judge — because a reader reasons as if what it is not
   shown did not happen. Each takes the whole record and renders what it can
   use, so none is left with whatever subset was wired to it.

   Flat, with the layer a field of each row rather than a grouping over them:
   the warden is asked to place an account's contents against a layer OTHER
   than the one it is filed under, so the label has to be something it reads.

   Landed rows come off `history`, the rest off `carry`, and each keeps the
   lifetime its channel gives it: a refusal or a decline lives while its
   findings are open (see `carried-while-open`), an unstarted launch until a
   later fixer on its layer runs (see `unstarted-fixers`), and a landed repair
   for the whole run, because it is in the code whatever became of its finding.
   Titles on a landed row come from the round the fix was in: a later round
   rewords a finding, and the words the fixer saw are that round's."
  [history carry]
  (let [carried  (fn [findings] (mapv #(select-keys % [:id :title :sweep]) findings))
        landed   (for [{:keys [iter fixes findings]} history
                       :let [by-id (into {} (map (juxt #(or (:handle %) (:id %)) identity))
                                         findings)]
                       {:keys [layer commit handed account] :as fix} fixes
                       :let [answer (into {}
                                          (for [k [:absent :refuted :rerouted :partial :residual]
                                                {:keys [id]} (get fix k)]
                                            [id k]))
                             answer (into answer (map (fn [id] [id :disputed])) (:disputed fix))
                             unverified? (and (map? (:verified fix))
                                              (not (:ran? (:verified fix))))]]
                   (cond-> {:outcome :landed :layer layer :round iter
                            :findings (mapv (fn [h]
                                              (let [f (get by-id h)]
                                                (cond-> {:id h
                                                         :title (or (:title f) h)
                                                         :sweep (boolean (:sweep f))}
                                                  (answer h) (assoc :answer (answer h))
                                                  (and unverified? (not (answer h)))
                                                  (assoc :unverified true))))
                                            handed)}
                     commit                             (assoc :commit commit)
                     (:verified fix)                    (assoc :verified (:verified fix))
                     (not (str/blank? (str account)))   (assoc :account (str account))))
        refused  (for [[label {:keys [since commit account conflicted findings]}]
                       (:rolled-back carry)]
                   (cond-> {:outcome :refused :layer label :round since
                            :conflicted (vec conflicted)
                            :findings (carried findings)}
                     commit                             (assoc :commit commit)
                     (not (str/blank? (str account)))   (assoc :account (str account))))
        declined (for [[label {:keys [since reason findings commit]}] (:fixer-declines carry)]
                   (cond-> {:outcome :declined :layer label :round since
                            :findings (mapv #(select-keys % [:id :title :sweep :answer :evidence])
                                            findings)}
                     commit                             (assoc :commit commit)
                     (not (str/blank? (str reason)))    (assoc :account (str reason))))
        unstarted (for [{:keys [layer round handed exit-code]}
                        (unstarted-fixers (:fixer-launches carry))]
                    (cond-> {:outcome :unstarted :layer layer :round round
                             :findings (mapv (fn [id] {:id id}) handed)}
                      (some? exit-code) (assoc :exit-code exit-code)))]
    (->> (concat landed refused declined unstarted)
         (sort-by (juxt #(or (:round %) 0) (comp str :layer)))
         vec)))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  with-fix-memory
  "Hand each target its own layer's rows of `outcomes` — a `fix-outcomes` —
   where a fixer RAN: a repair that landed, one the stack put back, and an
   argument for writing none. And, marked `:above`, every repair that landed on
   a HIGHER layer for a finding this target reported, carrying only the findings
   it reported. `rounds` is each round's findings, oldest first; reported means
   raised under the repaired handle in one of them.

   Every reviewer starts cold and is shown a diff, so nothing else in the loop
   asks whether a fix closed what it was handed. A swept defect came back at the
   same window in rounds 2, 3 and 4 of one run, each time as a fresh finding,
   because the reviewer reading those lines had never been told a repair for
   them had already landed there.

   A refused repair and a decline are here for the mirror-image reason. Neither
   moved the code, so the reviewer reading it next has no diff to notice — one
   round re-read a byte-identical patch and returned `correct` on a P2 the round
   before had ruled `fix`. All three are one list in round order, because they
   answer one question: what has a fixer already tried here.

   A launch that never started is not in it. It wrote nothing and said nothing,
   and the ids it was handed name nothing in a reviewer's vocabulary; the warden
   and the design judge are its readers.

   The `:above` rows are the one repair a reviewer cannot see from its own
   range. The warden files a finding under the layer that owns it, which need
   not be the layer whose reviewer read it, and the repair lands up there — while
   the reporting layer is still read at its own head, beneath it, where the
   defect is genuinely present. So it comes back every round, under a new id
   whenever the anchor drifts a line or the title is reworded, and one round
   sent a fixer after it that found the repair already in. The stack collapses
   at land time, so nothing structural closes that; the memory has to follow
   the finding. Landed rows only, and higher layers only: a refusal or a
   decline moved nothing, and a repair below is in the tree this reviewer
   reads.

   A warden promotion is reported by no layer, so the first time a layer raises
   one is not matched: that report is what ties the two. Nor is a report made
   in a round that landed nothing, which the history does not keep.

   Keyed on the layer label, which is what `fix-plan` groups by and what the
   commit is recorded under — except on a branch with no layers, where the two
   sides spell the same thing differently; see `fix-label`. Heights are the
   targets' order, bottom→top; the whole-stack target has none, since every
   repair is inside its range.

   Like `with-composition-memory`, nothing it adds reaches the cache key —
   `with-patch-hashes` builds that from the range, so a value that changes every
   round cannot switch the cache off by living here."
  [targets outcomes rounds]
  (let [rows     (remove #(= :unstarted (:outcome %)) outcomes)
        height   (into {} (map-indexed (fn [i t] [(:label t) i])) (remove :stack? targets))
        reported (reduce (fn [m f]
                           (update m (:from-layer f) (fnil conj #{}) (or (:handle f) (:id f))))
                         {} (apply concat rounds))
        above    (fn [t {:keys [outcome layer findings] :as row}]
                   (let [h    (height (:label t))
                         up   (height layer)
                         mine (filterv (comp (get reported (:label t) #{}) :id) findings)]
                     (when (and h up (< h up) (= :landed outcome) (seq mine))
                       (assoc row :above true :findings mine))))]
    (mapv (fn [t]
            (if-let [prior (seq (keep #(if (= (fix-label t) (:layer %)) % (above t %))
                                      rows))]
              (assoc t :prior-fixes (vec prior))
              t))
          targets)))

;; Defined below, with the other readings taken off the workstream's ledger.
(declare standing-needs prior-open with-layer-moves prior-standing discover-design-record discover-baseline
         off-yardstick)

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  with-standing-needs
  "Hand each target what the last run's design verdict left outstanding, so a
   reviewer can turn it into a finding — see `standing-needs`.

   Never the composition pass. The verdict names located defects in code, and
   that pass is asked whether the cut holds and is told in as many words not to
   report what the layer reviews are already holding; a defect at a line is
   exactly what it must not answer with. The flat whole-stack target has no
   `:composition` and does get it — on a branch with no layers it is the only
   reviewer there is.

   Nothing it adds reaches the cache key, for the reason `with-fix-memory` gives:
   `with-patch-hashes` builds that from the range, so a value that changes
   between runs cannot switch the cache off by living here. That matters more
   here than there — a standing item is the same string every round, and a
   target skipped on a converged hash is a target whose code nobody is claiming
   changed."
  [targets standing]
  (if-not standing
    targets
    (mapv #(cond-> % (nil? (:composition %)) (assoc :standing standing))
          targets)))

(defn- touching
  "The labels of the `toc` layers whose files include `file`, bottom→top; empty
   for a blank file or one no layer touches. Both paths are resolved against
   `cwd` before they are compared: a finding's file is absolute, and the file
   lists are relative to the worktree."
  [cwd toc file]
  (let [path #(str (fs/normalize (fs/path (str cwd) (str %))))]
    (if (str/blank? (str file))
      []
      (let [target (path file)]
        (into [] (comp (filter (fn [{:keys [files]}] (some #(= target (path %)) files)))
                       (map :label))
              toc)))))

(defn- cited-files
  "Every distinct file `findings` cite or name as a repair site, each with the
   layers touching it — `{:file :layers}`, in the order first named. Read by the
   warden beside the stack map.

   The map lists each layer's files capped, and the warden owns a finding at
   the highest layer touching its file. A file past the cap is one it cannot
   place, so it guessed — owning a domain defect at the layer that plausibly
   calls it, in its own words unable to verify — and the guess reached a
   fixer, then a person's standing list. Uncapped here because these are the
   only files a ruling has to place. A file no layer touches is listed with
   none, which is itself the answer. A repair site counts as a cited file: the
   owner a ruling names is the layer allowed to edit where the repair is
   written, which is often a test beside the file the finding cites."
  [cwd toc findings]
  (into []
        (comp (mapcat #(cons (:file %) (:repair-files %)))
              (remove nil?) (map str) (remove str/blank?) (distinct)
              (map (fn [f] {:file f :layers (touching cwd toc f)})))
        findings))

(defn ^{:malli/schema [:=> [:cat :Path :any :any :any] [:maybe :string]]}
  placed-on
  "The layer of `toc` a finding NO REVIEWER RAISED is owed of: `named` when that
   is one of its layers, otherwise the highest layer whose files include `file`,
   and nil when neither places it. `toc` is the round's, bottom→top — see
   `build-toc`.

   Two kinds of finding enter a run naming their layer instead of being read off
   one: a warden's promotion, and a row the last run left open. Either can name
   no layer the stack has — a warden that gave null, a label a rename or a fold
   has since removed — and a finding owed of no layer holds no layer's
   convergence open and reaches no layer's reviewer, while every count still
   calls it open. Both are placed here, so the rule and its tie-break are stated
   once for both.

   A named layer the stack still has wins: whoever named it read more than a
   path. A file several layers touch goes to the HIGHEST of them. Nothing above
   that layer changes the file, so a repair made there is rebased over no later
   edit to it, where one made lower down is rebased through every one of them —
   the collision the fix stage rolls back.

   Both paths are resolved against `cwd` before they are compared: a finding's
   file is absolute, and the file lists are relative to the worktree."
  [cwd toc named file]
  (if (contains? (into #{} (map :label) toc) named)
    named
    (peek (touching cwd toc file))))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :any]}
  within-the-fence
  "`findings` with every `:fix` ruling owned by a layer whose fixer may edit
   where its repair is written: one owned below the highest layer touching those
   files is moved up to it, and its `:because` says so. Every other ruling, and
   every finding with no file or on an unlayered branch, is returned as it was.

   Where the repair is written is the finding's `:repair-files` when it names
   any — the warden's, else the reviewer's — and its `:file` otherwise. Not the
   two together: a symptom cited in a file a higher layer touches, repaired in
   a file only a lower one touches, moved up by its symptom went to a fixer that
   could not make the repair. Of several repair files the highest toucher of
   any is the one whose fixer may edit them all.

   The warden attributes by where a defect was CAUSED, and the fixer is fenced by
   where a repair may be WRITTEN — every file a layer above its own touches is
   not its to edit, because rebasing that layer over the edit is what
   `run-fix-stage` rolls back. Where the two disagree the fixer declines, or
   obeys the finding over the fence and loses the whole attempt, and the next
   round hands the same finding to the same layer. The layer the fence permits
   is the one `placed-on` already chooses for a file: the highest that touches
   it.

   Only ever UP. An owner above every toucher is one the warden moved there on
   purpose — a claim that covers the remedy — and nothing above it is rebased
   through the file; an owner naming no layer is the top layer's already, by
   `owned-by`."
  [cwd toc findings]
  (if (empty? toc)
    findings
    (let [at  (into {} (map-indexed (fn [i {:keys [label]}] [label i])) toc)
          top (dec (count toc))]
      (mapv (fn [{:keys [owner-layer disposition file repair-files] :as f}]
              (let [sites   (or (seq repair-files) [file])
                    placed  (when (= :fix disposition)
                              (keep (fn [site]
                                      (when-let [l (placed-on cwd toc nil site)] [l site]))
                                    sites))
                    [highest site] (when (seq placed) (apply max-key (comp at first) placed))]
                (if (and highest (> (at highest) (get at owner-layer top)))
                  (assoc f
                         :owner-layer highest
                         :because (str/join
                                   " — "
                                   (remove str/blank?
                                           [(:because f)
                                            (str "moved up from " owner-layer " to " highest
                                                 ", the highest layer touching " site
                                                 (when (seq repair-files) ", where the repair is written")
                                                 ": a fixer below it may not edit that file")])))
                  f)))
            findings))))

(defn- already-rewritten-above
  "`findings` with every `:fix` owned ABOVE the layer that reported it ruled a
   broken-intermediate `deviation` instead, when an earlier round of this run
   found a finding from below that same owner, on the same file, absent at the
   owner's head — closed as `absent-at-head`, or the deviation `absent-ruling`
   settles that answer as. `toc` is the stack bottom→top, `history` each earlier
   round's findings.

   The warden cannot read the owner's head, and that answer is the evidence that
   the owner rewrote the code the lower layer saw: in review-82abf881 two later
   findings on the file were sent up as `fix` anyway, and the fixer found
   nothing either time. The reporting layer's tip still holds the defect by the
   stack's cut — the deviation `broken-intermediates` would derive from the fix,
   made without a fixer launch. A reviewer on the owner who finds it at its head
   raises it from that layer, which this never touches."
  [cwd toc history findings]
  (let [at   (into {} (map-indexed (fn [i {:keys [label]}] [label i])) toc)
        path #(when-not (str/blank? (str %)) (str (fs/normalize (fs/path cwd (str %)))))
        above? (fn [{:keys [from-layer owner-layer]}]
                 (and (at from-layer) (at owner-layer) (> (at owner-layer) (at from-layer))))
        gone (into #{}
                   (comp cat
                         (filter #(and (above? %)
                                       (or (and (= :deviation (some-> (:disposition %) keyword))
                                                (= :broken-intermediate (some-> (:kind %) keyword)))
                                           (and (= :closed (:disposition %))
                                                (= "absent-at-head" (some-> (:authority %) name))))))
                         (keep #(when-let [p (path (:file %))] [(:owner-layer %) p])))
                   history)
        claims (into {} (map (juxt :label :claim)) toc)]
    (if (empty? gone)
      findings
      (mapv (fn [{:keys [disposition from-layer owner-layer file] :as f}]
              (if (and (= :fix disposition) (above? f)
                       (contains? gone [owner-layer (path file)]))
                (assoc f
                       :disposition :deviation :kind :broken-intermediate
                       :owner-layer from-layer
                       :of (or (get claims from-layer) from-layer)
                       :because (str/join
                                 " — "
                                 (remove str/blank?
                                         [(:because f)
                                          (str "not sent to " owner-layer "'s fixer: it already found a"
                                               " finding from below on " file " absent at its head"
                                               " this run, so " from-layer "'s tip holds this by the"
                                               " stack's cut and " owner-layer " rewrote it")])))
                f))
            findings))))

(defn- of-a-claim
  "`ruled` with every `deviation` whose `of` is a layer's LABEL demoted to
   `:fix`, the way `ruling` demotes a disposition missing its field.

   `of` is the claim a deviation qualifies, and a label is no claim: the
   warden that writes one has not found the sentence the finding contradicts.
   Accepted, two findings of one broken-intermediate shape in one round got
   opposite rulings — one settled on a layer's name, the other sent to a
   fixer — and the settled one ships no claim anybody can read qualified."
  [toc ruled]
  (let [labels (into #{} (map :label) toc)]
    (mapv (fn [{:keys [disposition of because] :as f}]
            (if (and (= :deviation disposition) (contains? labels (str/trim (str of))))
              (assoc f :disposition :fix :of nil
                     :because (str "the warden ruled `deviation` of the layer " of
                                   ", which names no claim, so this is being fixed"
                                   " rather than settled"
                                   (when-not (str/blank? (str because))
                                     (str " — it said: " because))))
              f))
          ruled)))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :map :any] [:vector :map]]}
  broken-intermediates
  "The deviations the run's routing makes: one for every `:fix` owned ABOVE the
   layer that reported it, against that reporting layer. `order` is the layer
   labels bottom→top, `claims` each label's claim, `rounds` each round's
   findings, oldest first.

   A repair made at the owner reaches the owner's tip and every tip above it,
   never the reporting layer's: that layer converges while its own tip keeps
   the defect. A deviation used to exist only if a later reviewer happened to
   re-find the defect — one of two such findings in one run was, and the other
   appeared in no deviation, standing item or verdict — and the re-finding cost
   a round to rule again on a move the loop had made itself.

   DERIVED, never stored, and from each finding's LATEST ruling only: a later
   round that re-owns the repair onto the reporting layer has changed that
   layer's tip, and a stored deviation would outlive it into a false
   `Deviation:` line. One per reporting layer, keyed `bi-<layer>-<handle>`, so
   two layers re-reporting one defect each keep theirs. Owned by the reporting
   layer, whose claim it qualifies in `of`, and settled: the code it describes
   is exactly what the routing chose. A fix later found absent at the owner
   leaves it standing — the reporting layer's tip is unchanged either way.

   Only between two layers of `order`: the composition pass reports from no
   layer, and an owner the stack does not hold sits nowhere."
  [order claims rounds]
  (let [at     (into {} (map-indexed (fn [i l] [l i])) order)
        k      #(or (:handle %) (:id %))
        latest (reduce (fn [m [i fs]] (reduce #(assoc %1 (k %2) i) m fs))
                       {} (map-indexed vector rounds))]
    (into []
          (comp (mapcat (fn [[i fs]] (filter #(= i (latest (k %))) fs)))
                (keep (fn [{:keys [disposition from-layer owner-layer] :as f}]
                        (when (and (= :fix disposition)
                                   (at from-layer) (at owner-layer)
                                   (> (at owner-layer) (at from-layer)))
                          (let [id (str "bi-" from-layer "-" (k f))]
                            (-> (select-keys f [:title :file :line-start :line-end :priority :reach])
                                (assoc :id id :handle id
                                       :from-layer from-layer :owner-layer from-layer
                                       :disposition :deviation :kind :broken-intermediate
                                       :broken-intermediate-of (k f)
                                       :of (or (get claims from-layer) from-layer)
                                       :because (str "owned by " owner-layer ", above " from-layer
                                                     ": its repair reaches " owner-layer
                                                     "'s tip and not " from-layer
                                                     "'s, which holds this defect by the stack's cut")))))))
                (distinct))
          (map-indexed vector rounds))))

(defn- routed-deviations
  "`broken-intermediates` over a round's `toc` and the run's rounds."
  [toc rounds]
  (broken-intermediates (mapv :label toc) (into {} (map (juxt :label :claim)) toc) rounds))

(defn- where-file
  "The file in a ledger row's `:where` — `file:line`, or the file alone when the
   finding had no line."
  [where]
  (some->> where str (re-matches #"(.+?)(?::\d+)?") second))

(defn- unplaced-item
  "The `standing` entry for a finding `placed-on` put on no layer. `source` is how
   it entered the run, which its title does not say."
  [{:keys [title where layer]} source]
  {:what           (str title (when where (str " (" where ")")) " — " source)
   :why-no-finding (str (if (str/blank? (str layer))
                          "it names no layer"
                          (str "it names " layer ", which is no layer of this stack"))
                        (if where
                          ", and no layer of this stack touches its file"
                          ", and it carries no file to place it by"))})

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  unplaced-standing
  "The `standing` entry for an inherited row no layer of this stack holds — the
   run's `:unplaced`. Public because the design verdict can answer the row after
   the loop has ended, and retiring the row must retire this entry with it; it
   is matched by value, so it has to be built by the same function."
  [row]
  (unplaced-item row "left owed by the last review of this workstream"))

(defn- design-undecided
  "The `standing` entry for a round whose design check could not decide, `error` being the
   checker's own words. A gap in what the round covered rather than a finding: it is handed to
   no warden and no fixer, and a run ending on it ends `:unresolved` — see
   `tasks.nido-review/owed`."
  [error]
  {:what           (str "design undecided: " error)
   :why-no-finding (str "`bb nido:design:check` could not decide twice in this round, so nothing "
                        "says the branch obeys the declared design; `bb nido:land:check` refuses "
                        "it until a check decides")})

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :map]}
  place-inherited
  "The last run's open rows put onto this round's stack: `:rows` is every row,
   each one `placed-on` places carrying that layer as its `:layer`, and
   `:unplaced` is the rows it places nowhere, still naming what they named.

   A row's file comes out of its `:where`, the only form the ledger keeps it in.

   With no layers, every row is the whole-stack target's: a flat branch has
   nowhere else for a defect to be, and nothing to place against."
  [cwd toc rows]
  (if (empty? toc)
    {:rows (mapv #(assoc % :layer stack-label) rows) :unplaced []}
    (reduce (fn [acc r]
              (if-let [l (placed-on cwd toc (:layer r) (where-file (:where r)))]
                (update acc :rows conj (assoc r :layer l))
                (-> acc (update :rows conj r) (update :unplaced conj r))))
            {:rows [] :unplaced []}
            rows)))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  with-prior-open
  "Hand each layer the findings the last run left OWED against it, so the one
   reviewer that reads that code is told what is already known about it — see
   `prior-open`.

   Matched on the label, which is the only identity that survives the gap. The
   patch hash cannot do it: a run that repairs a layer moves its patch, so the
   answers hung off the hash are about content that no longer exists, and
   `answered-by-layer` makes the same argument about the settled half of the
   same history. The label is the one `place-inherited` gave the row this round,
   so a row that named a layer the stack no longer has still reaches the
   reviewer of the layer holding its file.

   A PARK is withheld, and for the reason `with-standing-needs` withholds an
   invalidating verdict's `:needs`: a park is a question put to a human — that
   is what makes it a park — and `tasks.nido-review/parked-blocker` carries it
   to the gate. A reviewer asked to re-report it would have a fixer patch away
   the very question somebody is being asked. The warden is shown it instead,
   under its own id, beside this run's own parks — see `run-warden-stage`.

   A row a reviewer has already answered `repaired` is withheld too: it is
   settled for this run, and asking again spends a reading on a closed question.

   Never the composition pass, again as `with-standing-needs`: these are
   defects at lines, and that pass is told not to answer with one. A flat
   branch's whole-stack target has no `:composition` and does get them.

   Nothing it adds reaches the cache key — `with-patch-hashes` builds that from
   the range — which matters here for the same reason it matters there: the
   inherited list is the same text every round of a run, and a target skipped on
   a converged hash is one whose code nobody is claiming changed."
  [targets inherited]
  (let [by-layer (group-by :layer (remove #(or (= :park (:disposition %)) (:answered %))
                                          inherited))]
    (if (empty? by-layer)
      targets
      (mapv (fn [t]
              (if-let [owed (and (nil? (:composition t)) (seq (get by-layer (:label t))))]
                (assoc t :prior-open (vec owed))
                t))
            targets))))

(declare answered-for merge-answered park-blocks? latest-rulings)

(defn- held-from-below
  "The deviations this run ruled against the layers under `label` that `label`'s
   tip still holds — `order` is the layer labels bottom→top.

   A deviation is kept code: its claim was overstated and nothing repairs it,
   so it is in every tip above the layer it was ruled at — unless its owner sits
   between that layer and this one, which says a layer under this tip remedies
   it. One the owner above this layer remedies is in this tip too, as it is in
   the reporting layer's. Carried with the layer it was ruled at and the claim
   it qualifies, because the reviewer above meets it at another site, and the
   claim is what tells it the finding is the same."
  [label order rounds]
  (let [at   (into {} (map-indexed (fn [i l] [l i])) order)
        here (at label)]
    (into []
          (comp (filter (fn [{:keys [disposition from-layer owner-layer]}]
                          (let [from  (at from-layer)
                                owner (get at owner-layer from)]
                            (and here from (= :deviation disposition) (< from here)
                                 (not (< from owner (inc here)))))))
                (map #(-> (select-keys % [:id :title :disposition :authority :of :because])
                          (assoc :layer (:from-layer %)))))
          (latest-rulings rounds))))

(defn- with-rulings-against
  "Hand each layer what is already ruled against its own patch, and what the
   layers above it claim — see `prompts/ruled-against-block`.

   The warden has always been shown what a layer's earlier readings settled;
   the reviewer of that layer, which is the reader that re-raises it, was shown
   none of it. A reviewer starts blank every round, so a settled finding at an
   unchanged patch came back under a fresh id each time it was read: one
   broken intermediate, ruled a deviation owned by the top layer, was reported
   six times across two runs from the two layers beneath it.

   Five sources, each the one that reaches its own case. What this run's
   wardens settled of the layer, by label — `answered-for`; what earlier runs
   settled of this exact patch, out of the workstream cache; the broken
   intermediates the routing left at this layer's tip — `broken-intermediates`;
   every park standing on the layer, a question already put to a person; and
   the deviations ruled against a layer beneath it that its tip still holds —
   `held-from-below` — which a reviewer reading only its own patch's rulings
   raised again at another site of the same claim.

   `above` is the claims of the layers over this one, because a defect at this
   layer's tip that a later layer claims to close is a broken intermediate and
   not a defect of the change — and nothing else tells the reviewer of an
   intermediate layer what the layers above it are for.

   Never the composition pass, which judges the cut, not lines. Nothing it adds
   reaches the cache key, for the reason `with-fix-memory` gives."
  [targets ctx cached toc]
  (let [rounds (mapv :findings (:history ctx))
        routed (routed-deviations toc rounds)
        parks  (get-in ctx [:carry :parks] {})
        layers (vec (remove :stack? targets))]
    (mapv (fn [t]
            (if (some? (:composition t))
              t
              (let [above   (into []
                                  (comp (drop-while #(not= (:label t) (:label %)))
                                        (drop 1)
                                        (keep (fn [{:keys [label brief]}]
                                                (when-not (str/blank? (str (:claims brief)))
                                                  {:label label :claim (:claims brief)}))))
                                  layers)
                    parked  (for [[k p] (sort-by key parks)
                                  :when (= (:label t) (:owner-layer p))]
                              {:id (str k) :title (:title p) :disposition :park
                               :because (:because p)})
                    against (-> (merge-answered (cache/answered cached (:patch-hash t))
                                                (answered-for (:label t) rounds))
                                (into (comp (filter #(= (:label t) (:from-layer %)))
                                            (map #(select-keys % [:id :title :disposition :because])))
                                      routed)
                                (into parked)
                                (into (held-from-below (:label t) (mapv :label toc) rounds)))]
                (cond-> t
                  (seq against) (assoc :ruled-against (vec against))
                  (seq above)   (assoc :above above)))))
          targets)))

(defn- with-answers
  "`rows` with each one a reviewer answered marked `:answered` — `answers` is the
   run's `{id answer}`, see `reviewer-answers`."
  [rows answers]
  (if (empty? answers)
    rows
    (mapv #(if-let [a (get answers (:id %))] (assoc % :answered a) %) rows)))

(defn- reviewer-answers
  "The inherited rows this round's reviewers answered REPAIRED, as
   `{id {:by <label> :round <n> :evidence <text>}}`.

   Only a row the target was handed, and only with evidence. A reviewer asked
   about three ids that names a fourth is answering a question it was not asked,
   and `repaired` with nothing behind it is the silence this slot replaces,
   spelled as a word. `still_present` answers nothing: the reviewer is told to
   report it as a finding, and that finding is what carries it."
  [results iter]
  (into {}
        (for [{:keys [target prior-open-answers]} results
              :let [asked (into #{} (keep :id) (:prior-open target))]
              {:keys [id status evidence]} prior-open-answers
              :when (and (contains? asked id)
                         (= "repaired" (str status))
                         (not (str/blank? (str evidence))))]
          [id {:by (:label target) :round iter :evidence (str/trim (str evidence))}])))

(defn- unless-parked
  "`standing` — `standing-needs`' answer — unless its `:needs` names a park the
   last run left open, by id. That question is in front of the warden and of a
   person already; put to a reviewer as a thing to report, it came back as a
   finding, was ruled `fix`, and a fixer wrote one answer to a question a person
   was still being asked."
  [standing rows]
  (when standing
    (let [needs (str (:needs standing))]
      (when-not (some #(and (= :park (:disposition %))
                            (not (str/blank? (str (:id %))))
                            (str/includes? needs (str (:id %))))
                      rows)
        standing))))

(declare unanswered-inherited with-round-history)

(defn- run-owed
  "What the run is still owed, off a round's ctx, by the pipeline's own reading:
   the `:owed` its caller handed the engine — see `nido.review.loop/run-loop` —
   which is the ONE derivation the status, the ledger entry and the headline all
   read. Without one, the carry's half stands in: every park the run holds and
   every inherited row nobody answered."
  [ctx]
  (if-let [owed (get-in ctx [:config :owed])]
    (owed ctx)
    (concat (vals (get-in ctx [:carry :parks])) (unanswered-inherited ctx))))

(defn- composition-key
  "The composition target's identity: the patch it spans, plus the cut that
   divides it — each layer's label paired with its own patch hash, in stack
   order.

   Every component is derived from content, so the key holds across a rebase, a
   squash or an amend exactly as a layer's key does. Built from `composition-of`
   instead, it would carry each range's commit ids and the text of its brief,
   and miss whenever the stack was rewritten at all: one run reviewed a
   composition that had converged eight minutes earlier while both of its layers
   hit the cache at their own unchanged hashes.

   The patch stays in beside the cut, because the layers do not quite cover the
   range: they end at the top bookmark and the range ends at `@`, so anything
   sitting above the stack reaches the key through the patch and nowhere else.

   nil when the range or any one layer's hash is unknown. A key built over a
   hole would let a later run skip content nothing has established is
   unchanged."
  [whole-hash cut]
  (when (and whole-hash (seq cut) (every? (comp some? second) cut))
    (digest/sha256-hex (pr-str [whole-hash cut]))))

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  with-patch-hashes
  "Stamp each target with the hash of the patch it contributes — its identity
   for the cache. A target whose hash cannot be computed keeps nil and is
   therefore never skipped.

   The composition target folds in the CUT as well as the patch. Its range is
   `base-rev..@`, and re-cutting a stack — moving code between layers, splitting
   one in two, reordering them — leaves that range byte-identical: the branch
   still contains the same work. So a composition pass that demanded a
   re-layering, got one, and ran again would find its own hash unchanged and
   skip the very thing it asked for. What that pass reviews is not the patch but
   how the patch was divided, so its identity has to include the division.

   Every layer hash is taken first because the cut is built out of them — which
   is also why the composition target has to arrive in the same vector as the
   layers it composes, as `review-targets` hands them over.

   The range's own hash survives the fold as `:range-hash`, because the key that
   replaces it is derived and a reader of the report can otherwise only see the
   derivation. Each layer's half of the cut reaches the loop's report on that layer's
   row; keeping this half puts the whole of the key's input there, so a
   composition that failed to skip can be traced to the component that moved."
  [cwd targets]
  (let [hashed (mapv #(assoc % :patch-hash (layers/patch-hash cwd (:from %) (:to %)))
                     targets)
        cut    (into [] (comp (remove :stack?) (map (juxt :label :patch-hash))) hashed)]
    (mapv (fn [t]
            (cond-> t
              (:composition t) (assoc :range-hash (:patch-hash t)
                                      :patch-hash (composition-key (:patch-hash t) cut))))
          hashed)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  content-hashes
  "What the branch holds this round, as a set — every target's patch hash,
   skipped ones included.

   Compared across rounds it answers one question: did the code move? Which is
   what tells a stalled loop from one still narrowing a defect class, so it
   covers the targets the round SKIPPED as well as those it read — a layer left
   alone because it converged is still part of what the branch contains.

   A target whose hash could not be computed contributes nothing rather than a
   nil, so a round jj could not diff produces an empty set: unknown content is
   not evidence of change, and the callers that read this treat it as none.

   Two rounds can only collide by contributing the same patches under the same
   cut — the composition target's hash folds in the layer/hash pairs, so a
   re-cut that moves code between layers lands here even though the set of
   layer hashes it is built from could not."
  [targets]
  (into #{} (keep :patch-hash) targets))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  layer-identities
  "Each layer the round in `ctx` ended over as `{:label :patch-hash}`, bottom first — reviewed
   and skipped alike, the composition pass excluded, a layer nothing could hash without its
   hash. What the ledger entry keeps of which content the run ended over, so the next run can say
   what moved without this run's dir, which is routinely gone by then."
  [ctx]
  (->> (concat (map :target (:reviews ctx)) (:skipped ctx))
       (remove :stack?)
       (sort-by #(or (:index %) 0))
       (mapv (fn [{:keys [label patch-hash]}]
               (cond-> {:label label} patch-hash (assoc :patch-hash patch-hash))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:sequential :map] :map] :map]}
  stack-delta
  "How this round's `targets` stand against `previous`, the `[{:label :patch-hash}]` a :review
   entry kept, given the workstream `cache`. :added and :removed are labels on one side only, in
   stack order. A label on both sides whose patch differs is :reverted, `{:label :from :to}`,
   when the cache already holds the patch it is at now — content an earlier reading saw, so a
   layer put back rather than moved on, which is what a clean reading of it does not say on its
   own — and :changed otherwise. The composition pass is no layer and is ignored."
  [previous targets cache]
  (let [layers  (sort-by #(or (:index %) 0) (remove :stack? targets))
        prev    (into {} (map (juxt :label :patch-hash)) previous)
        now     (into {} (map (juxt :label :patch-hash)) layers)
        moved   (for [{:keys [label patch-hash]} layers
                      :when (and (contains? prev label) (not= patch-hash (get prev label)))]
                  {:label label :from (get prev label) :to patch-hash})
        {reverted true changed false} (group-by #(contains? cache (:to %)) moved)]
    {:added    (into [] (comp (map :label) (remove prev)) layers)
     :removed  (into [] (comp (map :label) (remove now)) previous)
     :changed  (vec changed)
     :reverted (vec reverted)}))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  stack-delta-line
  "`stack-delta`'s answer as one line: each movement that happened, hashes cut to eight
   characters, or `unchanged`."
  [{:keys [added removed changed reverted]}]
  (let [short #(some-> % (subs 0 (min 8 (count %))))
        arrow (fn [{:keys [label from to]}]
                (str label " (" (or (short from) "?") "→" (or (short to) "?") ")"))
        parts (cond-> []
                (seq added)    (conj (str "added " (str/join ", " added)))
                (seq removed)  (conj (str "removed " (str/join ", " removed)))
                (seq changed)  (conj (str "changed " (str/join ", " (map arrow changed))))
                (seq reverted) (conj (str "reverted " (str/join ", " (map arrow reverted)))))]
    (if (seq parts) (str/join " · " parts) "unchanged")))

(defn- round-layers
  "The `[{:label :patch-hash}]` a report round's last review phase names reviewed or skipped,
   bottom first, the composition pass out — nil when it names none."
  [round]
  (when-let [review (last (filter #(= "review" (:phase %)) (:phases round)))]
    (not-empty (into [] (comp (remove :stack?)
                              (filter :label)
                              (map #(cond-> {:label (:label %)}
                                      (:patch-hash %) (assoc :patch-hash (:patch-hash %)))))
                     (sort-by #(or (:index %) 0) (:layers review))))))

(defn- reported-layers
  "The layers the last round of the loop `entry` names reviewed or skipped (`round-layers`), off
   the report its stream was sealed with — nil when the core holds no such report, or it holds no
   such rows. What an entry from before entries kept :layers can still be read against."
  [project entry]
  (try
    (when-let [r (some->> (records/entry-loop-id entry) (records/sealed-report project))]
      (last (keep round-layers (:rounds r))))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  stack-across-run
  "How the stack the `report`'s last round read stands against the one its first round read:
   `{:line <stack-delta-line>}`, or nil when no round named a layer. The run's own movement —
   what its repairs did to the stack — which `stack-since-last-review` cannot carry, being read
   in round 1, before any repair. No cache: content the run moved away from and back to reads
   unchanged, and anything else it moved is `changed`."
  [report]
  (let [read (keep round-layers (:rounds report))]
    (when (seq read)
      {:line (stack-delta-line (stack-delta (first read) (last read) {}))})))

(defn ^{:malli/schema [:=> [:cat [:maybe :keyword] [:maybe :string] :map :any [:? :any]] [:maybe :map]]}
  stack-since-last-review
  "The stack against the last :review entry on the workstream, for the report's target:
   `{:seq <that entry> :layers <its layers> :delta <stack-delta> :line <stack-delta-line>}`;
   `{:seq n}` alone when that entry kept no layers and its report can no longer say which it
   ended over; nil when no run has recorded one, or there is no workstream. An entry written
   before entries kept :layers is read through the report its loop's stream was sealed with
   (`reported-layers`), marked `:from-report`. `base`, this run's, beside that entry's when they differ, is `:base-was` and
   said on the line: a range read whole again because its base moved is otherwise a cache miss
   nothing explains. Reads the ledger, that report and the `cache` the round already holds, and
   writes nothing."
  ([project ws-id cache targets] (stack-since-last-review project ws-id cache targets nil))
  ([project ws-id cache targets base]
   (when-let [prev (and project ws-id (ws/latest-entry project ws-id :review))]
     (let [kept     (seq (:layers prev))
           layers   (or kept (reported-layers project prev))
           base-was (when (and base (:base prev) (not= (str base) (str (:base prev))))
                      (str (:base prev)))
           moved    (when base-was (str "base was " base-was))]
       (if layers
         (let [delta (stack-delta layers targets cache)]
           (cond-> {:seq (:seq prev) :layers (vec layers) :delta delta
                    :line (str/join " · " (remove nil? [(stack-delta-line delta) moved]))}
             (not kept) (assoc :from-report true)
             base-was   (assoc :base-was base-was)))
         (cond-> {:seq (:seq prev)}
           base-was (assoc :base-was base-was :line (str "that entry kept no layers · " moved))))))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  to-review
  "Split targets into those this round must review and those already converged
   at exactly this patch. A target with no hash is always reviewed: unknown
   content is reviewed content.

   A skipped target is stamped with WHEN its convergence was recorded. A skip is
   the loop declining to look at something, and the report could not say on what
   authority: the row named the layer and nothing else, so `skipped` was
   indistinguishable from a claim the reader had to take on trust.

   A timestamp rather than the round number the row used to carry. The cache
   outlives any one run, so that round belonged to whichever run wrote the entry
   — a one-round report carried three rows reading `converged-at 2`, from a run
   six hours earlier, and nothing on the row said the number was foreign. A
   round the reader cannot place is worse than none; a timestamp says at a
   glance how old the convergence is, and the patch hash beside it is what makes
   the row checkable against the cache.

   An entry with no timestamp — one written before this was recorded — stamps
   nothing rather than nil, so the row says what it can stand behind."
  [cache targets]
  (let [skip? (fn [t] (and (:patch-hash t) (cache/converged? cache (:patch-hash t))))]
    {:review  (into [] (remove skip?) targets)
     :skipped (into []
                    (comp (filter skip?)
                          (map (fn [t]
                                 (let [at (:at (get cache (:patch-hash t)))]
                                   (cond-> t at (assoc :converged-at at))))))
                    targets)}))

(defn- answered-by-park
  "Split `review`, the targets `to-review` would read, into those still to be
   read and those a standing park answers. `held` is the carry's `:park-held`:
   each layer whose only debt was a blocking park, at the patch it was last
   read at.

   A layer whose only debt is a park cannot be settled by a reviewer — a park
   is a question for a person — so re-reading it at the same patch buys
   nothing, and every reading is another chance to re-raise the parked defect
   under a fresh id for a warden to rule again. It is answered from its park
   instead: skipped, and still owed, because the park still names it. A patch
   that moved is new content and is read; so is a layer carrying a row the last
   run left owed, which a reviewer can answer.

   Never the composition target, whose question is whether the pieces fit."
  [held review]
  (let [held? (fn [t] (and (not (:stack? t))
                           (:patch-hash t)
                           (= (:patch-hash t) (get held (:label t)))
                           (empty? (:prior-open t))))]
    {:review (into [] (remove held?) review)
     :held   (into [] (comp (filter held?) (map #(assoc % :park-held true))) review)}))

(defn- collect-findings
  "Flatten every target's findings, stamping each with the target that reported
   it, and drop exact repeats.

   A finding seen at the same file, line and title by two targets is one
   finding — the layer reviewer's copy wins because layer targets come first and
   its view is the more specific one. This is only the mechanical case; deciding
   that two DIFFERENTLY worded findings are the same defect needs a view across
   layers, which is the warden's job."
  [results]
  (->> results
       (mapcat (fn [{:keys [target] :as r}]
                 (map #(assoc % :from-layer (:label target)) (:findings r))))
       (reduce (fn [{:keys [seen out] :as acc} f]
                 (let [k [(:file f) (:line-start f) (:title f)]]
                   (if (contains? seen k)
                     acc
                     {:seen (conj seen k) :out (conj out f)})))
               {:seen #{} :out []})
       :out))

(defn- build-toc
  "The stack's table of contents — one entry per layer, bottom→top: what it
   claims, what it declared out of scope, and which files it touches. This is
   what the warden gets INSTEAD of the other layers' diffs, so it can attribute
   deliberately without re-deriving them, what a fixer gets so it can tell its
   own files from the ones a layer above will be rebased over, and what
   `placed-on` places a finding no reviewer raised against.

   EVERY layer, from the round's targets rather than from its results. Built
   from the results it named only the layers this round actually reviewed, so a
   layer that converged and was skipped vanished from the map — a stack of four
   rendered as two by the third round. That is a lie in the one direction that
   hurts: a reader is told a layer does not exist exactly when it has gone
   quiet, and a quiet layer is still in the stack and still owns its files.

   `:out-of-scope` is carried because the warden is told it may close a finding
   on the authority `out-of-scope` — \"a layer's Out of scope names it\". Without
   the field, that authority is one the warden can cite but never actually
   read, which is how a close stops being evidence and becomes a guess.

   The same table `composition-of` builds, minus the revisions. Both read the
   files off the layer's own range, and the omission is deliberate: see
   `prompts/composition-layer-rows` for why only one of the two readers is
   given coordinates."
  [cwd targets]
  (into []
        (comp (remove :stack?)
              (map (fn [{:keys [label from to brief]}]
                     {:label        label
                      :claim        (:claims brief)
                      :out-of-scope (:out-of-scope brief)
                      :files        (pass/changed-files cwd from to)})))
        targets))

(def ^:private cleared-verdict
  "The only correctness answer that clears a target. `review_prompt.md` asks for
   \"correct\" when the patch is free of blocking issues and \"incorrect\"
   otherwise, and the schema types the field as a bare string — so a reviewer
   that answered anything else did not clear what it read."
  "correct")

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  round-correctness
  "The round's correctness verdict: the worst answer its reviewers gave, or nil
   when none of them reached one.

   A round has as many verdicts as it opened targets, and the whole-stack pass's
   is not the round's. On a layered stack that pass is the COMPOSITION reviewer
   — asked whether the cut holds, not whether the code inside a layer is right —
   so a round that took its answer alone published `correct` on a report row
   whose own findings array held a P1 the layer pass had reported `incorrect`
   for. A reader comparing the two fields had no way to tell which was lying.

   A dissent is carried through VERBATIM rather than flattened to \"incorrect\":
   an unrecognised answer is a reviewer that said something, and normalising it
   into the vocabulary would hide that it was never in it. Ties break on target
   order for the same reason the fan-out rethrows the first failure in target
   order — which of several dissents matters most is a judgement this makes no
   claim about, and fixing the order is what makes the round reproducible.

   Silent targets contribute nothing: one that read nothing carries no verdict,
   and a layer skipped on a converged hash had no reviewer this round at all."
  [results]
  (let [answers (keep :overall-correctness results)]
    (or (first (remove #(= cleared-verdict %) answers))
        (first answers))))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]}
  announce-targets!
  "Publish what this round is about to review, BEFORE any agent starts — and, in round 1, how
   the stack stands against the last :review entry (`stack-since-last-review`, read over the
   `:cache` the split carries), so a stack recut or a layer put back between runs is on the
   report's target rather than in a join of two run dirs with review-cache.edn.

   Everything here is known at setup: the fork point from jj, the target list
   from the stack, the manifest from one `jj diff --name-only`. It used to reach
   the report only as a by-product of the WHOLE-STACK target's result — the last
   and widest target of the round — so the header could not name the stack until
   the slowest thing in it had finished, and a run interrupted before that
   reported nothing at all about what it had been reviewing.

   Best-effort by design. A run must not die because a display event could not be
   built, so a failure here is swallowed and the round proceeds exactly as it did
   before this event existed."
  [ctx {:keys [review skipped cache]}]
  (when-let [emit (get-in ctx [:config :emit])]
    (try
      (let [cwd      (get-in ctx [:config :cwd])
            base-rev (:from (first (filter :stack? (concat review skipped))))
            row      (fn [status t]
                       (cond-> {:label  (:label t)
                                :stack? (boolean (:stack? t))
                                :status status}
                         (:index t) (assoc :index (:index t))
                         (contains? t :brief?) (assoc :brief? (:brief? t))))
            previous (when (= 1 (:iter ctx))
                       (let [[project ws-id] (project+ws-from-cwd cwd)]
                         (stack-since-last-review project ws-id (or cache {})
                                                  (concat review skipped)
                                                  (get-in ctx [:config :base]))))]
        (emit (cond-> {:event    :targets-resolved
                       :iter     (:iter ctx)
                       :at       (str (java.time.Instant/now))
                       :base-rev base-rev
                       :files    (if base-rev (pass/changed-files cwd base-rev "@") [])
                       :targets  (into (mapv (partial row "pending") review)
                                       (mapv (partial row "skipped") skipped))}
                previous (assoc :previous previous))))
      (catch Throwable _ nil))))

(defn- announce-target!
  "Move one target's row. Called from the fan-out, so it runs on a worker thread
   — `nido.review.frontend/emit-fn` serializes on our behalf.

   Best-effort for the same reason as announce-targets!: a review that finished
   must not be lost because the event describing it could not be sent."
  [ctx status t extra]
  (when-let [emit (get-in ctx [:config :emit])]
    (try
      (emit (merge {:event  :target-moved
                    :iter   (:iter ctx)
                    :at     (str (java.time.Instant/now))
                    :label  (:label t)
                    :status status}
                   extra))
      (catch Throwable _ nil))))

(defn- stack-conflicts
  "The change ids `<base>..@` is holding conflict markers on, or nil when the
   workspace could not be asked.

   Nil and [] are different answers and every reader here keeps them apart: []
   is the stack read and found clean, nil is a run that got no answer at all.
   That distinction is the whole value of asking — four consecutive runs on one
   branch ended holding the same two change ids, and nothing recorded whether
   they were standing when the run began or created by it.

   Swallowing the failure, where the fix stage's own call deliberately does not:
   a preflight that cannot run must not stop a round that would otherwise
   proceed, which is the reading `layers/resolve-rev` takes of an unaskable
   workspace. Mid-repair the answer is load-bearing and an exception there is
   the right outcome."
  [cwd base]
  (try (vec (layers/conflicted cwd base))
       (catch Throwable _ nil)))

(defn- announce-conflicts!
  "Publish what the stack's conflict state was at the start of this round.

   Emitted whatever the answer is, including the empty one. A report that
   records the ids only when there are some cannot tell a stack that was read
   and found clean from a run that never looked — and the clean answer is the
   one that settles whether a recurring conflict is being re-created each run
   or has been standing since the last one.

   Best-effort like `announce-targets!`: a display event that cannot be built
   must not end a round."
  [ctx conflicted]
  (when conflicted
    (when-let [emit (get-in ctx [:config :emit])]
      (try
        (emit {:event      :stack-conflicts
               :iter       (:iter ctx)
               :at         (str (java.time.Instant/now))
               :conflicted conflicted})
        (catch Throwable _ nil)))))

;; Defined below, beside the cache reasoning they belong with. `record-review!`
;; is called from both stages that can end a round — see its docstring — and
;; `record-statuses!` from the fan-out, for a round that ends by aborting.
;; `read-once-targets` and `with-quiet-reads` read what the write resolved, so
;; they belong to the same reasoning and are called from the same two stages.
(declare record-review! record-statuses! salvaged-statuses unanswered-of
         read-once-targets with-quiet-reads quiet-patches paired-with-earlier
         with-converged-reads)

(defn- review-target!
  "One target's review, as a VALUE: the reviewer's result, or `{:target …
   :failure <throwable>}` when it could not produce one.

   Returned rather than thrown because the siblings are the point. A fan-out is
   the round's whole spend, and a thrown reviewer takes every review that had
   already finished down with it — one round lost two completed layer reviews,
   265,708 codex tokens between them, to a billing quota the third reviewer hit.
   What to do about a failure is the stage's decision, and it cannot make it
   while the exception is still in flight.

   Every throwable, not only the ex-infos the review path raises: a reviewer
   that dies some other way costs its siblings exactly as much. The stage
   rethrows what it catches, so nothing above here sees a different exception
   than it did before."
  [ctx t]
  (let [{:keys [cwd run-id reviewer]} (:config ctx)]
    (announce-target! ctx "running" t nil)
    (try
      (let [r (assoc (pass/review!
                      {:cwd cwd :run-id run-id :iter (:iter ctx) :reviewer reviewer
                       :from (:from t) :to (:to t)
                       :label (:label t) :brief (:brief t)
                       :design (:design ctx)
                       :swept (swept-claims (:history ctx) (:design ctx))
                       :composition (:composition t)
                       :prior-fixes (:prior-fixes t)
                       :standing (:standing t)
                       :prior-open (:prior-open t)
                       :ruled-against (:ruled-against t)
                       :above (:above t)})
                     :target t)]
        (announce-target! ctx "reviewed" t {:findings (count (:findings r))})
        r)
      (catch Throwable e
        ;; Which target failed, on the row for it. A round that aborted used to
        ;; leave every unfinished row reading `running` for ever, so the report
        ;; named the phase that died and not the reviewer that died in it.
        (announce-target! ctx "error" t {:error (ex-message e)})
        {:target t :failure e}))))

(defn- aborted-round
  "The round a fan-out that lost a reviewer leaves behind: the reviews that came
   back and what they found, unruled, beside the targets whose reviewer did not.

   `ctx` already holds the design the reviewers were given, and that is what the
   `:review` entry must cite — ended on the ctx before it, the run has none, and
   a workstream holding a design refuses an entry citing nothing. The findings
   are a reviewer's word with no warden behind them, so they are carried as owed
   and ruled on by nobody. They are the only copy of what the surviving
   reviewers found: a round that drops them reports a P1 it was handed as
   nothing found.

   `:review-aborted?` is what keeps the round from reading as a check on the one
   before it — see `nido.review.verdict/fold-rulings`. Only a round a reviewer
   was lost from carries it: a throw after the reviews stood, like
   `:stack-unmovable`, ends a round that did read the branch."
  [ctx results failed skipped toc]
  (assoc ctx
         :findings (cite-invariants (collect-findings results) (:design ctx))
         :reviews results
         :skipped skipped
         ;; Rowed by the report as `error`: the phase is rebuilt from this ctx,
         ;; and a target named nowhere in it would vanish from the round. With
         ;; the reviewer's last line when its failure carried one (`pass/review!`).
         :failed (mapv (fn [{:keys [target failure]}]
                         (if-let [line (:last-line (ex-data failure))]
                           (assoc target :last-line line)
                           target))
                       failed)
         :toc toc
         :review-aborted? true))

(defn- with-aborted-round
  "`e` rethrown carrying `round` as `:ctx`, the channel
   `nido.review.loop/run-pipeline` ends a run on — `with-round-carried`'s idiom
   for the fix stage. A throwable that is no ExceptionInfo is returned as it is:
   it crashes the run, and has no ex-data to carry anything on."
  [e round]
  (if (instance? clojure.lang.ExceptionInfo e)
    (ex-info (ex-message e) (assoc (ex-data e) :ctx round) e)
    e))

(defn- undeclared-strata
  "One row per brief whose `Stratum:` names a stratum `design` does not declare in
   its `:strata`: `{:layer label :strata [the ids it names that are not there]}` —
   one per commit, so a layer two of whose commits name one is two rows. A brief
   naming no stratum is not a row — most stacks are cut
   without one. A nil `design`, or one declaring no strata, declares none, so
   every stratum a layer names is a row. An envisioned design makes no decision about strata —
   it names the namespaces it touches (`:scope`), and the fabric's reading holds the code to the
   project's design — so there is nothing to hold a brief's stratum to, and no row.

   A seat's layer is written in its stratum, so a layer naming one the governing
   design never declared is either work the design did not decide or a design
   that moved without being amended; reviewing it against that design would
   judge it on a yardstick it was not built to. The ids are split on commas and
   whitespace."
  [design targets]
  (if (:envisioned design)
    []
    (let [declared (set (:strata design))]
      (into []
            (keep (fn [{:keys [label brief]}]
                    (let [named (some->> (:stratum brief)
                                         (re-seq #"[^,\s]+")
                                         distinct)
                          off   (vec (remove declared named))]
                      (when (seq off) {:layer label :strata off}))))
            targets))))

(defn- layer-briefs
  "Every commit this round reviews with its brief, `{:label :brief}` bottom→top, labelled by the
   layer owning it — `stack-label` on a branch no layer of the session owns, which is reviewed
   whole. Every commit rather than every layer tip, so no shape of branch has a brief the check
   skips. Throws when the session or what `layers/commit-briefs` reads cannot be read: a brief
   read as naming no stratum is one the check passes."
  [cwd base]
  (let [session (or (:session (lifecycle/session-from-cwd cwd))
                    (throw (ex-info "the session could not be resolved" {:cwd cwd})))]
    (mapv (fn [{:keys [label brief]}] {:label (or label stack-label) :brief brief})
          (layers/commit-briefs cwd session (or base "main")))))

(declare ledger-rows)

(defn- workstream-of
  "`project+ws-from-cwd`, throwing where that answers nil for a failure as for a cwd outside any
   workstream."
  [cwd]
  (or *claimed-ws*
      (ws/turn-ws)
      (when-let [{:keys [project session]} (lifecycle/session-from-cwd cwd)]
        (when-let [ws-id (ws/of-session (keyword project) session)]
          [(keyword project) ws-id]))))

(defn- preflight-design
  "The workstream's governing design as the round's preflight reads it — delivered or not — with
   whether it is delivered, and the workstream it read: `{:ws [project ws-id] :design d
   :delivered? b}`; `{:ws …}` alone when it holds none; `{}` outside a workstream; `{:unread e}`
   when the workstream could not be resolved, its ledger could not be asked or the design that
   governs it could not be read. The one reading the preflight checks against and every stop it
   makes cites, so a stop never cites a design its check did not read. An unread ledger is
   carried rather than thrown: a park or a conflict stops the round without it, and only the
   stratum check, which cannot be made without it, refuses on it.

   `project+ws-from-cwd` and `standing/governing-design` each answer nil for a failure as for
   nothing there, so a nil from either is asked again of a reading that tells the two apart."
  [cwd]
  (try
    (if-let [[project ws-id :as ws] (or (project+ws-from-cwd cwd) (workstream-of cwd))]
      (if-let [d (standing/governing-design project ws-id)]
        {:ws ws :design d :delivered? (phase/delivered? d (ledger-rows project ws-id))}
        (if-let [n (some-> (ws/read-ws project ws-id) generation/current-design)]
          (throw (ex-info (str "the governing design at entry " n " cannot be read")
                          {:ws-id ws-id :design n}))
          {:ws ws}))
      {})
    (catch Throwable e {:unread e})))

(defn- layers-off-strata
  "`undeclared-strata` over this round's layers, against the preflight's reading `pre` — its
   governing design, delivered or not, and none when it holds none. nil outside a workstream,
   which has no design to name strata. Throws when the workstream, its ledger or the layers'
   briefs could not be read, so a layer whose stratum went unchecked never reaches a reviewer.
   The throw is `:review-failed`, `:cause :stratum-unchecked`: the run ends on it with the round
   it was in, reviewing nothing."
  [cwd base pre]
  (when-let [e (:unread pre)]
    (throw (ex-info (str "Cannot check the layers' strata: the ledger could not be read — "
                         (ex-message e))
                    {:reason :review-failed :cause :stratum-unchecked} e)))
  (when (:ws pre)
    (let [briefs (try (layer-briefs cwd base)
                      (catch Throwable e
                        (throw (ex-info (str "Cannot check the layers' strata: their briefs could "
                                             "not be read — " (ex-message e))
                                        {:reason :review-failed :cause :stratum-unchecked} e))))]
      (undeclared-strata (:design pre) briefs))))

(defn- current-generation
  "The number of `ws-id`'s current generation — 1 when its ledger cannot be read."
  [project ws-id]
  (try (generation/current (:entries (ws/read-ws project ws-id))) (catch Exception _ 1)))

(defn- generation-cache
  "`ws-id`'s review cache as generation `g` knows it: the entries written
   in that generation, an unstamped one being the first's. What the cache knows of a patch — that it
   converged, and the rulings on it — was decided under a design a re-cut replaced, and crosses
   into the new generation by no record its opening carries. Every read of the cache is this.

   The map carries the generation it was read in as metadata, and what a round writes back is
   stamped with that generation. No generation opens under a live review run — opening one is
   refused while a run holds the workstream — so that is the current one."
  [project ws-id g]
  (with-meta (into {} (filter #(= g (or (:generation (val %)) 1))) (cache/read-cache project ws-id))
    {::generation g}))

(defn ^{:malli/schema [:=> [:cat :any] [:sequential :map]]}
  unruled-residuals
  "The partial and residual answers in `declines`, a `:fixer-declines` carry,
   that a fixer left beside an edit it landed and that no warden has been shown
   yet, as `{:id :layer :answer :evidence}`. The warden stage marks every entry
   it carries on `:shown`; the fix stage writes a fresh entry without it."
  [declines]
  (vec (for [[label {:keys [commit shown findings]}] declines
             :when (and commit (not shown))
             {:keys [id answer evidence]} findings
             :when (#{:partial :residual} answer)]
         {:id id :layer label :answer answer :evidence evidence})))

(defn ^{:malli/schema [:=> [:cat :any] [:sequential :map]]}
  unshown-siblings
  "The SIBLING lines in `carried`, a `:fixer-siblings` carry, that no warden
   has been shown yet, as `{:layer :where :evidence}`. A sibling is open work
   only a warden can place, so it is owed until one has read it; the warden
   stage marks every entry it carries on `:shown`."
  [carried]
  (vec (for [[label {:keys [shown siblings]}] carried
             :when (not shown)
             {:keys [where evidence]} siblings]
         {:layer label :where where :evidence evidence})))

(defn- start-design-check
  "The round's design check, started on a thread of its own and timed there: a future of
   `conformance/reading` with `:ms` added, or nil when `project` is nil. Its duration is its
   own, not the round's, because it runs while the reviewers do."
  [project cwd]
  (when project
    (future
      (let [t0 (System/nanoTime)
            r  (conformance/reading project cwd)]
        (assoc r :ms (quot (- (System/nanoTime) t0) 1000000))))))

(defn- design-check-of
  "What `checking` answered, nil for no check. A throw inside it propagates as itself, as it
   would have from a check run in place, rather than wrapped in an ExecutionException."
  [checking]
  (when checking
    (try @checking
         (catch java.util.concurrent.ExecutionException e
           (throw (or (.getCause e) e))))))

(defn- fan-out-reviews
  [ctx]
  (let [{:keys [cwd base]} (:config ctx)
        [project ws-id] (project+ws-from-cwd cwd)
        g       (when ws-id (current-generation project ws-id))
        cached  (if ws-id (generation-cache project ws-id g) {})
        ;; Pin the top of the reviewed range for the whole round. `@` is
        ;; whatever the working copy currently is, and every stage that resolved
        ;; it again was silently asking about a different tree — a concurrent
        ;; rebase moved it out from under a run and nothing noticed, so the
        ;; round reviewed one state and tried to fix another.
        at      (layers/resolve-rev cwd "@")
        targets (review-targets cwd base)
        ;; Before any reviewer runs, because the round needs the map before it
        ;; has results: to place what the last run left open, just below, and
        ;; for the warden of a round that found nothing — which, handed no map,
        ;; is told the branch has no layers and so is never asked which one a
        ;; promotion belongs to.
        toc     (build-toc cwd targets)
        ;; What the last run left owed, placed on this round's layers and put
        ;; onto the carry so the stages after this one can be asked whether the
        ;; run answered it. The carry is the only channel between rounds and it
        ;; survives onto the terminal ctx, which is where the ledger entry and
        ;; the design verdict read it from.
        {inherit :rows unplaced-rows :unplaced} (place-inherited cwd toc (prior-open cwd))
        inherit (with-answers inherit (get-in ctx [:carry :inherited-answers]))
        ctx     (cond-> (dissoc ctx :design-check)
                  (seq inherit) (assoc-in [:carry :inherited-open] inherit)
                  ;; Read at the first round only: the first warden to answer
                  ;; empties it, and a later round re-reading the ledger would
                  ;; hand back what that warden let go. See `prior-standing`.
                  (not (contains? (:carry ctx) :inherited-standing))
                  (assoc-in [:carry :inherited-standing] (prior-standing cwd)))
        ;; Once per round rather than per target: every reviewer of a round is
        ;; judging one change against one design, so a second read could only
        ;; differ by racing an author editing the ledger mid-round — which would
        ;; put two reviewers of the same change on two yardsticks.
        design  (discover-design-record cwd)
        ctx     (cond-> (assoc ctx :design design)
                  design (assoc :off-yardstick
                                (off-yardstick design (discover-baseline cwd design)
                                               (into [] (comp (mapcat :files) (distinct))
                                                     targets))))
        all     (with-patch-hashes
                 cwd (-> targets
                         (with-composition-memory (:history ctx))
                         (with-fix-memory (fix-outcomes (:history ctx) (:carry ctx))
                                          (mapv :findings (:history ctx)))
                         (with-standing-needs (unless-parked (standing-needs
                                                              cwd (into [] (comp (mapcat :files) (distinct))
                                                                        targets))
                                                             inherit))
                         (with-prior-open (get-in ctx [:carry :inherited-open]))))
        inherit (with-layer-moves inherit all)
        ctx     (cond-> ctx
                  (seq inherit) (assoc-in [:carry :inherited-open] inherit))
        all     (with-rulings-against all ctx cached toc)
        {:keys [review skipped]} (to-review cached all)
        {review :review held :held} (answered-by-park (get-in ctx [:carry :park-held]) review)
        skipped (into skipped held)
        targets review
        _       (announce-targets! ctx {:review review :skipped skipped :cache cached})
        ;; Beside the reviewers rather than after them: the check reads the worktree, which no
        ;; reviewer writes, and run after them it added its whole two minutes to every round.
        checking (start-design-check project cwd)
        outcomes (in-parallel (map (fn [t] #(review-target! ctx t)) targets))
        failed   (filterv :failure outcomes)
        results  (filterv (complement :failure) outcomes)
        ;; A reviewer's `repaired` answers, onto the carry and onto the rows, so
        ;; everything below — the warden's view, the quiet round's status, the
        ;; cache's denial — reads a row this round settled as settled. Kept on
        ;; the carry because the rows are re-read off the ledger every round.
        answered (reviewer-answers results (:iter ctx))
        answers  (merge (get-in ctx [:carry :inherited-answers]) answered)
        ;; What reviewers set aside, onto the carry, tagged with its round: this
        ;; round's warden reads the round's own, and the verdict pass reads the
        ;; run's after the last round, and a round's own fields do not outlive it.
        aside    (into [] (mapcat (fn [{:keys [target set-aside]}]
                                    (map #(assoc % :layer (:label target) :round (:iter ctx))
                                         set-aside)))
                       results)
        ctx      (cond-> ctx
                   ;; This round's own, for its review phase; the carry holds the run's.
                   (seq answered) (assoc :inherited-answered answered)
                   (seq answers)
                   (-> (assoc-in [:carry :inherited-answers] answers)
                       (assoc-in [:carry :inherited-open] (with-answers inherit answers)))
                   (seq aside)
                   (update-in [:carry :set-aside] (fnil into []) aside))
        ;; The last point at which this round can leave anything behind: the
        ;; engine has no stage after a throw, so a clean bill a reviewer already
        ;; paid for is discarded unless it is written here. Best-effort like
        ;; every other cache write — a salvage that cannot be persisted costs
        ;; the next run some duplicated review and nothing else.
        ;;
        ;; The FIRST failure is rethrown, in target order. Which of several
        ;; matters most is a judgement this makes no claim about; ordering it
        ;; makes the report of a round two reviewers died in reproducible.
        ;;
        ;; Quiet is what each reviewer READ, not what its status grants: the
        ;; composition target is never granted `:converged` here, and pairing
        ;; only grants left its quiet reading of an unchanged patch unpaired
        ;; through every abort — `pair-quiet-readings` pairs on the reading.
        _        (when (seq failed)
                   (let [salvaged (salvaged-statuses results)]
                     (record-statuses! cwd (assoc ctx :cache cached) salvaged nil
                                       (into #{} (comp (filter #(empty? (:findings %)))
                                                       (keep (comp :patch-hash :target)))
                                             results)))
                   (throw (with-aborted-round (:failure (first failed))
                            (aborted-round ctx results failed skipped toc))))
        ;; The whole-range target, and only what is a fact about that range:
        ;; where the review started from and which files it covered. NOT where a
        ;; round-level answer comes from — on a layered stack this target is the
        ;; composition pass, which reviews the cut rather than the code. See
        ;; `round-correctness`.
        whole    (or (first (filter #(:stack? (:target %)) results))
                     (first results))
        ;; The mechanical reviewer runs beside the fan-out, but not in the layer
        ;; bookkeeping: it reports on the worktree rather than on a range, so it is no
        ;; layer and belongs in neither :reviews nor the toc. Its findings are ordinary
        ;; findings from here on — handled, ruled on, owned and fixed like any other.
        ;; A check it could not decide is no finding but the round's `:design-undecided`.
        design   (design-check-of checking)
        checked  (when design (cond-> {:ms (:ms design)}
                                (:status design) (assoc :status (name (:status design)))))
        conform  (when design {:target {:label "design"} :findings (:findings design)})
        undecided (some->> (:undecided design) design-undecided)
        findings (-> (collect-findings (cond-> (vec results)
                                         (seq (:findings conform)) (conj conform)))
                     (cite-invariants (:design ctx)))
        rounds   (conj (mapv :findings (:history ctx)) findings)
        ;; What the last run left owed that this round could place on no layer
        ;; and no reviewer has raised since, as the run's own `standing`: it is
        ;; handed to nobody and still counted open, and a warden cannot list it
        ;; for being shown none of it. See `placed-on`.
        unplaced (mapv unplaced-standing (unanswered-of unplaced-rows rounds))
        ;; A quiet round holding a fixer's partial or residual no warden has
        ;; ruled on, or a SIBLING no warden has been shown, goes on to the
        ;; warden with no findings: each is open work only the warden can
        ;; settle, place or hand on, and a review pass's silence answers none.
        residual? (and (seq results)
                       (not-every? #(= :nothing-to-review (:status %)) results)
                       (or (seq (unruled-residuals (get-in ctx [:carry :fixer-declines])))
                           (seq (unshown-siblings (get-in ctx [:carry :fixer-siblings])))))]
    (if (and (empty? findings) (not residual?))
      ;; Two different terminal rounds arrive here, and only one of them is a
      ;; review that found nothing.
      ;;
      ;; EVERY reviewed target came back with a blank manifest: no reviewer read
      ;; anything, so there is no clean bill to record. It is terminal all the
      ;; same — there is nothing to fix and nothing a further round would change
      ;; — but it is reported under its own status so the report row, the ledger
      ;; entry and the analysis gate all inherit the distinction rather than each
      ;; re-deriving it from an empty finding list. Nothing is cached either:
      ;; convergence is a memory of content having been reviewed, and an empty
      ;; patch has no content to remember.
      ;;
      ;; Otherwise something was genuinely reviewed and reported nothing, so
      ;; nothing is owed anywhere — and every target whose patch a reading had
      ;; already found nothing owed of has now been read the twice convergence
      ;; is earned by. Recorded here rather than at the warden: the engine stops
      ;; on :control :stop, so a round that ends clean never reaches the stage
      ;; convergence is otherwise written at, and a round still owed a second
      ;; reading has nothing for a warden to rule on.
      (let [nothing? (and (seq results)
                          (every? #(= :nothing-to-review (:status %)) results))
            ;; A quiet round is evidence about what the reviewers read; it is
            ;; not evidence that a park somebody must answer has been answered,
            ;; or that a defect the last run ruled `:fix` has gone and nobody
            ;; said so. `clean` published over either is the miss `run-owed`
            ;; exists to close — the run says nothing is owed, and the entry it
            ;; writes is what the run after reads. Terminal either way: a third
            ;; pass over the same code by the same reviewers would produce the
            ;; same silence, so what changes is the answer, not the effort.
            reading  (cond-> (assoc ctx :findings [] :reviews results :skipped skipped
                                    :reviewed-at at :patch-hashes (content-hashes all)
                                    :cache cached :toc toc :unplaced unplaced)
                       undecided (assoc :design-undecided undecided)
                       checked   (assoc :design-check checked))
            ;; Written before the round decides anything, because what the write
            ;; RESOLVES is the decision: a patch no earlier reading found
            ;; nothing owed of comes back `:read-once`, and a target left there
            ;; is one this run may not end over. Nothing is written for a round
            ;; that read nothing — convergence is a memory of content having
            ;; been reviewed, and an empty patch has no content to remember.
            ;;
            ;; ONE pass over a range is a sample rather than a verdict: the
            ;; round that missed a change's only P1 reported one of three
            ;; pre-existing defects and called it clean. A LAYERED stack is no
            ;; exception — each layer's code is read by exactly one layer
            ;; reviewer, and the only other pass over that range is the
            ;; composition reviewer, asked whether the cut holds and told not to
            ;; report what the layer reviews already hold (see
            ;; `round-correctness` and `nido.review.prompts`). There is no
            ;; cross-check between layers to stand in for the second reading.
            statuses (when-not nothing? (record-review! cwd reading))
            ;; A second reading is owed so the run may END over a quiet patch.
            ;; A blocking park it is holding already decides how it ends —
            ;; `:unresolved`, whatever the second reading finds — so the round
            ;; would buy only a cache pairing, which the `:read-once` entry
            ;; just written lets the next run make anyway.
            parked?  (some #(and (= :park (:disposition %)) (park-blocks? %))
                           (run-owed reading))
            sampled  (when-not parked? (read-once-targets statuses))
            paired   (paired-with-earlier reading (quiet-patches results [] #{}))
            ctx'     (-> (with-quiet-reads reading statuses
                                           (quiet-patches results [] #{}))
                         (with-converged-reads statuses)
                         (cond-> (seq paired) (assoc :paired-with-earlier paired))
                         (assoc :control (if (seq sampled) :next-round :stop)
                                :status (cond
                                          nothing?               :nothing-to-review
                                          (seq sampled)          nil
                                          (seq (run-owed reading)) :unresolved
                                          undecided              :unresolved
                                          :else                  :clean))
                         (cond->
                          ;; What the round is going back for, by layer. The
                          ;; report reads it to say why a round that found
                          ;; nothing did not end the run.
                          (seq sampled) (assoc :read-once (mapv :label sampled))
                          ;; The round's correctness verdict, on the one branch
                          ;; that used to drop it. A terminal clean round is the
                          ;; round whose verdict is most worth keeping — it is
                          ;; the only evidence that anyone looked — and it was
                          ;; the only round the report had none for. Absent for
                          ;; a round that read nothing, because no reviewer
                          ;; reached a verdict.
                          (not nothing?)
                          (assoc :overall-correctness (round-correctness results))))]
        ctx')
      (cond-> (assoc ctx
                     :findings findings
                     :reviews results
                     :skipped skipped
                     :reviewed-at at
                     ;; What the branch held when these findings were read. The next
                     ;; round compares its own against it to tell a stall from a class
                     ;; still being narrowed; see `round-changed?`.
                     :patch-hashes (content-hashes all)
                     ;; The carry passes through untouched. What this round read of each
                     ;; patch is folded into it by the stage that ENDS the round, which
                     ;; on this branch is never this one — a round with findings has a
                     ;; warden to run, and `with-quiet-reads` is what drops the patches
                     ;; this round found something owed of.
                     :cache cached
                     :toc toc
                     :unplaced unplaced
                     :overall-correctness (round-correctness results)
                     :base-rev (:base-rev whole)
                     :manifest (:manifest whole))
        undecided (assoc :design-undecided undecided)
        checked   (assoc :design-check checked)))))

(declare workspace-moved recovery drift-record)

(defn- drifted-before-review
  "The stop a round ends on when `e`, thrown resolving the merge base, was the
   working copy going stale rather than the workspace being unreviewable — or nil
   when it was not, or when this is the first round.

   Only after the first round, because only then has this run's merge base
   resolved on this cwd: the same question failing minutes later is the copy
   having changed under the run, not a cwd that was never reviewable, and filed
   as `:review-failed` it sends a reader to look for a broken reviewer. Only
   staleness is asked — a copy jj still answers for resolves a merge base
   wherever `@` has moved to."
  [ctx e]
  (let [{:keys [cwd]} (:config ctx)]
    (when (and (= :merge-base (:step (ex-data e))) (> (:iter ctx) 1))
      (when-let [moved (workspace-moved cwd nil)]
        (assoc ctx :control :stop :status :workspace-drifted
               :drift (drift-record nil moved (recovery moved nil)))))))

(declare stood-too-long)

(defn- run-review-stage
  "Ask whether the round should run and whether the stack can be reviewed at
   all, then review it.

   A park that has stood too long ends the run before anything is read — see
   `stood-too-long`. Only a round that ran no repair reaches it: one that did
   was stopped before its repairs by `run-reshape-stage`, which asks the same
   question of the round after it.

   A stack holding conflict markers is not reviewable: the markers are in
   committed text, so a reviewer reads a namespace that does not parse and a
   fixer spends its round undoing them. That was reached the long way round —
   four consecutive runs on one branch fanned out six agents, ruled on what they
   found, and aborted at the first landing when jj refused it. The answer was
   one revset call away the whole time, and asking it first turns twenty minutes
   into a second.

   A layer naming a stratum the governing design does not declare is refused
   the same way, before anything is read — see `undeclared-strata`."
  [ctx]
  (let [{:keys [cwd base]} (:config ctx)
        stood (stood-too-long (get-in ctx [:carry :parks]) (:iter ctx))
        conflicted (when-not stood (stack-conflicts cwd base))
        pre        (preflight-design cwd)
        undeclared (when-not (or stood (seq conflicted))
                     (layers-off-strata cwd base pre))]
    (announce-conflicts! ctx conflicted)
    (cond
      ;; A round stopped before `fan-out-reviews` still ends under the design it would have
      ;; judged against: the run's ledger entry cites it, and a stop citing none on a workstream
      ;; holding one never reaches the ledger.
      (or stood (seq conflicted) (seq undeclared))
      (cond-> (cond
                stood
                (assoc ctx :control :stop :status :unfixable :unfixable stood :parks-stood stood
                       :findings [])

                (seq conflicted)
                (assoc ctx :control :stop :status :stack-conflicted :conflicted conflicted)

                :else
                (assoc ctx :control :stop :status :stratum-undeclared
                       :stratum-undeclared undeclared :findings []))
        ;; The design the preflight read: the stratum check's own, delivered or not; any other
        ;; stop cites it as `discover-design-record` would — none once it is delivered.
        (or (seq undeclared) (not (:delivered? pre)))
        (assoc :design (:design pre)))

      :else
      (try
        (fan-out-reviews ctx)
        (catch clojure.lang.ExceptionInfo e
          (or (drifted-before-review ctx e) (throw e)))))))

(def review-stage
  "Every layer and the whole stack, reviewed in one round.

   Reviews are read-only and independent — that independence is exactly what a
   layer's `Out of scope` buys — so they fan out in parallel. Nothing here
   touches the working copy, and file content is read at each target's own
   revision, so concurrent reviews cannot see each other's state."
  {:name :review
   :run  run-review-stage})

(defn- ledger-rows
  "`ws-id`'s index rows, or `[]` when the ledger cannot be read. An unreadable
   ledger shows no `:merged`, so a design it holds is offered rather than
   withheld: the refusal is for a design known to have landed."
  [project ws-id]
  (or (try (:entries (ws/read-ws project ws-id)) (catch Exception _ nil)) []))

(defn- slice-yardstick
  "A drain slice's yardstick: the recipe version it runs under and the plan it was started from,
   in the shape a design record is rendered from — the recipe's steps, ready gates and standing
   orders as its invariants, verbatim, and the sites of the plan the slice still holds
   (`drain/sites-held`) as its shape — carrying `{:recipe {:seq v}}` and no `:seq`, since it is no
   design record. nil for a workstream that is no slice, or a slice whose recipe version or plan
   cannot be read. A slice writes no design of its own (its recipe is its drain's), so this is the
   only yardstick a review of one has.

   The recipe's text is verbatim, so a gate reading \"every site in the plan\" still says so; the
   shape is what narrows it, naming the sites the coordinator took off the slice as none of its.
   Judged against the whole plan, a slice whose site was carved out could never pass, and nothing
   but a new recipe version — which lapses an autonomous drain's autonomy — would free it."
  [project ws-id]
  ;; An unreadable ledger reads as no slice, as `ledger-rows` reads it as no landing: the design
  ;; it may hold is still offered.
  (let [w (try (ws/read-ws project ws-id) (catch Exception _ nil))]
    (when (and w (drain/slice? w))
      (let [d    (drain/drain-of w)
            v    (drain/slice-version w)
            r    (some->> v (ws/entry-at-seq project d) :recipe)
            n    (:plan (drain/slice-birth w))
            plan (some->> n (ws/entry-at-seq project d))]
        (when (and r plan)
          (let [held (drain/sites-held (ws/read-ws project d) ws-id plan)
                off  (remove (set held) (:sites plan))]
            {:shape      (str "Slice " ws-id " of drain " d " applies recipe version " v
                              " to the sites of its plan (entry " n " on the drain): "
                              (str/join ", " held)
                              ". It applies the recipe to those sites and no others, and writes no"
                              " design of its own: a site the recipe does not cover is a misfit for"
                              " the drain's coordinator, not something to resolve here."
                              (when (seq off)
                                (str " The drain's coordinator took " (str/join ", " off)
                                     " off this slice as residue — carved from its misfit or left"
                                     " at its clearance — so " (if (next off) "they are" "it is")
                                     " not of its plan here: a step, ready gate or standing order"
                                     " that speaks of every site in the plan asks nothing of "
                                     (if (next off) "them" "it") " on this slice.")))
             :invariants (vec (concat (map #(str "Step: " %) (:steps r))
                                      (map #(str "Ready gate: " %) (:ready-gates r))
                                      (map #(str "Standing order: " %) (:standing-orders r))))
             :recipe     {:seq v}}))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :map]]}
  discover-design-record
  "The :design record that governs this workstream (`standing/governing-design`), or nil — nil
   too when that record is DELIVERED (`delivered-design`), and in a generation that holds no
   design yet. A drain slice's is its recipe version and plan (`slice-yardstick`), which cites
   `:recipe` and no `:seq`.

   Replaces a glob for the newest `docs/superpowers/specs/*-design.md`, which
   picked a file by filename order — in a project with a specs directory that is
   almost never the design of the change under review. The yardstick has to be the
   design *this* change committed to, and the ledger is where that lives.

   A delivered design is absent rather than offered, and so refused at the same
   gate as a workstream holding none: its code is on main, so a diff reviewed on
   this workstream afterwards is other work reusing the branch. Judged against it,
   every invariant it names holds vacuously over files it never mentions, and the
   verdict comes back :sound for a change nobody designed.

   An envisioned design names its claims and states them in the project's design, so it is
   offered with what each says under `:rested-on` (`envision/rested-on`, read in `cwd`): every
   reader takes its claims through `report.model/claims`, and a reviewer shown only the names
   is shown no design."
  [cwd]
  (when-let [[project ws-id] (project+ws-from-cwd cwd)]
    (or (slice-yardstick project ws-id)
        (when-let [d (standing/governing-design project ws-id)]
          (when-not (phase/delivered? d (ledger-rows project ws-id))
            (cond-> d
              (:envisioned d) (assoc :rested-on (envision/rested-on project ws-id cwd d))))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :map]]}
  delivered-design
  "The :design record that governs this workstream when it is delivered — a `:merged`
   follows it and no phase of its plan is left — else nil. What
   `discover-design-record` declines, named so the refusal can say why the
   workstream holds a design and still has no yardstick."
  [cwd]
  (when-let [[project ws-id] (project+ws-from-cwd cwd)]
    (when-let [d (standing/governing-design project ws-id)]
      (when (phase/delivered? d (ledger-rows project ws-id))
        d))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :keyword :string]] [:maybe :map]] [:maybe :map]]}
  cited-baseline
  "`discover-baseline` on a `[project ws-id]` ledger already resolved — what a run that pinned its
   ledger at start reads through, since resolving it again from a directory can answer nil while
   the session restarts. nil for a nil ledger, as for a design citing no baseline."
  [[project ws-id] design]
  (when-let [n (get-in design [:baseline :seq])]
    (when project
      (let [e (ws/entry-at-seq project ws-id n)]
        (when (= :baseline (:format e)) e)))))

(defn ^{:malli/schema [:=> [:cat :Path :map] [:maybe :map]]}
  discover-baseline
  "The baseline `design` was judged against — the entry it CITES, not the newest
   one. A workstream may baseline more than once, and the design committed to a
   particular reading; handing the judge a later baseline would have it check the
   change against a yardstick the author never saw.

   nil for a pre-baseline design record, which is correct rather than degraded:
   there was no baseline, and the judge is told so instead of being handed
   something invented in its place."
  [cwd design]
  (when (get-in design [:baseline :seq])
    (cited-baseline (project+ws-from-cwd cwd) design)))

(def ^:private named-file-re
  #"[A-Za-z0-9_./-]*[A-Za-z][A-Za-z0-9_./-]*\.(?:clj|cljs|cljc|bb|edn|sql|md|js|ts|tsx|py|java)\b")

(def ^:private named-ns-re
  #"\b[a-z][a-z0-9-]*(?:\.[a-z][a-z0-9-]*){2,}\b")

(defn- extensionless [path]
  (str/replace path #"\.[A-Za-z]+$" ""))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:set :string]]}
  named-locations
  "The places in the code `design` and the `baseline` it cites name, as
   extension-less path fragments: every file the baseline `:read` (line ranges
   dropped), every file path the design's text mentions, and every namespace of
   three or more segments it mentions, as the path it would live at.

   Read out of prose because no field carries it — a design's model names
   modules by id and its strata by level — so this is the evidence of what the
   record is ABOUT, never a bound on what the change may touch. Over-reading is
   the safe direction: a stray fragment can only make a stack look covered."
  [design baseline]
  (let [text (pr-str (dissoc design :baseline :intent :supersedes))
        tidy #(-> % (str/replace #"^\./" "") extensionless)]
    (into #{}
          (remove str/blank?)
          (concat (map #(tidy (str/replace % #":[0-9].*$" "")) (:read baseline))
                  (map tidy (re-seq named-file-re text))
                  (map #(-> % (str/replace "." "/") (str/replace "-" "_"))
                       (re-seq named-ns-re text))))))

(defn- covers?
  "Whether the location fragment `loc` names `file`: the same path, a suffix of
   it, or a directory or namespace prefix above it."
  [loc file]
  (let [f (extensionless file)]
    (or (= f loc)
        (str/ends-with? f (str "/" loc))
        (str/starts-with? f (str loc "/"))
        (str/includes? f (str "/" loc "/")))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map] [:sequential :string]] [:maybe :map]]}
  off-yardstick
  "A standing item saying `design` is not the yardstick of a stack changing
   `files`, or nil.

   Only when the record NAMES places — `named-locations` — and the stack changes
   none of them. A record naming none says nothing either way, and an empty
   stack has nothing to be off. Standing rather than a finding: it is about
   which record the loop was handed, and no fixer can change that. The verdict
   pass does not run under one (`tasks.nido-review/append-design-verdict!`) —
   every invariant of such a record holds vacuously, and that pass came back
   :sound four runs running over another story's record."
  [design baseline files]
  (let [locs (named-locations design baseline)]
    (when (and design (seq locs) (seq files)
               (not-any? (fn [f] (some #(covers? % f) locs)) files))
      {:what (str "The design record" (when-let [n (:seq design)] (str " at entry " n))
                  " names " (count locs) " places in the code — "
                  (str/join ", " (take 5 (sort locs)))
                  (when (> (count locs) 5) ", …")
                  " — and this stack changes none of them, so it is not this change's"
                  " yardstick: every invariant it states holds here vacuously.")
       :why-no-finding (str "It is about which record the loop was judged against, not a"
                            " defect in any layer's code. A person decides whether this"
                            " work needs its own design record or its own workstream.")})))

(defn- latest-in-span
  "The newest `kind` entry of `ws-id`, when the current generation's span holds it, else nil —
   the newest of a kind is the current generation's, or that generation holds none. A verdict or
   a review an earlier generation recorded is not this one's: what crosses a re-cut is what its
   :generation entry carries, and a design's amendment chain. A ledger that cannot be read holds
   no generation to cut by, so the newest is taken."
  [project ws-id kind]
  (when-let [e (ws/latest-entry project ws-id kind)]
    (let [span (try (some-> (ws/read-ws project ws-id) :entries generation/current-span)
                    (catch Exception _ nil))]
      (when (or (nil? span) (some #(= (:seq e) (:seq %)) span))
        e))))

(defn- same-phase?
  "Whether `prior` was reached in the phase of `design`'s plan the workstream is in
   now. What a phased design owes changes at a gate: an :on-completion invariant
   excused before the last phase is required on it, so a verdict judged under an
   earlier phase answers a different question.

   `read-entries` is a thunk over the workstream's index rows, called only for a
   phased design. The phase `prior` stood in is read from the rows at or before
   its :seq; a verdict is never carried across a gate, so a carried entry's phase
   is the one its judgment was reached in. True for an unphased design; false when
   the rows could not be read, because a position nobody could read is not one the
   verdict is known to share."
  [design prior read-entries]
  (boolean
   (or (empty? (:phases design))
       (when-let [entries (read-entries)]
         (= (:current (phase/progress design entries))
            (:current (phase/progress design (filter #(<= (:seq %) (or (:seq prior) 0))
                                                     entries))))))))

(defn ^{:malli/schema [:=> [:cat :Path :map] [:maybe :map]]}
  discover-prior-verdict
  "The verdict this workstream last recorded against the SAME design record, or
   nil.

   Matched on :design-seq rather than taken as the newest, for the same reason
   `discover-baseline` follows a citation instead of reading the latest
   baseline: a verdict against a superseded record answered a different
   question, and offering it as a standing answer would have the pass defend a
   yardstick nobody is using. A design record carrying no :seq matches nothing —
   there is no record such a verdict could be about.

   Only the latest is offered. The ones before it are the same answer at an
   earlier round, and a judge handed all of them is reading a changelog when the
   question is what stands now.

   And only from the phase the workstream is in now — see `same-phase?`. What a
   phased design owes changes at a gate, so a verdict reached before it is as
   stale a standing answer as one against a superseded record, for the verdict
   pass and for the reviewers `standing-needs` hands its :needs to alike."
  [cwd design]
  (when-let [n (:seq design)]
    (when-let [[project ws-id] (project+ws-from-cwd cwd)]
      (let [v (latest-in-span project ws-id :design-verdict)]
        (when (and (= n (:design-seq v))
                   (same-phase? design v #(try (:entries (ws/read-ws project ws-id))
                                               (catch Exception _ nil))))
          v)))))

(defn- verdict-row-file
  "The file a design verdict's row locates it in — the text of `where` before
   the first `:` or space, so `a/b.clj:12-20 (f)` is `a/b.clj` — or nil when
   that names no file. Looser than `where-file`, which reads the `file:line` a
   reviewer's finding is recorded as: a judge writes `where` freehand."
  [where]
  (when-let [f (re-find #"^[^\s:]+" (str/trim (str where)))]
    (when (re-find #"\.[A-Za-z0-9]+$" f) f)))

(defn ^{:malli/schema [:=> [:cat :any :any] :boolean]}
  in-files?
  "Whether `where` locates its row in one of `files`, a reviewed range's changed
   paths. A judge abbreviates — `course_tab.clj:879` for
   `src/main/brian/ui/course_tab.clj` — or writes the absolute path, so a row
   matches a path when either is a whole trailing segment of the other, never on
   a bare substring: `tab.clj` is not `course_tab.clj`. False for a row that
   names no file."
  [files where]
  (boolean
   (when-let [f (verdict-row-file where)]
     (some #(or (= % f)
                (str/ends-with? % (str "/" f))
                (str/ends-with? f (str "/" %)))
           (map str files)))))

(defn- verdict-row-line
  "The line a design verdict's row names — the number after its file's `:` —
   or nil, so `a/b.clj:12-20 (f)` is 12."
  [where]
  (some-> (re-find #"^[^\s:]+:(\d+)" (str/trim (str where))) second parse-long))

(defn- blamed-ranges
  "The ranges `final`'s last round reviewed, read, skipped or lost, one per
   label: every layer's, or the whole branch's where the branch has no layers."
  [final]
  (let [ts (vals (reduce (fn [m t] (cond-> m (not (contains? m (:label t))) (assoc (:label t) t)))
                         {}
                         (filter #(and (:label %) (:from %) (:to %))
                                 (concat (map :target (:reviews final))
                                         (:skipped final) (:failed final)))))]
    (or (seq (remove :stack? ts)) (filter :stack? ts))))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :any]}
  written-by
  "`rows`, a design verdict's `:unraised`, each stamped `:written-by` with the
   label of the range whose commits last wrote the line its `where` names, at
   `@`. A row whose line predates the branch, whose file no range touches or
   matches more than one path, or that names no line stays as it is.

   By the line, not by the file: two layers touching one file is the case an
   analysis needs it for, and `placed-on`'s file rule gives that file to the
   higher of them whichever wrote the defect. Matched on change ids, which a
   fix round's rewrite of a layer keeps. Never throws: a blame jj cannot give
   is a row unstamped, not a verdict lost."
  [cwd final rows]
  (if (empty? rows)
    rows
    (try
      (let [ranges (delay (mapv (fn [{:keys [label from to]}]
                                  (let [{:keys [exit out]} (jj/jj! cwd "log" "--no-graph"
                                                                   "-r" (str from ".." to)
                                                                   "-T" "change_id ++ \"\\n\"")]
                                    {:label   label
                                     :changes (if (zero? exit) (set (str/split-lines (str out))) #{})
                                     :files   (pass/changed-files cwd from to)}))
                                (blamed-ranges final)))
            ;; the file under jj's own root, not under `cwd`: jj names its root by the real path,
            ;; and refuses as outside the repo a path spelled through a symlink — a session home's
            ;; worktree/ link, macOS's /var → /private/var
            root   (delay (let [{:keys [exit out]} (jj/jj! cwd "root")]
                            (when (zero? exit) (str/trim (str out)))))
            blame  (memoize (fn [path]
                              (when-let [r @root]
                                (let [{:keys [exit out]} (jj/jj! cwd "file" "annotate" "-r" "@"
                                                                 "-T" "commit.change_id() ++ \"\\n\""
                                                                 (str (fs/path r path)))]
                                  (when (zero? exit) (str/split-lines (str out)))))))]
        (mapv (fn [{:keys [where] :as row}]
                (let [line  (verdict-row-line where)
                      paths (when line
                              (into #{} (filter #(in-files? [%] where)) (mapcat :files @ranges)))
                      change (when (= 1 (count paths))
                               (nth (blame (first paths)) (dec line) nil))
                      label (when change
                              (some #(when (contains? (:changes %) change) (:label %)) @ranges))]
                  (cond-> row label (assoc :written-by (str label)))))
              rows))
      (catch Exception _ rows))))

(defn- named-by?
  "Whether `design`'s text names the file `where` locates its row in, by its
   last segment — the spelling a record is likeliest to use."
  [design where]
  (boolean
   (when-let [f (verdict-row-file where)]
     (str/includes? (pr-str design) (last (str/split f #"/"))))))

(defn ^{:malli/schema [:=> [:cat :Path :map] [:maybe :map]]}
  across-amendment
  "The workstream's last verdict when it was reached against a record `design`
   has since superseded, holding only the `:unraised` rows `design` does not
   name and, from a verdict that left its record standing, its `:needs` — or nil
   when there is neither.

   `discover-prior-verdict` refuses such a verdict, and rightly for its JUDGMENT:
   whether the old record held is not a question about the new one. A row is not
   a judgment of the record. It is a defect at a line, and an amendment that never
   mentions that line has not answered it. Refused with the verdict, located
   defects would be lost on every amendment and named again from scratch by a
   later verdict, with no reviewer in between ever asked. A row whose file
   the amendment does name may be exactly what it re-decided, so it is not
   carried.

   A standing verdict's `:needs` is carried on the same argument: advice to a
   person is not a judgment of the record either, and refused with the verdict
   one phase question was re-derived from scratch by each verdict after each
   amendment. The judge re-checks it against what changed; it is not filtered
   here, because whether an amendment answered a paragraph of prose is that
   reading's question. A decision's `:needs` asked whether the record stands,
   which the amendment is the answer to.

   Never across a phase gate, for `same-phase?`'s reason, and only from a record
   older than `design`."
  [cwd design]
  (when-let [n (:seq design)]
    (when-let [[project ws-id] (project+ws-from-cwd cwd)]
      (let [v (latest-in-span project ws-id :design-verdict)]
        (when (and (integer? (:design-seq v)) (< (:design-seq v) n)
                   (same-phase? design v #(try (:entries (ws/read-ws project ws-id))
                                               (catch Exception _ nil))))
          (let [rows  (vec (remove #(named-by? design (:where %)) (:unraised v)))
                needs (when-not (report/verdict-invalidates (:verdict v))
                        (not-empty (str/trim (str (:needs v)))))]
            (when (or (seq rows) needs)
              (cond-> (assoc (dissoc v :needs :advice) :unraised rows)
                needs (assoc :needs needs)
                (and needs (seq (:advice v))) (assoc :advice (:advice v))))))))))

(declare answered-parks)

(defn ^{:malli/schema [:=> [:cat :Path :any] [:maybe :map]]}
  standing-needs
  "What the last verdict left outstanding in the code `files` holds — the
   round's reviewed paths — as `{:round :verdict :needs}`, or nil. `:needs` is
   the verdict's `:unraised` rows, one `where — what` line each, then the last
   run's parks a person has answered since, see `answered-parks`. The verdict is
   the one against this workstream's design record, or failing that the one
   before its last amendment, see `across-amendment`.

   Only the rows inside `files`. A reviewer is asked about its range and is told
   that out of range is a silence, so a row about a file the branch never touches
   can only come back unraised, run after run; the verdict pass routes those to a
   person instead, see `verdict/outside-the-change`. nil `files` filters nothing.

   The verdict pass names concrete, located defects, and it runs after the loop
   has already returned, so no reviewer, warden or fixer in the run that
   produced one can act on it. It reaches the ledger and the report and stops.
   This is the way back in: what one run's judgment left open becomes what the
   next run's reviewers are asked about, where a finding is the one currency a
   fixer can be handed. Without it a verdict can name the same located defect
   run after run and nothing in the loop is ever able to hear it.

   :unraised alone, out of everything a verdict carries. :invariants-broken and
   :load-bearing-broken each name the finding that broke them, so they were
   raised by construction; :unraised is the field for what nobody raised. The
   verdict's own :needs is advice to a person — a chore before landing, a record
   to amend — and handed to a reviewer as a thing to find in the code it became
   a question no reviewer could answer, run after run.

   Only from a verdict that leaves the design STANDING. :invalidated and
   :standing-challenged put their :needs to a person — that is what makes them
   decisions — and `tasks.nido-review/parked-blocker` already carries one to the
   gate. Seeding it here as well would have a reviewer raise, and a fixer patch,
   the very question a human was asked to answer.

   `:dismissed` is each reviewer set-aside that verdict dismissed, with its
   evidence. A set-aside is ruled only by the verdict, so a reviewer never told
   of the dismissal raised the same observation again as a fresh finding.

   A park is not a verdict's row — it was raised, so it is never `:unraised` —
   but once a person has answered it, it is in the same place one is: a located
   defect no reviewer has been asked about. `prior-open` stops carrying it then,
   and with no other channel a park answered `take the repair` stood in the code
   three rounds of the next run and nobody raised it. It rides this one channel,
   under the same still-true question, rather than a second carry list."
  [cwd files]
  (when-let [design (discover-design-record cwd)]
    (when-let [v (or (discover-prior-verdict cwd design) (across-amendment cwd design))]
      (let [rows      (cond->> (concat (:unraised v) (answered-parks cwd files))
                        (seq files) (filter #(in-files? files (:where %))))
            dismissed (filterv #(= :dismissed (:ruling %)) (:set-aside-ruled v))]
        (when (and (not (report/verdict-invalidates (:verdict v)))
                   (or (seq rows) (seq dismissed)))
          (cond-> {:round (:round v) :verdict (:verdict v)}
            (seq rows)
            (assoc :needs (str/join "\n" (map #(str "- " (:where %) " — " (:what %)) rows)))
            (seq dismissed)
            (assoc :dismissed (mapv #(select-keys % [:observation :evidence]) dismissed))))))))

(def ^:private person-answers
  "The entry kinds that are a person answering the workstream's open questions:
   the gate's answer to a blocker, and an approval of the design a park asked
   about. Nothing an agent writes is one."
  #{:blocker-answered :design-approved})

(defn- answered-by-a-person?
  "Whether a person answered on `ws-id`'s ledger after entry `since`. Every park
   a run leaves reaches that person in one blocker, so an answer after the entry
   carrying them answers all of them — a person who wants one kept open says so
   by the answer, and the next run's reviewers raise it again if the code still
   holds it. A ledger that cannot be read has no answer on it."
  [project ws-id since]
  (boolean
   (when since
     (some #(and (contains? person-answers (:kind %)) (> (:seq %) since))
           (try (:entries (ws/read-ws project ws-id)) (catch Exception _ nil))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] [:maybe :map]]}
  last-review
  "The newer of `ws-id`'s last `:review` and last `:review-settled` in its current
   generation — what the last run on this workstream left, whether it finished or
   was settled from its run dir — or nil when the generation holds neither. A run
   before a re-cut left its obligations to a design the generation replaced.

   Both kinds, because a run that stopped mid-fix may be holding the rulings the
   next run most needs, and reading `:review` alone would inherit from the run
   before it. `nido.coordinator.report/ReviewSettled` says why a settled run is
   not a `:review`."
  [project ws-id]
  (->> [(latest-in-span project ws-id :review)
        (latest-in-span project ws-id :review-settled)]
       (remove nil?)
       (sort-by :seq)
       last))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  prior-open
  "What the last review of this workstream left OWED — `last-review`, so a run
   settled from its run dir counts — as ledger rows carrying the layer each is
   owed of. Empty when the workstream has no such entry,
   when the last run finished owing nothing, or when cwd maps to no workstream.

   THE ONE READ three things in this run depend on. Every run writes this list
   and nothing has ever read it, so an obligation the loop itself recorded
   reached the next run through no channel at all: a finding ruled `:fix` and
   never repaired was invisible to the reviewer of its own file, the layer took
   an irrevocable `:converged` mark over it, and the design verdict was carried
   forward as though the run had produced no evidence. The three are one defect
   — see `with-prior-open`, `deny-inherited-convergence` and
   `nido.review.verdict/still-answers?` for what each does with it.

   The LAST entry only, and a row it marks `:inherited` is dropped unless it is
   a PARK. That bounds a defect's carry to a single hop, which is what keeps
   this from becoming a trap: a defect whose owning layer was handed to a
   reviewer and put in front of a warden, and still went unreported and
   unruled, is not evidence enough to hold a branch open for ever. One run of
   extra attention is the same price `nido.review.cache` pays everywhere else
   for leaning toward over-invalidating.

   A park is a question for a person, and no number of quiet runs answers it:
   dropped after one hop, every park on one workstream lived exactly two
   entries and reached no blocker. It is carried until a person answers on the
   ledger — a `:blocker-answered` or `:design-approved` after the entry that
   carried it, see `answered-by-a-person?` — or a warden rules on it.

   So is a row carrying `:belongs-in`: a fixer said the repair is in a file its
   layer may not edit, which is a statement about ownership and not about the
   defect. Quiet runs do not answer that either — the layer that reads the
   defect is not the one that may repair it — and dropped after one hop, a
   defect a fixer had confirmed and named the fix for lapsed to `clean` with
   the code unchanged. A repair, a ruling or a person answers it.

   Rows are returned as the ledger holds them — the writer already trimmed them
   to what a reader outside the run needs — so the two consumers that put them
   back into a ledger entry can do it without a translation. The one addition is
   `:raised`, on a row that does not carry one yet: that entry, and its layer's
   patch hash there — see `with-layer-moves`."
  [cwd]
  (when-let [[project ws-id] (project+ws-from-cwd cwd)]
    (let [entry  (last-review project ws-id)
          hashes (into {} (map (juxt :label :patch-hash)) (:layers entry))]
      (into []
            (comp (remove (if (answered-by-a-person? project ws-id (:seq entry))
                            #(or (:inherited %) (= :park (:disposition %)))
                            #(and (:inherited %) (not= :park (:disposition %))
                                  (str/blank? (str (:belongs-in %))))))
                  (map (fn [r]
                         (if (or (:raised r) (not (:seq entry)))
                           r
                           (let [h (get hashes (:layer r))]
                             (assoc r :raised (cond-> {:seq (:seq entry)}
                                                h (assoc :patch-hash h))))))))
            (:open entry)))))

(defn- answered-parks
  "The parks the last review of this workstream left open that a person has
   answered since — exactly the parks `prior-open` stops carrying — as verdict
   rows, `{:where :what}`, for `standing-needs`. `[]` when there are none or cwd
   maps to no workstream.

   A warden records `:where` as an absolute path in the worktree it ran in; a
   `files` entry it names stands in for that path, so the reviewer is pointed at
   its own tree."
  [cwd files]
  (or (when-let [[project ws-id] (project+ws-from-cwd cwd)]
        (let [entry (last-review project ws-id)]
          (when (answered-by-a-person? project ws-id (:seq entry))
            (into []
                  (comp (filter #(= :park (:disposition %)))
                        (map (fn [{:keys [id title where because]}]
                               (let [f    (verdict-row-file where)
                                     path (when f (some #(when (in-files? [%] where) %) files))]
                                 {:where (if path (str path (subs (str/trim (str where)) (count f))) where)
                                  :what  (str title
                                              (when-not (str/blank? (str because)) (str ": " (str/trim (str because))))
                                              " (parked as " id " by the warden of the run at entry "
                                              (:seq entry) "; a person has answered since)")}))))
                  (:open entry)))))
      []))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:sequential :map]] [:vector :map]]}
  with-layer-moves
  "Each inherited row marked `:moved` — whether the patch of the layer it is
   placed on differs from the one `:raised` recorded — against this round's
   hashed `targets`. A row either hash is unknown for carries no `:moved`.

   A park's `:because` and a recurrence count are readings of the code that run
   read. Undated, a park whose premise a later verdict refuted was printed at the
   gate as though it were current, and a warden counted findings about code
   every layer had since replaced toward a claim's recurrence."
  [rows targets]
  (let [now (into {} (comp (remove :stack?) (map (juxt :label :patch-hash))) targets)]
    (mapv (fn [r]
            (let [was (get-in r [:raised :patch-hash])
                  is  (get now (:layer r))]
              (if (and was is)
                (assoc r :moved (not= was is))
                (dissoc r :moved))))
          rows)))

(defn ^{:malli/schema [:=> [:cat :Path] [:vector :map]]}
  prior-standing
  "What the last review of this workstream left STANDING — `last-review`'s
   `:standing`, the items its warden knew were open and handed to nobody — or
   `[]` when a person has answered on the ledger since, or cwd maps to no
   workstream.

   Carried as a park is, and for its reason: a standing item is addressed to a
   person, and no number of quiet runs answers it. Written once and read by
   nothing, the one run that named a misattached design record said so, and the
   run after — quiet, so no warden — wrote an entry holding no trace of it.

   Three things end the carry. A person answering after that entry, as
   `answered-by-a-person?` reads it. A warden of this run, which is shown the
   list and restates what still stands; one it leaves out is its answer — that
   is `nido.review.report/stopped-on`'s to apply. And this run's design verdict
   answering the item from the code, which `nido.review.verdict/settled` takes
   off the terminal ctx before the entry this reads is written — a quiet run
   has no warden, so without it an answered item was carried for ever."
  [cwd]
  (or (when-let [[project ws-id] (project+ws-from-cwd cwd)]
        (let [entry (last-review project ws-id)]
          (when-not (answered-by-a-person? project ws-id (:seq entry))
            (vec (:standing entry)))))
      []))

(def ^:private stance-char-cap
  "The most of a stance a judge is shown. A guard against a runaway file blowing up a prompt, never a
   budget a shipped stance is written to: a stance past it reaches a judge cut off from its end,
   where the stance says it is amendable, so nido's tests refuse any shipped stance longer than this."
  16000)

(defn ^{:malli/schema [:=> [:cat :ProjectName] :Path]}
  stance-path
  "Where `project`'s stance text lives: its own file if it has one, otherwise the
   common `default.md`.

   Falling back rather than requiring a file per project is what makes the
   yardstick reachable at all. The relation-honest derivation is made against the
   stance, and a project without one made it :underivable — a verdict naming a
   missing document, which no amender can repair and which therefore escalated to
   a human every round. A default answers it instead.

   The override still wins, and that is the point of keeping one: a project with
   its own file has DECLARED that it diverges, where a project with none is
   declaring that the common stance governs it. Both are now statements; before,
   the second was silence."
  [project]
  (let [dir (fs/path (core/nido-source-dir) ".claude" "skills" "design" "stances")
        own (fs/path dir (str (name project) ".md"))]
    (if (fs/exists? own) own (fs/path dir "default.md"))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] [:maybe :string]]}
  read-stance
  "The project's stance text, from nido's own tree, capped so it can't blow up the
   warden prompt. Read from the source dir rather than cwd: the review runs in the
   worktree, and the stance ships with the /design skill in nido's `.claude`, which
   the worktree does not carry. Missing or unreadable degrades to nil — a headless
   review must not die for want of framing."
  [project]
  (when project
    (try
      (let [f (stance-path project)]
        (when (fs/exists? f)
          (let [s (slurp (str f))]
            (if (> (count s) stance-char-cap)
              (str (subs s 0 stance-char-cap) "\n\n…[stance truncated]")
              s))))
      (catch Throwable _ nil))))

(def ^:private halting-kinds
  "The composition kinds a standing park may still stop a run for: the ones whose
   defect is in what LANDS. Read off the taxonomy, so this and the routing
   cannot disagree about which they are."
  (into #{} (comp (filter #(= :merged-tree (:costs %)))
                  (map (comp keyword :kind)))
        prompts/composition-kinds))

(defn- park-blocks?
  "Whether a standing park is something the branch is really waiting on.

   A park with no kind is an ordinary finding the warden put to a human — it
   contradicts a named invariant, or it is a defect its repairs did not settle —
   and it blocks, as it always has. A park on a composition finding blocks only
   when the defect reaches the merged tree.

   The rest ask about a boundary that will not exist: the stack is collapsed into
   one commit before it lands, so the question is about this review's packaging
   and about nothing downstream. Two things read this, and both had to move for
   either to help. `park-persists-for` ends the run outright — 42 of the corpus's
   46 parks were layering findings, and a park standing four rounds stopped the
   whole run `:unfixable` while other findings were still fixable. And
   `converged-targets` counts every standing park as OWED, so a park that stopped
   halting and kept blocking convergence would only trade a stop for a run to
   `max-iters`, which is the same time lost under a worse name.

   It stops blocking; it does not stop existing. The park is still carried, still
   shown back to the next warden instead of being re-adjudicated, and still in
   the run's remainder for a human to read."
  [p]
  (let [k (:kind p)]
    (boolean (or (nil? k) (contains? halting-kinds (keyword k))))))

(defn- owed-by
  "What a round leaves OWED: every finding it did not settle, every duplicate of
   one that is still owed, and every park still blocking.

   One derivation because `converged-targets` and `reopened-patches` are the same
   rule read from opposite ends — a target the round read converges when nothing
   here names it, and a target the round SKIPPED is reopened when something does.
   Two spellings of it would be two rules, and the pair would disagree exactly
   when a defect crosses from a layer under review to one that is not, which is
   the case both exist for.

   A `duplicate` close settles the finding and not the defect. The defect is the
   finding `:duplicate-of` names, and the layer that reported the copy saw it
   too, so the copy is owed for exactly as long as its target is — followed down
   a chain of copies to the one that is not a copy. Settled on its own, a copy of
   a recut the reshape went on to refuse converged its layer, while the only
   thing still holding the defect was a park that names no layer.

   A target this round does not hold, or a chain that comes back on itself, is
   owed: nothing here shows the defect settled. Holding a layer one round too
   long costs a review; converging it wrongly writes the finding out of a store
   that only grows."
  [findings parks]
  (let [by-id (into {} (map (juxt :id identity)) findings)
        owed? (fn owed? [f seen]
                (cond
                  (not (settled? f))       true
                  (nil? (:duplicate-of f)) false
                  :else
                  (let [t (get by-id (:duplicate-of f))]
                    (or (nil? t)
                        (contains? seen (:id t))
                        (owed? t (conj seen (:id f)))))))]
    (concat (filter #(owed? % #{}) findings) (filter park-blocks? parks))))

(defn- park-held-layers
  "The layers whose every debt this round is a blocking park — see
   `answered-by-park`. `parks` is the carry's, after this round's rulings."
  [findings parks]
  (let [blocking (filter park-blocks? (vals parks))
        other    (into #{} (comp (remove #(= :park (:disposition %))) (keep :owner-layer))
                       (owed-by findings nil))]
    (into #{} (comp (keep :owner-layer) (remove other)) blocking)))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  converged-targets
  "Pure: the targets this round left with nothing OWED, paired with the patch
   they were reviewed at.

   Owed, not unfixed. A target converges when every finding naming it was
   SETTLED — decided, by a disposition that ends it, and a duplicate only once
   what it repeats is — not merely when none of them was handed to a fixer.
   Those two differ for every disposition that is neither, and the difference is
   not academic: a finding the loop has no move for is still open, and marking
   its target converged writes that patch into a store
   that only grows, so a later run at the same content skips the target and the
   finding is gone. `nido.review.cache` leans toward over-invalidating for
   exactly this reason — over-invalidating costs one review, and reading
   `not :fix` as `nothing owed` cost a P1 that no re-run would have shown again.

   Owed by this round's open findings AND by the parks the run is carrying. A
   park is by construction never raised twice — that is what a park IS — so from
   the round after the one that raised it the findings do not mention it, and
   the carry is the only thing that knows it is standing. Read the findings
   alone and that silence becomes the answer: the layer converges on whatever
   the round's fresh reviewer happens not to say, into the same store that only
   grows. `carried-parks` holds the parks between rounds, and each names its
   layer, so a park holds exactly the target an open finding naming that layer
   would.

   A finding an upper layer reported but a lower one owns leaves the upper layer
   converged, correctly: nothing about it needs changing. The other direction
   converges the reporter too, and there its tip still holds the defect, since
   the repair lands above it — `broken-intermediates` records that as a
   deviation against it, so converging it loses nothing. Something open that
   names no layer — a finding the warden gave no owner, a park raised for the
   shape of the stack rather than for a line in it — blocks none of them, but it
   is still open, so the whole-stack target holds it, and that target converging
   on `nothing anywhere is open` is what stops it being lost.

   A landed fix invalidates the layer it lands on and the composition, and
   nothing else. A layer ABOVE it keeps its key: a fix underneath moves what
   that layer sits on rather than what it contributes, and its reviewer would be
   handed the same diff again. What the fix can still have broken is how the
   pieces fit — which is the composition target's question, and its key spans
   the whole range, so the fix moves it. Re-cutting a stack is the opposite
   case: it moves code between layers without changing `base-rev..@` by a byte,
   which is why that key folds in the cut as well; see `with-patch-hashes`."
  [reviews findings parks]
  (let [owed   (owed-by findings parks)
        owners (into #{} (map :owner-layer) owed)]
    (into []
          (comp (map :target)
                (filter (fn [t]
                          (and (:patch-hash t)
                               (if (:stack? t)
                                 (empty? owed)
                                 (not (contains? owners (:label t))))))))
          reviews)))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  reopened-patches
  "Pure: the patches of targets this round SKIPPED that something owed still
   names — the ones whose recorded convergence this round has falsified.

   `converged-targets` over the complement, and it is the half that was missing.
   Only a target a reviewer READ ever rewrites its cache entry, so a defect
   attributed to a layer whose patch the cache already held converged was owed by
   a layer nothing would look at again: the warden could place it and the
   placement changed nothing. One run named an unrepaired credential leak at a
   converged layer's file in a fixer's account, quoted it in the next round's
   warden reason and carried it as a follow-up of the design verdict, while that
   layer sat skipped at an unmoved patch hash for all three rounds and the run
   ended clean with nothing open.

   That layer is where a promotion most often points, and it is not a
   coincidence: a sibling survives a sweep precisely where no reviewer has been.

   The skipped composition target reopens on ANYTHING owed, for the reason it
   converges only on nothing being owed — its question is whether the pieces fit,
   and a defect anywhere is a piece that has moved."
  [skipped findings parks]
  (let [owed   (owed-by findings parks)
        owners (into #{} (map :owner-layer) owed)]
    (into []
          (comp (filter :patch-hash)
                (filter (fn [t]
                          (if (:stack? t)
                            (boolean (seq owed))
                            (contains? owners (:label t)))))
                (map :patch-hash))
          skipped)))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  reviewed-statuses
  "Every target this round reviewed, paired with the status its patch is left
   at: `:converged` when the target owes nothing — `converged-targets` is that
   rule — and `:partial` when it still does.

   What this reading owed, which is not yet what the entry says. A `:converged`
   here is one reading finding nothing owed, and convergence is earned by two:
   `record-statuses!` turns the first one down to `:read-once` — see
   `pair-quiet-readings` — so what is written is what the CONTENT has earned
   rather than what this round alone saw.

   Only `:converged` grants a skip, so a `:partial` entry is re-reviewed, which
   is correct: something is owed of it. What the entry buys is the other half of
   what the cache holds. Answers were recorded only against converged patches,
   and a converged patch is by definition one the next round skips — so the
   answers sat in a store nothing would ever come back to, and the target that
   HAS a question outstanding, the one a fresh reviewer will report on again,
   was the one nothing was written about at all.

   A target with no patch hash is dropped rather than recorded under nil: an
   entry keyed on unknown content is a claim about every patch and about none."
  [reviews findings parks]
  (let [converged (into #{} (map :label) (converged-targets reviews findings parks))]
    (into []
          (comp (map :target)
                (filter :patch-hash)
                (map (fn [t]
                       [t (if (contains? converged (:label t)) :converged :partial)])))
          reviews)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  salvaged-statuses
  "Every target of an ABORTED round paired with the status its patch is left at
   — the partial-round counterpart of `reviewed-statuses`.

   A round that loses a reviewer never reaches a warden, so no finding carries a
   disposition or an owner and the rule `converged-targets` applies cannot be
   asked here. What CAN be asked is what each reviewer that returned said about
   its own patch, and a reviewer that read a manifest and reported nothing has
   issued a clean bill on that exact content — a bill a sibling's quota does not
   retract. What the bill earns is one READING of that patch rather than a skip:
   `record-statuses!` pairs it like any other, so a patch with no earlier
   reading behind it is recorded `:read-once` and is read again.

   The composition target never converges here, whatever it reported. It
   converges on `nothing anywhere is open`, and a round holding a target nobody
   read cannot know that.

   Under-recording is the safe direction and this leans it: a `:partial` entry
   is simply reviewed again, and the worst a missing entry costs is the review
   the abort had already paid for. A target that read nothing is dropped rather
   than recorded, because convergence is a memory of content having been
   reviewed and an empty patch has no content to remember; so is one with no
   patch hash, because an entry keyed on unknown content is a claim about every
   patch and about none."
  [results]
  (into []
        (comp (filter #(:patch-hash (:target %)))
              (remove #(= :nothing-to-review (:status %)))
              (map (fn [{:keys [target findings]}]
                     [target (if (and (not (:stack? target)) (empty? findings))
                               :converged
                               :partial)])))
        results))

(defn- latest-rulings
  "One entry per finding across every round of the run, carrying its LATEST
   ruling — the same fold `verdict/final-rulings` performs, and for the same
   reason: a run's decisions are spread over its rounds and no single round
   holds them all.

   Keyed on the handle, which is the identity a re-wording cannot move, falling
   back to the id for a finding that reached no warden. A later round that
   reverses a ruling wins, so a finding closed in round 1 and re-opened in
   round 3 is open.

   Ordered by FIRST raising, because the reader is a prompt block: a list whose
   order is the map's is stable for a short run and arbitrary for a long one,
   and one that reads oldest-first tells a warden how the run went."
  [rounds]
  (let [all    (apply concat rounds)
        latest (reduce (fn [acc f] (assoc acc (or (:handle f) (:id f)) f)) {} all)]
    (into []
          (comp (map #(or (:handle %) (:id %))) (distinct) (map latest))
          all)))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  answered-for
  "What this target reported and the warden SETTLED, over the WHOLE run —
   `rounds` is each round's findings, oldest first. Two readers, and the same
   answer serves both: `answered-by-layer` shows it to the next round's warden,
   and `record-statuses!` writes it into the workstream cache for the next RUN.

   Every round rather than the converging one, because the converging round is
   the one least likely to hold anything: a run ends by finding nothing, and
   reading its last round alone recorded `:answered` of length zero against
   every target it had just spent three rounds adjudicating. The same silence
   costs a round mid-run — a target's entry is rewritten at its own unchanged
   hash every round it is reviewed, so a reviewer that happens not to re-report
   a settled finding would erase the answer the round before had recorded.

   Every settling disposition, not only a close. A decline is a decision — the
   finding is true and this branch is leaving it — and a decision re-argued
   every round is not one: the reviewer has no memory, so without this the same
   defect is declined again and again at full cost, and the reason given the
   first time is never seen by the round that needs it. The disposition rides
   along so the next warden can tell what kind of answer it is looking at."
  [label rounds]
  (into []
        (comp (filter #(and (= label (:from-layer %)) (settled? %)))
              (map #(select-keys % [:id :title :disposition :authority :because])))
        (latest-rulings rounds)))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  unanswered-of
  "The rows of `inherited` this run has said nothing about — pure over the
   inheritance and the run's rounds, oldest first.

   Three things answer a row, and silence is not one of them:

   - a RULING on it. The warden is shown every row by its id and may rule on it
     directly — the ruling becomes a finding of that round under the row's id —
     or file a fresh finding under it with `same_as`, which gives that finding
     the row's id as its handle. Either way the run now owns the defect: its own
     accounting decides whether it is open, kept or settled, and carrying the
     inherited copy beside it would count one defect twice.
   - the same defect raised again at the same file, line and title, which
     `pass/finding-id` derives the same id from — the row's `:aka`, when its
     `:id` is the warden's handle.
   - an explicit answer with its evidence, marked on the row as `:answered`:
     a reviewer's `repaired`, by `fan-out-reviews`, or the design verdict's
     `inherited_answered`, by `nido.review.verdict/settled` after the loop. The
     verdict is the only reader a row placed on no layer ever reaches, and in a
     quiet run the only one that reads any row's code at all.

   A reviewer's silence stays unanswered, and the reviewer is told so: it read
   the code, and not reporting a defect is not evidence the defect is gone —
   the case this read exists for is a defect the last run ruled on that this
   run's reviewers were told about and did not report."
  [inherited rounds]
  (let [ruled (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?))
                    (latest-rulings rounds))]
    (into [] (remove #(or (:answered %) (contains? ruled (:id %))
                          (contains? ruled (:aka %))))
          inherited)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  unanswered-inherited
  "What the last run left owed that this whole run neither raised nor answered,
   off a terminal ctx. See `prior-open` for the read and `unanswered-of` for the
   fold.

   The inherited half of `nido.review.verdict/still-owed`, which is what every
   reader of the remainder reads — the status, the entry, the headline, the
   gate and the carried verdict — so the count and the list a human reads are
   about the branch rather than about the run. The design judge is shown it on
   its own, because no round's findings mention these."
  [final]
  (unanswered-of (get-in final [:carry :inherited-open])
                 (conj (mapv :findings (:history final)) (vec (:findings final)))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  deny-inherited-convergence
  "Pure: the same `[target status]` pairs with `:converged` downgraded to
   `:partial` on every target an unanswered inherited finding names.

   `:converged` is the one mark that grants a skip, and `nido.review.cache`
   states it is not granted by an agent and cannot be revoked by one — so a
   layer that takes it while a known defect stands in it is exempt from the code
   lane until somebody happens to edit the file. That is what happened: a
   finding ruled `:fix` and never repaired sat in a layer the next run marked
   converged at an unchanged hash, and nothing short of a human touching the
   file would ever have re-opened it.

   A downgrade, not a drop. The entry is still written and still carries what
   the run settled about the target — the answers are worth recording whatever
   the status, and `:partial` is exactly the entry a next run comes back to."
  [statuses unanswered]
  (let [owed (into #{} (keep :layer) unanswered)]
    (if (empty? owed)
      statuses
      (mapv (fn [[t status :as pair]]
              (if (and (= :converged status) (contains? owed (:label t)))
                [t :partial]
                pair))
            statuses))))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  pair-quiet-readings
  "Pure: the same `[target status]` pairs with every target whose reading was
   its patch's FIRST quiet one turned to `:read-once`. `known` is the patches a
   quiet reading is already on record for; `quiet` is the patches THIS round's
   reading left nothing owed of — see `quiet-patches`.

   A reviewer is not deterministic at a byte-identical patch. Across five
   analysed runs a second read at an unchanged hash found a P1 or P2 the first
   had missed, and every one of those second reads happened by accident — an
   inherited row nobody could answer was holding the layer open, and the layers
   with no such row converged on their single reading and were never read again.
   So convergence is earned by two readings that each left nothing owed, and
   this is where the first one is refused it.

   Paired on the READING, not on the grant. A park or an unanswered inherited
   row holds a target `:partial` whatever its reviewer said, and pairing only a
   `:converged` let that hold cancel the rule: a run carrying a park ended
   `clean` on one reading of a patch its fixer had just rewritten at three sites,
   where the same run without the park read it twice. A held target's first
   quiet reading is `:read-once` like any other, and its second leaves the hold
   standing — the reading is earned, the convergence is not.

   Per TARGET, which is what makes the two readings pairable at all. The pair
   used to be two whole quiet ROUNDS over identical branch content, so a layer
   read quiet twice at an unchanged hash had its second reading discarded
   whenever any other layer moved in between: one run ended `converged` having
   recorded convergence for none of the four layers it had just read.

   A reading that is not quiet earns nothing, even where nothing is owed of its
   target: its reviewer raised a defect this run had not met — see
   `quiet-patches` — so the pair restarts and the patch is read again.

   A target whose patch could not be hashed is in no store and can pair with
   nothing. It is recorded nowhere and holds nothing open — `reviewed-statuses`
   drops it before this sees it — so unknown content costs the next run a review
   rather than costing this one a round it could never finish."
  [statuses known quiet]
  (mapv (fn [[t status :as pair]]
          (cond
            (not (contains? quiet (:patch-hash t)))
            (if (= :converged status) [t :partial] pair)

            (not (contains? known (:patch-hash t)))
            [t :read-once]

            :else pair))
        statuses))

(defn- seen-handles
  "Every identity a finding this run has already been filed under: the ruled
   rounds' findings and the rows the last run left owed, by id and by handle."
  [ctx]
  (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?))
        (concat (mapcat :findings (:history ctx))
                (get-in ctx [:carry :inherited-open]))))

(defn- raised-new
  "The labels of the targets whose reviewer reported a finding under an identity
   not in `seen` — a defect this run had not met before this reading."
  [findings seen]
  (into #{} (comp (remove #(or (contains? seen (:handle %)) (contains? seen (:id %))))
                  (keep :from-layer))
        findings))

(defn- quiet-patches
  "The patches this round READ and left nothing owed of by what the round
   itself found — `converged-targets` with no park in the reckoning — and whose
   reviewer raised nothing new. What still holds such a target open is carried
   from before this reading, and says nothing about what the reading saw; see
   `pair-quiet-readings`.

   New is by handle, not by owner. Ownership says who repairs a defect, and a
   layer that owns none of what its reviewer reported has nothing to repair —
   but a reviewer that reports a defect the run had not met at a byte-identical
   patch is the non-determinism the two-reading rule exists to catch, and read
   by owner that reading paired as quiet and the layer was skipped from then on.
   Re-reports of what the run already holds — a defect routed to the layer that
   owns it, a row the last run left — are what a fresh reviewer is expected to
   say again, and stay quiet. `seen` is `seen-handles`."
  [reviews findings seen]
  (let [new (raised-new findings seen)]
    (into #{} (comp (remove #(contains? new (:label %))) (map :patch-hash))
          (converged-targets reviews findings nil))))

(defn- quiet-before
  "The patches a reading that left nothing owed is already on record for, out of
   the two channels that can hold one.

   The CACHE is the durable half, and the one that matters between runs: a first
   quiet reading is written there as `:read-once`, so a later run at identical
   content pairs with it instead of paying for a second fan-out of its own.
   That is what makes the rule affordable on a layer nobody is touching — the
   second reading is owed once per patch rather than once per run.

   The CARRY is this run's own rounds, and it covers what the cache cannot: a
   cache write is best-effort and a review outside a workstream has no cache at
   all, so a run that could pair only through the cache would re-read a quiet
   layer every round and never converge."
  [ctx]
  (into (get-in ctx [:carry :quiet-reads] #{})
        (keep (fn [[h _]] (when (cache/read-quiet? (:cache ctx) h) h)))
        (:cache ctx)))

(defn- paired-with-earlier
  "The targets this round read quiet (`quiet`, its patches) whose reading pairs with a quiet one an
   EARLIER run left in the cache, as `[{:label :run-id :round :at}]` — the cached entry's, :run-id
   absent on an entry written before entries named their run. Read off `ctx` before its own reads
   are folded into the carry, and against the cache as the round found it. A layer that converges
   this way rows exactly like one this run read twice, and the partner is otherwise found only by
   matching patch hashes across other runs' reports."
  [ctx quiet]
  (let [mine (get-in ctx [:carry :quiet-reads] #{})
        run  (str (get-in ctx [:config :run-id]))]
    (vec (for [{:keys [target]} (:reviews ctx)
               :let [h (:patch-hash target)
                     e (get (:cache ctx) h)]
               :when (and h (contains? quiet h) (not (contains? mine h))
                          (cache/read-quiet? (:cache ctx) h)
                          (not= run (str (:run-id e))))]
           (cond-> {:label (:label target)}
             (:run-id e) (assoc :run-id (str (:run-id e)))
             (:round e)  (assoc :round (:round e))
             (:at e)     (assoc :at (:at e)))))))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :map]}
  with-quiet-reads
  "ctx with what this round read of each patch folded into the carry: the
   patches a reading left owing nothing added, and the patches a reading found
   something owed of dropped.

   The round that most needs this channel at all is the one whose cache write
   failed — see `quiet-before`.

   The DROP is the other half of the pair rule, and the case it is for is
   content that comes back. A reading that owed something is counter-evidence
   about that exact patch, so it ends any pair standing at it: without this, a
   repair the stack later refused would return a layer to the patch an earlier
   round read quiet, and that round's reading would pair with one taken after a
   defect had been found in between. The cache says the same by writing
   `:partial` over the entry; the carry has to be told.

   `quiet` is the patches the round's reading left nothing owed of —
   `quiet-patches` — rather than the statuses' own reading, because a park
   holding a target `:partial` is not something the reading found."
  [ctx statuses quiet]
  (let [read  (into #{} (keep (comp :patch-hash first)) statuses)
        quiet (into #{} (filter read) quiet)
        owed  (into #{} (remove quiet) read)]
    (cond-> ctx
      (or (seq quiet) (seq owed))
      (update-in [:carry :quiet-reads]
                 #(into (into #{} (remove owed) %) quiet)))))

(defn- read-once-targets
  "The targets this round left at one quiet reading: what a second reading is
   still owed of, and so what no round may end the run over."
  [statuses]
  (into [] (comp (filter #(= :read-once (second %))) (map first)) statuses))

(defn- unquiet-targets
  "The targets nothing is owed of whose reading this round was not quiet — a
   reviewer that raised a defect the run had not met, owned elsewhere or
   settled. Owed a reading like a `:read-once` one, since the pair restarted on
   it; without that a round the warden stops ends the run on the reading that
   found something new."
  [ctx statuses quiet]
  (let [parks   (vals (get-in ctx [:carry :parks] {}))
        granted (into #{} (map :label) (converged-targets (:reviews ctx) (:findings ctx) parks))]
    (into [] (comp (map first)
                   (filter #(and (contains? granted (:label %))
                                 (not (contains? quiet (:patch-hash %))))))
          statuses)))

(defn- converged-then-found
  "The labels of targets read this round at a patch the run had held converged
   whose reviewer raised a defect the run had not met: the two-reading rule's
   misses, measured rather than assumed. See `with-converged-reads`."
  [ctx seen]
  (let [held (get-in ctx [:carry :converged-reads] #{})
        new  (raised-new (:findings ctx) seen)]
    (into [] (comp (map :target)
                   (filter #(and (contains? held (:patch-hash %)) (contains? new (:label %))))
                   (map :label))
          (:reviews ctx))))

(defn- with-converged-reads
  "ctx with the patches this run held converged folded into the carry: the
   targets it skipped on a convergence (not on a park) and the ones this round
   resolved `:converged`. Never dropped — a convergence that a later reading
   falsifies is the event `converged-then-found` counts."
  [ctx statuses]
  (let [hs (concat (keep (fn [t] (when-not (:park-held t) (:patch-hash t))) (:skipped ctx))
                   (keep (fn [[t s]] (when (= :converged s) (:patch-hash t))) statuses))]
    (cond-> ctx
      (seq hs) (update-in [:carry :converged-reads] (fnil into #{}) hs))))

(defn- merge-answered
  "One row per finding, out of the two sources of answers about a target.

   Deduped on the finding id, which `pass/finding-id` derives from the file,
   the line and the title — so one defect at one site carries the same id
   whichever run raised it, and the two sources can be joined on it. Where they
   collide `in-run` wins, being the later decision.

   Ordered `stored` first, so the row a reader meets first is the oldest."
  [stored in-run]
  (let [by-id (into {} (map (juxt :id identity)) in-run)
        seen  (into #{} (map :id) stored)]
    (into (mapv #(get by-id (:id %) %) stored)
          (remove (comp seen :id))
          in-run)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  answered-by-layer
  "What has already been SETTLED about each layer under review, per layer. Fed
   to the warden so a fresh reviewer reporting a decided finding gets answered
   rather than re-adjudicated — the reviewer starts blank every round, so
   without this a decline is re-argued at full cost for as long as the defect is
   visible.

   Two sources, because a layer has two kinds of history and only one of them
   survives a fix landing on it.

   THIS RUN's rulings arrive by LABEL, out of the round history. The label is
   the only identity that holds across a repair: the moment a fix lands, the
   layer is different content and everything hung off its patch hash is about a
   patch that no longer exists. On the hash alone this block was inert for
   precisely the layers a round had worked on — one run wrote a layer's declined
   deviation three times, under three successive hashes, and read it back none
   of the times.

   EARLIER RUNS' rulings arrive by patch hash, out of the workstream cache,
   where the hash is the right key: those answers were about the content that
   run read, and a layer that has since moved has no answer from it. This is the
   source that carries a decline across the gap between two runs on a branch
   nothing landed on.

   They cover each other exactly, which is why neither alone was enough. Only a
   round a warden ruled on is in `:history` at all — and a round no warden ruled
   on landed nothing, so it leaves the patch where it was and what the label
   cannot reach the hash still finds.

   The cache is asked about the targets UNDER REVIEW, which is what makes what
   is written there matter as much as what is read. While convergence was the
   only thing recorded, its entries were exactly the patches `to-review` skips
   and this looked up their complement; a target that owes something is recorded
   too, and that is the entry a next run comes back to.

   The broken intermediates the routing left at a layer's tip are answers too —
   see `broken-intermediates` — so a stack reviewer re-finding one meets a
   warden that already holds it, rather than one ruling it new.

   Layers with nothing answered are dropped rather than carried as empty rows:
   the prompt block is evidence, and a layer named with nothing under it reads
   as a layer that was asked and had no answer."
  [ctx]
  (let [rounds (mapv :findings (:history ctx))
        routed (routed-deviations (:toc ctx) rounds)]
    (into []
          (keep (fn [{:keys [target]}]
                  (let [a (merge-answered
                           (cache/answered (:cache ctx) (:patch-hash target))
                           (into (answered-for (:label target) rounds)
                                 (comp (filter #(= (:label target) (:from-layer %)))
                                       (map #(select-keys % [:id :title :disposition :because])))
                                 routed))]
                    (when (seq a)
                      {:label (:label target) :answered (vec a)}))))
          (:reviews ctx))))

(defn ^{:malli/schema [:=> [:cat :Path :map] :any]}
  record-review!
  "Write what this round's review left each target at into the workstream's
   cache: its status, and what the run has settled about it.

   Called from the two stages that can end a round, rather than from a stage of
   its own: the engine short-circuits on `:control :stop`, so anything sequenced
   after the stage that stopped would never run. Those two are the warden, which
   stops once every finding is settled, and the review stage, which stops before
   a warden exists when the round reported nothing on a second reading. The
   second is the one most worth recording and was the one missing — a round that
   finds nothing is the loop's best outcome, and it was the only outcome it
   forgot, so re-reviewing an untouched patch cost a full fan-out every time.

   Whichever of them calls it, a patch this run has no earlier quiet reading of
   is left at `:read-once` rather than `:converged`; `record-statuses!` resolves
   that and hands back what it wrote, so the calling stage can see which targets
   are still owed a second reading before it decides whether the round may end
   the run.

   The SKIPPED targets are written about too, and only when the round has
   something to say about them: `reopened-patches` revokes the convergence of any
   the round left owing work. Without that half, what the cache records of a
   round is only ever about the targets a reviewer happened to read — so a defect
   attributed to a layer nobody read was owed by a patch nothing would look at
   again.

   Safe to call from either stage because it reads only `:reviews`, `:skipped`,
   `:findings`, `:cache`, the round history and the carry, all of which are set
   by then, and because `reviewed-statuses` and `reopened-patches` are pure.

   Best-effort — a cache that cannot be written costs the next run some
   duplicated review and nothing else."
  [cwd ctx]
  (let [parks (vals (get-in ctx [:carry :parks] {}))]
    (record-statuses! cwd ctx
                      (reviewed-statuses (:reviews ctx) (:findings ctx) parks)
                      (reopened-patches (:skipped ctx) (:findings ctx) parks)
                      (quiet-patches (:reviews ctx) (:findings ctx) (seen-handles ctx)))))

(defn- record-statuses!
  "Write one cache entry per `[target status]` pair, each carrying what the run
   has settled about that target.

   Split out because a round that ABORTS mid-fan-out derives its statuses by a
   different rule — `salvaged-statuses` rather than `reviewed-statuses`, since
   no warden ran to rule on anything — while WHAT is written about each target,
   and where, is the same either way.

   The history plus this round's findings is the run's whole account, and it is
   assembled here rather than in `answered-for` so that function stays pure over
   what it is given. The fix stage appends a round to the history and the warden
   runs before it, so the two never overlap.

   Two denials land here rather than in `reviewed-statuses`, because both
   derivations pass through this and a salvaged round grants `:converged` on a
   reviewer's clean bill alone. An unanswered inheritance says that bill is not
   the whole story about the layer; `pair-quiet-readings` says one bill is not
   the whole story about the content. Both downgrade and neither drops: the
   entry and its answers are still written, and the patch is simply read again.
   The reopens are untouched by either — revoking a convergence is never what an
   unearned one is held back from.

   Returns the pairs it resolved, which is how the stage that called it learns
   what it wrote. A target left at `:read-once` is one the run may not end over,
   and re-deriving that from the same inputs is how a second rule grows where
   there is one. The pairs come back whether or not they could be persisted:
   what the run owes a second reading of is a fact about the round, not about
   the write.

   `reopen` is the patches of targets the round did NOT read and has nonetheless
   learnt something about: their content has not moved, so there is no entry to
   write from, and what wants correcting is the status alone. A salvaged round
   passes none — no warden ruled on anything, so nothing is attributed to a layer
   at all.

   `quiet` is the patches the round's reading left nothing owed of, which is
   what the pair rule is about — see `pair-quiet-readings`."
  [cwd ctx statuses reopen quiet]
  (let [rounds   (conj (mapv :findings (:history ctx)) (vec (:findings ctx)))
        statuses (-> statuses
                     (deny-inherited-convergence
                      (unanswered-of (get-in ctx [:carry :inherited-open]) rounds))
                     (pair-quiet-readings (quiet-before ctx) quiet))]
    (when-let [[project ws-id] (project+ws-from-cwd cwd)]
      (when (or (seq statuses) (seq reopen))
        (let [now (str (java.time.Instant/now))
              read (or (:cache ctx)
                       (generation-cache project ws-id (current-generation project ws-id)))
              g   (::generation (meta read))
              c   (reduce (fn [c [t status]]
                            (cache/record c (:patch-hash t)
                                          (cond-> {:status   status
                                                   :generation g
                                                   :label    (:label t)
                                                   :round    (:iter ctx)
                                                   :at       now
                                                   :answered (answered-for (:label t) rounds)}
                                            ;; Which run read it, so a later run pairing with
                                            ;; this reading can name it (`paired-with-earlier`).
                                            (get-in ctx [:config :run-id])
                                            (assoc :run-id (str (get-in ctx [:config :run-id]))))))
                          read
                          statuses)
              c   (reduce (fn [c h] (cache/reopen c h now)) c reopen)]
          (cache/write! project ws-id c))))
    statuses))

(defn ^{:malli/schema [:=> [:cat :any :Finding] :any]}
  resolve-handle
  "The identity a finding is filed under: the handle of the finding the warden
   says it restates, or its own id when it restates nothing.

   `handles` maps a finding id to the handle it was filed under, and every entry
   in it is already resolved — so one lookup is enough, and a chain of
   restatements collapses onto the FIRST raising rather than onto its immediate
   predecessor. That is what makes a handle stable across a run rather than
   merely between two rounds.

   A `same_as` naming an id this run never issued resolves to nothing and the
   finding keeps its own. Strict on purpose, and in the cheap direction: a link
   missed costs one round of not recognising a repeat, while a link invented
   welds two defects into one and the second is never fixed."
  [handles {:keys [id same-as]}]
  (or (get handles same-as) id))

(def ^:private packaging-kinds
  "The composition kinds whose defect the collapse erases and whose only remedy
   is rearranging layers — read off the taxonomy the reviewer was taught, so the
   prompt and this enforcement cannot disagree about which they are."
  (into #{} (comp (filter #(= :packaging (:costs %)))
                  (map (comp keyword :kind)))
        prompts/composition-kinds))

(def ^:private advisory-dispositions
  "What a packaging finding may be ruled. `declined` settles it, keeps it, and
   carries the warden's own sentence to the human; the other settling
   dispositions are still legal because a packaging finding can genuinely be a
   duplicate or be answered by the design."
  #{:declined :closed :deviation})

(defn- advisory-ruling
  "Coerce a packaging finding away from any disposition that spends a round on
   it — `fix` hands it to a fixer, `recut` to the reshape stage, `park` stops the
   run for it — and leave every other ruling alone.

   Enforced here rather than trusted to the prompt for the reason the whole
   change exists: composition findings were ruled `fix` 26 times in 133 while
   ordinary findings were ruled `fix` 388 in 424, and the two packaging kinds
   accounted for 2 fixes in 49 against 42 of the run corpus's 46 parks. A rule
   this consequential that only lives in prose is a fourth soft bar.

   The warden's `because` is kept whatever it said, so the human still reads why
   the reviewer thought the cut was wrong. What changes is only where it goes."
  [f]
  (if (and (contains? packaging-kinds (:kind f))
           (not (contains? advisory-dispositions (:disposition f))))
    (assoc f :disposition :declined
           :advisory-of (:disposition f)
           :because (str (or (:because f) "the reviewer reported a defect in the cut")
                         " — advisory: the layers are collapsed before this lands,"
                         " so rearranging them now buys nothing that survives it."))
    f))

(defn- designless-ruling
  "With no `design` to judge against, park a `structural` finding the warden ruled `fix`, and
   leave every other ruling alone.

   `structural` is the reviewer saying the design does not settle this — a question about where
   a boundary sits rather than a line to change. Holding a design, the warden weighs that against
   the record's invariants; holding none, ground (a) cannot fire, so a design question would reach
   a fixer as an ordinary defect and be settled by being patched out of sight. A design-less run
   is one a person chose to take without a design, so the question goes back to that person.

   A composition finding (one carrying a `kind`) is left out: its route is RECUT, NO MOVE and the
   advisory kinds, none of which turns on a design. Enforced here rather than in the prompt for
   `advisory-ruling`'s reason — a routing rule this consequential that lives only in prose is
   ruled around."
  [design f]
  (if (and (nil? design)
           (= :structural (:reach f))
           (nil? (:kind f))
           (= :fix (:disposition f)))
    (assoc f :disposition :park
           :designless-of :fix
           :because (str (or (:because f) "the reviewer marked this structural")
                         " — parked: this run holds no design record, so a question about"
                         " where a boundary sits is a person's to decide, not a fixer's to patch."))
    f))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  apply-rulings
  "Merge the warden's per-finding rulings onto the findings, and file each under
   the identity the warden gave it.

   A finding the warden did not rule on defaults to :fix. That is the fail-safe
   direction and it is what keeps \"nothing is dropped\" true of a malformed
   answer: an omitted finding is worked on, never silently discarded. It keeps
   its own id as its handle for the same reason — an unrecognised repeat costs a
   round, an invented one loses a defect.

   A warden's `:repair-files` replaces the reviewer's: it read the stack map
   the reviewer never saw. Naming none leaves the reviewer's standing.

   `:class-of` is the handle of the finding the warden named in `sibling_of`,
   resolved through the same `handles` and as strictly: a link to an id this
   run never issued is no link. It welds nothing — see `with-sweep-memory`,
   its one reader."
  [findings rulings handles]
  (let [by-id (into {} (map (juxt :id identity)) rulings)]
    (mapv (fn [f]
            (let [r (get by-id (:id f))
                  merged (merge f
                                {:same-as     (:same-as r)
                                 :class-of    (some->> (:sibling-of r) (get handles))
                                 :owner-layer (:owner-layer r)
                                 :disposition (or (:disposition r) :fix)
                                 :authority   (:authority r)
                                 :of          (:of r)
                                 :duplicate-of (:duplicate-of r)
                                 :sweep       (boolean (:sweep r))
                                 :introduced-by-round (:introduced-by-round r)
                                 :because     (or (:because r)
                                                  (when-not r "the warden did not rule on this finding"))})]
              (advisory-ruling
               (cond-> (assoc merged :handle (resolve-handle handles merged))
                 (:repair-files r) (assoc :repair-files (:repair-files r))))))
          findings)))

(def ^:private promoted-by
  "The `:from-layer` a promoted finding carries.

   No layer of the stack, because no layer's reviewer reported it — and that
   matters beyond the rendering: `answered-for` reads `:from-layer` to decide
   what a TARGET reported and settled, and a promotion filed under the layer it
   is aimed at would tell the next round that layer's reviewer had raised and
   answered something it never saw.

   The same shape the mechanical design reviewer already has: a reporter that
   contributes findings and is no layer of the stack."
  "warden")

(declare with-repair-history)

(defn ^{:malli/schema [:=> [:cat :Path :any :any :any :any] :map]}
  promoted-findings
  "The warden's `promote` entries as ruled findings of this round, under
   `:findings` — and under `:standing`, an entry for each one no layer of the
   stack can take.

   A fixer told to sweep names the siblings its repair could not reach, and the
   warden is the only reader holding the file lists those paths can be placed
   against. Promotion is that placement made into work: the entry arrives here
   already dispositioned `:fix`, so it is handed out this round rather than
   waiting for a fresh reviewer to rediscover it — which is what it waited for
   before, when it converted at all. Of five siblings named across one run, two
   converted and each cost a round; the other three were still standing at the
   end.

   Its layer is the warden's where that is a layer of `toc`, and otherwise the
   one its file places it on — see `placed-on`, which the last run's open rows
   are placed through as well. Taken verbatim, a null or a stale label would be
   an owner nothing matches: the layer the sibling sits in would converge over
   it, and `owned-by` would hand the repair to the top layer's fixer wherever
   the file is. A promotion neither places is not a finding. It goes to
   `standing`, where the warden is told to put a sibling it cannot place: a
   promotion is work for a layer's fixer, and there is no layer to give it. A
   branch with no layers has nothing to place against, and is the one place
   every promotion goes.

   The reporter is the FIXER whose account named it, or the REVIEWER whose
   set-aside did, and the two refusals here are what hold that line.
   An entry with no `title` names nothing, and an entry whose coordinates are a
   finding this round already holds is that finding — ruling it is what the
   warden is for, and promoting it as well would put one defect in front of two
   fixers under two ids. An entry with a title and no `file` gives a fixer no
   place to start from, so it is standing too: a set-aside the reviewer placed
   nowhere reaches the warden as a promotion it cannot complete, and dropped
   here it would reach no reader at all.

   The id is derived exactly as a reviewer's is, from file, line and title. So a
   sibling promoted from the same account in a later round lands on the same id
   and `resolve-handle` files it under the same handle, which is what lets
   `no-progress?` and the give-up counter see a promotion that keeps coming back
   as one defect rather than as a fresh one each round.

   `:sweep` and `:class-of` are the warden's, read as a ruling's are: a
   promotion out of a reviewer's set-aside can open a class no fixer has swept,
   and its next member can arrive as another promotion, so a promotion with
   neither field is a recurrence `class-roots` and `repair-history` never
   count."
  [cwd toc handles findings promotions]
  (select-keys
   (reduce
    (fn [{:keys [seen] :as acc} p]
      (let [title (str/trim (str (:title p)))
            file  (str/trim (str (:file p)))
            line  (when (number? (:line p)) (long (:line p)))
            f     {:title      title
                   :body       (:body p)
                   :priority   (if (number? (:priority p)) (long (:priority p)) 2)
                   :file       file
                   :line-start line
                   :line-end   line
                   :from-layer promoted-by}
            id    (pass/finding-id f)
            named (:owner_layer p)
            owner (if (seq toc) (placed-on cwd toc named file) named)]
        (cond
          (or (str/blank? title) (contains? seen id))
          acc

          (str/blank? file)
          (-> acc
              (update :seen conj id)
              (update :standing conj
                      {:what           (str title " — promoted by the warden out of a fixer's account or a reviewer's set-aside")
                       :why-no-finding "it carries no file for a fixer to start from"}))

          (and (seq toc) (nil? owner))
          (-> acc
              (update :seen conj id)
              (update :standing conj
                      (unplaced-item {:title title
                                      :where (str file (when line (str ":" line)))
                                      :layer named}
                                     "promoted by the warden out of a fixer's account or a reviewer's set-aside")))

          :else
          (let [placed (when (not= owner named)
                         (str "placed on " owner " by its file: the warden named "
                              (if (str/blank? (str named))
                                "no layer"
                                (str named ", which is no layer of this stack"))))
                ruled  (assoc f
                              :id          id
                              :same-as     (:same_as p)
                              ;; As `ruling` and `apply-rulings` read it: never
                              ;; beside a `same_as`, and only to a handle this
                              ;; run issued.
                              :class-of    (when-not (:same_as p)
                                             (some->> (:sibling_of p) (get handles)))
                              :owner-layer owner
                              :disposition :fix
                              :authority   nil
                              :of          nil
                              :sweep       (boolean (:sweep p))
                              :because     (if placed
                                             (str/join " — " (remove str/blank? [(:because p) placed]))
                                             (:because p)))]
            (-> acc
                (update :seen conj id)
                (update :findings conj
                        (assoc ruled :handle (resolve-handle handles ruled))))))))
    {:seen (into #{} (map :id) findings) :findings [] :standing []}
    promotions)
   [:findings :standing]))

(def ^:private inherited-by
  "The `:from-layer` an inherited row carries once the warden rules on it: no
   layer's reviewer raised it this run, which is `promoted-by`'s argument. Filed
   under a layer instead, `answered-for` would tell the next round that layer's
   reviewer had raised and answered something it was only shown."
  "last run")

(defn- ruled-inherited
  "The rows the last run left owed that the warden RULED on this round, each as a
   ruled finding of this round under the row's own id.

   A ruling on a row makes it this run's, and a finding is the one currency the
   rest of the loop spends: `fix` hands it to the fixer of its layer, `park`
   carries it with this run's parks to the gate, a settling ruling ends it — and
   `unanswered-of` reads any of them as the row answered. A row the warden says
   nothing about gets no default, unlike a finding: a finding left unruled is
   still in front of a fixer, and a row made `fix` by omission would spend one
   on a defect nobody this run has looked at.

   A row this round's reviewers raised again is left to that finding — it
   carries the same id and is ruled as itself. The owner is the warden's where
   it named one and the row's layer otherwise, which `place-inherited` already
   put on this stack."
  [rows rulings handles findings]
  (let [by-id  (into {} (map (juxt :id identity)) rulings)
        raised (into #{} (map :id) findings)]
    (into []
          (keep (fn [{:keys [id title where layer disposition because attempts belongs-in]}]
                  (when-let [r (and (not (contains? raised id)) (get by-id id))]
                    (let [[_ file line] (re-matches #"(.+?)(?::(\d+))?" (str where))
                          line (some-> line parse-long)
                          f    (cond-> {:id         id
                                        :title      (str title)
                                        :body       (str "Left owed by the last review of this workstream"
                                                         (when disposition
                                                           (str ", which ruled it " (name disposition)))
                                                         (when-not (str/blank? (str because))
                                                           (str ": " because)))
                                        :priority   2
                                        :file       (not-empty file)
                                        :line-start line
                                        :line-end   line
                                        :from-layer inherited-by}
                                 attempts   (assoc :prior-attempts attempts)
                                 belongs-in (assoc :belongs-in belongs-in))]
                      (first (apply-rulings [f]
                                            [(cond-> r (str/blank? (str (:owner-layer r)))
                                               (assoc :owner-layer layer))]
                                            handles))))))
          rows)))

(def ^:private absent-at-head
  "The authority a close rests on when its defect is no longer in the code."
  "absent-at-head")

(defn- closed-absent?
  "Does this ruling close its finding as no longer in the code?"
  [r]
  (and (= :closed (:disposition r)) (= absent-at-head (:authority r))))

(defn- not-absent-when-raised
  "`r`, a ruling on a finding a reviewer raised THIS round, read as `fix` where
   it closes the finding as absent. The reviewer read the code after any account
   the warden could cite, and the warden reads none, so the account is the stale
   one: a recurrence closed on it would be lost."
  [r]
  (if (closed-absent? r)
    (assoc r :disposition :fix :authority nil
           :because (str "the warden closed this as `absent-at-head`, but a reviewer"
                         " read it in the code this round, so this is being fixed"
                         " rather than settled — it said: " (:because r)))
    r))

(defn- ruled-carried
  "The findings carried from earlier rounds that the warden RULED on this round
   by id, each as a ruled finding of this round — `declines` is the
   `:fixer-declines` carry, `parks` the `:parks` one, `rounds` each earlier
   round's findings.

   The warden is shown every refusal and every park, and the finding itself is
   usually not in front of it: no reviewer raises a park twice, or a refused
   finding whose code did not change. A ruling by id lands here, on the finding
   as the run last held it, and the fold reads it like any later ruling.

   A refusal takes any ruling, because it is an argument owed an answer. A park
   is a question put to a person, so it takes only a close as `absent-at-head`:
   its defect being gone is a fact about the code, while any other ruling would
   answer the question in the person's place. A finding that is both takes any
   ruling, as a refusal.

   `findings` are this round's, ruled. A carried finding raised again, under its
   own id or through `same_as`, is left to the one that raised it, whose handle
   says so; an id the history does not hold is skipped."
  [declines parks rulings handles rounds findings]
  (let [by-id   (into {} (map (juxt :id identity)) rulings)
        raised  (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?)) findings)
        refused (into #{} (for [[_ {fs :findings}] declines {:keys [id]} fs] id))
        held    (into {} (map (juxt #(or (:handle %) (:id %)) identity))
                      (latest-rulings rounds))]
    (into []
          (keep (fn [id]
                  (let [r (get by-id id)
                        f (get held id)]
                    (when (and r f
                               (not (contains? raised id))
                               (or (contains? refused id) (closed-absent? r)))
                      (first (apply-rulings [(assoc f :id id)] [r] handles))))))
          (distinct (concat refused (keys parks))))))

(defn ^{:malli/schema [:=> [:cat :any :any :any :any] :any]}
  handed-residuals
  "The `unruled` residuals — an `unruled-residuals` — that the warden shown them
   left without a ruling, each as the finding the run last held, ruled `fix`
   again with its fixer's words on what is still owed as the `because` the next
   fixer reads. `rulings` are this round's, `rounds` each earlier round's
   findings, `findings` this round's, ruled.

   A fixer's partial is work it named as unfinished. Unruled, it stays open on
   the ledger and goes to no fixer, so it waits for a reviewer to find it again.
   One the round raised again is left to the finding that raised it; an id the
   history does not hold is skipped."
  [unruled rulings rounds findings]
  (let [ruled  (into #{} (map :id) rulings)
        raised (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?)) findings)
        held   (into {} (map (juxt #(or (:handle %) (:id %)) identity))
                     (latest-rulings rounds))]
    (into []
          (keep (fn [{:keys [id answer evidence]}]
                  (when-let [f (and (not (contains? ruled id))
                                    (not (contains? raised id))
                                    (get held id))]
                    (assoc f :id id :disposition :fix
                           :because (str "its fixer left it " (name answer)
                                         (when-not (str/blank? (str evidence))
                                           (str ": " evidence)))))))
          unruled)))

;; Defined beside the fix stage that writes the rows it reads.
(declare repaired-ids)

(defn- last-rulings
  "Each finding id or handle in `history` mapped to how the newest round that
   answered it left it, as `{:disposition :authority :at}` — the warden's ruling
   under the finding's id, or a landed fixer's own answer that the defect is
   absent or refuted at head under the handle-or-id its fix row names it by,
   which closes it as not real whatever the warden ruled before the fixer ran.
   `:at` orders the two, so a reader holding both an id and a handle takes the
   newer."
  [history]
  (let [answers (for [h history
                      a (concat (for [f (:findings h) :when (:disposition f)]
                                  [(:id f) (cond-> {:disposition (:disposition f)}
                                             (:authority f) (assoc :authority (:authority f)))])
                                (for [[k authority] [[:absent "absent-at-head"] [:refuted "false-positive"]]
                                      r (mapcat k (:fixes h))]
                                  [(:id r) {:disposition :closed :authority authority}]))]
                  a)]
    (into {} (map-indexed (fn [i [k v]] [k (assoc v :at i)])) answers)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  seen-findings
  "Every finding an earlier round raised, oldest first, as {:round :id :title},
   with `:swept`, `:made-by` (the round whose repair made it) and `:class-of`
   where the round's ruling gave them — the repair history the warden reads
   beside its `same_as` and `sibling_of` — and `:repaired` and `:last` where
   there is one.

   `:repaired` is how many rounds landed a repair that reached the row's handle:
   `repaired-ids` of each round's fix rows, so a partial or residual hand-off,
   or an answer that the defect was absent or refuted, is no repair. It is the
   count `nido.review.loop/repair-budget` is spent against.
   `:last` is how the newest round that answered the row left it — see
   `last-rulings` — so a row closed as not real reads as closed rather than as
   one more member of its class.

   This is the pool the warden's `same_as` points into, and it cannot come from
   the round history beside it in the prompt: that carries what each round
   DECIDED, and deciding whether this defect is that one needs the defect.

   First raising wins on a repeated id, so a finding that survived three rounds
   unchanged appears once, at the round it arrived."
  [history]
  (let [repaired (map #(into #{} (mapcat repaired-ids) (:fixes %)) history)
        lasts    (last-rulings history)]
    (mapv (fn [{:keys [id handle] :as row}]
            (let [n     (count (filter #(contains? % (or handle id)) repaired))
                  ruled (last (sort-by :at (keep lasts (distinct (remove nil? [id handle])))))]
              (cond-> (dissoc row :handle)
                (pos? n) (assoc :repaired n)
                ruled    (assoc :last (dissoc ruled :at)))))
          (:out (reduce (fn [acc h]
                          (reduce (fn [{:keys [seen] :as a} f]
                                    (if (contains? seen (:id f))
                                      a
                                      {:seen (conj seen (:id f))
                                       :out  (conj (:out a)
                                                   (cond-> {:round  (:iter h)
                                                            :id     (:id f)
                                                            :title  (:title f)
                                                            :handle (:handle f)}
                                                     (and (:sweep f) (= :fix (:disposition f)))
                                                     (assoc :swept true)
                                                     (:introduced-by-round f)
                                                     (assoc :made-by (:introduced-by-round f))
                                                     (:class-of f)
                                                     (assoc :class-of (:class-of f))))}))
                                  acc
                                  (:findings h)))
                        {:seen #{} :out []}
                        history)))))

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe :map]]}
  usage-limited
  "The account usage limit that refused `agent`'s launch, as the run records it —
   `{:agent \"warden\" :type \"seven_day\" :resets-at <ISO instant> :message <its
   result text>}` — or nil when `launch` (`agent/launch!`'s answer) met none.

   Every agent a run launches spends one account, so a limit that refused one
   refuses the next: asking again, or launching the stage after, costs seconds
   and learns nothing until `:resets-at`. A caller that reads non-nil here ends
   the run on `:usage-limited` rather than on whatever the missing answer would
   otherwise be read as. `:resets-at` is absent when claude named no reset, and
   `:message` when it said nothing."
  [agent {:keys [usage-limit result-text]}]
  (when usage-limit
    (cond-> {:agent agent}
      (:type usage-limit)
      (assoc :type (str (:type usage-limit)))
      (:resets-at-ms usage-limit)
      (assoc :resets-at (str (java.time.Instant/ofEpochMilli (long (:resets-at-ms usage-limit)))))
      (not (str/blank? (str result-text)))
      (assoc :message (str/trim (str result-text))))))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  warden-failure
  "Why there is no ruling, when the round cannot use the answer.

   FOUR DIFFERENT THINGS END A ROUND HERE and they ask different things of
   whoever reads the report: the agent exited on an error it stated, it was
   killed on its budget mid-answer, it ran and produced nothing, or it answered
   and the answer would not parse. Only the last is a claim about JSON.

   Collapsing them onto the parser's verdict is how a session limit came to be
   reported as `no json decision block` — a complaint about a block that was
   never going to exist, with the 429 in agent.log and nowhere a reader looks.
   `result-error?` was already computed and already right; it was the
   explanation that was thrown away.

   A kill is asked about FIRST and asked about at all because it is the one
   ending that leaves no evidence of itself in the launch result: the budget
   timer destroys the process before claude emits its `result` event, so
   `num-turns` is nil exactly as it is for an agent that never started, and
   `:timed-out?` is the only field that tells a warden that spent thirty minutes
   from one that was rejected at the door.

   A usage limit is asked next, ahead of the error it also is: the account
   refused the agent, so the answer is missing for a reason no relaunch can
   change — see `usage-limited`."
  [{:keys [num-turns result-error? result-text timed-out? lapsed?] :as launch} decision]
  (cond
    lapsed?
    {:cause  :claim-lapsed
     :reason "the agent was stopped mid-answer when the run's review claim lapsed — whatever it had settled went with the process"}

    timed-out?
    {:cause  :budget-spent
     :reason "the agent was killed on its budget mid-answer — whatever it had settled went with the process"}

    (:usage-limit launch)
    {:cause  :usage-limited
     :reason (or (some-> result-text str/trim not-empty)
                 "the account's usage limit refused the agent")}

    result-error?
    {:cause  :launch-failed
     :reason (or (some-> result-text str/trim not-empty)
                 "the agent exited with an error and said nothing")}

    (zero? (or num-turns 0))
    {:cause  :no-answer
     :reason "the agent ran no turns — nothing was asked of the findings"}

    :else
    {:cause :unusable-answer :reason (:reason decision)}))

(defn- ask-the-warden-again?
  "Whether a warden answer the round cannot use is worth one more launch.

   The failures this answers yes to are the ones a second asking can fix: the
   model wrote tool calls it does not hold (its report's :malformed-tool-use cause, or an
   answer `wrote-tool-calls?`), the API turned it away (`:launch-failed` — a 529
   is the common one), or it answered in a shape the parser refuses. Each cost a
   whole round's reviewer fan-out, and a warden retry costs seconds.

   Never on `:budget-spent`: that warden already had the whole wall clock, and a
   second one would spend it again on the same findings. Never on `:claim-lapsed`: no launch
   runs under a lapsed claim. Never on
   `:usage-limited`: the second launch meets the same exhausted account, and the
   relaunch carrying the identical limit text is all it would add. Never once a ruling
   parsed, either — a launch that errored after writing rulings has given the
   round something, and asking again could only replace it."
  [launch decision {:keys [cause]}]
  (and (not (#{:budget-spent :claim-lapsed :usage-limited} cause))
       (empty? (:rulings decision))
       (or (= :malformed-tool-use (:cause launch))
           (contains? #{:launch-failed :unusable-answer} cause))))

(defn- restated-warden-prompt
  "`prompt` with the output contract put first, naming why the last answer could
   not be used. The contract is already in `prompt`; it goes in front because
   the answer that failed had it too, and ignored it. The reason is cut to a
   line: on `:launch-failed` it is the agent's whole result text, which for a
   degenerate answer is the degenerate answer."
  [prompt {:keys [reason]}]
  (str "YOUR LAST ANSWER TO THIS COULD NOT BE USED"
       (when-not (str/blank? (str reason))
         (let [r (str/trim (str reason))]
           (str ": " (subs r 0 (min (count r) 300)))))
       ".\n"
       "You hold NO tools. Everything you can rule from is inlined below; a tool\n"
       "call written as text runs nothing and costs the round again. Where a\n"
       "finding turns on code that is not inlined, rule on what is, and put the\n"
       "fact you could not settle in `standing` as unverifiable.\n"
       "Reply with EXACTLY one fenced ```json block holding `decision`, and\n"
       "nothing else.\n\n"
       prompt))

(def ^:private kept-answer-chars
  "How much of an unusable warden answer the report keeps. Enough to read the
   rulings a malformed answer did contain, short of the 226k a degenerate one
   wrote."
  4000)

(def ^:private park-persists-for
  "How many rounds an unresolved park may survive before the run stops for it.

   Matched to `loop/unfixable-after`, and for the same reason: three rounds is
   long enough that the cut is not going to resolve itself and short enough
   that the human hears about it while the branch is still warm."
  4)

(defn ^{:malli/schema [:=> [:cat :any :any :int] :any]}
  carried-parks
  "The open parks this run is holding, each with the round it was first parked
   in — the previous round's carry, updated with this round's rulings.

   A park is by construction never fixed, so no later round raises it again and
   it vanishes from the findings the moment the reviewer stops mentioning it.
   That is why it needs carrying: the warden re-adjudicated the same cut from
   scratch fifteen times in one run, with its own accumulating prose as the only
   memory, and the run still reported nothing remaining.

   A park that a later round SETTLES drops out. Being parked is not permanent —
   it is a question, and a question can be answered.

   Each entry keeps the layer the warden gave the finding, because a standing
   park is something owed and `converged-targets` has to hold that layer's patch
   out of the cache for as long as it stands. Nil is a real answer to that: a
   park nobody attributed names no layer and holds only the whole-stack target."
  [prior ruled iter]
  (let [settled (into #{} (comp (filter settled?) (map #(or (:handle %) (:id %)))) ruled)
        prior'  (into {} (remove (fn [[k _]] (contains? settled k))) prior)]
    (reduce (fn [acc f]
              (let [k (or (:handle f) (:id f))]
                (if (contains? acc k)
                  acc
                  (assoc acc k {:since iter
                                :owner-layer (:owner-layer f)
                                :kind (:kind f)
                                :title (:title f)
                                :because (:because f)}))))
            prior'
            (filter #(= :park (:disposition %)) ruled))))

(defn- stood-too-long
  "The keys of the carried `parks` that have stood `park-persists-for` rounds
   by round `iter`, counting the round each was parked in; nil when none has.

   A park is a question put to a human, and a run that keeps fixing around one
   is answering a different question. Once a park has stood this long the loop
   has nothing further to offer it, and stopping is the report — even while
   other findings are still fixable, because those fixes are not what the
   branch is waiting on — and no repair is dispatched that no round will read.

   Asked at the START of a round for whether the round runs: that is decided by
   parks the rounds before it carried, which nothing this round reads can
   change, and a read-once round has no warden to ask it after. Asked of
   `(inc iter)` once the warden has ruled, by `run-reshape-stage`, for whether
   the round's repairs would be read."
  [parks iter]
  (not-empty (vec (for [[k p] (sort-by key parks)
                        :when (and (park-blocks? p)
                                   (>= (inc (- iter (:since p))) park-persists-for))]
                    k))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  carried-while-open
  "A per-layer carry, with every entry this round SETTLED taken out.

   Two channels are carried this way, and neither is a ruling: a fixer's
   argument for refusing work it was handed, and a repair the stack would not
   take. A fixer decline is not the warden's `:declined` disposition and the two
   are kept apart everywhere they meet — that one is a decision that the defect
   is real and the branch is shipping it, this one is a fixer deciding nothing
   at all — and a rolled-back repair decides even less: an edit was written and
   the rebase refused it.

   Both are ABOUT a finding, so both live exactly as long as that finding is
   open. The round that accepts the argument and closes, declines or deviates
   the finding has answered it, and carrying it past that point tells a later
   reader a decided thing is still owed. Mirrors `carried-parks`, which drops a
   park a later round settles for the same reason.

   A layer whose every finding was settled drops out entirely. A layer holding a
   mix keeps its entry beside the findings still open — the fixer made one case
   about the batch it was handed, and half of it being answered does not make
   the other half unargued."
  [prior ruled]
  (let [settled (into #{} (comp (filter settled?) (map #(or (:handle %) (:id %)))) ruled)]
    (reduce-kv (fn [acc label entry]
                 (let [open (into [] (remove #(contains? settled (:id %)))
                                  (:findings entry))]
                   (if (seq open)
                     (assoc acc label (assoc entry :findings open))
                     acc)))
               {}
               prior)))

(defn ^{:malli/schema [:=> [:cat :any] [:sequential :map]]}
  unstarted-fixers
  "The layers whose LATEST fixer launch never started, one row each, oldest
   first: `:layer`, the `:round`, what it was `:handed`, and the `:exit-code`
   where the process left one. Read off the launch record — see `record-launch`.

   Latest, because a layer some later fixer ran on has been attempted since, and
   the failure before it says nothing about what is open now. What remains is
   the fact nothing else in the run states: findings the loop ruled `fix` and no
   process ever read. The warden is shown it rather than left to infer it from a
   missing commit, and the run's ledger entry carries it, because there the
   status names the machinery and only this names where it failed."
  [launches]
  (->> launches
       (keep (fn [[label rows]]
               (let [r (peek (vec rows))]
                 (when (and r (not (:ran? r)))
                   (-> r (dissoc :ran?) (assoc :layer label))))))
       (sort-by (juxt :round (comp str :layer)))
       vec))

(defn- attributed-before
  "`rulings` with every `:introduced-by-round` that does not name a round before
   `iter` cleared. A repair from this round or a later one has not landed yet, so
   it cannot have introduced anything this round's reviewers read; an
   attribution to one is a slip, and a slip here would count a defect the branch
   arrived with as one the loop made."
  [iter rulings]
  (mapv #(cond-> %
           (not (< (or (:introduced-by-round %) iter) iter))
           (assoc :introduced-by-round nil))
        rulings))

(defn- out-of-scope-unread
  "`rulings` with each `closed` on the authority `out-of-scope` demoted to `fix` where no row of
   `toc` for its owner layer carries an Out of scope.

   The authority is \"a layer's Out of scope names it\", and the table of contents is all of any
   layer's brief the warden is shown: where the owner's row has none, the close rests on a brief
   nobody could read — a prior run's account of it, or a guess. `unmet-requirement` cannot see
   this, holding one ruling and no stack, so it is asked here, where the round's table is."
  [toc rulings]
  (let [declared (into #{} (comp (remove #(str/blank? (str (:out-of-scope %)))) (map :label)) toc)]
    (mapv (fn [{:keys [owner-layer because] :as r}]
            (if (and (= :closed (:disposition r))
                     (= "out-of-scope" (:authority r))
                     (not (contains? declared owner-layer)))
              (assoc r
                     :disposition :fix
                     :authority nil
                     :because (str "the warden ruled `closed` as out of scope, and "
                                   (if owner-layer (str "layer " owner-layer) "no layer")
                                   " declares no Out of scope it could have read,"
                                   " so this is being fixed rather than settled"
                                   (when (and (string? because) (not (str/blank? because)))
                                     (str " — it said: " because))))
              r))
          rulings)))

(defn- spit-prompt!
  "Leave `prompt` in `run-dir` as `file`, when the dir exists. Best-effort: a prompt that cannot be
   kept costs the reader, never the round."
  [run-dir file prompt]
  (try
    (when (fs/directory? run-dir)
      (spit (str (fs/path run-dir file)) prompt))
    (catch Exception _ nil)))

(defn- run-warden-stage
  [ctx]
  (let [{:keys [cwd run-id budget]} (:config ctx)
        ;; What the last run left owed and nothing this run has answered —
        ;; parks included, which no reviewer is shown. Their ids join the pool
        ;; `same_as` resolves against, so a fresh finding the warden recognises
        ;; as one of them is filed under the row's id and answers it.
        inherited (unanswered-of (get-in ctx [:carry :inherited-open])
                                 (conj (mapv :findings (:history ctx)) (:findings ctx)))
        handles (merge (into {} (mapcat (fn [{:keys [id aka]}]
                                          (cond-> [[id id]] aka (conj [aka id]))))
                             inherited)
                       (get-in ctx [:carry :handles] {}))
        ;; Read once and used twice: the block the warden is shown is the list
        ;; its quotes are checked against, so a citation that does not match is
        ;; a restatement rather than a stale read.
        design (discover-design-record cwd)
        prompt (prompts/warden-prompt
                {:findings (:findings ctx)
                 :seen     (seen-findings (:history ctx))
                 ;; Findings are shown separately, and the patch hashes are for
                 ;; the termination check rather than for a reader — a page of
                 ;; sha256 the warden can do nothing with. The accounts come out
                 ;; for the same reason and go back in below, rendered: whole and
                 ;; unlabelled inside this pr-str they were bytes in the prompt
                 ;; that nothing told the warden to read.
                 :history  (mapv #(-> %
                                      (dissoc :findings :patch-hashes)
                                      (cond-> (:fixes %)
                                        (update :fixes
                                                (partial mapv (fn [f] (dissoc f :account))))))
                                 (:history ctx))
                 :design   design
                 :round    (:iter ctx)
                 :stance   (read-stance (first (project+ws-from-cwd cwd)))
                 :toc      (:toc ctx)
                 :cited    (when (seq (:toc ctx))
                             (cited-files cwd (:toc ctx)
                                          (concat (:findings ctx)
                                                  (map #(assoc % :file (where-file (:where %)))
                                                       inherited))))
                 :parked   (mapv (fn [[id p]] (assoc p :id id))
                                 (sort-by (juxt (comp :since val) (comp str key))
                                          (get-in ctx [:carry :parks])))
                 :inherited inherited
                 :inherited-standing (get-in ctx [:carry :inherited-standing])
                 :fix-outcomes (fix-outcomes (:history ctx) (:carry ctx))
                 :set-aside (filterv #(= (:iter ctx) (:round %))
                                     (get-in ctx [:carry :set-aside]))
                 :answered (answered-by-layer ctx)})
        run-dir (str (cstate/run-dir run-id))
        ;; `file` is the prompt's name in the run dir. The warden is handed its prompt as an
        ;; argument, so agent.log never holds it, and its docstring's promise — inputs
        ;; reconstructable from the report afterwards — rests on the prompt being kept.
        ask (fn [message file attempt]
              (spit-prompt! run-dir file message)
              (let [{:keys [num-turns result-error? result-text] :as launch}
                    ;; In the run dir, not the reviewed worktree. Started there,
                    ;; claude hands the agent that directory's CLAUDE.md and its
                    ;; git status — which in a jj workspace binds to the parent
                    ;; repo, and two wardens reported the branch as sitting at
                    ;; main. Nothing it rules from may come from anywhere but
                    ;; this prompt.
                    ;; Its own log, beside its prompt: an ended Job's report is that log read
                    ;; again, which a log shared with other calls cannot give.
                    (let [call {:run-id run-id :cwd run-dir
                                :first-message message :budget budget
                                :tools :none
                                :out-file (str (fs/path run-dir (str (str/replace file #"-prompt\.txt$" "") ".log")))
                                :fresh-log? true
                                :err-file (str (fs/path run-dir "agent.err.log"))
                                :loop-launch (some-> launch/*loop-launch* (assoc :role :review-warden :attempt attempt))}]
                      (launch/answer-report (agent/launch! call) call))
                    decision (-> (parse-warden-decision result-text design)
                                 (update :rulings #(some->> %
                                                            (attributed-before (:iter ctx))
                                                            (out-of-scope-unread (:toc ctx)))))]
                {:launch   launch
                 :decision decision
                 :failure  (when (or (zero? (or num-turns 0)) result-error?
                                     (= :indeterminate (:decision decision)))
                             (warden-failure launch decision))}))
        prompt-file (str "warden-round-" (:iter ctx) "-prompt.txt")
        first-ask (ask prompt prompt-file :first)
        relaunched (when-let [f (:failure first-ask)]
                     (when (ask-the-warden-again? (:launch first-ask) (:decision first-ask) f)
                       f))
        {:keys [launch decision failure]} (if relaunched
                                            (ask (restated-warden-prompt prompt relaunched)
                                                 (str "warden-round-" (:iter ctx) "-relaunch-prompt.txt")
                                                 :retry)
                                            first-ask)]
    (if failure
      (let [limited (when (= :usage-limited (:cause failure)) (usage-limited "warden" launch))]
        (cond-> (assoc ctx :warden (cond-> (merge decision failure)
                                     (not (str/blank? (str (:result-text launch))))
                                     (assoc :result-text (let [t (str (:result-text launch))]
                                                           (subs t 0 (min (count t) kept-answer-chars))))
                                     relaunched (assoc :relaunched relaunched))
                       :control :stop
                       :status (if limited :usage-limited :warden-indeterminate))
          limited (assoc :usage-limit limited)))
      (let [{promoted :findings unplaceable :standing}
            (promoted-findings cwd (:toc ctx) handles (:findings ctx) (:promote decision))
            ;; A sibling the warden could not place is one it is told to list
            ;; in `standing`, so one it promoted anyway is listed there for it.
            decision (cond-> decision
                       (seq unplaceable)
                       (update :standing #(into [] (distinct) (concat % unplaceable))))
            raised (into (apply-rulings (:findings ctx)
                                        (mapv not-absent-when-raised (:rulings decision))
                                        handles)
                         promoted)
            residuals (handed-residuals (unruled-residuals (get-in ctx [:carry :fixer-declines]))
                                        (:rulings decision)
                                        (mapv :findings (:history ctx))
                                        raised)
            ruled (->> (-> raised
                           (into (ruled-inherited inherited (:rulings decision) handles
                                                  (:findings ctx)))
                           (into (ruled-carried (get-in ctx [:carry :fixer-declines])
                                                (get-in ctx [:carry :parks])
                                                (:rulings decision) handles
                                                (mapv :findings (:history ctx))
                                                raised))
                           (into residuals))
                       (of-a-claim (:toc ctx))
                       (within-the-fence cwd (:toc ctx))
                       (already-rewritten-above cwd (:toc ctx) (mapv :findings (:history ctx)))
                       ;; Last, so it sees the disposition every rule above settled on.
                       (mapv (partial designless-ruling design)))
            {ruled :findings by-history :escalated} (with-repair-history ruled (:history ctx))
            ;; A history met is a design question, whatever the warden decided
            ;; about the rest of the round.
            decision (cond-> decision
                       (seq by-history)
                       (assoc :decision :escalate
                              :reason (str/join " " (remove str/blank?
                                                            (cons (:reason decision)
                                                                  by-history)))))
            parks (carried-parks (get-in ctx [:carry :parks] {}) ruled (:iter ctx))
            declines (carried-while-open (get-in ctx [:carry :fixer-declines] {}) ruled)
            ;; The same lifetime rule over the other channel a fixer leaves
            ;; behind. A refusal the stack made is spent the moment the finding
            ;; it was aimed at is settled, and holding it past that would tell
            ;; the next reviewer to look for a defect this round just closed.
            refused  (carried-while-open (get-in ctx [:carry :rolled-back] {}) ruled)
            ctx' (assoc ctx
                        :warden  (cond-> decision relaunched (assoc :relaunched relaunched))
                        :findings ruled
                        ;; Kept beside the findings they are now part of,
                        ;; because they are the one thing about the round that
                        ;; the phases either side of this one cannot show: the
                        ;; review phase folded before they existed, and a ruling
                        ;; row carries an id and a disposition but not the title,
                        ;; file and line that say what was raised.
                        :promoted promoted
                        ;; The handles have to reach the next round, and
                        ;; :carry is the only thing here that does —
                        ;; every other key is rebuilt from :config,
                        ;; :iter and :history. Merged rather than
                        ;; replaced, so a finding that stops being
                        ;; reported keeps its filing for a later round
                        ;; that raises it again.
                        :carry (assoc (:carry ctx)
                                      :handles (into handles
                                                     (map (juxt :id :handle))
                                                     ruled)
                                      :parks parks
                                      ;; Read off every target the round held,
                                      ;; skipped ones too: a layer answered by
                                      ;; its park this round stays answered at
                                      ;; the patch it is still at.
                                      :park-held (let [held (park-held-layers ruled parks)]
                                                   (into {}
                                                         (keep (fn [{:keys [label patch-hash]}]
                                                                 (when (and patch-hash (contains? held label))
                                                                   [label patch-hash])))
                                                         (concat (map :target (:reviews ctx))
                                                                 (:skipped ctx))))
                                      ;; Every entry this warden was shown; see `unruled-residuals`.
                                      :fixer-declines (update-vals declines #(assoc % :shown (:iter ctx)))
                                      ;; Shown in WHAT THE FIXERS SAID; see `unshown-siblings`.
                                      :fixer-siblings (update-vals (get-in ctx [:carry :fixer-siblings])
                                                                   #(update % :shown (fnil identity (:iter ctx))))
                                      :rolled-back refused
                                      ;; Shown the last run's standing list, this
                                      ;; warden restated what still holds in its
                                      ;; own; what it left out is answered.
                                      :inherited-standing [])
                        ;; A promotion outranks a `stop` in the same answer, and
                        ;; so does a residual handed on. They answer one question
                        ;; — is there work — and each is the specific answer: it
                        ;; names the work, on a layer, for a fixer. Honouring the stop
                        ;; instead would end the run holding a finding it had
                        ;; just created, which is the prose outcome this channel
                        ;; exists to replace. `escalate` is untouched: a design
                        ;; question outranks a repair, and the promoted finding
                        ;; is repaired beside it only as any other `fix` is —
                        ;; see `escalation-repairs`.
                        :control (if (and (or (seq promoted) (seq residuals))
                                          (= :stop (:decision decision)))
                                   :continue
                                   (:decision decision)))
            ;; What the round leaves each patch at, and the only reading of it:
            ;; the write is what resolves a reading into a status, so the stop
            ;; below is decided off what was written rather than off a second
            ;; derivation of the same rule.
            statuses (record-review! cwd ctx')
            seen     (seen-handles ctx')
            quiet    (quiet-patches (:reviews ctx') (:findings ctx') seen)
            sampled  (into (read-once-targets statuses) (unquiet-targets ctx' statuses quiet))
            found    (converged-then-found ctx' seen)
            paired   (paired-with-earlier ctx' quiet)
            ;; A stop over a layer read quiet once ends the ROUND and not the
            ;; run. The warden is never told which layers are on their first
            ;; reading — it rules on findings, and this is a fact about content
            ;; — so its stop used to overwrite the review stage's `continue`,
            ;; and the engine published the single sample as `converged`. What
            ;; the run goes back for is one review-only round over those
            ;; layers: they are the only targets `to-review` will not skip, so
            ;; it costs the one fan-out the rule is about and nothing else.
            ;;
            ;; Only a stop, and only one the stage did not already end the run
            ;; on. `escalate` puts a design question to a human, which no
            ;; further reading answers. A round that is CONTINUING anyway
            ;; leaves this alone — its layers are about to be repaired or read
            ;; again regardless, and the round did not go back for them.
            hold?    (and (seq sampled) (= :stop (:control ctx')) (not (:status ctx')))]
        ;; A held round runs no fix stage, which is where a round is otherwise
        ;; entered in `:history`, so it is entered here.
        (cond-> (-> (with-quiet-reads ctx' statuses quiet)
                    (with-converged-reads statuses))
          (seq sampled) (assoc :first-reading (mapv :label sampled))
          (seq found)   (assoc :converged-then-found found)
          (seq paired)  (assoc :paired-with-earlier paired)
          hold? (-> (assoc :read-once (mapv :label sampled) :control :next-round)
                    with-round-history))))))

(def warden-stage
  "The one reader with a view across layers, so attribution is its job.

Called the arbiter until it absorbed the stage in front of it — a per-layer
   pass, confusingly the original holder of this name, that ruled first and
   handed its dispositions down as advice. That pass held no tools and read no
   diff, the same shape as this one, so the only things it had that this stage
   did not were two pieces of text: each layer's Out of scope, and what earlier
   rounds had already closed. Both are inputs here now (`toc` carries the first,
   `answered-by-layer` the second), and its rulings were advisory anyway: this
   stage was always told it could overrule them freely, and always had to rule
   on every finding itself.

   Report-only and fully inlined, deliberately: it is the component that decides
   to interrupt a human, and its inputs have to be reconstructable from the
   report afterwards. What genuinely accumulates across rounds is carried as an
   inspectable value (history, answered), never as a resumed conversation."
  {:name :warden
   :run  run-warden-stage})

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  working-copy-dirty?
  "True when jj reports working-copy changes in cwd.

   Answers `is there anything uncommitted`, which is what the diff fixer needs:
   it starts from a restored copy, so anything at all means its fixer wrote.

   Throws when jj will not answer, since false is an answer: that the fixer
   wrote nothing. A stale working copy got that answer for a fixer reporting two
   verified repairs and a green suite, and the round filed them as a decline."
  [cwd]
  (let [r (jj/jj! cwd "diff" "--git")]
    (if (zero? (:exit r))
      (not (str/blank? (:out r)))
      (throw (layers/refusal "could not read what the fixer wrote" r {:cwd cwd})))))

(def ^:private tree-entry
  "One line of `jj debug tree`: the path, then what it holds. Greedy on the path, because the entry
   is the part with a known opening and a path may itself contain `: `."
  #"^(.*): ((?:Ok|Err)\(.*)$")

(defn ^{:malli/schema [:=> [:cat :Path] :map]}
  working-copy-state
  "What the working copy's tree currently holds, path by path, as a value to compare against a later
   reading: `{:identity <hash of the listing> :entries {path entry}}`, or `{:unreadable <why>}`.

   The TREE of @, not `jj diff --git`. The diff is @ against its parent, so it moves when a caller
   commits, squashes or rebases while the tree stays byte-identical, and the text of it attributes a
   change to no path anyone could check. Listing the tree snapshots the working copy first, so an
   uncommitted edit moves it, and each entry carries the content id of what the path holds.

   Unreadable is its own answer and never an empty tree. A failed read that compared as a value
   would say the tree moved on the one occasion nobody looked at it."
  [cwd]
  (let [{:keys [exit out err]} (try (jj/jj! cwd "debug" "tree" "-r" "@")
                                    (catch Throwable t {:exit -1 :err (ex-message t)}))
        lines   (when (zero? exit) (str/split-lines out))
        entries (keep #(re-find tree-entry %) lines)]
    (if (and (zero? exit) (= (count lines) (count entries)))
      {:identity (digest/sha256-hex out)
       :entries  (into {} (map (fn [[_ path entry]] [path entry])) entries)}
      {:unreadable (if (zero? exit)
                     "jj debug tree listed a line with no path"
                     (str "jj debug tree exited " exit
                          (when-not (str/blank? err) (str ": " err))))})))

(defn- moved-paths
  "Every path whose entry differs between two tree readings, added and removed included; nil when
   either could not be read, which is not the same answer as nothing having moved."
  [before after]
  (when-not (or (:unreadable before) (:unreadable after))
    (let [a (:entries before) b (:entries after)]
      (vec (sort (filter #(not= (get a %) (get b %))
                         (into (set (keys a)) (keys b))))))))

(def ^:private amender-jj-reads
  "The jj subcommands an amender may run: each reads the repo and none writes a path in its tree.
   Only with --ignore-working-copy, so that none snapshots the working copy either — a snapshot
   writes the working-copy lock, which a read-only sandbox denies, and records an operation on a
   tree someone else may be editing. The amender's prompt (`record/amender-reading`) says so, since
   a rule matches the command as spelled and a bare `jj log` is refused."
  (mapv #(str "jj --ignore-working-copy " %)
        ["log" "show" "diff" "st" "status" "file show" "file list" "file annotate"]))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  amender-tools
  "The call options that confine an amender — `agent/launch!`'s :confined tools profile — so that
   the only paths it can write are its answer file at `out-path` and the dirs under `cwd` named in
   `permitted`, and the only commands it can run are read-only jj, `check-cmd` verbatim (nil for
   none) and the plain reads its agent itself classes as read-only.

   The confinement is what makes `amender-trespass` exact. A shell command can write a path it
   never names and name a path it only reads, so attribution read off commands convicted amenders
   that had only read a file somebody else was editing — structural on a live worktree, where the
   amender reads the area the implementer edits. With no command that writes, only file-writing
   tools can move a path, and each names the one path it wrote."
  [{:keys [cwd out-path permitted check-cmd]}]
  {:tools          :confined
   :writable-files [(str out-path)]
   :writable       (mapv #(str (fs/path cwd %)) permitted)
   :commands       amender-jj-reads
   :exact-commands (if check-cmd [check-cmd] [])})

(def ^:private writing-ops
  "The tool calls of a report that name the one file they write."
  #{:write :edit :write-unknown})

(defn- transcript-write-calls
  "Every file-writing tool call in an agent's transcript, as its adapter reads it (`agent/read-log`)
   — its report's :tool-calls of a writing op — in the order it made them, less the calls whose
   result came back an error — a write the permission rules denied, an edit whose old text was not
   there — since those wrote nothing. A call with no result yet (the agent was killed mid-write)
   counts. An absent or unreadable transcript shows nothing."
  [transcript]
  (if (and transcript (fs/exists? transcript))
    (filterv #(and (writing-ops (:op %)) (:path %) (not (:error? %)))
             (:tool-calls (agent/read-log nil transcript)))
    []))

(defn- transcript-writes
  "Every path a file-writing tool in an agent's transcript was pointed at
   (`transcript-write-calls`)."
  [transcript]
  (mapv :path (transcript-write-calls transcript)))

(defn- replay-edit
  "`content` with one Edit's `old` replaced by `new` as the tool replaces it — every occurrence
   under `all?`, else the one occurrence it must find — or ::unknown when the replay cannot be
   made exactly."
  [content old new all?]
  (let [old (str old)
        i   (when (and (string? content) (seq old)) (str/index-of content old))]
    (cond (nil? i)                         ::unknown
          all?                             (str/replace content old (str new))
          (str/index-of content old (inc i)) ::unknown
          :else (str (subs content 0 i) new (subs content (+ i (count old)))))))

(defn- replay-write
  "What a file holding `content` holds after one file-writing tool call, by the call alone, or
   ::unknown when it cannot be told exactly (a notebook edit, an edit the replay does not hold the
   old text of). Only an edit reads `content`, through `replay-edit`, which is the one place an
   unknown base stays unknown: a full Write states the file whole, so it is known whatever
   preceded it."
  [content {:keys [op] :as call}]
  (case op
    :write (str (:content call))
    :edit  (reduce (fn [c {:keys [old new all?]}] (replay-edit c old new all?))
                   content (:edits call))
    ::unknown))

(defn- under
  "`file` as a path relative to `root`, or nil when it lies outside it. Both are canonicalized, since
   the amender is launched from a session home whose worktree is a symlink."
  [root file]
  (let [root (str (fs/canonicalize root))
        f    (str (fs/canonicalize (if (fs/absolute? file) file (fs/path root file))))]
    (when (str/starts-with? f (str root "/"))
      (subs f (inc (count root))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  amender-left
  "What each path under `permitted` that an amender's own file-writing tools wrote holds by those
   writes alone: its calls in `transcript`, replayed in order over `before` (path relative to
   `cwd` → what it held as the amender launched, nil when absent). The value is what the amender
   left, read from what it wrote rather than from the disk after it exits, so a person's edit made
   while it ran is never taken for the amender's. A path whose replay cannot be made exactly maps
   to ::unknown, which no file's content equals, so it is never taken for the amender's either."
  [{:keys [transcript cwd permitted before]}]
  (let [permitted? (fn [p] (some #(or (= p %) (str/starts-with? p (str % "/"))) permitted))]
    (reduce (fn [left {:keys [path] :as call}]
              (let [p (under cwd path)]
                (if (and p (permitted? p))
                  (assoc left p (replay-write (if (contains? left p) (get left p) (get before p)) call))
                  left)))
            {}
            (transcript-write-calls transcript))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  amender-trespass
  "What moved in `cwd` while an amender ran, and which of it the amender wrote.

   `before` and `after` are `working-copy-state` readings either side of the launch; `transcript`
   is the amender's own transcript; `permitted` holds dirs relative to `cwd` the amender may
   write in, whose moves are reported and never held against it. Returns

     {:before id :after id :moved [path] :permitted [path] :attributed [path] :wrote [path]}

   plus `:unreadable` when either reading failed. The amender trespassed iff `:attributed` is
   non-empty. `:wrote` is every path under `permitted` a file-writing tool of its own wrote, moved
   or not — what is the amender's to put back when its amendment is not kept, where `:permitted`
   is what moved there whoever moved it.

   ATTRIBUTED, not detected. An amender runs in a live session worktree that a person, their
   agent, an editor's cache and the REPL all write to, so a moved path is the amender's only when
   a file-writing tool of its own wrote it. That is exact only for an amender launched under
   `amender-tools`, whose shell cannot write; a command is not read. With the tree unreadable
   nothing is known to have moved, and every write aimed inside `cwd` counts."
  [{:keys [before after transcript cwd permitted]}]
  (let [moved      (moved-paths before after)
        written    (set (keep #(under cwd %) (transcript-writes transcript)))
        permitted? (fn [p] (some #(or (= p %) (str/starts-with? p (str % "/"))) permitted))
        suspects   (if moved (filter written moved) written)
        unreadable (or (:unreadable before) (:unreadable after))]
    (cond-> {:before     (:identity before)
             :after      (:identity after)
             :moved      (vec moved)
             :permitted  (vec (filter permitted? moved))
             :attributed (vec (sort (remove permitted? suspects)))
             :wrote      (vec (sort (filter permitted? written)))}
      unreadable (assoc :unreadable unreadable))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  layer-label
  [layer]
  (or (:slug layer) (:bookmark layer)))

(def ^:private remedy-by-kind
  "Which reshape a composition defect's own kind calls for, read off the
   taxonomy the reviewer was taught. A kind with no remedy named is not one this
   stage can act on."
  (into {} (keep (fn [{:keys [kind remedy]}]
                   (when remedy [(keyword kind) remedy])))
        prompts/composition-kinds))

(def ^:private routed-remedies
  "The moves some composition kind is reshaped by, as a set.

   What separates the two halves of a remedy refusal in the sentence a human
   reads: a finding asking for a `reorder` where its kind is folded is asking
   for the wrong move, and one asking for a `split` is asking for a move this
   stage does not have at all."
  (set (vals remedy-by-kind)))

(defn ^{:malli/schema [:=> [:cat :any :Finding] :map]}
  reshape-plan
  "What to do about one finding whose remedy is the stack's shape — or, when
   nothing can be done about it here, which precondition failed.

   The move comes from the finding's own `remedy` where it names one, and the
   stage acts only where that is the move its kind is reshaped by. The two
   disagreeing is a refusal rather than a tie broken toward the taxonomy: a
   finding whose body argues that folding two layers cannot resolve the
   dependency between them, and asks instead for one of them to be split, has
   named the fold as the wrong answer — and the kind alone cannot tell that from
   a finding the fold would have settled. A finding that names nothing still
   plans from its kind; the refusal is about a remedy a finding NAMES.

   The layers a defect spans are read back in STACK order rather than in the
   order the finding happens to list them, so `lower` is the bottom-most named
   layer and `upper` the top-most whatever the reviewer wrote. For an
   order-dependence that pair is the whole instruction: the upper layer
   establishes what the lower one reaches for, so it belongs below it. For a
   cut or a duplication there is no order to correct — the division itself is
   the defect — so the two are folded into one.

   A FOLD additionally requires the named layers to be contiguous. A fold does
   not remove one boundary, it removes every boundary between the layers it
   spans, and each unnamed layer in between is absorbed with them — landing
   changes no reviewer implicated under a claim that never covered them. A cut
   reported across layers 2 and 9 of a nine-layer stack is not a request to
   collapse the stack; jj answers it with a conflict on everything in between,
   and the round has spent its one attempt on an operation that could not have
   applied.

   Where a CUT's span has holes there is a smaller move than the fold: put the
   file the cut runs through in the lower layer, and absorb nothing. That was
   the repair both the reviewer and the warden named on the case this comes from
   — layer 9 rewriting a migration whose checksum layer 1's deploy had already
   recorded — while the stage had only the fold, and so only a refusal. Scoped
   to the misplaced-cut kind: for a duplication, moving one copy down puts both in one
   layer without removing either, which is not what the finding asked for.

   Where the span has holes and there is no file to move, the right cut is a
   judgement, so this still says so and leaves it.

   Never nil. A stage that cannot act still has to say why: `:refused` with its
   reason is what the phase shows instead of the silence that let one finding be
   raised four rounds running with no record that anything was ever tried."
  [stack finding]
  (let [index  (into {} (map-indexed (fn [i l] [(layer-label l) i])) stack)
        named  (vec (sort (distinct (keep index (:layers finding)))))
        asked  (:remedy finding)
        remedy (remedy-by-kind (:kind finding))]
    (cond
      (> 2 (count named))
      {:refused :unnamed-layers
       :because (str "it names " (count named) " layer of this stack; a defect "
                     "inside one layer is not a defect of the cut")}

      (nil? remedy)
      {:refused :no-remedy
       :because (str (if-let [k (:kind finding)] (name k) "this kind")
                     " is repaired by completing a layer, not by moving a boundary")}

      (and asked (not= asked remedy))
      {:refused :remedy-mismatch
       :because (str "it asks for a " (name asked) " and a " (name (:kind finding))
                     " is reshaped by a " (name remedy) "; "
                     (if (contains? routed-remedies asked)
                       "the loop performs the move a finding names, never another one"
                       (str "a " (name asked) " is not a move the loop has, and it "
                            "does not answer with the nearest one it does")))}

      :else
      (let [lo    (long (first named))
            hi    (long (peek named))
            lower (nth stack lo)
            upper (nth stack hi)
            held  (set named)
            gap   (mapv #(layer-label (nth stack %))
                        (remove held (range lo (inc hi))))]
        (cond
          (not (and (= :fold remedy) (seq gap)))
          {:remedy remedy :lower lower :upper upper :fold-legal? (empty? gap)}

          (and (= :misplaced-cut (:kind finding)) (not (str/blank? (str (:file finding)))))
          {:remedy :move :lower lower :upper upper :fold-legal? false
           :file (:file finding)}

          :else
          {:refused :span-has-holes
           :because (str "folding " (layer-label lower) "…" (layer-label upper)
                         " would absorb " (str/join ", " gap)
                         ", which this finding does not name")})))))

(defn- reshape!
  "Carry out one plan: fold two layers into one, move one file's changes down
   between two, or reorder a layer below another.

   A reorder that will not apply falls back to a fold, which removes the
   boundary instead of moving it — the defect is real either way, and jj
   refusing the reorder is jj saying the layers genuinely depend on each other,
   which is a reason to merge them rather than to give up.

   That fallback inherits the fold's own precondition. A reorder over a span
   with holes is legal because it moves one layer and absorbs none; the fold
   over that same span is what `reshape-plan` refuses outright, and reaching it
   through a refused reorder would be the same unappliable squash by a longer
   route."
  [cwd base {:keys [remedy lower upper fold-legal? file]}]
  (case remedy
    :fold (assoc (layers/fold! cwd base upper lower) :did :fold)
    ;; No fallback. A move that will not apply is not evidence that the layers
    ;; depend on each other — it is evidence about that one file — and the fold
    ;; it would fall back to is the operation this plan exists because jj cannot
    ;; perform.
    :move (assoc (layers/move! cwd base upper lower file) :did :move)
    (let [r (layers/reorder! cwd base upper lower)]
      (cond
        (:ok? r)    (assoc r :did :reorder)
        fold-legal? (assoc (layers/fold! cwd base upper lower) :did :fold
                           :after-reorder-refused (:reason r))
        :else       (assoc r :reason
                           (str (:reason r) "; and folding instead would absorb "
                                "layers this finding does not name"))))))


(defn- reshape-outcome
  "What became of one recut finding this round, as the phase will report it.

   Every recut the round held gets one, acted on or not. A reshape that cannot
   run is this round's most consequential silence: the warden withheld the
   finding from the fixers precisely BECAUSE the remedy was the shape, so a
   stage that then does nothing and records nothing leaves the finding with no
   path at all — raised, re-raised, and finally reported unfixable with no trace
   that its one remedy was attempted once and rolled back."
  [finding plan extra]
  (merge {:handle (:handle finding)
          :title  (:title finding)}
         (when-let [k (:kind finding)] {:kind (name k)})
         (when-let [l (:lower plan)] {:lower (layer-label l)})
         (when-let [u (:upper plan)] {:upper (layer-label u)})
         ;; Which file moved, on a move and nowhere else. A move between two
         ;; layers that both survive is invisible in the outcome otherwise —
         ;; lower and upper are the same pair a fold would have named, and they
         ;; are the one thing that does not say what happened to them.
         (when-let [f (:file plan)] {:file f})
         extra))

(def ^:private recut-outcomes-that-park
  "Reshape outcomes after which nothing further will happen to the finding in
   this run.

   Not `deferred`, which is the one outcome that means try again: another
   reshape ran this round, so the plan was made against a stack that has since
   moved, and the next round replans it. Everything else here is terminal —
   the plan was refused, the attempt was made and failed, or the run's one
   attempt is already spent — and terminal with no path is exactly the state a
   park describes."
  #{"refused" "unnamed-layers" "no-remedy" "remedy-mismatch" "span-has-holes"
    "already-attempted"})

(defn ^{:malli/schema [:=> [:cat :any :any :int] :any]}
  park-refused-recuts
  "Add a park for every recut this round could not act on, carrying the
   reshape's own words.

   A recut is withheld from the fixers on purpose — the warden rules it `recut`
   BECAUSE a patch on one side of a bad cut makes that cut permanent — so when
   the reshape stage then refuses it, the finding has no path at all. It went to
   the round's `:reshapes` array and to nothing the next warden or the
   termination check could see: `fix-plan` filters on `:disposition :fix`, and
   nothing else carried a refused recut forward. One run refused two recuts;
   one was ruled real and then appeared in no later round's findings or rulings,
   and the other ended the run under a status about the fixer's empty input.

   A park is the same shape of answer — no fix, and a question for a human — and
   all of its lifecycle already exists: carried across rounds, shown back to the
   warden instead of being re-adjudicated, counted against `park-persists-for`,
   terminal at four. The refusal sentence is what makes it decidable; \"folding
   diary-message…teacher-diary-section would absorb seven layers this finding
   does not name\" is precisely the thing a human needs in front of them.

   An existing park is never overwritten. It holds the round it was first raised
   in, which is what the give-up counter reads.

   It names no layer, and that is the accurate answer rather than a gap: a recut
   asks where a boundary belongs, so what it holds open is how the pieces fit —
   the whole-stack target's question — and no single layer's content is in
   doubt because of it."
  [parks outcomes iter]
  (reduce (fn [acc {:keys [handle title outcome because]}]
            (if (or (nil? handle)
                    (contains? acc handle)
                    (not (contains? recut-outcomes-that-park outcome)))
              acc
              (assoc acc handle
                     {:since iter
                      :title title
                      :because (str "the loop refused the recut this asked for"
                                    (when because (str ": " because)))})))
          (or parks {})
          outcomes))

(declare reshape-round)

(defn- run-reshape-stage
  "The first stage after the judgement, so the one that asks whether anything
   this round repairs would be read.

   A park the next round's `stood-too-long` will stop on ends the run here, on
   the rulings the warden just made: the next round would read nothing, so a
   reshape or fix dispatched now is a repair no round reads, and its rulings are
   handed on owed instead. The carried parks are final once the warden has
   ruled — `park-refused-recuts` only adds parks raised this round, which stand
   one round."
  [ctx]
  (let [parks (get-in ctx [:carry :parks])
        stood (when (and (seq parks) (not= :escalate (:control ctx)))
                (stood-too-long parks (inc (:iter ctx))))]
    (cond
      ;; Not under an escalation: a recut rewrites the cut, and the question escalated may be
      ;; about the cut. The round's fixes still run — see `escalation-repairs`. Nor does a
      ;; standing park outrank it: an escalating round is the run's last either way.
      (= :escalate (:control ctx)) ctx
      stood (assoc ctx :control :stop :status :unfixable :unfixable stood :parks-stood stood)
      :else (reshape-round ctx))))

(defn- reshape-round
  [ctx]
  (let [{:keys [cwd base dry-run?]} (:config ctx)
        tried  (get-in ctx [:carry :reshaped] #{})
        stack  (session-stack cwd base)
        recuts (filterv #(= :recut (:disposition %)) (:findings ctx))]
    (if (or dry-run? (empty? recuts))
      ctx
      ;; One attempt per round. A second would be planned against a stack the
      ;; first one just rewrote, and the labels it resolved are already stale.
      (let [plans (mapv (fn [f] [f (reshape-plan stack f)]) recuts)
            pick  (first (keep-indexed
                          (fn [i [f p]]
                            (when (and (:remedy p) (not (contains? tried (:handle f)))) i))
                          plans))
            ;; Asked BEFORE anything is attempted, because afterwards it is no
            ;; whatever happened — see the re-pin below. Only a round that still
            ;; held the tree its reviewers read may re-pin; one that had already
            ;; lost it keeps the stale pin, so the fix stage still refuses and
            ;; still names the revision an outside rebase left.
            ours? (and pick (:reviewed-at ctx)
                       (layers/descends-from? cwd (:reviewed-at ctx)))
            done  (when pick (reshape! cwd base (second (nth plans pick))))]
        (when pick (layers/restore-top! cwd (session-stack cwd base)))
        (let [outcomes (vec (map-indexed
                             (fn [i [f p]]
                               (reshape-outcome
                                f p
                                (cond
                                  (= i pick)
                                  (if (:ok? done)
                                    ;; `:applied?` rather than leaving readers to
                                    ;; recognise fold/move/reorder: this is the
                                    ;; only outcome after which the stack is not
                                    ;; what it was, and the reshape vocabulary
                                    ;; that says so is declared in `reshape!`
                                    ;; where nothing downstream can reach it.
                                    {:outcome (name (:did done)) :applied? true}
                                    {:outcome "refused" :because (:reason done)})

                                  (:refused p)
                                  {:outcome (name (:refused p)) :because (:because p)}

                                  (contains? tried (:handle f))
                                  {:outcome "already-attempted"
                                   :because (str "this run's one attempt at it was made "
                                                 "and did not clear it")}

                                  :else
                                  {:outcome "deferred"
                                   :because (str "another reshape ran this round, so the "
                                                 "stack this was planned against has moved")})))
                             plans))]
          (cond-> (assoc ctx :reshapes outcomes)
            ;; Into :carry, which is the only thing a round hands the next one —
            ;; and the same key the warden's own parks ride in, so one lifecycle
            ;; carries both and the termination check cannot see one kind and
            ;; not the other.
            true (update-in [:carry :parks] park-refused-recuts outcomes (:iter ctx))
            ;; The round's pin follows the rewrite this stage just made, or the
            ;; fix stage reads it as somebody else moving the tree and throws the
            ;; round's repairs away. `restore-top!` parks a fresh `@` on the
            ;; stack top and jj drops the empty commit the round pinned, so the
            ;; pinned revision stops being an ancestor of `@` — which is the one
            ;; thing the drift guard tests. True of a REFUSED attempt too: the
            ;; rollback puts that commit back, and moving off it again is what
            ;; loses it.
            ;;
            ;; Re-pinning is honest rather than a way round the guard because a
            ;; reshape moves boundaries and not content: what `@` holds now is
            ;; what the reviewers read.
            ours? (assoc :reviewed-at (layers/resolve-rev cwd "@"))
            pick (update-in [:carry :reshaped] (fnil conj #{})
                            (:handle (first (nth plans pick))))))))))

(def reshape-stage
  "Findings whose remedy is the shape of the stack, acted on once each.

   Between the warden and the fixers, because a reshape rewrites the layers a
   fixer is about to be positioned on — running one after a fix would land the
   fix on a layer that is about to move, and running both in one round is only
   safe in this order.

   Once per defect per run, keyed on the handle rather than on the finding. That
   is what makes the attempt safe to make on a maybe: a defect the reshape did
   not clear comes back next round under new words, and without the handle it
   would be reshaped again every round for as long as the run lasted. The set
   rides in :carry, which is the only thing a round hands the next one.

   Reports on every recut it held, including the ones it did not act on. Acting
   at most once each is what keeps the attempt cheap; saying so every round is
   what keeps the silence from reading like a decision, because a recut is a
   finding the warden has already kept away from the fixers."
  {:name :reshape
   :run  run-reshape-stage})


(defn- toc-row
  "The table-of-contents row for one layer, by label, or nil.

   The fixer's bound. The row already exists — it is what the warden is given so
   it can attribute deliberately — and the fixer, which is the reader that has
   to STAY inside a layer, was the one shown none of it."
  [toc label]
  (first (filter #(= label (:label %)) toc)))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  accounts-naming
  "The accounts in `said` — `{:layer :account :handed}` for each fixer that
   already ran this stage — that name one of `files`, by its path or by its file
   name alone, since an account says `voice_socket.clj` as often as the path.

   What a lower fixer could not do because the file is above its layer is
   exactly what the upper fixer may do, and it runs later in the same stage. The
   warden reads the account only NEXT round, so without this the handoff costs a
   round per hop; on a run capped at two it is never acted on. A match on a bare
   file name can hand over an account that meant another file of that name —
   the fixer reads it as a claim to check, so the cost is a reading, where the
   miss is a round."
  [said files]
  (let [names (into #{} (comp (mapcat (fn [f] [(str f) (str (fs/file-name (str f)))]))
                              (remove str/blank?))
                    files)]
    (filterv (fn [{:keys [account]}]
               (some #(str/includes? (str account) %) names))
             said)))

(def ^:private fixer-close-authorities
  "The authorities a fixer's own answer settles a finding on — see
   `absent-ruling`. The warden closes a carried finding on the first of them
   too. A finding settled on one and raised again is a dispute the second time,
   because a reviewer read the code after the evidence it was settled on."
  #{absent-at-head "refuted-at-head"})

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  repaired-ids
  "The ids a landed fix row's remedy reached: `:repaired` where the row carries
   it, else `:handed` — a row written before fixers answered on the landed
   branch, when every handed id was taken as repaired."
  [fix]
  (if (contains? fix :repaired) (:repaired fix) (:handed fix)))

(defn- class-roots
  "Each handle in `history` mapped to the handle its class was first swept
   under, following `:class-of` links. A link to a handle that is itself a
   sibling resolves through it, so a class keeps one key however many rounds
   it comes back in; a cycle — a warden linking two findings to each other —
   stops at the first handle seen twice rather than looping."
  [history]
  (let [links (into {}
                    (comp (mapcat :findings)
                          (filter :class-of)
                          (map (juxt #(or (:handle %) (:id %)) :class-of)))
                    history)]
    (fn root [k]
      (loop [k k seen #{}]
        (let [next-k (get links k)]
          (if (or (nil? next-k) (= next-k k) (contains? seen k))
            k
            (recur next-k (conj seen k))))))))

(defn- swept-classes
  "The classes a landed sweep reached in `history`: `:key-of`, a finding's class
   key (see `class-roots`); `:swept`, each class key mapped to its swept members
   as `{:round :handle}`, oldest first; and `:by-repair`, each `[round owner-layer]`
   mapped to the class keys that round's swept repair on that layer reached.

   Only a sweep a landed fix commit named counts, so a round named here is one
   whose sweep was carried out and survived. A round enters `:history` once its
   warden rules, fixer or not — so a sweep ordered in a round whose fixer
   declined, or that ran no fix stage at all, is in the history and was never
   carried out. One that answered absent swept nothing and is skipped too, so
   nothing here mistakes a refusal for a sweep that failed."
  [history]
  (let [root   (class-roots history)
        key-of #(root (or (:class-of %) (:handle %) (:id %)))]
    (assoc (reduce (fn [acc round]
                     (let [repaired (into #{} (mapcat repaired-ids) (:fixes round))]
                       (reduce (fn [a f]
                                 (if (and (:sweep f)
                                          (contains? repaired (or (:handle f) (:id f)))
                                          (not (contains? fixer-close-authorities (:authority f))))
                                   (-> a
                                       (update-in [:swept (key-of f)] (fnil conj [])
                                                  {:round (:iter round) :handle (or (:handle f) (:id f))})
                                       (update-in [:by-repair [(:iter round) (:owner-layer f)]]
                                                  (fnil conj #{}) (key-of f)))
                                   a))
                               acc
                               (:findings round))))
                   {:swept {} :by-repair {}}
                   history)
           :root root
           :key-of key-of)))

(defn- class-keys
  "The swept classes `f` belongs to, by `swept-classes`: its own class key, the
   key its handle roots to, and every class the swept repair that made it
   reached on its owner layer."
  [{:keys [root key-of by-repair]} f]
  (let [n (:introduced-by-round f)]
    (into (hash-set (key-of f) (root (or (:handle f) (:id f))))
          (when n (get by-repair [n (:owner-layer f)])))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  with-sweep-memory
  "Mark each finding whose class a fixer has ALREADY swept in this run, with the
   rounds it was swept in.

   A sweep that comes back is evidence about the REMEDY rather than about the
   search. Enumerating a class one instance at a time is what a returning class
   has already disproved, and the fixer is the one reader who could act on that
   and the only one never told: `:history` reaches the reviewer through
   `with-fix-memory` and stops there.

   A finding is matched to a swept class three ways, because a class comes back
   in three shapes:
   - under the same HANDLE — the warden ruled it `same_as` a swept finding;
   - under a CLASS LINK — `:class-of`, from the warden's `sibling_of`: a
     different defect of a class already swept, which `same_as` must not weld
     to it. Keyed on handle alone, every such sibling arrived fresh and its
     fixer was told to enumerate again, while the warden wrote the
     derive-from-the-source remedy into `because` as prose;
   - by REPAIR — introduced by round N, on an owner layer where round N landed
     a swept fix. A swept repair that wrote a new defect is that sweep's class
     coming back whatever the warden calls it, and its identity calls on one
     such class drifted sibling, sibling, same over three rounds; this one
     needs no judgement, so it carries the swept rounds of every class that
     round's fix on that layer repaired.

   Which sweeps count is `swept-classes`'s rule."
  [findings history]
  (let [classes (swept-classes history)]
    (mapv (fn [f]
            (let [rounds (->> (class-keys classes f)
                              (mapcat #(get-in classes [:swept %]))
                              (map :round)
                              distinct
                              sort)]
              (if (seq rounds)
                (assoc f :swept-before (vec rounds))
                f)))
          findings)))

(def ^:private not-a-member
  "The authorities a close says the finding was never a defect of this code, so
   it is no member of the class it was linked to."
  #{"false-positive" absent-at-head "refuted-at-head" "duplicate"})

(defn ^{:malli/schema [:=> [:cat :any :any] [:maybe :map]]}
  repair-history
  "The repair history `f` completes, or nil: `{:class <key> :members [handles]}`
   when `loop/class-history-members` other members of a class it belongs to
   were swept and landed in `history`, and `{:made-by-repair-of <handle>}` when the repair that
   made `f` was the repair of a defect a repair made — on the same layer, since
   one round repairs every layer.

   Asked only of a finding that carries a class link or a made-by mark. Those
   are the warden's own readings of where it came from; a finding with neither
   has no history this could count."
  [f history]
  (when (or (:class-of f) (:introduced-by-round f))
    (let [classes (swept-classes history)
          own     (or (:handle f) (:id f))
          lasts   (last-rulings history)
          closed? #(let [r (get lasts %)]
                     (and (= :closed (:disposition r))
                          (contains? not-a-member (some-> (:authority r) name))))
          [k members] (->> (class-keys classes f)
                           (map (fn [k] [k (->> (get-in classes [:swept k])
                                                (map :handle)
                                                (remove #{own})
                                                (remove closed?)
                                                distinct
                                                vec)]))
                           (sort-by (comp - count second))
                           first)
          round   (when-let [n (:introduced-by-round f)]
                    (some #(when (= n (:iter %)) %) history))
          landed  (into #{} (mapcat repaired-ids) (:fixes round))
          chain   (some (fn [g]
                          (let [h (or (:handle g) (:id g))]
                            (when (and (:introduced-by-round g)
                                       (= (:owner-layer g) (:owner-layer f))
                                       (contains? landed h))
                              h)))
                        (:findings round))]
      (cond
        (>= (count members) loop/class-history-members) {:class k :members members}
        chain                                       {:made-by-repair-of chain}))))

(defn- history-sentence
  [{:keys [class members made-by-repair-of]}]
  (if made-by-repair-of
    (str "repair history: made by the repair of " made-by-repair-of
         ", itself a defect a repair made.")
    (str "repair history: the class of " class " has " (count members)
         " earlier swept members (" (str/join ", " members) ").")))

(def escalated-park
  "The sentence `with-repair-history` closes an escalated finding's `because` with: the
   warden's count, not a reading of the code. A design verdict that classifies the finding
   as implementation has read the code and answered it the other way."
  "A design question, not one more repair.")

(defn ^{:malli/schema [:=> [:cat :any :any] :map]}
  with-repair-history
  "Escalate every `fix` or `park` ruling whose `repair-history` is met:
   `{:findings ruled :escalated [sentences]}`, each escalated finding parked with
   the history in `:repair-history` and said in `because`, and one sentence per
   escalated finding for the round's reason.

   A class that keeps coming back under sweeps is one the design keeps
   producing, and another fixer only enumerates it again. Counted here rather
   than by the warden, whose rulings are what the count is about: it reads the
   count as a question about the disposition in front of it, and a `fix` it has
   already chosen answers that question for it."
  [ruled history]
  (let [out (mapv (fn [f]
                    (if-let [h (and (contains? #{:fix :park} (:disposition f))
                                    (repair-history f history))]
                      (assoc f
                             :disposition :park
                             :repair-history h
                             :because (str/join " " (remove str/blank?
                                                            [(:because f) (str "Its " (history-sentence h))
                                                             escalated-park])))
                      f))
                  ruled)]
    {:findings  out
     :escalated (into [] (comp (filter :repair-history)
                               (map #(str "Escalated " (or (:handle %) (:id %)) " on its "
                                          (history-sentence (:repair-history %)))))
                      out)}))

(defn- owned-by
  "The label of the layer a finding is worked under: its `owner-layer` where
   that names a layer of this stack, and the top layer otherwise — the same
   assign-to-highest rule the warden is told to use for a composition defect,
   applied to an answer that named nothing usable. Every label is nil on an
   unlayered branch, which is the one place a defect can live there.

   One rule for the work and for the decisions, because both are read by the
   same fixer. Two would put a settled finding in front of a layer whose fixer
   never runs while the code it is about is handed to one that is never told."
  [known top f]
  (let [o (:owner-layer f)]
    (if (contains? known o) o top)))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  fix-plan
  "Findings the warden dispositioned :fix, grouped by the layer that OWNS them,
   ordered bottom→top.

   Bottom-up is what makes the fixes cheap rather than what makes them correct:
   landing a fix on a lower layer rewrites every layer above it, so doing the
   lower one first means the upper fixer works against code that will not move
   under it again this round. That holds in the conflict case too, because
   `run-fix-stage` puts a conflicting fix back: either the lower fix is in and
   the layers above were rebased onto it before their fixers started, or it is
   gone and they never moved.

   A finding whose owner_layer names no layer of this stack falls to the top
   layer — the same assign-to-highest rule the warden is told to use for a
   composition defect, applied to an answer that named nothing usable."
  [stack findings]
  (let [to-fix (filter #(= :fix (:disposition %)) findings)]
    (if (empty? stack)
      (if (seq to-fix) [{:label nil :layer nil :findings (vec to-fix)}] [])
      (let [labels (mapv layer-label stack)
            known  (set labels)
            top    (last labels)
            by     (group-by #(owned-by known top %) to-fix)]
        (into []
              (keep (fn [layer]
                      (when-let [fs (seq (get by (layer-label layer)))]
                        {:label (layer-label layer) :layer layer :findings (vec fs)})))
              stack)))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  settled-by-layer
  "What the run has already SETTLED, keyed by the layer whose fixer would meet
   it — `rounds` is each round's findings, oldest first, THIS round's included.

   The fixer of a layer is the reader that can undo a decision without knowing
   there was one, so it is shown what the warden settled about the same code and
   held back from the plan; `prompts/settled-block` renders it and argues why.

   This round's rulings are the point, not a bonus. The warden rules and the
   fixers run inside one round, so the deviation a fixer is about to walk into
   is most often one decided minutes earlier — `:history` gains the round only
   after the fixes land, which is why the caller conjoins the live findings on
   exactly as `record-statuses!` does.

   Attributed by `owned-by`, the rule `fix-plan` routes work with, so what a
   fixer is handed and what it is told to leave come off one map of the stack.
   Every finding lands under nil on an unlayered branch, which is where the flat
   plan's single entry looks for it.

   Latest ruling per finding, via `latest-rulings`: a round that reverses an
   earlier decision has decided, and a fixer told to honour the decision that
   was reversed would be honouring nothing."
  [stack rounds]
  (let [known (set (mapv layer-label stack))
        top   (last (mapv layer-label stack))]
    (->> (latest-rulings rounds)
         (filter settled?)
         (map #(-> (select-keys % [:title :disposition :authority :of :because
                                   :file :line-start :line-end :owner-layer])
                   (assoc :id (or (:handle %) (:id %)))))
         (group-by #(owned-by known top %)))))

(def ^:private unrepaired-re
  "One line of a fixer's final message answering a finding it was handed — see
   `prompts/fix-prompt` for the wording it is asked to write. Leading list
   markers and backticks are tolerated, because a model that writes the line
   inside a bullet or a code span has still answered."
  #"(?m)^[^\S\n]*(?:[-*>•][^\S\n]*)?`?UNREPAIRED`?[^\S\n]+`?([^\s`]+)`?[^\S\n]+(absent|belongs-in|disputes|refuted|partial|residual)\b(.*)$")

(defn- answer
  "One parsed UNREPAIRED line as `{:kind … :evidence …}`, `:where` on an absent
   or refuted answer and `:file` on a belongs-in one. An answer missing the part
   its kind stands on is read as `:disputes` — an absent or refuted claim
   without a `file:line` is an assertion nobody can check, a belongs-in naming
   no file routes nowhere, and a partial or residual that does not say what was
   left hands the next reader nothing to rule on, so each falls to the reading
   that puts it in front of a person."
  [kind rest]
  (let [evidence (str/trim (str/replace (str rest) #"^[\s:—–-]+" ""))]
    (case kind
      ("absent" "refuted")
      (if-let [[_ where] (re-find #"^`?([^\s`]+?:\d+)" evidence)]
        {:kind (keyword kind) :where where :evidence evidence}
        {:kind :disputes :evidence evidence})

      "belongs-in"
      (if-let [[_ file] (re-find #"^`?([^\s`,;]+?)`?(?::\d+)?(?:[\s,;:—–]|$)" evidence)]
        {:kind :belongs-in :file file :evidence evidence}
        {:kind :disputes :evidence evidence})

      ("partial" "residual")
      (if (str/blank? evidence)
        {:kind :disputes :evidence evidence}
        {:kind (keyword kind) :evidence evidence})

      {:kind :disputes :evidence evidence})))

(defn ^{:malli/schema [:=> [:cat :any :any [:? [:or :keyword :map]]] :map]}
  fixer-answers
  "What a fixer said about each finding it was handed, keyed by the handed id:

     :absent     the defect is not in the code at its head; `:where` shows it
     :refuted    the finding is false; `:where` shows it, and an edit the fixer
                 made anyway is hardening, not a repair
     :belongs-in the repair is in `:file`, which it may not edit
     :partial    it made less than the remedy asked for; `:evidence` is the
                 part it refused and why
     :residual   it left part of the repair undone; `:evidence` says what
     :disputes   the finding is wrong or not this branch's

   Each is a different fact about the branch and the fix stage acts on each
   differently — absent and refuted settle the finding, belongs-in hands it to
   the layer that may make it, partial and residual keep it owed for the next
   warden to rule on, and only a dispute on an untouched tree is a decision a
   person reads.

   Every handed id gets an answer. One the fixer gave no line for is `silent`,
   a kind or a whole answer: `:disputes` (the default) on a tree the fixer left
   unchanged, where an unexplained refusal is exactly what that status is for
   and reading silence as anything else would settle or move a finding on
   nobody's word; where its edit landed, whatever `landed-silence` says. The
   first line naming an id wins."
  ([text ids] (fixer-answers text ids :disputes))
  ([text ids silent]
   (let [parsed (reduce (fn [m [_ id kind rest]]
                          (if (contains? m id) m (assoc m id (answer kind rest))))
                        {}
                        (re-seq unrepaired-re (str text)))
         silent (if (map? silent) silent {:kind silent})]
     (into {} (map (fn [id] [id (get parsed id silent)])) ids))))

(def ^:private unrepaired-any-re
  "Any UNREPAIRED line, `UNREPAIRED none` included: the mark of an account that
   answered the question at all."
  #"(?m)^[^\S\n]*(?:[-*>•][^\S\n]*)?`?UNREPAIRED`?[^\S\n]+\S")

(defn ^{:malli/schema [:=> [:cat :any :any] :map]}
  landed-silence
  "The answer for a handed id a fixer whose edit landed gave no line for.

   `:repaired` only from an account that answered the question — one with an
   UNREPAIRED line, `UNREPAIRED none` being the line for nothing left. A fixer
   is told to answer only what it left, and silence everywhere is
   indistinguishable from a fixer that never read the instruction: one wrote a
   narrower remedy up in prose, wrote no line, and had the finding counted
   repaired until a reviewer found the limit two rounds later. Such an account
   leaves the finding `:residual`, owed to the next warden, who reads the
   account.

   A fixer killed on its budget is `:residual` whatever it wrote: the kill
   commits the tree mid-repair, with whatever the fixer was doing to it at that
   moment, and nobody has said which of its findings that tree repairs."
  [text timed-out?]
  (cond
    timed-out?
    {:kind :residual
     :evidence "the fixer was killed on its budget before it answered; its tree was landed as it stood"}

    (re-find unrepaired-any-re (str text))
    {:kind :repaired}

    :else
    {:kind :residual
     :evidence "the fixer's account has no UNREPAIRED line, not even `UNREPAIRED none`, so it never said this was finished"}))

(def ^:private also-fixed-re
  #"(?m)^[^\S\n]*(?:[-*>•][^\S\n]*)?`?ALSO-FIXED`?[^\S\n]+`?([^\s`]+?)`?[^\S\n]+`?(repair|branch)`?\b(.*)$")

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  fixer-also-fixed
  "The ALSO-FIXED lines of a fixer's final message — defects it repaired that it
   was not handed — as `{:where :made-by-repair? :evidence}` in the order
   written. `:made-by-repair?` is the fixer's word that an edit earlier in this
   run caused it, which is what `verdict/settled-the-loop-made` counts."
  [text]
  (mapv (fn [[_ where cause rest]]
          {:where where
           :made-by-repair? (= "repair" cause)
           :evidence (str/trim (str/replace (str rest) #"^[\s:—–-]+" ""))})
        (re-seq also-fixed-re (str text))))

(def ^:private sibling-re
  "A SIBLING line of a fixer's final message: open work at a place it was not
   handed and did not repair — see `prompts/fix-prompt`."
  #"(?m)^[^\S\n]*(?:[-*>•][^\S\n]*)?`?SIBLING`?[^\S\n]+`?([^\s`]+?)`?(?:[^\S\n]+(.*))?$")

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  fixer-siblings
  "The SIBLING lines of a fixer's final message, as `{:where :evidence}` in the
   order written. Data rather than prose, because prose is what an account
   excerpt cuts, and a named sibling cut from the middle of a section reached no
   warden in six runs running."
  [text]
  (mapv (fn [[_ where rest]]
          {:where where
           :evidence (str/trim (str/replace (str rest) #"^[\s:—–-]+" ""))})
        (re-seq sibling-re (str text))))

(defn- handed-invariants
  "The design invariants finding `f` was handed under, as `citation-text`
   spells them: the claim its `:contradicts` names, and every claim a quoted
   span of the warden's `because` cites — see `cites?`."
  [f inv]
  (cond-> (into #{}
                (comp (keep #(cites? inv %)) (map citation-text))
                (quoted-spans (citation-text (:because f))))
    (:contradicts f) (conj (citation-text (:contradicts f)))))

(defn ^{:malli/schema [:=> [:cat :any :any :any :any :any] :any]}
  own-regressions
  "`answers` with each SIBLING a fixer named of its OWN repair read as the
   residual of the finding it was handed — `siblings` as `fixer-siblings` gives
   them, `edited` the files its landed edit touched.

   A sibling is the fixer's own when it sits in a file that edit touched and
   cites an invariant one of `findings` was handed under: the repair broke the
   rule it was sent to keep, in a file it was free to edit. Filed as a sibling,
   that regression reached nobody but the next round's reviewer, who had to find
   it again; as a residual it keeps the finding it came from open and in front
   of the next warden, and out of the repairs counted this round.

   Only a finding the fixer left unanswered is read this way. An answer it
   wrote is its word on that finding and is kept."
  [answers siblings edited findings design]
  (let [inv    (design-invariants design)
        edited (set edited)
        hid    (fn [f] (or (:handle f) (:id f)))
        held   (keep (fn [f] (let [is (handed-invariants f inv)]
                               (when (seq is) [(hid f) is])))
                     findings)
        cited  (fn [{:keys [evidence]} is]
                 (let [ev (citation-text evidence)]
                   (or (some #(str/includes? ev %) is)
                       (some #(when-let [c (cites? inv %)] (is (citation-text c)))
                             (quoted-spans ev)))))]
    (reduce (fn [answers {:keys [where evidence] :as s}]
              (let [file (str/replace (str where) #":\d+(?:-\d+)?$" "")
                    id   (when (contains? edited file)
                           (some (fn [[id is]]
                                   (when (and (cited s is)
                                              (= :repaired (:kind (get answers id))))
                                     id))
                                 held))]
                (if id
                  (assoc answers id {:kind :residual
                                     :evidence (str "the repair's own regression, named as a SIBLING at "
                                                    where ": " evidence)})
                  answers)))
            answers
            siblings)))

(def ^:private verified-re
  #"(?m)^[^\S\n]*(?:[-*>•][^\S\n]*)?`?VERIFIED`?:?[^\S\n]+(.*)$")

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  fixer-verified
  "What a fixer says it ran to check its own repair, from its VERIFIED line:
   `{:ran? false :what …}` for `VERIFIED nothing — …`, `{:ran? true :what …}`
   for any other VERIFIED line, and `{:ran? false :stated? false}` when it wrote
   no such line. A stated line is a run whatever word opens it (`VERIFIED red
   on the pre-repair copy, green after`): only `nothing` says it was not. A
   repair nobody ran reads like a REPL-checked one on every other
   field of its row, so silence is unverified rather than unknown."
  [text]
  (if-let [[_ line] (re-find verified-re (str text))]
    (let [[_ opener rest] (re-find #"^`?(nothing\b|ran\b)?`?(.*)$" (str/trim line))]
      {:ran? (not= "nothing" opener)
       :what (str/trim (str/replace (str rest) #"^[\s:—–-]+" ""))})
    {:ran? false :stated? false}))

(defn- absent-ruling
  "The ruling a finding is settled on when the fixer handed it on layer `label`
   answered that it is already absent at its head, or that it was never true
   there: a close on that authority, with the fixer's evidence as the reason. A
   close and not a decline, because a decline keeps a defect the branch is
   shipping and this one says the branch does not have it. A refuted finding is
   a false positive, and it is not counted as a repair even where the fixer
   edited for it.

   An absent finding reported from a layer BELOW `label` is not closed: the
   reporting layer's tip holds it by the stack's cut, and `label` is where it is
   gone. That is a broken intermediate, settled as a `deviation` of the
   reporter's claim (`claims` by label) that `label` remedies. A close there was
   contradicted by the next reviewer of the lower layer, whose re-raise then
   cost a second warden ruling; a deviation is what that layer is shown as
   already ruled against it.

   It is the fixer's word until the round after reads the code: a reviewer that
   raises the finding again there overrides it, as any later ruling does."
  [label {:keys [from-layer]} {:keys [kind evidence]} below? claims]
  (let [on (str "the fixer on " (or label "the branch"))]
    (cond
      (= :refuted kind)
      {:disposition :closed
       :authority   "refuted-at-head"
       :because     (str on " refuted it, a false positive at its head: " evidence)}

      below?
      {:disposition :deviation :kind :broken-intermediate
       :owner-layer label
       :of          (or (get claims from-layer) from-layer)
       :because     (str on " found it already absent at its head, above " from-layer
                         ", whose tip holds it by the stack's cut: " evidence)}

      :else
      {:disposition :closed
       :authority   absent-at-head
       :because     (str on " found it already absent at its head: " evidence)})))

(defn- answered
  "What a fixer's `answers` (see `fixer-answers`) do to the `findings` it was
   handed on layer `label`, whether or not its edit `landed?`:

     :by-fate  the findings grouped by what becomes of them — :repaired,
               :absent, :refuted, :rerouted, :partial, :residual, :disputed
     :revised  per id, what is merged onto the round's copy of the finding: the
               closing ruling of an absent or refuted one, the new owner of a
               rerouted one
     :moved    the rerouted findings, carrying their new owner and reason
     :scoped   per id, the file a belongs-in answer named

   One reading for both outcomes of a launch. Read on the unchanged tree alone,
   a fixer that landed anything had every answer it gave dropped and every
   finding it was handed counted repaired — an admitted residual, a refused
   half-remedy, a finding it showed was absent all filed as fixes.

   A partial or residual answer is a fact about a landed edit; on a tree the
   fixer left unchanged nothing was partly done, so it is a dispute there. A
   belongs-in counts only where the file sits on a layer ABOVE this one: a file
   at or below it is one this fixer was free to edit, and naming it instead is a
   refusal like any other."
  [{:keys [cwd ctx stack label findings answers landed?]}]
  (let [hid     (fn [f] (or (:handle f) (:id f)))
        settled-before (into #{}
                             (comp (mapcat :findings)
                                   (filter #(contains? fixer-close-authorities (:authority %)))
                                   (map hid))
                             (:history ctx))
        height  (into {} (map-indexed (fn [k l] [(layer-label l) k])) stack)
        claims  (into {} (map (juxt :label :claim)) (:toc ctx))
        owner   (fn [{:keys [kind file]}]
                  (when (= :belongs-in kind)
                    (let [to (placed-on cwd (:toc ctx) nil file)]
                      (when (and to (height label)
                                 (> (get height to -1) (height label)))
                        to))))
        fate    (fn [f]
                  (let [{:keys [kind] :as a} (get answers (hid f))]
                    (cond
                      (= :repaired kind)                                :repaired
                      (and (#{:absent :refuted} kind)
                           (not (contains? settled-before (hid f))))    kind
                      (owner a)                                         :rerouted
                      (and landed? (#{:partial :residual} kind))        kind
                      :else                                             :disputed)))
        by-fate (group-by fate findings)
        moved   (mapv (fn [f]
                        (let [{:keys [file evidence] :as a} (get answers (hid f))
                              to (owner a)]
                          (assoc f
                                 :owner-layer to
                                 :because (str/join
                                           " — "
                                           (remove str/blank?
                                                   [(:because f)
                                                    (str "the fixer on " label
                                                         " answered that the repair belongs in "
                                                         file ", which " to " touches: "
                                                         evidence)])))))
                      (:rerouted by-fate))]
    {:by-fate by-fate
     :moved   moved
     :revised (into {}
                    (concat
                     (for [f (concat (:absent by-fate) (:refuted by-fate))]
                       [(hid f) (absent-ruling label f (get answers (hid f))
                                               (< (get height (:from-layer f) Long/MAX_VALUE)
                                                  (get height label -1))
                                               claims)])
                     (for [f moved]
                       [(hid f) (select-keys f [:owner-layer :because])])))
     :scoped  (into {}
                    (keep (fn [[id a]]
                            (when (= :belongs-in (:kind a)) [id (:file a)])))
                    answers)}))

(defn- answer-fields
  "`row` — a fix stage row for one fixer — with what its answers settled, under
   one key per fate. Absent and refuted carry the ruling each was closed on,
   because a report rebuilt from its phases has no other copy; partial and
   residual carry the fixer's words, which are what the next warden rules on."
  [row answers {:keys [by-fate revised moved]}]
  (let [hid  (fn [f] (or (:handle f) (:id f)))
        said (fn [fs] (mapv (fn [f] {:id (hid f) :evidence (:evidence (get answers (hid f)))}) fs))]
    (cond-> row
      (seq (:absent by-fate))
      (assoc :absent (mapv #(assoc (get revised (hid %)) :id (hid %)) (:absent by-fate)))
      (seq (:refuted by-fate))
      (assoc :refuted (mapv #(assoc (get revised (hid %)) :id (hid %)) (:refuted by-fate)))
      (seq moved)
      (assoc :rerouted (mapv (fn [f] {:id (hid f) :to (:owner-layer f)}) moved))
      (seq (:partial by-fate))  (assoc :partial (said (:partial by-fate)))
      (seq (:residual by-fate)) (assoc :residual (said (:residual by-fate)))
      (seq (:disputed by-fate)) (assoc :disputed (mapv hid (:disputed by-fate))))))

(defn- with-fixer-answers
  "`acc` with a fixer's answers applied: the round's copy of each finding
   revised as `answered` says, and — where the fixer `argued?` — every finding
   it disputed, or on a landed edit left partial or residual, carried to the
   next warden under `[:carry :fixer-declines label]`.

   Into :carry, the only thing a round hands the next one. Such a finding stays
   at :fix, so without this the fixer's words reach the loop's report and no reader —
   not the warden that could settle it, not the fixer that would otherwise have
   to rediscover it. A residual is open work on the layer, and handing it to the
   next warden as a ruling it owes is what keeps the layer owed rather than
   waiting for a reviewer to happen on it again.

   `commit` is the landed edit's, nil on an unchanged tree: it is what tells the
   next warden that these findings sit beside a repair rather than in front of
   a fixer that changed nothing."
  [acc {:keys [label iter findings answers argued? reason commit]}
   {:keys [by-fate revised scoped]}]
  (let [hid  (fn [f] (or (:handle f) (:id f)))
        open (concat (:disputed by-fate) (:partial by-fate) (:residual by-fate))]
    (cond-> (update acc :findings
                    (partial mapv (fn [f]
                                    (let [k (hid f)]
                                      (cond-> (merge f (get revised k))
                                        (scoped k) (assoc :belongs-in (scoped k)))))))
      (and argued? (seq open))
      (assoc-in [:carry :fixer-declines label]
                (cond-> {:layer label
                         :since iter
                         :reason reason
                         ;; Named by handle where the warden gave one, exactly
                         ;; as :handed is, so the carry and the report row
                         ;; point at one finding rather than at two spellings
                         ;; of it a round apart.
                         :findings (mapv (fn [f]
                                           (let [{:keys [kind evidence]} (get answers (hid f))]
                                             (cond-> {:id (hid f) :title (:title f)}
                                               (#{:partial :residual} kind)
                                               (assoc :answer kind :evidence evidence))))
                                         open)}
                  commit (assoc :commit commit))))))

(defn ^{:malli/schema [:=> [:cat :any :any :int :any :any] :any]}
  plan-with-rerouted
  "`plan` with `findings` added to the entry for layer `to`, which sits above
   entry `i` — onto that entry where the plan already holds one after `i`, and
   otherwise as a new entry at `to`'s place in `stack` order.

   The fix stage runs its plan bottom→top and a fixer may not edit a file a
   higher layer touches, so a repair it names in such a file is owed of a layer
   the stage has not reached yet. Adding it to the plan while the stage runs is
   what gets that layer's fixer launched this round; left for the next round,
   the finding is re-raised at the lower head, where it is still true, and
   routed back to the fixer that could not make it."
  [plan stack i to findings]
  (let [at    (into {} (map-indexed (fn [k l] [(layer-label l) k])) stack)
        later (subvec (vec plan) (inc i))
        j     (first (keep-indexed #(when (= to (:label %2)) %1) later))]
    (if j
      (into (subvec (vec plan) 0 (inc i))
            (update-in later [j :findings] (fnil into []) findings))
      (let [layer (first (filter #(= to (layer-label %)) stack))
            k     (or (first (keep-indexed #(when (> (get at (:label %2) -1) (at to)) %1) later))
                      (count later))]
        (-> (subvec (vec plan) 0 (inc i))
            (into (subvec later 0 k))
            (conj {:label to :layer layer :findings (vec findings)})
            (into (subvec later k)))))))

(defn ^{:malli/schema [:=> [:cat :any :any] :string]}
  layer-fixer-session
  "A stable claude session id per layer, derived from the run's own id so it is
   the same across rounds without being carried in mutable state.

   One session per LAYER, never one across layers: a fixer resumed across layers
   would carry one layer's context into another, which is exactly the boundary
   the stack exists to keep."
  [impl-session-id label]
  (str (java.util.UUID/nameUUIDFromBytes
        (.getBytes (str impl-session-id "|" label) "UTF-8"))))

(defn- record-launch
  "`ctx` with one fixer launch entered in the run's launch record, and the
   findings it was handed stamped with whether it ran.

   The record is `:carry :fixer-launches`: per layer label, every launch the fix
   stage has made on it this run, oldest first, as `{:round :handed :ran?}` plus
   the `:exit-code` of one that did not run. It is the one account of whether a
   fixer ran on a layer, written at launch by the only thing that launches
   fixers. The outcome lists (`:fixes`, `:rolled-back`, `:declined`,
   `:launch-failed`) say what a launch PRODUCED; each holds only some of the
   launches that ran, so a reader asking whether one ran at all reconstructs the
   answer from them and misses whichever list it did not read.

   Never pruned. A session once opened stays opened whatever later becomes of
   the findings it was opened for — which is why this is not one of the
   channels `carried-while-open` trims.

   The stamp, `:fixer-ran?` on each handed finding, is the same fact filed per
   finding, because a finding is all the give-up counter is handed; see
   `repair-attempted?`. Keyed by handle-or-id, as `:handed` is."
  [ctx label handed ran? exit-code]
  (let [ids (set handed)]
    (-> ctx
        (update-in [:carry :fixer-launches label] (fnil conj [])
                   (cond-> {:round (:iter ctx) :handed handed :ran? ran?}
                     (and (not ran?) (some? exit-code)) (assoc :exit-code exit-code)))
        (update :findings
                (partial mapv #(cond-> %
                                 (contains? ids (or (:handle %) (:id %)))
                                 (assoc :fixer-ran? ran?)))))))

(defn- session-opened?
  "Has a fixer on this layer opened its claude session this run? Its next launch
   resumes that session only then, and records a new one otherwise.

   This is a question about claude's session store, not about what the last
   fixer produced: `--session-id` is refused for an id claude already holds and
   `--resume` for one it has never seen, and either refusal kills the launch
   before a turn. So it is read off the launch record, where every launch that
   ran is entered whatever came of it — a landed repair, one the stack rolled
   back, an argued refusal, a silent one, a fixer the budget killed. Read off
   the outcome lists instead, a layer is re-issued an id claude already holds
   whenever its last fixer's outcome is one the reader skipped or one that was
   pruned when its findings settled, and every launch after that dies at the
   door.

   So a fixer the budget killed with nothing written RESUMES, carrying the lap
   the kill cut short into its next launch. That is the price of one session per
   layer: the only other launch on the same id is one that does not start.

   A launch that took no turn is not counted as having opened anything. If it
   did, the next launch is refused, and that refusal is a launch failure like
   any other, bounded by `launch-failure-limit`."
  [launches label]
  (boolean (some :ran? (get launches label))))

(def ^:private launch-failure-limit
  "How many launches in a row on one layer may produce no running fixer before
   the run stops over it, on `:fix-launch-failed`.

   Needed because the give-up counter does not count such a launch — nothing
   was tried, and `repair-attempted?` says so — so a layer whose fixer never
   starts would otherwise be dispatched to in every round the rest of the stack
   lands a repair in, with nothing to end the run over it. Two, because one can
   be the machinery failing once, and the next launch is how anyone finds out;
   two in a row on one layer is the machinery failing the same way, and a third
   would spend a whole round learning it again."
  2)

(defn- unlaunchable
  "The labels in `plan` whose last `launch-failure-limit` launches all failed to
   start — the layers this machinery has shown it cannot put a fixer on."
  [launches plan]
  (into []
        (comp (map :label)
              (filter (fn [label]
                        (<= launch-failure-limit
                            (count (take-while (complement :ran?)
                                               (rseq (vec (get launches label)))))))))
        plan))

(defn- with-working-copy-restored
  "Run `f`, and whatever happens put the working copy back on top of `stack`
   before returning or before the failure propagates.

   The invariant this defends is that the fix stage never hands back a working
   copy parked mid-stack WITHOUT SAYING SO. A fix inserts onto its own layer, so
   a plan that dies part-way through — a layer that will not position, a fixer
   that blows its budget — leaves `@` somewhere inside the stack, and from there
   `<base>..@` no longer spans the branch. The next run would then review a
   truncated stack without ever saying so.

   A drift stop is the one exit that leaves the working copy where it is, and it
   is not a failure: somebody else moved the tree, so moving it again is either
   refused (a stale copy) or lands on top of whatever they did. Its `:drift`
   record says where it was left — see `drift-stop`.

   The restore is best-effort BECAUSE it runs on the failure path: a restore
   that also fails must not replace the diagnosis the caller is about to see."
  [cwd stack f]
  (try
    (f)
    (catch Throwable t
      (try (layers/restore-top! cwd stack) (catch Throwable _ nil))
      (throw t))))

(defn- handed-ids
  "The findings a fix row is about, named rather than counted — the warden's
   handle where it assigned one, else the reviewer's id."
  [findings]
  (mapv (fn [f] (or (:handle f) (:id f))) findings))

(def ^:private fix-budget-ceiling
  "The most wall clock one fixer launch may hold, however many findings it was
   handed.

   The scale below is per finding and the rounds above it are uncapped, so
   without a ceiling one launch of one round can spend the budget of the whole
   stage: `nido.coordinator.lane.drive` gives a driven review stage 8h to hold
   however many rounds it takes, and the fix stage runs a fixer per layer inside
   each of them.

   Three times the loop's default, which is the whole of the measured range and
   then some: the one fixer known to have overrun was killed at 30m on its final
   verification lap, with its repairs written. Past here a fixer is not slow, it
   has hung — which is the failure a wall clock exists for."
  "90m")

(defn- budget-str
  "Milliseconds as `agent/parse-budget-ms` spells a duration: whole minutes where
   the figure is one, seconds otherwise.

   Seconds rather than a rounded minute, because `0m` is not a short budget. It
   parses, arms the kill timer at zero, and destroys the agent before it has read
   anything — so rounding a sub-minute budget down turns a test's `30s` into a
   launch that cannot succeed."
  [ms]
  (let [s (max 1 (quot ms 1000))]
    (if (zero? (mod s 60)) (str (quot s 60) "m") (str s "s"))))

(defn- fix-budget
  "The wall clock ONE fixer gets: the loop's per-launch budget for the lap it
   ends on, and that budget again for each finding it was handed.

   `:budget` is one wall for every agent a loop launches and it is calibrated on
   the cheapest of them. The fixer is the only one that both edits and verifies:
   on the run this is measured from, the warden answered in 34s and the design
   verdict in 5m, while the fixer was killed at 30m mid-`kaocha` on its final
   verification lap with both repairs already written. Rounds are deliberately
   uncapped, so the per-launch wall is the only cap the loop has and it was set
   by the stage that needs it least.

   Scaled by the findings handed rather than raised flat, because that is what
   sets a fixer's work: the repair, the ordered sweep and the account are per
   finding, while the verification lap it ends on is paid once whatever it was
   asked to do. `prompts/account-excerpt` sizes the other half of the same
   asymmetry the same way.

   Never below `budget` itself — a caller naming a longer wall for a slow project
   is asking for more everywhere, and a fixer given less than the reviewers that
   read for it is the defect this closes, upside down. And never a refusal: a
   budget `agent/parse-budget-ms` cannot read is handed on untouched, so the
   launch refuses it in the one place whose message names the caller."
  [budget handed]
  (if-let [base (let [b (agent/parse-budget-ms budget)] (when (int? b) b))]
    (-> (* base (inc (max 1 (long handed))))
        (min (launch/budget-ms! fix-budget-ceiling))
        (max base)
        budget-str)
    budget))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string] [:maybe :int] :string] :string]}
  fixer-log
  "Where one fixer's `suffix` log goes — per layer and per round, which is the
   granularity at which two of them can be told apart.

   The name is the ONLY record of which fixer wrote a file. A round on a layered
   branch launches one fixer per layer, and nothing in the run dir maps a claude
   session id back to the launch that made it: `layer-fixer-session` derives the
   id from the impl session and the label, and the impl session id is written
   nowhere the run dir can be read against. So lines that share a file with
   another fixer's cannot be attributed to a layer afterwards at all — not
   tediously, not at all."
  [run-id label iter suffix]
  (str (fs/path (cstate/run-dir run-id)
                (format "fix-%s-round-%d%s"
                        (pass/safe-label label)
                        (or iter 1)
                        suffix))))

(defn- unattempted-tail
  "The plan entries from `from` on, and every entry marked `:read-only` wherever
   it sits: layers a fixer was owed and never launched for, because the stage
   stopped before reaching them — on a conflict it could not roll back, or on the
   workspace moving under it — or because jj will not rewrite the layer
   (`layers/read-only`), whose row carries jj's reason as `:reason`.

   The one thing that recorded a skipped layer before this was the ABSENCE of
   its `fix-<layer>-round-N.err.log` from the run dir. In the report a finding
   the abort never reached was indistinguishable from one a fixer read and
   refused — the same `:disposition :fix` in the open list, and nothing else
   either way.

   `:handed` names what the layer was OWED — nothing was handed to a fixer that
   never ran. It keeps that name because `:fixes`, `:rolled-back` and this list
   are one account of every :fix ruling the round held, and they only read as one
   if the finding ids are under one key."
  [plan from]
  (into []
        (keep-indexed (fn [i {:keys [label findings read-only]}]
                        (when (or read-only (>= i from))
                          (cond-> {:layer label :handed (handed-ids findings)}
                            read-only (assoc :reason read-only)))))
        plan))

(defn- workspace-moved
  "How the working copy has left `pin`, the place the stage last held it — or
   nil while it has not.

   `{:stale? true :now nil}` when jj refuses the working copy as stale, asked
   first because that refusal fails the descent check too and is the one case
   whose remedy must be named — with `layers/staleness`'s `:since-op` and
   `:moved-by` beside it, because the loop's own fixers run no jj and the
   operation that rewrote the copy is somebody else's, nameable from nothing
   else the run keeps. `{:now <rev>}` when jj answers and `@` is no longer at or
   above `pin`. A nil `pin`, a round that could not pin, is still asked about
   staleness, which needs none.

   Asked at the top of the stage and again the moment each fixer returns. The
   stage holds the workspace for as long as its fixers take — 24 and 36 minutes
   on the branch whose working copy went stale under two consecutive runs, by
   operations that were not the loop's, since its fixers ran no jj at all."
  [cwd pin]
  (if-let [stale (layers/staleness cwd)]
    (merge {:stale? true :now nil} stale)
    (when (and pin (not (layers/descends-from? cwd pin)))
      {:now (layers/resolve-rev cwd "@")})))

(defn- fix-subject
  "The subject of the commit a fixer's repair lands as: `review-loop <run>: iter N fixes (<layer>)`,
   `<run>` the run id's first eight characters past its `review-` prefix. A branch carries the fix
   commits of every run that reviewed it, all numbering their rounds from 1, so without the run a
   reader of the log — a judge among them — takes another run's iter-1 commit for this one's."
  [run-id iter label]
  (let [id    (str/replace (str run-id) #"^review-" "")
        short (subs id 0 (min 8 (count id)))]
    (str "review-loop " short ": iter " iter " fixes"
         (when label (str " (" label ")")))))

(defn- save-fixer-patch!
  "Keep `wrote`, what a fixer left on the disk, as its `fix-<layer>-round-N.patch`
   in the run dir, and answer the path — nil when there is nothing to keep or it
   could not be written.

   Read before anything that can refuse it. The edits exist only as files
   until jj records them, and a working copy that went stale while the fixer
   ran refuses every jj command, `jj diff` included: a repair lost that way was
   re-derived by the next run, identically, in the same 19 turns.
   `layers/working-copy-patch` is the route that needs no jj.

   Written even when empty, so a missing file means the stage never got to
   look, not that the fixer wrote nothing."
  [wrote run-id label iter]
  (when wrote
    (let [path (fixer-log run-id label iter ".patch")]
      (try (fs/create-dirs (fs/parent (fs/absolutize path)))
           (spit path wrote)
           path
           (catch Throwable _ nil)))))

(defn- stranded-row
  "A fixer that ran and whose outcome the stage never settled: the workspace
   moved while it ran, or jj refused a step before its repair landed. Its
   repair is on no layer — the stage stopped before `land-fix!` returned — so
   `:patch` is the only copy of it the run keeps, and `:account` the only
   reading of it."
  [label handed patch result-text timed-out? wall]
  (cond-> {:layer label :handed handed}
    patch                                (assoc :patch patch)
    (not (str/blank? (str result-text))) (assoc :account (str result-text))
    timed-out?                           (assoc :timed-out? true :budget wall)))

(defn- recovery
  "What a person does about a drift stop, or nil when a re-run is the whole
   answer — the tree moved before any fixer ran, and jj still answers for it.

   The stale sentence leads because nothing else can run until it has. The
   warning that the update takes a stranded fixer's edits off the disk is
   measured on jj 0.45: it records them as a divergent copy of the working-copy
   commit and checks out the other copy, so the patch is the clean way back."
  [{:keys [stale?]} stranded]
  (let [{:keys [layer patch]} (first stranded)
        who (or layer "the branch")]
    (not-empty
     (str/join
      " "
      (remove nil?
              [(when stale?
                 (str "jj refuses this working copy as stale: another operation rewrote"
                      " its commit without updating its files. Run `jj workspace"
                      " update-stale` before anything else."))
               (when (seq stranded)
                 (str "The fixer on " who " had not committed its edits"
                      (if patch (str "; they are in " patch) ", and no copy of them could be read")
                      (when (and stale? patch) ", and the update takes them off the disk")
                      "."
                      (when (and stale? layer)
                        (str " The working copy is on " layer "'s fix, not the stack's top."))))])))))

(defn- drift-record
  "The `:drift` a stop records: the revisions, the staleness and the operations
   `workspace-moved` read, and `recover` when there is something to do."
  [reviewed-at moved recover]
  (cond-> (merge {:now (:now moved)} (select-keys moved [:since-op :moved-by]))
    reviewed-at     (assoc :reviewed-at reviewed-at)
    (:stale? moved) (assoc :stale? true)
    recover         (assoc :recover recover)))

(defn- drift-stop
  "Stop the stage on `:workspace-drifted` with what it has: whatever `acc` has
   landed, the plan from entry `from` on as never attempted, and a `:drift`
   record naming the revisions and, where there is something to do, what.

   Keeps the fixes already landed, as the conflict stop does — they are
   committed on their layers whatever moved the tree afterwards. The working
   copy is left where the move found it; see `with-working-copy-restored`."
  [acc reviewed-at moved plan from]
  (let [recover (recovery moved (:stranded acc))]
    (assoc acc :control :stop :status :workspace-drifted
           :drift (drift-record reviewed-at moved recover)
           :unattempted (unattempted-tail plan from))))

(defn- refused-repair
  "The record of a repair the stack would not take, as it stood BEFORE
   `layers/restore-op!` put it back.

   `:commit` and `:account` are what a LANDED fix keeps and this row used to
   throw away. The commit stays in the operation log after the restore, so its
   id is what recovers the edit itself; the account is the only reading of that
   edit anyone will get, and recovering one otherwise meant opening the agent's
   transcript. `:conflicted` is what the rebase collided with, which is where
   the layer order is wrong rather than the code."
  [label handed cid account conflicted]
  (cond-> {:layer label :handed handed :conflicted (vec conflicted)}
    (not (str/blank? (str cid)))     (assoc :commit cid)
    (not (str/blank? (str account))) (assoc :account (str account))))

(defn- refused-carry
  "What the NEXT round is handed about a refused repair: the row, the round it
   happened in, and the findings it was for.

   The channel a decline already had. A rolled-back repair leaves its finding at
   `:fix` and the code byte-identical, so without this the round after re-reads
   the same patch with nothing to say that a repair for it was written and
   refused — one did exactly that and returned `correct` on a P2.

   The findings are named by handle where the warden gave one, exactly as
   `:handed` is, so the carry and the report row point at one finding rather
   than at two spellings of it a round apart. `:handed` comes off for that
   reason: the titles and the sweep flag are what the next round's reviewer is
   shown, and the ids alone beside them would be the same list twice."
  [row iter findings]
  (assoc (dissoc row :handed)
         :since iter
         :findings (mapv (fn [f] {:id (or (:handle f) (:id f))
                                  :title (:title f)
                                  :sweep (boolean (:sweep f))})
                         findings)))

(defn- with-round-history
  "`ctx` with this round entered in `:history` when its warden ruled on anything,
   landed a fix, or settled a finding on a fixer's evidence that it is already
   absent or never true — the only channel that carries a round's account to the termination
   check and to the readers of the run's final value. A round that did none of
   these enters nothing, and one that did enters it however the plan ended: run
   through, stopped, or thrown out of part-way.

   A ruled round is entered whether or not a fixer ran, because the next round
   replaces `:findings`: left out, every ruling it held vanishes from
   `verdict/fold-rulings` rather than being read as decided. The round the
   read-once hold carries on from (see `run-warden-stage`) is the one that
   matters: a park ruled there is in no later round's findings, so the history
   is the only place the remainder can find it.

   Call it at most once per round: a second call enters the round twice."
  [ctx]
  (if (or (seq (:fixes ctx)) (some #(or (:absent %) (:refuted %)) (:declined ctx))
          (seq (get-in ctx [:warden :rulings])))
    (update ctx :history (fnil conj [])
            {:iter (:iter ctx)
             :fixes (:fixes ctx)
             :fixed-count (reduce + 0 (map :fixed-count (:fixes ctx)))
             :partial-landed (reduce + 0 (keep :partial-landed (:fixes ctx)))
             :findings (:findings ctx)
             ;; What the reviewers of THIS round read, so the next round can ask
             ;; whether these fixes reached the code. See `round-changed?`.
             :patch-hashes (:patch-hashes ctx)
             :warden (:warden ctx)})
    ctx))

(defn- with-round-carried
  "Run `f`, the fix plan, and let an ExceptionInfo out of it leave carrying
   `@!left` — the round as the plan last knew it — on its ex-data as `:ctx`.

   The engine ends a run on the round a terminal throw carries, and without one
   it has only the round as this stage received it: before any fixer ran. A
   plan that throws on its third layer after three fixers have each reported
   success is then published as `fix-attempts 0`, with the landed repair, the
   unsettled one and the layer never reached recorded nowhere. See
   `nido.review.loop/run-pipeline`.

   `!left` is written by the plan itself, each time a layer's outcome changes
   class — owed, launched and unsettled, landed, landed onto a conflict,
   declined, never started — so a throw between two of those points reports the
   first. What a throw carries is therefore only what the stage knew, and every
   layer after the one it stopped on is `:unattempted`."
  [!left f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (if-let [left @!left]
        (throw (ex-info (ex-message e) (assoc (ex-data e) :ctx (with-round-history left)) e))
        (throw e)))))

(defn- shell-tests
  "The command that runs `project`'s unit tests from a worktree of it with no REPL, or nil when
   none is known. nido's is its own verb, narrowed to the namespaces named, which runs the tree it
   is invoked in; any other project's is the argv its registry entry declares as :test-command. A
   declared project-command runs through the session's services, so it is no reach when those are
   down."
  [project]
  (if (= "nido" project)
    "bb nido:test :namespaces [<ns> …]"
    (let [tc (project/test-command project)]
      (when (vector? tc) (str/join " " tc)))))

(defn ^{:malli/schema [:=> [:cat :Path] :map]}
  session-repl
  "The nREPL serving the session whose worktree is `cwd`: `{:port n}` when the session's runtime
   recorded one and it answers, else `{:none <why>}` — carrying `:tests`, the shell command that
   runs the project's unit tests from this worktree (`shell-tests`), when one is known. Read from
   the registry, as the session's own briefing is, because a judge or fixer left to find a REPL
   itself finds none in a jj worktree — no `.nrepl-port`, and `--discover-ports` lists other
   checkouts — or trusts one serving another tree.

   One answer per run (`run-context` records it on the target), so a fixer and the verdict judge
   are told the same thing about where tests can run."
  [cwd]
  (try
    (if-let [{:keys [instance-id] :as s} (lifecycle/session-from-cwd cwd)]
      (let [port  (some-> instance-id state/read-session (get-in [:context :repl :port]))
            none  (fn [why]
                    (let [tests (try (shell-tests (:project s)) (catch Throwable _ nil))]
                      (cond-> {:none why} tests (assoc :tests tests))))]
        (cond
          (nil? port)              (none "the session provisions no nREPL, or is down")
          (proc/tcp-open? port)    {:port port}
          :else                    (none (str "the session's nREPL (port " port ") is not answering — the session is down"))))
      {:none "this worktree is no live nido session's"})
    (catch Throwable e {:none (str "the session registry could not be read: " (ex-message e))})))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  no-repl-line
  "What a launch is told when `session-repl` answered `{:none why}`: that no test runs over a
   REPL here, that a REPL found elsewhere is not one, and the shell command that runs the tests
   instead when the answer names one."
  [{why :none tests :tests}]
  (str "NO SESSION REPL: " why ", so no test runs over an nREPL here. Do not look\n"
       "for one, and never use another checkout's: it does not hold this tree.\n"
       (when tests
         (str "Run the unit tests from the shell in this worktree instead: `" tests "`.\n"))))

(defn- fixer-system-prompt
  "The live-session block a fixer is launched with: the session's services, or — when it has
   none to connect to — `no-repl-line` from the run's `repl` (`session-repl`), so a fixer and the
   verdict judge are told the same thing.

   A fixer's cwd is the WORKTREE, so the only nido guidance it can discover for
   itself is whatever the project ships at that root — and a project with a real
   CLAUDE.md there keeps it, by `agent-guidance/write!`'s own rule. The ports of
   the services this session is already running therefore reach the fixer
   through the system prompt or not at all, which is what this supplies.

   Never a precondition for running a fixer: an unreadable registry is a session with no
   services."
  [cwd repl]
  (or (try
        (when-let [{:keys [instance-id worktree]} (lifecycle/session-from-cwd cwd)]
          (some-> instance-id (launcher/live-services-prompt worktree)))
        (catch Throwable _ nil))
      (when (:none repl) (no-repl-line repl))))

(defn- tell-fix-progress!
  "Hand the report the fix phase's account so far — `account` is the round as
   `left!` last recorded it — and `fixing`, the fixer about to launch, or nil
   when none is.

   What an orphan keeps. The phase is otherwise folded once, when it finishes,
   so a run killed on its fourth fixer published `0 repairs dispatched` over
   three landed ones and named no layer its stop interrupted.

   Best-effort, like every display event: a repair must not fail because the
   event describing it could not be sent."
  [ctx account fixing]
  (when-let [emit (get-in ctx [:config :emit])]
    (try
      (emit (cond-> {:event :fix-progress
                     :iter  (:iter ctx)
                     :at    (str (java.time.Instant/now))
                     :ctx   (with-round-history account)}
              fixing (assoc :fixing fixing)))
      (catch Throwable _ nil))))

(defn- until-usage-limited
  "`f`, a fix plan's step, stopping the plan after the step whose fixer met the
   account's usage limit — `@!limited`, which the step sets — with the limit as
   `:usage-limit` and every later entry of `@!plan` unattempted.

   After the step rather than instead of it: the fixer may have written before
   the limit refused it, and what it wrote is settled the way any fixer's is. What
   is refused is the NEXT launch, which meets the same account. A step that
   already stopped the plan keeps its own stop."
  [!limited !plan f]
  (fn [acc [i :as step]]
    (let [r (f acc step)]
      (if-let [limit (and (not (reduced? r)) @!limited)]
        (reduced (assoc r :usage-limit limit :unattempted (unattempted-tail @!plan (inc i))))
        r))))

(defn- reduce-plan
  "`reduce` of `f` over the plan in `!plan`, each entry as `[i entry]`, reading
   the plan afresh before every step — so an entry `f` adds after the one it is
   on is reached this stage. Honours `reduced` as `reduce` does."
  [f init !plan]
  (loop [acc init i 0]
    (if (< i (count @!plan))
      (let [r (f acc [i (nth @!plan i)])]
        (if (reduced? r) @r (recur r (inc i))))
      acc)))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :any]]}
  escalation-repairs
  "The findings a round whose warden escalated still hands to fixers: those it ruled `fix` under
   a handle no park holds.

   An escalation is a question about the design, and the parks are what it asks; a `fix` ruling
   beside them is a defect the warden already judged repairable on its own. Left for the person,
   it reaches them merged into `still open` with the question, which is the one thing it is not.
   A `fix` under a handle a park still holds is the question's own subject, so it waits with it."
  [ctx]
  (let [parked (set (keys (get-in ctx [:carry :parks])))]
    (filterv #(and (= :fix (:disposition %))
                   (not (contains? parked (or (:handle %) (:id %)))))
             (:findings ctx))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  repair-before-escalate?
  "The diff loop's `run-loop` :repair-before-escalate? — whether an escalating round has any
   `escalation-repairs` to run before it ends."
  [ctx]
  (boolean (seq (escalation-repairs ctx))))

(defn- still-escalated
  "`ctx`, the end of an escalating round's repairs, ended as the escalation it ran under.

   A repair status the fix stage reached is about the repair, and the escalation outranks it: a
   fixer declining or timing out beside a design question leaves the question what the person is
   asked, with the fix rows in the report beside it. Two are about the BRANCH and stand, because
   nothing can be answered on it until they are cleared: conflict markers the repair left, and a
   working copy someone else moved. A usage limit stands too: it is about the account, and the
   person is asked nothing until it resets."
  [ctx]
  (if (#{:fix-conflicted :workspace-drifted :usage-limited} (:status ctx))
    ctx
    (assoc (dissoc ctx :status) :control :escalate)))

(declare fix-round)

(defn- run-fix-stage
  [ctx]
  (if (= :escalate (:control ctx))
    (still-escalated (fix-round ctx (escalation-repairs ctx)))
    (fix-round ctx (:findings ctx))))

(defn- fix-round
  "The fix stage over `to-fix`, the findings of `ctx` its plan is drawn from — every finding of
   the round, or on an escalating round only `escalation-repairs`."
  [ctx to-fix]
  (if (:dry-run? (:config ctx))
    (assoc ctx :control :stop :status :dry-run)
    (let [{:keys [cwd base run-id budget impl-session-id fixer-model]} (:config ctx)
          stack (session-stack cwd base)
          ;; Once per stage rather than per launch: every fixer in the round
          ;; stands in the same worktree, so the answer cannot differ between
          ;; them and the registry read is not worth repeating.
          sys-prompt (fixer-system-prompt cwd (or (:repl (:config ctx)) (session-repl cwd)))
          ;; A layer jj will not rewrite is owed its findings but launched no
          ;; fixer: its rows go to `:unattempted` with jj's reason, and every
          ;; other layer's fixer still runs.
          frozen (if (seq stack) (layers/read-only cwd stack base) {})
          ;; What an unlayered change touches, read before any fixer edits, so
          ;; the fixer is told which files are its own — see
          ;; `prompts/flat-change-block`. A layered one is told by its row.
          flat-base  (when (empty? (:toc ctx))
                       (try (pass/merge-base cwd base) (catch Exception _ nil)))
          flat-files (when flat-base (pass/changed-files cwd flat-base "@"))
          plan  (mapv #(if-let [why (get frozen (:label %))] (assoc % :read-only why) %)
                      (fix-plan stack (with-sweep-memory to-fix (:history ctx))))
          ;; The round's own rulings are conjoined on because the warden runs
          ;; inside it: the decision a fixer is about to walk into is usually
          ;; one taken minutes ago, and `:history` does not hold this round
          ;; until the fixes have landed.
          decided (settled-by-layer stack
                                    (conj (mapv :findings (:history ctx))
                                          (vec (:findings ctx))))
          ;; SOMEBODY ELSE moved the tree between the review and the repair —
          ;; or rewrote it from another workspace, leaving this one stale.
          ;; Every finding this round holds was found in a state that is no
          ;; longer what `@` means, so landing fixes now writes them onto code
          ;; nobody reviewed.
          ;;
          ;; Somebody else, because the loop's own rewrites move the pin with
          ;; them — `run-reshape-stage` re-pins after it reshapes, and without
          ;; that this guard fires on every round the reshape stage acted in.
          moved (workspace-moved cwd (:reviewed-at ctx))]
      (cond
        ;; The whole plan, from the first entry: this stops before any fixer is
        ;; positioned, so every layer it was owed is a layer nobody was
        ;; launched for. Without it the phase reports `fixes []` with nothing
        ;; beside it, which is the same shape a round with no work at all
        ;; produces — and the round that stopped here is the one whose repairs
        ;; a reader most needs named.
        ;;
        ;; Owed by the layers the round's reviewers saw, when the stack read
        ;; here came back empty: `session-stack` answers [] for a copy jj
        ;; refuses, which is the stale stop itself, and a plan drawn over no
        ;; stack names no layer for anything it owes.
        moved
        (drift-stop ctx (:reviewed-at ctx) moved
                    (if (seq stack)
                      plan
                      (fix-plan (into [] (comp (keep :label) (map (fn [l] {:slug l})))
                                      (:toc ctx))
                                to-fix))
                    0)

        :else
        (if (empty? plan)
        ;; Nothing was routed to a layer a fixer can touch — distinct from
        ;; fixers running and declining, which is :fix-declined below. Both used
        ;; to be :fix-noop, so the one status covered "there was no work",
        ;; "the fixer never started" and "the fixer read it and said no", and a
        ;; reader could not tell which had happened.
        (assoc ctx :control :stop :status :fix-unrouted)
        (if (every? :read-only plan)
        ;; Every layer owed a repair is one jj will not rewrite, so no fixer can
        ;; run: the round's rulings stand, and what is owed is named with why.
        (assoc ctx :control :stop :status :stack-unmovable
               :unattempted (unattempted-tail plan (count plan)))
        (let [;; The round as the plan last knew it, for a throw to carry out of
              ;; the stage — see `with-round-carried`. `left!` records `a` with
              ;; every plan entry from `from` on still owed, and answers `a`.
              !left (volatile! nil)
              ;; The plan as it stands, which a fixer's answer can extend while
              ;; the stage runs — see `plan-with-rerouted`. Every reader of
              ;; "which layers are still owed" reads this, not `plan`.
              !plan (volatile! plan)
              ;; What each fixer that ran this stage said, bottom→top. Stage-
              ;; local: the next round's warden reads the same accounts off
              ;; the fix rows, as rulings' evidence rather than as a handoff.
              !said (volatile! [])
              ;; The usage limit the last fixer launched met, or nil.
              !limited (volatile! nil)
              left! (fn [a from]
                      (tell-fix-progress!
                       ctx (vreset! !left (assoc a :unattempted (unattempted-tail @!plan from)))
                       nil)
                      a)
              ctx'
              (with-working-copy-restored
               cwd stack
               (fn []
                (with-round-carried
                 !left
                 #(reduce-plan
               (until-usage-limited
                !limited !plan
               ;; Indexed, because where in the plan the stage stopped is the
               ;; only thing that says which fixers it never reached.
               (fn [acc [i {:keys [label layer findings]}]]
                 (if-let [why (get frozen label)]
                   ;; Read-only, so never positioned: inserting a fix after it
                   ;; is the step jj refuses. Marked here too, for an entry a
                   ;; fixer's answer rerouted onto it this stage.
                   (do (vswap! !plan assoc-in [i :read-only] why)
                       (left! acc (inc i)))
                 (let [;; Owed, with nothing launched for it yet.
                       _      (left! acc i)
                       ;; The point this attempt rolls back to, taken BEFORE the
                       ;; insert so that undoing it undoes the whole attempt —
                       ;; the inserted commit, the fixer's edits, the describe
                       ;; and the bookmark move — rather than half of one.
                       op     (layers/current-op cwd)
                       _      (layers/position-for-fix! cwd layer)
                       ;; Where this fixer starts, twice over. `start` is the
                       ;; commit its edits are measured against. `seat` is the
                       ;; change the stage expects the working copy still to be
                       ;; on when the fixer returns — the change, because the
                       ;; snapshot that records the fixer's edits rewrites the
                       ;; commit, and a commit-id pin reads every fixer that
                       ;; wrote anything as the tree having moved. Both are taken
                       ;; here rather than from the round's pin, which the
                       ;; stage's own insert has just moved `@` off.
                       start  (layers/resolve-rev cwd "@")
                       seat   (not-empty (jj/current-change-id cwd))
                       ;; What this fixer was HANDED, named rather than counted.
                       ;; The count alone cannot answer the question every
                       ;; cross-round read wants — did this commit stop that
                       ;; finding coming back — because it holds one end of the
                       ;; join and discards the other.
                       handed (handed-ids findings)
                       ;; Launched and not yet settled, with the operation that
                       ;; undoes it: the one fact about a stop mid-repair that the
                       ;; tree cannot say for itself.
                       ;; Not unattempted any more: it is the one being
                       ;; attempted, and a stop now is a repair interrupted,
                       ;; which `:fixing` says.
                       _      (tell-fix-progress! ctx
                                                  (assoc @!left :unattempted
                                                         (unattempted-tail @!plan (inc i)))
                                                  {:layer label :handed handed :op op})
                       ;; This fixer's own wall, not the loop's. Bound here
                       ;; because the rows below report it: once the wall varies
                       ;; per launch, "killed on budget" no longer says which
                       ;; budget, and the number is the whole of what a reader
                       ;; would do about the kill.
                       wall   (fix-budget budget (count findings))
                       {:keys [tool-calls result-text timed-out? exit-code result-error?] :as launch}
                       (let [call {:run-id run-id :cwd cwd
                                   :system-prompt sys-prompt
                                   ;; nil unless a caller named one, and then it is the
                                   ;; FIXER's alone: the reviewers are codex and the warden
                                   ;; is a different launch, so a model chosen here says
                                   ;; nothing about how this branch was judged.
                                   :model fixer-model
                                   :first-message (prompts/fix-prompt
                                                   {:findings findings
                                                    :layer (assoc (toc-row (:toc ctx) label)
                                                                  :label label)
                                                    ;; The whole stack, not just this
                                                    ;; layer's row: what a fixer must not
                                                    ;; touch lives in the rows ABOVE its
                                                    ;; own, and the row alone cannot say
                                                    ;; where its own sits.
                                                    :stack (:toc ctx)
                                                    :design (:design ctx)
                                                    :scratch (fixer-log run-id label (:iter ctx) "-scratch")
                                                    :files flat-files
                                                    :base-rev flat-base
                                                    :settled (get decided label)
                                                    :handoffs (accounts-naming
                                                               @!said
                                                               (:files (toc-row (:toc ctx) label)))})
                                   :budget wall
                                   :session-id (layer-fixer-session impl-session-id label)
                                   :resume? (session-opened? (get-in acc [:carry :fixer-launches])
                                                             label)
                                   :err-file (fixer-log run-id label (:iter ctx) ".err.log")
                                   ;; Its own transcript, not the run's shared agent.log.
                                   ;; A fixer emits an order of magnitude more than the
                                   ;; warden does, so the shared file was mostly one
                                   ;; fixer's lines with the warden's lost among them —
                                   ;; and how a fixer spent its budget is read off the
                                   ;; order of its own tool calls, which a merge of
                                   ;; several destroys.
                                   :out-file (fixer-log run-id label (:iter ctx) ".log")
                                   :loop-launch (some-> launch/*loop-launch* (assoc :role :review-fixer :attempt :first))}]
                         (launch/answer-report (agent/launch! call) call))
                       ;; Whatever becomes of this repair below, the stage
                       ;; launches nothing after it — see `until-usage-limited`.
                       _      (vreset! !limited (usage-limited "fixer" launch))
                       ;; Before anything reads the tree, and for every launch:
                       ;; whether the tree moved is half of what says the fixer
                       ;; ran, and a stale copy refuses the jj calls after this
                       ;; one. Measured from `start`, so it holds only what was
                       ;; written while the fixer ran, never a human's uncommitted
                       ;; work the insert left in place.
                       wrote  (layers/working-copy-patch cwd start)
                       patch  (save-fixer-patch! wrote run-id label (:iter ctx))
                       ;; WHAT IT DID, NEVER HOW IT ENDED, and everything below
                       ;; turns on it. A fixer killed before claude emits its
                       ;; `result` event — by the budget, by the run's lapsed
                       ;; claim, by a signal from outside — comes back with no
                       ;; turn count and no account, exactly like one claude
                       ;; rejected at the door; only its own transcript and the
                       ;; tree tell them apart. Read off the count, a fixer killed
                       ;; by a signal after 44 tool calls was filed as never
                       ;; having started, and `restore-top!` moved `@` off its
                       ;; repair. A launch with neither a tool call nor a moved
                       ;; tree did nothing, so whatever the tree holds was
                       ;; already there, and landing it would commit someone
                       ;; else's work under a fixer's name.
                       ran?   (boolean (or (seq tool-calls)
                                           (not (str/blank? wrote))))
                       ;; Entered before the outcome is decided, so no branch
                       ;; below can forget it: the session exists whatever becomes
                       ;; of the repair.
                       acc    (record-launch acc label handed ran? exit-code)
                       ;; Whatever becomes of the repair: a rolled-back fixer's
                       ;; account names the edit the stack refused, which is the
                       ;; one an upper fixer can make.
                       _      (when (and ran? (not (str/blank? (str result-text))))
                                (vswap! !said conj {:layer label :account (str result-text)
                                                    :handed (count findings)}))
                       ;; Ran, and settled as nothing yet: what it wrote is in
                       ;; `patch` and on no layer, until a branch below lands it
                       ;; or finds it wrote nothing.
                       stranded (when ran?
                                  (left! (update acc :stranded (fnil conj [])
                                                 (stranded-row label handed patch
                                                               result-text timed-out? wall))
                                         (inc i)))
                       moved  (when ran? (workspace-moved cwd seat))]
                   (cond
                     ;; The workspace moved while the fixer ran. Nothing below
                     ;; may run: every step would read a tree the stage does not
                     ;; hold, and on a stale copy every step is refused. What
                     ;; the fixer wrote is in `patch`, and its layer is the one
                     ;; row of the round's account that is neither landed nor
                     ;; refused nor declined.
                     moved
                     (reduced (drift-stop stranded (:reviewed-at ctx) moved @!plan (inc i)))

                     :else
                   (if (and ran? (working-copy-dirty? cwd))
                     (let [cid (layers/land-fix!
                                cwd layer
                                (fix-subject run-id (:iter ctx) label))
                           ;; :account is what the fixer SAID, kept on the
                           ;; branch where it landed something and not only where
                           ;; it refused. A repair and a blocked verification
                           ;; arrive in one message — one fixer landed its fix
                           ;; and reported that babashka could not build a
                           ;; classpath in that worktree, so neither gate it was
                           ;; told to run had actually run — and keeping the text
                           ;; on the decline branch alone deleted the second half
                           ;; of every such message.
                           ;;
                           ;; A killed fixer has none, and `:timed-out?` is what
                           ;; says the account is missing because the process was
                           ;; destroyed rather than because the fixer landed its
                           ;; work in silence. It also says the repair may be
                           ;; part-done: the kill lands whatever the tree held at
                           ;; the moment it arrived, which is the only reading of
                           ;; that commit anyone gets.
                           ;;
                           ;; What it said is also what it DID, per finding: an
                           ;; id it answered is not one its edit repaired, so
                           ;; `:repaired` and `:fixed-count` hold only the ids it
                           ;; left unanswered, and only where `landed-silence`
                           ;; reads that silence as done. A fixer that ended on an error
                           ;; result said nothing it finished — its text is the
                           ;; error — so none of what it was handed counts, and
                           ;; every finding stays owed for the next round to read.
                           answers (if result-error?
                                     (zipmap handed (repeat {:kind :residual
                                                             :evidence "the fixer ended on an error"}))
                                     (-> (fixer-answers result-text handed
                                                        (landed-silence result-text timed-out?))
                                         (own-regressions
                                          (fixer-siblings result-text)
                                          (pass/changed-files cwd (str cid "-") cid)
                                          findings (:design ctx))))
                           ans (answered {:cwd cwd :ctx ctx :stack stack :label label
                                          :findings findings :answers answers
                                          :landed? true})
                           repaired (mapv (fn [f] (or (:handle f) (:id f)))
                                          (:repaired (:by-fate ans)))
                           fix (cond-> (-> {:layer label :commit cid
                                            :handed handed
                                            :repaired repaired
                                            :fixed-count (count repaired)
                                            :verified (fixer-verified result-text)}
                                           (answer-fields answers ans))
                                 ;; A partial is a repair in the branch that did
                                 ;; not finish its finding: `:fixed-count` leaves
                                 ;; it out, and this is where it is counted.
                                 (seq (:partial (:by-fate ans)))
                                 (assoc :partial-landed (count (:partial (:by-fate ans))))
                                 (seq (fixer-siblings result-text))
                                 (assoc :siblings (fixer-siblings result-text))
                                 (seq (fixer-also-fixed result-text))
                                 (assoc :also-fixed (fixer-also-fixed result-text))
                                 (not (str/blank? (str result-text)))
                                 (assoc :account (str result-text))
                                 result-error? (assoc :result-error? true)
                                 timed-out? (assoc :timed-out? true :budget wall))
                           ;; On its layer from here, whatever jj answers next.
                           _   (left! (update acc :fixes (fnil conj []) fix) (inc i))
                           _   (layers/restore-top! cwd stack)
                           ;; A fix lands by REWRITING its layer, so jj rebases
                           ;; every layer above it, and a rebase can conflict.
                           ;; Nothing asked. The markers rode up the stack in the
                           ;; committed text and were found a round later by a
                           ;; reviewer reading a namespace that no longer parsed
                           ;; — two of that round's three findings and one of its
                           ;; two fixers existed only to undo them. Had the round
                           ;; before been terminal, the run would have reported
                           ;; ten fixes on a branch whose tests do not read.
                           ;;
                           ;; Not covered by the :workspace-drifted guard, which
                           ;; asks whether somebody ELSE moved the tree: a
                           ;; conflict the stage creates itself is invisible
                           ;; to it.
                           bad (layers/conflicted cwd base)]
                       (if (empty? bad)
                         (do (doseq [[to fs] (group-by :owner-layer (:moved ans))]
                               (vswap! !plan plan-with-rerouted stack i to fs))
                             (-> (update acc :fixes (fnil conj []) fix)
                                 (with-fixer-answers {:label label :iter (:iter ctx)
                                                      :findings findings :answers answers
                                                      :argued? (and (not result-error?)
                                                                    (not (str/blank? (str result-text))))
                                                      :reason (str result-text) :commit cid}
                                                     ans)
                                 (cond-> (seq (:siblings fix))
                                   (assoc-in [:carry :fixer-siblings label]
                                             {:layer label :since (:iter ctx) :commit cid
                                              :siblings (:siblings fix)}))))
                         ;; The stack refusing ONE repair is not the round refusing
                         ;; the rest. Rolling this layer's fix back by operation id
                         ;; — the shape `layers/attempt-reshape!` already treats a
                         ;; refusal with — returns the stack to clean and lets every
                         ;; fixer still in the plan run. It also makes `fix-plan`'s
                         ;; bottom→top order true where it used to be merely
                         ;; intended: the layer that would have moved under the
                         ;; fixers above has been put back.
                         ;;
                         ;; Until the re-read below says whether the rollback
                         ;; took, what the stage knows is the conflict.
                         (do (left! (-> acc
                                        (update :fixes (fnil conj []) fix)
                                        (assoc :conflicted (vec bad)))
                                    (inc i))
                             (layers/restore-op! cwd op)
                             (if-let [still (seq (layers/conflicted cwd base))]
                               ;; `restore-op!` is best-effort by design, so whether
                               ;; it took is asked rather than assumed. It did not:
                               ;; the fix is still on the stack and so are the
                               ;; markers, which is the one case that genuinely
                               ;; needs a human before anything else runs.
                               ;;
                               ;; What the round was still going to do is named on
                               ;; the way out. Stopping here forfeits every fixer
                               ;; above this layer, and a forfeited repair is still
                               ;; owed — reported as nothing at all, it reads as a
                               ;; finding a fixer considered and let stand.
                               (reduced (-> acc
                                            (update :fixes (fnil conj []) fix)
                                            (assoc :conflicted (vec still))
                                            (assoc :unattempted
                                                   (unattempted-tail @!plan (inc i)))))
                               ;; Both records of the same refusal, and both are
                               ;; new: the row used to name the layer and the
                               ;; conflict and drop everything the fixer had
                               ;; done, and nothing was handed to the next round
                               ;; at all — which is the round that reads this
                               ;; unchanged code.
                               (let [row (refused-repair
                                          label handed cid result-text bad)]
                                 (-> acc
                                     (update :rolled-back (fnil conj []) row)
                                     (assoc-in [:carry :rolled-back label]
                                               (refused-carry row (:iter ctx)
                                                              findings))))))))
                     (if-not ran?
                       ;; No fixer ran: claude refused the launch — a session id
                       ;; it already held, a flag it would not take, a credential
                       ;; — or answered it having taken no turn. Its own outcome,
                       ;; because every other list here is something a fixer DID,
                       ;; and filed among them it reads as a fixer that looked at
                       ;; the findings and refused. The exit code is kept because it
                       ;; and the layer's err.log are all anyone has of why.
                       ;; Nothing is carried as an argument; the launch record is
                       ;; what tells the next warden, and `unlaunchable` what ends
                       ;; the run if it keeps happening.
                       (let [acc (left! (update acc :launch-failed (fnil conj [])
                                                (cond-> {:layer label :handed handed}
                                                  (some? exit-code)
                                                  (assoc :exit-code exit-code)
                                                  (not (str/blank? (str result-text)))
                                                  (assoc :reason (str result-text))))
                                        (inc i))]
                         (layers/restore-top! cwd stack)
                         acc)
                     ;; The fixer ran and left the tree unchanged. That is a
                     ;; decision it made and explained, and the explanation was the
                     ;; only account of why a round did nothing — discarded here,
                     ;; so a run could end on "no changes" with the reason it
                     ;; declined stated nowhere. It is kept per layer.
                     (let [;; An argument, as against silence. A killed fixer ran,
                           ;; and the argument it might have made was never
                           ;; emitted; carrying its empty account would tell the
                           ;; next warden a fixer had made a case nobody made. An
                           ;; error result is the same: its text is the error.
                           argued? (and (not result-error?)
                                        (not (str/blank? (str result-text))))
                           answers (fixer-answers (when-not result-error? result-text) handed)
                           ;; A finding the run already settled on a fixer's
                           ;; answer and a later round raised again is a dispute,
                           ;; for a person — see `answered`.
                           ans     (answered {:cwd cwd :ctx ctx :stack stack :label label
                                              :findings findings :answers answers
                                              :landed? false})
                           moved   (:moved ans)
                           acc
                           (-> (update acc :declined (fnil conj [])
                                       ;; :handed for the same reason it is on a
                                       ;; landed fix and on an unattempted layer:
                                       ;; the lists are one account of every :fix
                                       ;; ruling the round held, and they add up
                                       ;; only if the finding ids are under one
                                       ;; key.
                                       ;;
                                       ;; :timed-out? is what makes a row with no
                                       ;; `:reason` legible. Every other row of
                                       ;; that shape is a fixer that ran and said
                                       ;; nothing; this one is a fixer whose
                                       ;; account was still in the process when
                                       ;; the budget destroyed it, and the
                                       ;; findings it was handed stand for want of
                                       ;; time rather than on an argument.
                                       ;; :result-error? is the same for a fixer
                                       ;; the API stopped.
                                       ;;
                                       ;; The fates partition :handed.
                                       (-> (cond-> {:layer label :handed handed}
                                             result-text   (assoc :reason (str result-text))
                                             result-error? (assoc :result-error? true)
                                             timed-out?    (assoc :timed-out? true :budget wall))
                                           (answer-fields answers ans)))
                               (with-fixer-answers {:label label :iter (:iter ctx)
                                                    :findings findings :answers answers
                                                    :argued? argued? :reason (str result-text)}
                                                   ans))]
                       (doseq [[to fs] (group-by :owner-layer moved)]
                         (vswap! !plan plan-with-rerouted stack i to fs))
                       (left! acc (inc i))
                       (layers/restore-top! cwd stack)
                       acc)))))))
                 ) ctx !plan))))
              ctx' (with-round-history ctx')
              ;; A plan that ran through carries no `:unattempted` of its own, and
              ;; one that stopped already names the read-only rows in its tail.
              ctx' (if (some :read-only @!plan)
                     (assoc ctx' :unattempted
                            (vec (distinct (concat (:unattempted ctx')
                                                   (unattempted-tail @!plan (count @!plan))))))
                     ctx')]
          (cond
            ;; The plan stopped itself on a moved workspace, and the stop it
            ;; built is the account: every reading below would restate a round
            ;; that did not finish as one that did.
            (:drift ctx')
            ctx'

            ;; Conflict markers outrank it: they are on the branch, and the
            ;; limit is only on the account.
            (and (:usage-limit ctx') (empty? (:conflicted ctx')))
            (assoc ctx' :control :stop :status :usage-limited)

            ;; Reached only when the rollback above could not clear the conflict,
            ;; so the stack really is holding markers. Stop with it named rather
            ;; than reviewing it again: the next round would read those markers as
            ;; source and spend its reviewers and its fixers on repairing a mess
            ;; this stage made. The fixes that DID land stay — throwing them away
            ;; would discard a round's work over a rebase a human can resolve in
            ;; a minute, and the change ids say where.
            (seq (:conflicted ctx'))
            (assoc ctx' :control :stop :status :fix-conflicted)

            ;; A layer this machinery cannot put a fixer on. Its findings are
            ;; untried rather than resisted, so the give-up counter never reaches
            ;; them, and without this the round after re-dispatches to it for as
            ;; long as the rest of the stack keeps landing repairs. Whatever else
            ;; this round landed stays, as it does on a conflict: the stop is
            ;; about one layer's launches, and the repairs above and below it are
            ;; not in question.
            (seq (unlaunchable (get-in ctx' [:carry :fixer-launches]) @!plan))
            (assoc ctx' :control :stop :status :fix-launch-failed)

            ;; Every repair this round produced was refused by the stack and put
            ;; back, so the tree is exactly what the reviewers already read.
            ;; Distinct from :fix-declined, which is fixers reading the findings
            ;; and saying no: here they said yes and the rebase said no, and the
            ;; two want different things from whoever looks.
            (and (empty? (:fixes ctx')) (seq (:rolled-back ctx')))
            (assoc ctx' :control :stop :status :fix-rolled-back)

            ;; Nothing landed, and which of three things happened is the
            ;; difference between an answer and an interruption. :fix-declined is
            ;; fixers reading the findings and saying no, which is a decision a
            ;; human reads the reasons of; a kill decided nothing, and the run
            ;; wants more room rather than a different answer; a launch that
            ;; never started decided nothing either, and what it wants is the
            ;; machinery looked at. Collapsed onto the decline, a fixer that
            ;; spent thirty minutes on two findings arrives as `fix-declined · 2
            ;; open` — the report asserting a refusal nobody made, in the words of
            ;; the status just above.
            ;;
            ;; After :fix-rolled-back, which is a stronger statement about the
            ;; same round: a rollback is a completed event with a commit id
            ;; behind it and a layer order to question, where a kill on a clean
            ;; tree left nothing to look at. A launch failure goes before the
            ;; kill because it is the one of the two where nothing was attempted
            ;; at all.
            ;; Nothing landed because nothing was left to land: every fixer that
            ;; changed nothing answered that its finding is already absent at its
            ;; head or was never true there, or handed it up to a layer this stage then launched. No one
            ;; declined anything, and the tip may well be right — so the run goes
            ;; on to the round that reads it, which is what confirms the fixers'
            ;; evidence or raises the finding again over it. A second such answer
            ;; on the same finding is a dispute (see the decline branch), so this
            ;; cannot repeat on one finding.
            (and (empty? (:fixes ctx'))
                 (empty? (:launch-failed ctx'))
                 (not-any? :timed-out? (:declined ctx'))
                 (some #(or (:absent %) (:refuted %)) (:declined ctx'))
                 (not-any? (comp seq :disputed) (:declined ctx')))
            ctx'

            (empty? (:fixes ctx'))
            (assoc ctx' :control :stop
                   :status (cond
                             (seq (:launch-failed ctx'))         :fix-launch-failed
                             (some :timed-out? (:declined ctx')) :fix-timed-out
                             :else                               :fix-declined))

            :else ctx'))))))))

(def fix-stage
  "Fixes run only after every finding has an owner, one layer at a time,
   bottom→top.

   Serial because fixers mutate the single working copy — the reviews before
   them could fan out precisely because they do not. Each fix inserts onto its
   own layer and moves that layer's bookmark, so it reaches that layer's PR
   rather than riding up into the one above."
  {:name :fix
   :run  run-fix-stage})

(def diff-pipeline
  "The diff loop's program: review (fan out) -> warden (fan in) -> reshape -> fix
   (serial). The engine runs it because the diff loop's caller passes it; the
   engine names no program of its own.

   The warden is the round barrier: no fix runs until every finding has an
   owner, so a fixer never starts against a layer the warden is about to
   reassign work to. Reshape sits between the two because it rewrites the layers
   a fixer is about to be positioned on — the other order lands a fix on a layer
   that is about to move."
  [review-stage warden-stage reshape-stage fix-stage])

(defn ^{:malli/schema [:=> [:cat :map :any] :boolean]}
  round-changed?
  "Whether the round before this one moved the code, read off the two records it
   left: its fix rows, and the branch content each round's reviewers saw.

   `nido.review.loop/no-progress?` asks this before calling a repeated finding
   set a stall. The set alone cannot tell one apart from a defect class being
   narrowed — every instance of a class is filed under the handle the class was
   first given, so a round that closed two of them reports the same handles as
   the round before, which is the shape a run stopped on with an adjudicated fix
   in hand.

   Both halves are asked, because either alone answers a different question.
   Fix rows say the round attempted repairs at all; patch hashes say those
   repairs reached the branch — a fixer can land a commit that changes nothing,
   and a round whose reviewers read identical content has made no progress
   however many commits it wrote. A round absent from the history landed nothing
   and is no evidence of anything.

   Both sets must be non-empty to be compared: an empty one is a round jj could
   not diff, and the honest answer there is that nothing is known to have
   changed — which leaves the stall check exactly as strict as it was."
  [ctx prior]
  (let [prev  (last (filter #(= (dec (:iter ctx)) (:iter %)) prior))
        was   (:patch-hashes prev)
        holds (:patch-hashes ctx)]
    (boolean (and (or (pos? (long (or (:fixed-count prev) 0))) (seq (:fixes prev)))
                  (seq was) (seq holds)
                  (not= was holds)))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  owed-reading
  "The diff loop's `run-loop` :owes-reading: `{:read-once labels}` for a round that ended
   `:control :next-round` because those targets have been read quiet only once, else nil.

   What that round goes back for is a reading, not a repair — the review stage or the warden's
   hold sends it on only with nothing left to fix. So the round after it is not counted against
   the cap, and a cap reached on it ends :owed-second-reading naming these targets rather than
   :max-iters, which reads as findings left open."
  [ctx]
  (when (= :next-round (:control ctx))
    (when-let [labels (not-empty (:read-once ctx))]
      {:read-once (vec labels)})))
