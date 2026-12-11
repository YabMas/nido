(ns nido.review.prompts-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.review.loop :as rloop]
   [nido.review.prompts :as prompts]))

(def ^:private findings [{:priority 1 :title "t" :body "b"}])

(def ^:private design
  {:shape      "one rounding boundary at the order aggregate"
   :invariants ["a total is rounded exactly once"]
   :rejected   [{:alternative "round at render time" :why-not "money math in the view"}]
   :standing   {:relation :challenges :note "money math needs an accumulator"}})

(def ^:private a-toc
  "Two layers. Composition rules only exist where there is a composition, so a
   test about them has to hand the warden a stack — an empty toc now means a
   flat branch, and the prompt correctly stops talking about layers."
  [{:label "core" :claim "the ledger holds a decision"}
   {:label "wiring" :claim "the surface can reach it"}])

(def ^:private a-brief
  {:subject "refactor(pay): fold the rounding into the aggregate"
   :mode :mechanical
   :claims "the rename is uniform across all 40 call sites."
   :verify "confirm no call site got special handling."
   :lane "lane-malli"
   :out-of-scope "the new validation logic — that lands in the layer above."})

(deftest warden-prompt-inlines-the-design-record
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "one rounding boundary at the order aggregate"))
    (is (str/includes? out "a total is rounded exactly once"))
    (is (str/includes? out "challenges — money math needs an accumulator"))
    (is (not (str/includes? out "Design doc")) "no path-handoff, no glob'd spec")))

(deftest warden-prompt-puts-the-last-runs-standing-to-the-warden
  ;; The warden's `standing` replaces the carried list, so it has to be shown
  ;; that list for leaving an item out to be an answer rather than a loss.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :inherited-standing [{:what "the wrong design record was attached"
                                    :why-no-finding "a person checks the record"}]})]
    (is (str/includes? out "LEFT STANDING BY THE LAST RUN"))
    (is (str/includes? out "the wrong design record was attached"))
    (is (str/includes? out "a person checks the record")))
  (is (not (str/includes? (prompts/warden-prompt {:findings findings :history [] :design design})
                          "LEFT STANDING BY THE LAST RUN"))
      "nothing carried, no block"))

(deftest an-inherited-row-in-already-raised-says-whether-its-layer-moved
  ;; ws-20261017-2af6e4/1.1: a warden counted last run's parks toward a claim's
  ;; recurrence though every layer's patch had changed since they were raised.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :inherited [{:id "8cfda403" :title "parse rejects new rows" :disposition :park
                           :raised {:seq 71 :patch-hash "h1"} :moved true}
                          {:id "b752eb64" :title "declare the fragment" :disposition :park
                           :raised {:seq 71 :patch-hash "h2"} :moved false}]})]
    (is (str/includes? out "last run 8cfda403  parse rejects new rows  (ruled park)  [raised by the run at entry 71; its layer has changed since]"))
    (is (str/includes? out "[raised by the run at entry 71; its layer is unchanged since]"))))

(deftest warden-prompt-carries-rejected-alternatives-as-answered
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "round at render time"))
    (is (str/includes? out "rejected because money math in the view"))
    (is (str/includes? out "ANSWERED, not new")
        "a finding re-proposing a rejected alternative is answered, not a new problem")))

(def ^:private design-with-seams
  "One seam of each closure kind. The permanent one is the measured case: a human
   wrote it to answer a park, naming the parked finding and arguing that a fourth
   gate would buy nothing."
  (assoc design
         :seams
         [{:what        "a client can POST startup after the audio socket has gone"
           :visible-how "the handler logs the race and returns 409"
           :closed-by   :permanent
           :why         "three rounds narrowed the window twice and a fourth would buy nothing"}
          {:what        "the legacy per-line path stays for invoices"
           :visible-how "both writers are still registered"
           :closed-by   :phase
           :phase       "retire the per-line writer"}
          {:what        "totals are not backfilled for archived orders"
           :visible-how "the archive report shows a blank column"
           :closed-by   :spun-out
           :ref         "FU-41"}]))

(deftest warden-prompt-carries-seams-as-answered
  ;; A seam answers a defect in advance, exactly as a rejected alternative does.
  ;; Unrendered, the warden reads the finding as new and rules `fix` on the gap
  ;; the record argued for.
  (let [out (prompts/warden-prompt {:findings findings :history []
                                    :design design-with-seams})]
    (is (str/includes? out "a client can POST startup after the audio socket has gone"))
    (is (str/includes?
         out
         "permanent — three rounds narrowed the window twice and a fourth would buy nothing")
        "a permanent seam closes on its own argument, so the argument is what the warden needs")
    (is (str/includes? out "Rule it `closed` on the authority `design`.")
        "a warden shown a seam and no destination still has to pick one")))

(deftest warden-prompt-sends-no-seam-to-a-fixer-or-to-a-human
  ;; The two ways a seam reopens. `fix` builds the machinery the record decided
  ;; against; `park` puts to a human the question the seam is already the answer
  ;; to — and a park is where this seam came from.
  (let [out (prompts/warden-prompt {:findings findings :history []
                                    :design design-with-seams})]
    (is (str/includes? out "Not `fix`:"))
    (is (str/includes? out "`park`: a park puts to a human a question this record answers."))
    (is (str/includes? out "The exception is a finding showing harm OUTSIDE what the seam")
        "a seam answers what it declares and no more, or it licenses anything near it")))

(deftest warden-prompt-says-where-a-scheduled-seams-closure-lives
  ;; What makes a :phase or :spun-out seam answered is that the closure is booked
  ;; somewhere else, so the place is the whole of the answer. A seam written
  ;; before :closed-by existed names no closure, and says so by absence: inventing
  ;; one would put an answer in its author's mouth.
  (let [out    (prompts/warden-prompt {:findings findings :history []
                                       :design design-with-seams})
        legacy (prompts/warden-prompt
                {:findings findings :history []
                 :design   (assoc design :seams
                                  [{:what        "the old column is still written"
                                    :visible-how "both columns appear in the schema"}])})]
    (is (str/includes? out "closed by phase — retire the per-line writer"))
    (is (str/includes? out "spun out as FU-41"))
    (is (str/includes?
         legacy
         "- the old column is still written — visible as: both columns appear in the schema\n")
        "the bullet ends where the record does")))

(deftest warden-prompt-omits-the-seams-block-when-the-record-declares-none
  ;; :seams is optional and most records carry none. A heading over an empty list
  ;; asserts the change declared no incompleteness, which is not a claim the
  ;; record made.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (not (str/includes? out "DELIBERATE INCOMPLETENESS")))))

(deftest warden-prompt-asks-for-the-invariant-clause-verbatim
  ;; The rule the parser enforces has to be one the warden was told, and this is
  ;; where it is told: `stages/uncited-invariant` refuses an appeal that quotes
  ;; nothing, and a warden refused for breaking a rule nobody stated is failed
  ;; rather than checked. The cue word comes off the same var both sides read.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out (str "A `because` using the word \""
                                prompts/invariant-citation-cue "\"")))
    (is (str/includes? out "verbatim, in double quotes or\nbackticks"))
    (is (str/includes? out "prefixes your sentence with a refusal")
        "and what it costs to paraphrase, since nothing else reports it")))

(deftest warden-prompt-renders-a-phased-invariant-as-a-clause-it-can-quote
  ;; A record written after phasing carries {:invariant :holds} maps. Bulleted
  ;; raw they reach the warden as printed EDN — unquotable, since the check
  ;; compares a span against the clause and not against the map around it. The
  ;; qualifier still has to survive: an :on-completion invariant is false for
  ;; the whole middle of a plan, and a warden shown it bare escalates a decision
  ;; that was already made.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :design (assoc design :invariants
                             [{:invariant "a total is rounded exactly once" :holds :always}
                              {:invariant "every read goes through the aggregate"
                               :holds :on-completion}])})]
    (is (str/includes? out "- a total is rounded exactly once\n"))
    (is (not (str/includes? out ":holds")) "no EDN reaches the warden as prose")
    (is (str/includes? out "every read goes through the aggregate  [holds ON COMPLETION"))))

(def ^:private model-design
  "`design`'s record written in the shared model: its invariants are claims with ids."
  (-> design
      (dissoc :invariants)
      (assoc :model {:elements [{:id "order/aggregate" :sort :module}]
                     :claims   [{:id "rounded-once" :about ["order/aggregate"]
                                 :statement "a total is rounded exactly once"
                                 :evidence {:by :round}}
                                {:id "reads-through-aggregate" :about ["order/aggregate"]
                                 :statement "every read goes through the aggregate"
                                 :evidence {:by :round}}]}
             :holds {"rounded-once" :always "reads-through-aggregate" :on-completion})))

(deftest warden-prompt-shows-a-shared-model-claim-by-the-id-it-is-quoted-by
  ;; `stages/uncited-invariant` accepts a claim's whole id as its citation, so the
  ;; warden has to be shown the id and told that is what to quote.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design model-design})]
    (is (str/includes? out "- [rounded-once] a total is rounded exactly once\n"))
    (is (str/includes? out "[reads-through-aggregate] every read goes through the aggregate  [holds ON COMPLETION"))
    (is (str/includes? out "by its [bracketed id]"))
    (is (not (str/includes? out "verbatim"))
        "one citation rule, not two: a warden told both the id and the clause
         verbatim followed the second ten times, and was refused for it")))

(deftest a-reviewer-names-a-shared-model-claim-by-its-id
  ;; `stages/cite-invariants` checks `contradicts` against the ids, so the reviewer
  ;; is asked for the id — not told to copy wording that no longer has to match.
  (let [out (prompts/design-yardstick-block model-design)]
    (is (str/includes? out "- [rounded-once] a total is rounded exactly once"))
    (is (str/includes? out "put THAT claim's id"))
    (is (not (str/includes? out "copied VERBATIM")))))

(deftest warden-prompt-ties-escalate-to-a-named-invariant
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "CONTRADICTS A NAMED INVARIANT"))
    (is (str/includes? out "Do not escalate because a finding merely feels fundamental"))))

(deftest warden-prompt-counts-the-reference-key-in-a-coarser-keying-class
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "\"X keyed more coarsely than key K\" has K as a\nmember too"))
    (is (str/includes? out "whether K covers everything its\nconsumer depends on"))))

(deftest warden-prompt-without-a-design-record-forbids-escalation
  (let [out (prompts/warden-prompt {:findings findings :history [] :design nil})]
    (is (str/includes? out "No design record on this workstream"))
    (is (str/includes? out "do NOT park anything for contradicting an invariant"))
    (is (not (str/includes? out "Invariants:")))))

(deftest warden-prompt-without-a-design-record-still-recuts-a-bad-cut
  ;; The two destinations are independent. Park turns on a named invariant and
  ;; is unavailable with no design record; recut says the remedy is the stack's
  ;; shape, which is true whether or not anyone wrote a design
  ;; down. Collapsing them would send every cut finding to a fixer on exactly
  ;; the workstreams with the least written down about their shape.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design nil})]
    (is (str/includes? out "The RECUT kinds above are still `recut`"))
    (is (str/includes? out "duplicated-across-layers \u2192 fold")
        "which kinds those are is derived from the taxonomy, not written out here")
    (is (str/includes? out "neither case turns on the"))))

(deftest warden-prompt-marks-the-stance-as-framing-not-checklist
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                   :stance "the shape of the data is the design"})]
    (is (str/includes? out "the shape of the data is the design"))
    (is (str/includes? out "NOT a checklist"))
    (is (str/includes? out "never cite it against a specific finding"))))

(deftest warden-prompt-omits-the-stance-block-when-absent
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (not (str/includes? out "PROJECT STANCE")))))

(deftest warden-prompt-names-findings-by-id-and-shows-who-reported-them
  (let [out (prompts/warden-prompt
             {:findings [{:id "aa11" :priority 1 :title "t" :body "b"
                          :reach :structural :from-layer "drop-legacy"}
                         {:id "bb22" :priority 2 :title "u" :body "c"}]
              :history [] :design design})]
    (is (str/includes? out "id aa11  [P1/structural] reported-by drop-legacy"))
    (is (str/includes? out "id bb22  [P2/unclear]")
        "an unlabelled finding is unclear, not local")))

(deftest warden-prompt-requires-an-authority-for-every-non-fix
  ;; A closed with no authority is a shrug, and is how a review quietly stops
  ;; reviewing.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "Nothing is dropped"))
    (is (str/includes? out "it is a shrug"))))

(deftest every-disposition-in-the-vocabulary-reaches-the-warden
  ;; The published half of the contract. A destination added to the list but not
  ;; rendered is one the warden is never told it may use, which is the drift the
  ;; list exists to make impossible.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (doseq [{:keys [disposition]} prompts/disposition-vocabulary]
      (is (str/includes? out (str "- " (name disposition) ":"))
          (str (name disposition) " is offered in the prompt")))
    (is (str/includes? out (str/join "|" (map (comp name :disposition)
                                              prompts/disposition-vocabulary)))
        "the answer shape's enum is the list itself, in order"))
  (is (str/includes? (prompts/warden-prompt {:findings findings :history []})
                     (str "one of those " (count prompts/disposition-vocabulary)))
      "the count is read off the list, so a new destination cannot leave it stale"))

(def ^:private closing-authorities
  ;; Read off the vocabulary rather than off the helper that renders it, so this
  ;; checks the prompt against the declaration and not against itself.
  (some #(when (= :authority (:requires %)) (:one-of %))
        prompts/disposition-vocabulary))

(deftest every-authority-the-parser-accepts-is-one-the-warden-is-offered
  ;; The published half of the :one-of contract. The parser demotes a close on
  ;; an authority outside this list, so a ground the warden is never shown is a
  ;; close it cannot make — and one shown but not listed is a close the parser
  ;; silently refuses.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (doseq [a closing-authorities]
      (is (str/includes? out a)
          (str a " is offered as an authority the warden may close on")))
    (is (str/includes? out (str/join "|" closing-authorities))
        "and the answer shape's enum is the list itself, in order")))

(deftest warden-prompt-says-what-becomes-of-a-ruling-that-omits-its-field
  ;; The demotion is not a surprise to spring on the warden: a close it thought
  ;; it made and the loop read as a fix is a disagreement about the round's
  ;; result, so the rule it will be held to is stated where it answers.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "is read as `fix`"))))

(deftest every-field-an-authority-goes-on-to-require-is-in-the-answer-shape
  ;; The parser demotes a `duplicate` that names no finding. A field the warden
  ;; is held to and not given a slot for is a close it cannot make.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (some :and-requires prompts/disposition-vocabulary)
        "the loop below is not vacuous: `duplicate` requires its original")
    (doseq [{:keys [and-requires]} prompts/disposition-vocabulary
            [v field] and-requires]
      (is (str/includes? out (str "\"" (name field) "\":"))
          (str (name field) " has a slot in the answer shape"))
      (is (str/includes? out (str "or closes as `" v "` without its `" (name field) "`"))
          (str "and a `" v "` without it is named among the rulings read as `fix`")))))

(deftest the-sweep-criterion-is-on-the-field-the-warden-writes-it-in
  ;; `sweep` is the one field a warden can answer without deciding — an omitted
  ;; boolean is false — so a criterion thirty-five lines below the field is a
  ;; criterion the default never meets. One run's warden wrote a `because`
  ;; granting a sweep and emitted the field false; the fixer was told nothing
  ;; and the class stayed open.
  (let [out    (prompts/warden-prompt {:findings findings :history [] :design design})
        schema (subs out 0 (str/index-of out "Every finding below"))]
    (is (str/includes? schema "could fail this same")
        "the question is asked where the value is written, not in a later section")
    (is (str/includes? schema "Unsure is true")
        "the tie-break too — a warden that never reads the section never reads it")))

(deftest a-sweep-asks-about-the-class-not-about-a-sibling-already-named
  ;; A warden withheld a sweep because the finding's own prose said the
  ;; neighbouring window was already covered, so it asked whether a sibling was
  ;; KNOWN. Round 2 then found a different hole in the same claim clause, in the
  ;; same job of the same file, and cost 18 minutes of fan-out to do it.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "not about whether a sibling is")
        "an unenumerated class is exactly the one worth sweeping")
    (is (not (str/includes? out "one INSTANCE of a defect"))
        "asking whether this IS an instance invites counting the ones already visible")))

(deftest a-because-cannot-grant-a-sweep-the-field-denies
  ;; The fixer's SWEEP block renders on the field alone, so the prose is not a
  ;; second channel — a ruling whose sentence orders an audit over a field that
  ;; says false leaves an account claiming a class was closed that nothing swept.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "`sweep` and `because` are one ruling"))
    (is (str/includes? out "your sentence is not read for it")
        "the warden cannot otherwise know its prose is decorative here")))

(deftest warden-prompt-assigns-a-composition-finding-to-the-highest-layer
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})]
    (is (str/includes? out "assign it to the HIGHEST layer involved"))))

(deftest toc-block-is-a-map-of-claims-and-files-not-diffs
  (let [s (prompts/toc-block [{:label "a" :claim "the rename is uniform"
                               :files ["src/x.clj"]}])]
    (is (str/includes? s "the rename is uniform"))
    (is (str/includes? s "src/x.clj"))
    (is (str/includes? s "map only")))
  (is (nil? (prompts/toc-block []))))

(deftest warden-sees-each-layers-out-of-scope
  ;; It is told it may close on the authority "out-of-scope"; without the field
  ;; that is a word it can cite but never read.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :toc [{:label "shape" :claim "c"
                     :out-of-scope "the new validation logic"}]})]
    (is (str/includes? out "out of scope: the new validation logic"))))

(deftest warden-gets-back-what-it-already-closed-grouped-by-layer
  ;; The reviewer starts fresh every round and re-reports closed findings. These
  ;; are the warden's OWN prior closes, so they are a default it may reverse
  ;; rather than a ruling to defer to.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :answered [{:label "shape"
                          :answered [{:id "aa11" :title "t"
                                      :authority "out-of-scope"
                                      :because "the layer below owns it"}]}]})]
    (is (str/includes? out "ALREADY SETTLED IN AN EARLIER ROUND"))
    (is (str/includes? out "shape"))
    (is (str/includes? out "aa11"))
    (is (str/includes? out "out-of-scope"))
    (is (str/includes? out "say why that answer no\nlonger holds"))))

(deftest warden-omits-the-answered-block-when-nothing-was-closed
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (not (str/includes? out "ALREADY SETTLED IN AN EARLIER ROUND")))))

(deftest warden-is-told-not-to-patch-a-structural-finding-away
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "patching a\ndesign question makes it disappear without anyone deciding it"))))


(deftest layer-brief-block-states-out-of-scope-as-a-prohibition
  ;; Given merely as context, a reviewer flags the item anyway and lets the
  ;; reader sort it out — which is the whole cost bounded review avoids.
  (let [s (prompts/layer-brief-block a-brief)]
    (is (str/includes? s "the new validation logic"))
    (is (str/includes? s "PROHIBITION"))))

(deftest a-layer-reviewer-owns-its-own-claim-and-can-say-it-cannot-check-it
  ;; A claim only falsifiable by reading the layer ABOVE was written at the wrong
  ;; altitude, and the layer reviewer is the only reader holding that claim
  ;; against that diff. Without a way to say "I cannot check this from here" the
  ;; question travelled to the composition pass, which reported it as a defect in
  ;; the cut and got it parked.
  (let [s (prompts/layer-brief-block a-brief)]
    (is (str/includes? s "CHECKING IT IS"))
    (is (str/includes? s "CANNOT check a claim from this diff alone")
        "the reviewer is given the sentence it had no way to say")
    (is (str/includes? s "wrong altitude")
        "and told what that means about the cut")
    (is (str/includes? s "`mechanical`")
        "the sharp case is named, not left to be inferred")))

(deftest layer-brief-block-carries-the-claims-and-the-review-mode
  (let [s (prompts/layer-brief-block a-brief)]
    (is (str/includes? s "uniform across all 40 call sites"))
    (is (str/includes? s "mechanical"))
    (is (str/includes? s "lane-malli"))))

(deftest layer-brief-block-makes-a-named-test-namespace-evidence-to-read
  ;; The run this defends against: a layer split a rendered `60%` into a figure
  ;; and a unit span, the reviewer had `(is (str/includes? html "60%"))` open in
  ;; front of it, and reported nothing. A second round found it.
  (let [s (prompts/layer-brief-block a-brief)]
    (is (str/includes? s "EVIDENCE you must read")
        "unmarked, a test namespace in Verify reads as background a reviewer may skip")
    (is (str/includes? s "<head>")
        "an assertion read at the working copy may be one this layer already updated")
    (is (str/includes? s "you cannot run them")
        "the sandbox forbids running a test, so discharge has to be defined as reading")
    (is (str/includes? s "left standing is a")
        "a contradicted assertion the layer did not update has to arrive as a finding")
    (is (str/includes? s "UPDATED")
        "a test the layer rewrote on purpose must not read as one")))

(deftest layer-brief-block-is-nil-for-a-whole-stack-review
  ;; Saying "no brief" would read as an instruction to go wide; saying nothing
  ;; leaves the unbounded pass unbounded, which is what it is for.
  (is (nil? (prompts/layer-brief-block nil)))
  (is (nil? (prompts/layer-brief-block {:subject "review-loop: iter 1 fixes"}))))


;; ---- the composition pass -------------------------------------------------

(def ^:private two-layers
  [{:label "series" :from "FORK" :tip "cA"
    :claim "the series entity and its migration; nothing reads it yet."
    :out-of-scope "the banner UI — that lands in the layer above."
    :files ["src/model/series.clj"]}
   {:label "banner" :from "cA" :tip "cB"
    :claim "renders the banner; no change to how a goal is computed."
    :files ["src/ui/banner.clj"]}])

(deftest composition-block-asks-about-the-cut-and-the-wiring
  ;; Not about a wider diff. Reading the branch flat is what the layer reviews
  ;; already do between them; what nothing else in the loop is asked is whether
  ;; the change was cut into the right pieces and whether they hold together.
  (let [s (prompts/composition-block {:layers two-layers})]
    (is (str/includes? s "THE CUT — are these the right pieces?"))
    (is (str/includes? s "THE WIRING — do the pieces hold together?"))
    (is (str/includes? s "not so\nthat you can review it flat"))
    (doseq [{:keys [kind asks]} prompts/composition-kinds]
      (is (#{:cut :wiring} asks) (str kind " answers neither question")))))

(deftest composition-block-hands-over-the-intermediate-revisions
  ;; The evidence for the wiring half, and the whole difference between this
  ;; primer and the map a warden gets: `toc-block` withholds revisions so a
  ;; warden cannot re-derive its neighbours, and this hands them over so each
  ;; piece can be looked at standing on its own.
  (let [s (prompts/composition-block {:layers two-layers})]
    (is (str/includes? s "--from FORK --to cA"))
    (is (str/includes? s "--from cA --to cB"))
    (is (str/includes? s "-r cA") "the tree a layer's own PR would merge")
    (is (str/includes? s "--ignore-working-copy file show"))
    (is (str/includes? s "Never `cat`"))))

(deftest composition-block-refuses-a-defect-that-names-one-layer
  ;; Without this the pass re-derives every layer it was supposed to trust —
  ;; which is the exact cost the layering was built to avoid, paid again by the
  ;; one pass that was supposed to be buying something else.
  (let [s (prompts/composition-block {:layers two-layers})]
    (is (str/includes? s "without naming two
layers, it is not yours"))
    (is (str/includes? s "ALREADY been reviewed on its own"))
    (is (str/includes? s "Two or more, always"))))

(deftest composition-block-carries-each-layer-claim-and-exclusion
  (let [s (prompts/composition-block {:layers two-layers})]
    (is (str/includes? s "nothing reads it yet"))
    (is (str/includes? s "the banner UI — that lands in the layer above"))
    (is (str/includes? s "src/model/series.clj"))
    (is (str/includes? s "1. series"))
    (is (str/includes? s "2. banner"))))

(deftest composition-block-teaches-every-kind-the-schema-will-accept
  (let [s (prompts/composition-block {:layers two-layers})]
    (doseq [{:keys [kind]} prompts/composition-kinds]
      (is (str/includes? s kind) (str kind " is missing from the primer")))))

(deftest composition-block-asks-for-the-remedy-and-says-what-refusing-buys
  ;; The reviewer is the only reader that knows which move the defect in front
  ;; of it actually needs. Offered the values without being told that a split is
  ;; refused ON PURPOSE, it reaches for the nearest performable word and the
  ;; loop performs it.
  (let [s (prompts/composition-block {:layers two-layers})]
    (doseq [{:keys [remedy]} prompts/remedy-vocabulary]
      (is (str/includes? s remedy) (str remedy " is missing from the primer")))
    (is (str/includes? s "not for its kind"))
    (is (str/includes? s "refused and put to a human"))))

(deftest composition-block-is-nil-below-two-layers
  ;; Not a degradation: with nothing to compose the whole-stack target IS the
  ;; branch review, and priming it as a composition pass would tell it to
  ;; report only findings that cannot exist.
  (is (nil? (prompts/composition-block nil)))
  (is (nil? (prompts/composition-block {:layers []})))
  (is (nil? (prompts/composition-block {:layers [(first two-layers)]}))))

(deftest warden-prompt-shows-a-composition-findings-kind-and-span
  (let [out (prompts/warden-prompt
             {:findings [{:id "aa11" :priority 2 :title "t" :body "b"
                          :reach :structural :from-layer "stack"
                          :kind :misplaced-cut :layers ["series" "banner"]}]
              :history [] :design design})]
    (is (str/includes? out "reported-by stack · misplaced-cut · across series + banner"))))

(deftest warden-prompt-recuts-a-bad-cut-instead-of-handing-it-to-a-fixer
  ;; A fixer can only patch one side of a seam, and a patched seam converges —
  ;; so the round reports success and the wrong cut ships.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "the remedy is the SHAPE of the stack"))
    (is (str/includes? out "makes that cut permanent"))
    (is (str/includes? out "will move or merge them"))))

(deftest warden-prompt-attributes-a-composition-finding-by-what-it-spans
  ;; The highest-layer rule itself is guarded above; this is the new half — the
  ;; warden is no longer guessing the span off file lists, the pass reports it.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})]
    (is (str/includes? out "names the ones it spans after `across`"))
    (is (str/includes? out "spans only ONE layer")
        "a stack finding naming one layer is that layer's own, reported twice")))

(deftest an-unlayered-branch-is-never-asked-for-an-owner-layer
  ;; With no layers there is no label to attribute to, and asking anyway got a
  ;; file path back on every ruling of a run — a nonsense value the loop then
  ;; absorbed in silence.
  (let [flat (prompts/warden-prompt {:findings findings :history [] :design design})
        lay  (prompts/warden-prompt {:findings findings :history [] :design design
                                     :toc a-toc})]
    (is (not (str/includes? flat "\"owner_layer\":"))
        "the field is absent from the answer shape, not merely unexplained")
    (is (str/includes? flat "there is no owner_layer to give"))
    (is (str/includes? flat "single unlayered branch"))
    (is (str/includes? lay "\"owner_layer\":"))))

(deftest a-multi-layer-stack-finding-is-not-closed-as-a-duplicate
  ;; The one-layer rule says a stack finding naming a single layer belongs to
  ;; that layer. Applied to two, it swallows the only cut-level signal a round
  ;; produced — the remedy can be a duplicate while the observation is not.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})]
    (is (str/includes? out "spanning TWO"))
    (is (str/includes? out "Do not close it `duplicate`"))
    (is (str/includes? out "absorbs the only cut-level signal"))))

(deftest the-warden-can-park-a-recurrence-with-no-design-record
  ;; It diagnosed a three-round oscillation and had no disposition for it, so it
  ;; ruled fix a third time. The licence rests on the run's own history.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design nil})]
    (is (str/includes? out "RECURRENCE"))
    (is (str/includes? out "do NOT need a design record"))
    (is (str/includes? out "Park on RECURRENCE still applies"))))

(deftest a-composition-finding-the-loop-cannot-move-is-parkable-with-no-design
  ;; Run review-74e50bd5 found an `aggregate` defect whose answer was a boundary
  ;; decision, on a branch carrying no design record. `fix` the warden ruled out
  ;; itself, `recut` wants a move the kind does not have, and park offered a
  ;; design invariant or a recurrence — neither available. It fell through to
  ;; `deviation`, which settles AND keeps, so the run reported 0 remaining and
  ;; terminated clean on a question nobody had answered.
  (let [park (some #(when (= :park (:disposition %)) (:means %))
                   prompts/disposition-vocabulary)]
    (is (str/includes? park "NO MOVE")
        "the ground has a name the rest of the prompt can refer to")
    (is (str/includes? park "do NOT need a design record")
        "and it is reachable on a branch the reviewed work is free not to give one")
    (doseq [{:keys [kind]} prompts/composition-kinds]
      (is (not (str/includes? park kind))
          (str "the ground is stated over the finding's own kind and the RECUT"
               " list, never over an enumeration: naming " kind " here is how the"
               " next kind added falls out of it in silence")))))

(deftest the-no-design-branch-keeps-every-ground-that-is-not-the-record
  ;; It removes ground (a), which is right, and used to leave RECURRENCE as the
  ;; only park a design-less run could reach — three lines above telling the
  ;; warden that the kinds no fixer should get are still not a fixer's. Both
  ;; true, and together they name no destination at all.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design nil})]
    (is (str/includes? out "So does park on NO MOVE")
        "the ground that rests on the finding survives, as recurrence does")
    (is (str/includes? out "not a `deviation`")
        "and the settling door the warden went through instead is named")))

(deftest the-composition-pass-is-forbidden-the-module-boundary-subject
  ;; Where a module boundary belongs is judged before code exists, by the design
  ;; round's `decomposable`, which reads the surveyed modules. This pass has
  ;; neither. Of the 19 parked misplaced-cut findings in the corpus, several were
  ;; module-boundary observations wearing a layer's clothes — "put the lock
  ;; protocol in a database foundation layer" — and every one of them was ruled
  ;; un-actionable after costing a round.
  (let [out (prompts/composition-block
             {:layers [{:label "a" :from "x" :tip "y"}
                       {:label "b" :from "y" :tip "z"}]})]
    (is (str/includes? out "MODULE BOUNDARIES ARE NOT YOUR SUBJECT"))
    (is (str/includes? out "decomposable")
        "and it names where the subject does belong")
    (is (str/includes? out "belongs in a Y layer")
        "the phrasing to recognise it by is given")
    (testing "and the pass is told what earns a finding instead"
      (is (str/includes? out "WHAT EARNS A FINDING HERE"))
      (is (str/includes? out "INTERMEDIATE revisions")
          "its value is the reach no other reader has, not the wider range")
      (is (str/includes? out "Coming back empty is the common\ncorrect answer")))))

(deftest a-cut-kind-with-no-mechanical-remedy-is-not-a-fixers-work
  ;; claim-falsified asks about the cut and names no move the loop can make.
  ;; Hardcoding two kind names sent it to fixers, and their minimal edits made
  ;; the seam harder to see rather than gone.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})
        cut-kinds (->> prompts/composition-kinds (filter #(= :cut (:asks %))))]
    (is (str/includes? out "NOT A FIXER'S WORK"))
    (doseq [k (remove #(or (:remedy %) (= :merged-tree (:costs %))) cut-kinds)]
      (is (str/includes? out (str "- " (:kind k)))
          (str (:kind k) " is listed as something no fixer should get")))
    (doseq [k (filter #(and (:remedy %) (not= :packaging (:costs %)))
                      prompts/composition-kinds)]
      (is (str/includes? out (str "- " (:kind k) " → " (name (:remedy k))))
          (str (:kind k) " is listed as a recut with its move")))
    ;; A remedy is no longer reason enough to perform one. A packaging kind has
    ;; a fold or a reorder available and is still advisory, because the layers
    ;; are collapsed before the branch lands.
    (doseq [k (filter #(= :packaging (:costs %)) prompts/composition-kinds)]
      (is (str/includes? out (str "- " (:kind k) "\n"))
          (str (:kind k) " is listed"))
      (is (not (str/includes? out (str "- " (:kind k) " → ")))
          (str (:kind k) " must not be offered as a recut")))
    (is (str/includes? out "ADVISORY")
        "the advisory destination is named")))

(deftest a-cut-kind-whose-defect-lands-is-fixed-where-a-layer-can-place-it
  ;; orphaned-by-scope is a defect in the merged tree. Listed as no fixer's
  ;; work, a placeable code defect every layer's scope pushed away was ruled
  ;; deviation by kind alone and stood unrepaired across rounds.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})
        [before placeable] (str/split out #"FIX WHERE PLACEABLE" 2)
        no-fix (subs before (str/index-of before "NOT A FIXER'S WORK"))
        kinds (->> prompts/composition-kinds
                   (filter #(and (= :cut (:asks %)) (not (:remedy %))
                                 (= :merged-tree (:costs %)))))]
    (is (seq kinds) "the taxonomy still has such a kind")
    (doseq [k kinds]
      (is (str/includes? placeable (str "- " (:kind k) "\n"))
          (str (:kind k) " is offered to a fixer when placeable"))
      (is (not (str/includes? no-fix (str "- " (:kind k) "\n")))
          (str (:kind k) " is not listed as no fixer's work")))
    (is (str/includes? placeable "highest layer that may edit the file"))
    (is (str/includes? placeable "where a boundary belongs")
        "a boundary question stays a decision")))

(deftest the-warden-is-told-what-a-recut-actually-performs
  ;; It rules `recut` and the loop decides what happens next. Told only which
  ;; move each kind maps to, it reads the routing table as a promise, and a
  ;; recut the reshape stage refuses for its remedy looks like the loop losing
  ;; the finding rather than answering it.
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design
                                    :toc a-toc})]
    (is (str/includes? out "only where the finding's own"))
    (is (str/includes? out "refused and becomes a park"))
    (is (str/includes? out "Rule it `recut` all the same")
        "or the warden routes around the one record the refusal leaves")))

(deftest the-warden-sees-the-designs-claimed-decomposition
  ;; Without it the warden cannot tell that the stack has three layers where the
  ;; design named two — a finding about the cut nothing else in the loop reaches.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :toc a-toc
              :design (assoc design :layers [{:claim "the ledger holds a decision"
                                              :mode :structural}])})]
    (is (str/includes? out "CLAIMED DECOMPOSITION"))
    (is (str/includes? out "the ledger holds a decision"))
    (is (str/includes? out "A layer the design NEVER NAMED is a finding"))))

(deftest the-warden-holds-no-stack-to-a-design-that-names-its-strata
  ;; A design naming its strata states no cut, so there is no layering to hold the stack to — and a
  ;; warden left to the layered rule would read every layer as one the design never named.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :toc a-toc
              :design (assoc design :strata ["canvas.order.strata/totals"])})]
    (is (str/includes? out "THE STRATA THIS CHANGE TOUCHES"))
    (is (str/includes? out "canvas.order.strata/totals"))
    (is (str/includes? out "no layer is a finding for not being named in it"))
    (is (not (str/includes? out "A layer the design NEVER NAMED is a finding")))))

(deftest the-fixer-is-told-what-the-warden-wrote-for-it
  ;; :because is addressed to this reader — why the finding is real, or which
  ;; layer it was moved to and why. It was produced every round and rendered to
  ;; nobody.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :file "a.clj"
                          :line-start 1 :line-end 2
                          :kind "misplaced-cut" :across ["core" "wiring"]
                          :because "moved down: core is where the guarantee is dropped"}]})]
    (is (str/includes? out "moved down: core is where the guarantee is dropped"))
    (is (str/includes? out "misplaced-cut"))
    (is (str/includes? out "spans core, wiring"))))

(deftest a-fixer-that-moves-a-resource-checks-every-exit-of-the-scope
  ;; A sweep looks for siblings of the finding. A reorder that opens a leak on
  ;; another exit of the same with-open is no sibling of anything, and one run
  ;; settled two such leaks its own fixers had made, a round each. The clause is
  ;; unconditional: nothing before the fixer runs can tell a repair that moves a
  ;; resource's lifetime from one that does not.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? out "SCOPES YOU RESTRUCTURE"))
    (is (str/includes? out "for EVERY resource the scope holds")
        "the second leak was on a resource the finding never named")
    (is (str/includes? out "a throw from a release itself")
        "a throwing close skipping the cleanup after it is the exit a reorder most often opens")))

(deftest a-fixer-verifies-in-the-repl-with-at-most-one-shard
  ;; One fixer ran the same CI shard six times, ten minutes each, and was killed
  ;; on its budget with "focused, not a whole suite" already in its prompt.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? out "session's running REPL"))
    (is (str/includes? out "Run a CI shard\nat most ONCE"))))

(deftest a-fixer-is-handed-its-own-scratch-directory
  ;; With none named, a fixer whose REPL client hung wrote probes and a
  ;; hand-built client into shared /tmp, out of reach of every reader of the run.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]
                                 :scratch "/runs/r1/fix-core-round-2-scratch"})]
    (is (str/includes? out "  /runs/r1/fix-core-round-2-scratch\n"))
    (is (str/includes? out "never in /tmp")))
  (is (not (str/includes? (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})
                          "SCRATCH"))
      "a prompt with no directory to name names none"))

(deftest the-warden-is-asked-which-round-made-a-new-defect
  ;; Without the question and the current round the warden has nothing to put
  ;; in the field, and the settled count cannot separate the loop's own defects.
  (let [out (prompts/warden-prompt {:findings findings :history [] :round 3})]
    (is (str/includes? out "\"introduced_by_round\""))
    (is (str/includes? out "This is round 3."))))

(deftest the-fixer-is-bounded-by-the-layer-it-is-working-on
  ;; "Make the MINIMAL change" is the only guidance a fixer had, and for a defect
  ;; spanning a seam the minimal change is a patch on whichever side it was
  ;; reported from.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack a-toc
              :layer {:label "core" :claim "the ledger holds a decision"
                      :out-of-scope "the surface that reads it"}})]
    (is (str/includes? out "It claims: the ledger holds a decision"))
    (is (str/includes? out "OUT OF SCOPE: the surface that reads it"))
    (is (str/includes? out "That is a prohibition"))))

(deftest a-fixer-with-no-layer-gets-no-empty-brief
  ;; A flat branch has no layer to be bounded by, and a heading with nothing
  ;; under it reads as a bound that was checked and found empty.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (not (str/includes? out "ONE LAYER OF A STACKED CHANGE")))))

(deftest a-fixer-on-a-flat-change-is-told-every-file-it-touches-is-its-own
  ;; A flat fixer held only a finding's "the repair is written in" and took it
  ;; for its fence: it filed the defect the next round reported as a SIBLING
  ;; "in a file I couldn't edit", in a file the change touched.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"
                                             :repair-files ["a.clj"]}]
                                 :files ["a.clj" "b.clj"] :base-rev "abc123"})]
    (is (str/includes? out "YOUR CHANGE — this branch has no layers"))
    (is (str/includes? out "yours to edit: a.clj, b.clj"))
    (is (str/includes? out "jj diff --name-only --from abc123 --to @")
        "a path past the list's cap can still be settled")
    (is (str/includes? out "starts, not where your edits must stop")
        "the repair line is a place to start, not a fence")
    (is (not (str/includes? out "A file outside this list"))
        "the list fences no ruled finding: only a sibling outside it is named"))
  (is (not (str/includes? (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]
                                                :stack a-toc :layer {:label "core"}
                                                :files ["a.clj"]})
                          "YOUR CHANGE"))
      "a layered fixer's own files are its row in the stack"))

(deftest a-swept-member-in-an-editable-file-is-never-a-limit
  ;; A swept fixer enumerated a member and declined it under "a limit you know
  ;; about goes in your account" ("I believe that doesn't happen"); the next
  ;; round reported it and a whole fix round closed it.
  (let [swept (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})
        plain (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? swept "never a limit in your account"))
    (is (str/includes? swept "SIBLING you judged harmless"))
    (is (str/includes? swept "the sweep's to repair or to show is no member")
        "the limit clause yields to the sweep")
    (is (str/includes? plain "not into shipped code.\n")
        "with no sweep the limit clause stands as it was")
    (is (not (str/includes? plain "SWEEP below")))))

(deftest a-layer-that-declared-nothing-is-still-told-it-is-in-a-stack
  ;; The block used to be gated on the brief, so a stack whose layers carry no
  ;; Claims and no Out of scope told its fixer nothing about being in a stack at
  ;; all — which is how one edited a file the layer above it owns.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "bench" :files ["bench.clj" "doc.md"]}
                      {:label "doc" :files ["doc.md"]}]
              :layer {:label "bench" :files ["bench.clj" "doc.md"]}})]
    (is (str/includes? out "ONE LAYER OF A STACKED CHANGE — bench")
        "a layer that claims nothing is still a layer, and the fixer is standing in one")
    (is (str/includes? out "It is layer 1 of 2, bottom to top")
        "which layer it is decides which rows are above it")))

(deftest the-fixer-is-given-the-files-of-the-layers-above-its-own
  ;; The rollback this exists to stop: the fixer edited a file its own layer and
  ;; the layer above both touch, the rebase conflicted, and the whole repair was
  ;; restored away. Nothing in the prompt had named the overlap, though the run
  ;; had built the map that shows it.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "bench" :files ["bench.clj" "doc.md"]}
                      {:label "doc" :files ["doc.md"]}]
              :layer {:label "bench" :files ["bench.clj" "doc.md"]}})]
    (is (str/includes? out "THE LAYERS ABOVE YOURS"))
    (is (str/includes? out "2. doc — doc.md")
        "the file list is the whole point: a label cannot answer whose file this is")
    (is (str/includes? out "rolled back and lost")
        "what it costs to edit one is why the fixer should not")
    (is (str/includes? out "answer it `belongs-in` that file")
        "a file it may not touch reaches the layer that owns it only if it is said")))

(deftest the-top-layer-is-told-nothing-is-above-it
  ;; A block that lists layers above and then lists none reads as a lookup that
  ;; failed. The top layer has a real answer and it is worth having: nothing is
  ;; rebased onto its fix, so no file is out of reach.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "core" :files ["a.clj"]}
                      {:label "wiring" :files ["b.clj"]}]
              :layer {:label "wiring" :files ["b.clj"]}})]
    (is (str/includes? out "you are the top layer"))
    (is (not (str/includes? out "THE LAYERS ABOVE YOURS")))))

(deftest a-layer-the-stack-no-longer-names-gets-no-positional-claim
  ;; The reshape stage rewrites layers between the review that built this map and
  ;; the repair that reads it. A row that no longer matches is worse than no row
  ;; when what the row asserts is which files belong to whom.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "core" :files ["a.clj"]}
                      {:label "wiring" :files ["b.clj"]}]
              :layer {:label "folded"}})]
    (is (str/includes? out "ONE LAYER OF A STACKED CHANGE — folded")
        "it is still in a stack, and that much is known")
    (is (not (str/includes? out "bottom to top")))
    (is (not (str/includes? out "THE LAYERS ABOVE YOURS")))))

(deftest sweep-widens-one-finding-into-its-family
  ;; The warden sees the class and had no field to name it in, so rounds
  ;; surfaced its members one per round.
  (let [swept (prompts/fix-prompt
               {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})
        plain (prompts/fix-prompt
               {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? swept "SWEEP"))
    (is (str/includes? swept "find its siblings and fix those too"))
    (is (not (str/includes? plain "SWEEP")))))

(deftest a-sweep-searches-the-defect-class-not-the-diff
  ;; A sweep bounded to "this layer" is bounded to the patch, and the sibling
  ;; that then survives is the pre-existing line beside the one just edited —
  ;; one run swept an envelope-construction class, fixed the site in its diff,
  ;; and left the identical defect two lines above it for a design verdict to
  ;; catch two rounds later.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "over the defect CLASS, not over this")
        "the class is the search space; the diff is where the first instance happened to be")
    (is (not (str/includes? out "audit this layer"))
        "a layer is its diff, so bounding the search to it excludes pre-existing siblings")
    (is (str/includes? out "NAMED in your final message")
        "a sibling out of this fixer's reach reaches the next round only if it is said")))

(deftest a-sweep-searches-by-signature-rather-than-reading-the-files-whole
  ;; The whole-surface read is the prefix every swept finding's search shares,
  ;; so a fixer holding several front-loads all of it: one handed three findings
  ;; the warden had settled spent 42 tool calls, every one a read, and landed no
  ;; edit before a person stopped it.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "SEARCH for it rather than reading for it")
        "the sibling is found by what the class has in common, not by re-reading the surface")
    (is (str/includes? out "Name the signature the class shares")
        "a search the fixer cannot state is one nothing downstream can check")
    (is (str/includes? out "what you searched for")
        "a signature that hit nothing is an answer; a read that found nothing leaves none")
    (is (not (str/includes? out "read every file this change touched"))
        "reading the whole surface costs the round the repairs were supposed to land in")))

(deftest a-sweep-follows-the-cause-past-the-cited-file
  ;; A sweep that searched only the cited file repaired the cause's instances
  ;; there, and the next round named the cause in another namespace still in
  ;; place: the repair moved where the dependence entered.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "where the finding says the CAUSE is")
        "the search goes where the cause is, not only where the finding was cited")
    (is (str/includes? out "UNREPAIRED <id> belongs-in <file>")
        "a cause beyond the layer's files is reported in the form that keeps the finding open")))

(deftest a-swept-repair-lands-before-the-search-that-follows-it
  ;; A fixer killed on its budget has whatever the tree holds committed as its
  ;; repair, so the phase is incremental only if the edits precede the reading.
  ;; The per-finding prose alone did not hold it: with several findings the
  ;; shared read came first and three adjudicated defects were repaired zero
  ;; times.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "ORDER — repair first, everything else second")
        "what survives an early ending is what is already in the tree")
    (is (str/includes? out "Fix it and land that repair; only then")
        "the sweep block orders the same thing where the search is actually given")
    (is (< (.indexOf out "ORDER — repair first") (.indexOf out "SWEEP:"))
        "the fixer reads the ordering before it reads the search it governs")))

(deftest every-fixer-is-ordered-to-repair-before-it-orients
  ;; The ordering used to render only for a swept finding, on the reading that
  ;; with no search ordered there is no second. There is: the orienting read.
  ;; Over eighty-one fixer launches 37% of the phase elapsed before the first
  ;; source edit — against 23% after the last — and the reason the clause gives,
  ;; that a kill lands whatever the tree holds, never mentioned sweeps.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? out "ORDER — repair first, everything else second"))
    (is (str/includes? out "before any wider reading"))))

(deftest a-fixer-with-nothing-to-sweep-is-not-pointed-at-a-sweep
  ;; The ordering is unconditional; the half of its sentence that names a SWEEP
  ;; section is not. Pointing at a section the prompt did not render reads as a
  ;; lookup that failed — a reason to doubt the rest of it, not to obey it.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (not (str/includes? out "SWEEP")))
    (is (str/includes? out "before any wider reading.")
        "the sentence ends where the swept variant would go on to name the search")))

(deftest a-fixer-is-pointed-at-the-lines-the-finding-names
  ;; The longest orientations measured were whole-file reads of files the
  ;; finding already carries a line range in. The deferred read is the ORIENTING
  ;; one — saying so is what keeps it off the whole-file re-read that MINIMAL
  ;; asks for, which belongs to finishing a repair rather than starting one.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? out "Start from those lines"))
    (is (str/includes? out "ORIENTING"))
    (is (str/includes? out "Re-read\neach artifact you edit WHOLE before you finish")
        "the finishing re-read is still asked for")))

(deftest a-sweep-whose-class-already-came-back-asks-for-a-different-remedy
  ;; Enumerating the instances is the remedy the class has already survived. Of
  ;; six sweeps ordered in one run three classes returned the next round, and
  ;; both that held did so because the fixer changed what the instances were
  ;; derived from rather than by finding more of them.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true
                          :swept-before [2 3]}]})]
    (is (str/includes? out "already swept in rounds 2, 3")
        "the fixer starts cold every round and cannot tell a repeat from a first sweep")
    (is (str/includes? out "are DERIVED from, so the class cannot have another")
        "the remedy a returning class needs is at the source, not at the sites")
    (is (not (str/includes? out "find its siblings and fix those too"))
        "asking again for the enumeration that just failed buys another round of it")
    (is (str/includes? out "say THAT in your final")
        "a class with no common source is answered by saying so, not by a third sweep")))

(deftest one-earlier-sweep-is-named-in-the-singular
  ;; The count is the whole force of the sentence, so a plural over one round
  ;; reads as sloppiness and undercuts it.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true
                          :swept-before [2]}]})]
    (is (str/includes? out "already swept in round 2,"))
    (is (not (str/includes? out "swept in rounds")))))

(deftest a-first-sweep-is-still-asked-to-enumerate
  ;; Finding the siblings IS the remedy until it has been tried and failed.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "find its siblings and fix those too"))
    (is (not (str/includes? out "SWEEP AGAIN")))))

(deftest a-fixer-is-told-what-the-warden-settled-on-its-own-layer
  ;; The prompt rendered the findings dispositioned :fix and nothing else, so a
  ;; decision to LIVE with a defect reached the fixer as silence. One handed a
  ;; single finding rewrote two of the three sites named by a deviation the same
  ;; round had kept, and the run still reported the deviation as standing.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :settled [{:id "0f2ea8d2" :title "changelog contradicts the branch"
                         :disposition :deviation
                         :of "recording.clj documents the pre-branch modes"
                         :file "recording.clj" :line-start 1 :line-end 24}]})]
    (is (str/includes? out "ALREADY DECIDED"))
    (is (str/includes? out "0f2ea8d2 changelog contradicts the branch → deviation"))
    (is (str/includes? out "recording.clj documents the pre-branch modes")
        "a deviation without its claim is a title the fixer cannot weigh against the code")))

(deftest a-settled-decision-is-located-in-the-tree
  ;; The one thing this block carries that the warden's does not. The warden has
  ;; the finding in front of it; the fixer has the repository, and a decision it
  ;; cannot find is one it can only honour by accident.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :settled [{:id "aa11" :title "no backoff on reconnect"
                         :disposition :declined
                         :because "the caller owns the retry budget"
                         :file "transport.clj" :line-start 410 :line-end 418}]})]
    (is (str/includes? out "transport.clj:410-418"))
    (is (str/includes? out "the caller owns the retry budget")
        "a decision a fixer is asked to honour has to come with its grounds")))

(deftest a-fixer-that-disagrees-with-a-decision-is-sent-to-the-round-not-the-code
  ;; Editing a settled finding does not retract the ruling, so the branch and the
  ;; run's published account of it come apart with nothing to notice. The fixer
  ;; in the incident DID recognise the edit as out of its brief and made it
  ;; anyway, because the prompt offered it nowhere else to put the objection.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :settled [{:id "aa11" :title "x" :disposition :declined
                         :because "shipping it"}]})]
    (is (str/includes? out "leave these exactly as they are"))
    (is (str/includes? out "does not retract the ruling")
        "why an edit is worse than useless here is the whole argument for not making one")
    (is (str/includes? out "name the id")
        "disagreement has to have a destination or it becomes an edit")))

(deftest the-deviation-clause-appears-only-where-a-deviation-does
  ;; A block that explains a word absent from its own list teaches the reader to
  ;; skim the rest of it.
  (let [with (prompts/fix-prompt
              {:findings [{:priority 1 :title "t" :body "b"}]
               :settled [{:id "a" :title "x" :disposition :deviation :of "the claim"}]})
        without (prompts/fix-prompt
                 {:findings [{:priority 1 :title "t" :body "b"}]
                  :settled [{:id "a" :title "x" :disposition :declined
                             :because "shipping it"}]})]
    (is (str/includes? with "BOTH are being kept"))
    (is (not (str/includes? without "BOTH are being kept")))))

(deftest a-fixer-with-nothing-settled-against-its-layer-gets-no-empty-block
  ;; A heading with nothing under it reads as a bound that was checked and found
  ;; empty, which is a different claim from no bound at all.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (not (str/includes? out "ALREADY DECIDED")))))

(deftest minimal-does-not-license-leaving-an-artifact-contradicting-itself
  ;; For a declarative artifact the smallest edit that resolves a finding is
  ;; often the one that breaks it: one round declared a field required on a
  ;; schema without supplying it at the outcomes, and the next round existed to
  ;; report the spec as self-contradictory.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})]
    (is (str/includes? out "MINIMAL bounds how much you change, not what you may leave broken")
        "minimality is about the size of the edit, not about what may be left broken")
    (is (str/includes? out "leave it self-consistent"))
    (is (str/includes? out "say so in your final\nmessage")
        "a consistency repair too big to make must be reported, not silently skipped")))

(deftest the-composition-pass-is-told-what-it-already-reported
  ;; It is the only reader that can see across layers and it starts cold every
  ;; round, so it returns the same seam rather than looking further.
  (let [layers [{:label "core" :index 1 :from "a" :tip "b"}
                {:label "wiring" :index 2 :from "b" :tip "c"}]
        cold (prompts/composition-block {:layers layers})
        warm (prompts/composition-block
              {:layers layers
               :already-reported [{:round 1 :title "the migration and its reader split"
                                   :kind "misplaced-cut"}]})]
    (is (not (str/includes? cold "WHAT YOU ALREADY REPORTED")))
    (is (str/includes? warm "WHAT YOU ALREADY REPORTED IN THIS RUN"))
    (is (str/includes? warm "the migration and its reader split"))
    (is (str/includes? warm "round 1"))
    (is (str/includes? warm "spend this round somewhere you have not looked"))))

(deftest the-reviewer-is-told-what-a-fixer-already-landed-here
  ;; Nobody in the loop was asked whether a fix closed what it was handed: the
  ;; reviewer that reads those lines next round is shown a diff and no history,
  ;; so a partially-completed sweep came back at the same window as a fresh
  ;; finding two rounds running.
  (let [out (prompts/prior-fixes-block
             [{:round 1 :commit "4d52d218"
               :findings [{:title "reject a bad enum before the blob insert" :sweep true}]
               :account "fixed the enum check; the V243 cross-field rule is untouched"}])]
    (is (str/includes? out "A FIXER ALREADY WORKED ON WHAT YOU ARE REVIEWING"))
    (is (str/includes? out "4d52d218") "the commit, so the claim can be checked against it")
    (is (str/includes? out "reject a bad enum before the blob insert"))
    (is (str/includes? out "[SWEEP]")
        "a sweep is where a partial fix costs most — its siblings are at these lines")
    (is (str/includes? out "the V243 cross-field rule is untouched")
        "the fixer's own account is what tells the reviewer where to look")
    (is (str/includes? out "CLAIM about the code, not a record")
        "a reviewer that believes the account has been talked out of the diff")))

(deftest a-repair-the-stack-refused-says-the-code-is-unchanged
  ;; A rolled-back repair leaves the range byte-identical, so the reviewer that
  ;; reads it next has no diff to notice and every finding under it is still
  ;; true. One round-2 reviewer re-read exactly such a patch with nothing to
  ;; show it and returned `correct` on a P2 the round before had ruled `fix`.
  (let [out (prompts/prior-fixes-block
             [{:outcome :refused :round 1 :commit "f89f411b"
               :conflicted ["lktsqrrn" "llqpmolo"]
               :findings [{:title "add the digest to the owning contracts"}]
               :account "added the digest to all five contracts"}])]
    (is (str/includes? out "REFUSED")
        "the entry has to be readable as an attempt rather than as a repair")
    (is (str/includes? out "lktsqrrn")
        "what it conflicted with, because that is where the layer order is wrong")
    (is (str/includes? out "NOT in the range below")
        "a reviewer told a repair happened and not told it was undone believes
         the finding is closed — the failure this block exists to stop")
    (is (str/includes? out "added the digest to all five contracts")
        "the fixer's reading of an edit nobody else can now see")
    (is (str/includes? out "put back")
        "stated in the past, about an edit that is gone: present tense would
         make the account a claim about the code in front of the reviewer")
    (is (not (str/includes? out ", landed "))
        "nothing landed, and a change id beside a landed one reads as one")
    (is (not (str/includes? out "f89f411b"))
        "the refused commit rides on the row for the readers that can open it,
         and this one cannot")))

(deftest a-fixer-that-changed-nothing-is-shown-with-its-argument
  ;; A decline leaves the range byte-identical, exactly as a refusal does, and
  ;; its account can be the run's most decisive evidence: one recorded an
  ;; integration test executed and the refusal firing on the case its finding
  ;; described, and the next reviewer of that patch was shown none of it.
  (let [out (prompts/prior-fixes-block
             [{:outcome :declined :round 3
               :findings [{:title "a drag order reaches a single-choice question"}]
               :account "ran the integration test: the handler refuses the drag_order post"}])]
    (is (str/includes? out "ARGUED — no edit was written")
        "read as an attempt that wrote nothing, not as a repair to look for")
    (is (not (re-find #"(?i)declined" out))
        "`declined` is the warden's word for a defect the branch decided to
         ship; one word for both reads a fixer's refusal as that decision")
    (is (str/includes? out "a drag order reaches a single-choice question"))
    (is (str/includes? out "the handler refuses the drag_order post")
        "where the fixer looked and why it stopped, which is what the reviewer checks")
    (is (str/includes? out "evidence to check against the code, not a ruling")
        "a reviewer that takes the argument as settled has been talked out of
         the code, which is worse than never being told")
    (is (not (str/includes? out ", landed "))
        "nothing landed")
    (is (not (str/includes? out "An entry marked REFUSED"))
        "a marker no entry carries is not explained: the block is paid for on
         every round of every layer a fixer touched")))

(deftest a-repair-that-landed-above-says-the-defect-is-still-in-range
  ;; A layer is read at its own head, so a repair for what it reported that
  ;; landed higher up is not in its range and the defect is. Shown as a bare
  ;; landed entry, it reads as a repair that failed; not shown, as a defect
  ;; nobody touched — one layer re-raised such a defect every round after.
  (let [out (prompts/prior-fixes-block
             [{:outcome :landed :above true :layer "splice-recordings" :round 2
               :commit "c0815bd9"
               :findings [{:title "carry the continuation through the collector"}]
               :account "close-session! records the continuation in the same swap"}])]
    (is (str/includes? out "ABOVE — landed on splice-recordings at c0815bd9")
        "which layer holds the repair, and the commit to open, since this range
         cannot show it")
    (is (str/includes? out "still in the range below")
        "the reviewer will see the defect, and has to be told that is expected")
    (is (str/includes? out "gone in the merged tree"))
    (is (str/includes? out "NOT a finding")
        "reporting it again re-opens a defect the stack has already closed")
    (is (str/includes? out "close-session! records the continuation in the same swap")
        "the account is what says how far the repair reaches")
    (is (not (str/includes? out ", landed c0815bd9"))
        "a bare landed commit is a claim the edit is inside the range")
    (is (not (str/includes? out "An entry marked REFUSED"))))

  (testing "a block with no such entry does not explain the marker"
    (is (not (str/includes? (prompts/prior-fixes-block
                             [{:outcome :landed :round 1 :commit "c1" :findings [{:title "t"}]}])
                            "ABOVE")))))

(deftest a-target-no-fixer-touched-is-told-nothing
  ;; nil, not an empty heading: a block saying a fixer worked here and naming
  ;; nothing reads as a repair the reviewer failed to be shown.
  (is (nil? (prompts/prior-fixes-block []))))

(deftest a-long-fixer-account-keeps-both-of-its-ends
  ;; An account opens with what the fixer changed and closes with what it could
  ;; not — the sibling in another layer it was ordered to name rather than
  ;; touch. Cutting the tail is the one cut that costs a reader anything, and it
  ;; is the cut a length cap makes by default: one account lost its whole sweep
  ;; section, and both siblings named in it, to exactly this.
  (let [out (prompts/prior-fixes-block
             [{:round 1 :commit "c1" :findings [{:title "t"}]
               :account (str "landed the enum guard"
                             (apply str (repeat 4000 "x"))
                             "siblings I did not touch: deploy.yml:211")}])]
    (is (str/includes? out "landed the enum guard")
        "what the fixer changed is the head of every account")
    (is (str/includes? out "siblings I did not touch: deploy.yml:211")
        "and what it could not reach is the tail — the half a cap silently ate")
    (is (str/includes? out "chars elided")
        "a reader has to be able to tell a whole account from a cut one, and that
         the two halves it is holding are not adjacent")
    (is (< (count out) 2500)
        "the prompt is otherwise sized by how talkative one agent was")))

(deftest an-accounts-budget-is-bought-by-the-findings-it-covers
  ;; An account's length is set by how much the fixer was asked to do. Held flat
  ;; at one finding's worth, every account of one run — seven, 2001 to 3251
  ;; chars — was over the cap, including the three-finding one.
  (let [account (str "opening" (apply str (repeat 2400 "x")) "closing")
        one (prompts/prior-fixes-block
             [{:round 1 :commit "c1" :findings [{:title "t"}] :account account}])
        three (prompts/prior-fixes-block
               [{:round 1 :commit "c1" :account account
                 :findings [{:title "a"} {:title "b"} {:title "c"}]}])]
    (is (str/includes? one "chars elided")
        "one finding buys one finding's worth")
    (is (not (str/includes? three "chars elided"))
        "three repairs to describe is three times the account to describe them in")
    (is (str/includes? three account)
        "and it arrives whole, which is what the next reviewer has to check")))

(deftest a-multi-finding-account-keeps-the-close-of-every-repair
  ;; An account closes each repair where that repair's treatment ends, so on a
  ;; two-finding account the FIRST close sits in the middle of the text — which
  ;; is exactly where a single cut through the whole account lands. One
  ;; 4058-char account at budget 2400 lost the entire treatment of its second
  ;; finding to one 1658-char elision, including the residual the repair had
  ;; deliberately left; the post-loop verdict then found that residual breaks a
  ;; design invariant no reviewer had ever been shown it.
  (let [section (fn [head body close]
                  (str head "\n" body " " (apply str (repeat 1500 "x"))
                       "\n" close))
        account (str "two repairs landed.\n\n"
                     (section "## 1. Marker-bounded repair"
                              "took the marker boundary;"
                              "Residual: the alias map is still read once.")
                     "\n\n"
                     (section "## 2. Nested defmethods"
                              "walked every container;"
                              (str "Residual: a sibling form written after a "
                                   "nested method is captured as its body."))
                     "\n\nkondo: clean.")
        out (prompts/prior-fixes-block
             [{:round 1 :commit "c1" :account account
               :findings [{:title "a"} {:title "b"}]}])]
    (is (str/includes? out "the alias map is still read once")
        "the first repair's residual closes its section, not the account, so a
         cut through the whole text is aimed straight at it")
    (is (str/includes? out "a sibling form written after a nested method")
        "and the second repair's residual is what the next round needs — the one
         that went unraised for a round and came back as a broken invariant")
    (is (and (str/includes? out "took the marker boundary")
             (str/includes? out "walked every container"))
        "each repair still opens with what the fixer changed there")
    (is (str/includes? out "kondo: clean.")
        "the account's own tail survives as it did before")
    (is (< (count out) 3600)
        "cutting per section spends the same budget, not a budget per section")))

(deftest an-account-of-many-sections-is-cut-into-readable-ones
  ;; A section is shown as a head, an elision marker and a tail. Split far
  ;; enough and every share is too small to hold a sentence while the markers
  ;; themselves — which are not account text — outgrow what they separate.
  (let [account (str/join "\n\n"
                          (for [i (range 100)]
                            (str i ". item " i " " (apply str (repeat 90 "z")))))
        out (prompts/prior-fixes-block
             [{:round 1 :commit "c1" :findings [{:title "t"}] :account account}])]
    (is (< (count out) 2500)
        "a hundred sections at one finding's budget is still one finding's worth
         of prompt, or the cap has stopped bounding anything")
    (is (<= (count (re-seq #"chars elided" out)) 4)
        "adjacent sections past what the budget can serve are grouped and cut as
         one: a shorter account read in whole treatments beats a longer one read
         in fragments")))

(deftest the-warden-is-shown-every-fixers-account-and-the-layer-it-landed-on
  ;; A fixer under a sweep is ordered to name any sibling it may not touch, and
  ;; that text is rendered to the next reviewer OF ITS OWN LAYER — the one
  ;; reader it is by construction not about. One run ended `clean` with two
  ;; out-of-layer siblings named in an account, in a file another layer owned,
  ;; read by nobody.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :fix-outcomes
              [{:outcome :landed :layer "github-outcomes" :round 1 :commit "44249c19"
                :findings [{:title "the hotfix path skips the recorder" :sweep true}]
                :account (str "closed all three call sites. Siblings I did not "
                              "touch — outside this change: "
                              ".github/workflows/deploy_hotfix.yml:211 and :565.")}]})]
    (is (str/includes? out "WHAT THE FIXERS SAID ABOUT THE REPAIRS THEY LANDED"))
    (is (str/includes? out "github-outcomes")
        "the layer is a field the warden reads, because it is being asked to place
         the account's contents against a DIFFERENT one")
    (is (str/includes? out "deploy_hotfix.yml:211")
        "the named sibling is the whole reason this reader gets the account")
    (is (str/includes? out "[SWEEP]")
        "a sweep is where an unreachable sibling is expected, not incidental")
    (is (str/includes? out "PROMOTE it")
        "a sibling the warden can place becomes a finding of the round rather
         than a sentence about one")
    (is (str/includes? out "\"promote\"")
        "and the field it goes in is offered, because there is an account to
         promote out of")
    (is (str/includes? out "What you cannot place goes in `standing`")
        "what no layer could be found for is still reported — in the slot that
         reaches the ledger, rather than in a reason that reaches the run dir")))

(deftest the-warden-is-asked-what-it-is-leaving-standing-on-every-answer
  ;; Unconditional, unlike `promote` beside it: a promotion needs an account to
  ;; promote out of, and what the branch has open is something a round with no
  ;; fixes and no accounts holds just as well. Which round turns out to be the
  ;; last one is not knowable while it is running, so asking only on a `stop`
  ;; would mean asking the one warden that has already decided to say nothing.
  (let [out (prompts/warden-prompt {:findings findings :history []})]
    (is (str/includes? out "\"standing\""))
    (is (str/includes? out "STANDING — what you know is open and are handing to nobody"))
    (is (str/includes? out "carried onto the\nworkstream's ledger")
        "the reason it is not the `reason` is the reason it exists")
    (is (not (str/includes? out "\"promote\""))
        "and this run had no account to promote out of, which is what makes
         the pair's difference visible")))

(deftest the-warden-is-shown-this-rounds-set-asides-and-may-promote-one-against-the-design
  ;; A reviewer is not shown the record's rejected alternatives, so it set aside
  ;; code built the way a rejection refused as having no concrete impact. Shown
  ;; only to the verdict, after the last fixer had run, it became the verdict's
  ;; pressure on the design instead of a repair.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :set-aside [{:layer "route" :round 1
                           :observation "the route assembles the goal portion inline"
                           :why "could not establish impact"}]})]
    (is (str/includes? out "SEEN AND SET ASIDE BY A REVIEWER THIS ROUND"))
    (is (str/includes? out "route: the route assembles the goal portion inline — set aside: could not establish impact")
        "the observation, its layer and the reviewer's reason, as the reviewer wrote them")
    (is (str/includes? out "doing what a rejected alternative refused")
        "the warden is told what the reviewer could not check it against")
    (is (str/includes? out "\"promote\"")
        "and the field a promotion goes in is offered with no fixer account in the run")
    (is (str/includes? out "a row under SEEN AND SET ASIDE")
        "the promote field names the set-aside as what it may be filled from")
    (is (str/includes? out "STAYS set aside")
        "a set-aside departing from nothing in the design is not a lower bar for findings")))

(deftest a-set-aside-is-shown-to-the-warden-where-the-reviewer-placed-it
  ;; review-05def67f: two set-asides that departed from named claims named no
  ;; file, and the warden, told a set-aside naming none goes to `standing`,
  ;; carried them there for four rounds; the verdict then confirmed both.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :set-aside [{:layer "route" :round 1
                           :where "/w/src/route.clj:42"
                           :observation "the route assembles the goal portion inline"
                           :why "could not establish impact"}
                          {:layer "route" :round 1
                           :observation "no place given" :why "a doubt"}]})]
    (is (str/includes? out "- route (at /w/src/route.clj:42): the route assembles the goal portion inline")
        "the file and line the reviewer gave are what a promotion's `file` is taken from")
    (is (str/includes? out "- route: no place given")
        "a row the reviewer placed nowhere is still shown")
    (is (not (str/includes? out "you cannot\nplace it"))
        "and the warden is not told a set-aside naming no file is standing")))

(deftest a-set-aside-with-no-design-to-hold-it-against-offers-the-warden-nothing
  ;; The promotion's ground is a departure from the design; with no record
  ;; there is nothing to depart from, and the field would be an invitation to
  ;; fix what a reviewer already judged below the bar.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :set-aside [{:layer "route" :round 1 :observation "inline assembly" :why "no impact"}]})]
    (is (not (str/includes? out "SEEN AND SET ASIDE")))
    (is (not (str/includes? out "\"promote\"")))))

(deftest a-run-that-has-landed-no-fix-tells-the-warden-nothing-about-accounts
  ;; An empty heading reads as repairs the warden failed to be shown.
  (is (not (str/includes? (prompts/warden-prompt {:findings findings :history []})
                          "WHAT THE FIXERS SAID"))))

(deftest the-warden-is-told-which-findings-a-fixer-refused-and-why
  ;; A fixer that changes nothing leaves the finding at :fix, so without this
  ;; the next round hands the same finding to a fresh session and the warden
  ;; that could settle it never reads the argument the last fixer built.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :fix-outcomes [{:outcome :declined :layer "teacher-diary-section" :round 1
                              :findings [{:id "5cb720f4" :title "$ is not bound per element"}]
                              :account "Datastar 1.0.2 ships one global signal root"}]})]
    (is (str/includes? out "A FIXER WAS HANDED THESE AND CHANGED NOTHING"))
    (is (str/includes? out "teacher-diary-section"))
    (is (str/includes? out "5cb720f4"))
    (is (str/includes? out "Datastar 1.0.2 ships one global signal root"))
    (is (str/includes? out "argument, not a ruling")
        "the warden's own `declined` is a decision; a fixer refusing has decided nothing")
    (is (str/includes? out "RULING on its id")
        "an argument accepted in prose left the finding :open :fix on the ledger")))

(deftest the-fixer-answers-what-it-leaves-unrepaired-by-id
  ;; The fix stage settles, re-routes or stops on the answer, so the fixer has to
  ;; be told the id it answers by and the three forms it answers in.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"
                                             :id "r1" :handle "h1"}]})]
    (is (str/includes? out "id: h1") "the handle, as the stage names what it handed")
    (doseq [form ["absent <file>:<line>" "belongs-in <file>" "disputes"]]
      (is (str/includes? out (str "UNREPAIRED <id> " form))))))

(deftest the-fixer-says-it-finished-and-what-else-it-fixed
  ;; Silence was read as done, a structural remark as a partial remedy, and an
  ;; unhanded repair as nothing at all.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :id "h1"}]})]
    (is (str/includes? out "  UNREPAIRED none\n") "finishing is a line, not a silence")
    (is (str/includes? out "narrower than the warden's `because`")
        "partial is measured against the remedy ordered")
    (is (str/includes? out "  PRESSURE — ") "a structural remark has a line that owes nothing")
    (is (str/includes? out "  ALSO-FIXED <file>:<line> repair — "))
    (is (str/includes? out "never\ncopy or edit a red version over a file the branch tracks")
        "a kill commits whatever the tree holds")))

(deftest an-unverified-repair-is-put-to-the-next-reviewer
  (let [out (prompts/prior-fixes-block
             [{:outcome :landed :layer "core" :round 1 :commit "c1"
               :findings [{:id "e0" :title "extraction" :unverified true}]}])]
    (is (str/includes? out "extraction  [UNVERIFIED"))
    (is (str/includes? out "Nobody\nhas checked it"))))

(deftest the-fixer-reports-what-it-did-not-finish-and-what-it-ran
  ;; Fixers asked nothing about verification ran nothing, and a narrowed remedy
  ;; or an admitted leftover written as prose beside a landed edit was counted as
  ;; a repair.
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :id "h1"}]})]
    (doseq [form ["refuted <file>:<line>" "partial" "residual"]]
      (is (str/includes? out (str "UNREPAIRED <id> " form))))
    (is (str/includes? out "SIBLING <file>:<line>"))
    (is (str/includes? out "A defect your own repair introduced is never a SIBLING")
        "a regression the repair made is the handed finding's, not open work for the next reviewer")
    (is (str/includes? out "VERIFIED nothing") "what it ran is a required line, not prose")
    (is (str/includes? out "shown FAILING on the code\nbefore your repair")
        "a regression test never seen failing proves nothing about the repair")
    (is (str/includes? out "INERT HERE")
        "a git-reading gate in a jj workspace sees an empty diff and reports clean")
    (is (str/includes? out "Do not add a code path for an input you believe does not occur"))))

(deftest a-fixers-typed-lines-survive-any-cut-of-its-account
  ;; The account excerpt cut a sweep's named sites and a residual's file path
  ;; out of the middle of their sections, six runs running, and the warden
  ;; could only file them as unplaceable.
  (let [account (str "## Repair\nchanged the guard\n"
                     "## Sweep\n" (apply str (repeat 3000 "x")) "\n"
                     "- SIBLING src/login_codes.clj:190 — same unscoped read\n"
                     (apply str (repeat 3000 "y")) "\n"
                     "UNREPAIRED h1 residual — document_embeddings_test still unwritten\n"
                     "VERIFIED nothing — no REPL")
        out (prompts/prior-fixes-block [{:round 1 :commit "c1" :findings [{:title "t"}]
                                         :account account}])]
    (is (str/includes? out "chars elided") "the prose is still cut")
    (is (str/includes? out "SIBLING src/login_codes.clj:190 — same unscoped read"))
    (is (str/includes? out "UNREPAIRED h1 residual — document_embeddings_test still unwritten"))
    (is (str/includes? out "VERIFIED nothing — no REPL"))))

(deftest a-clean-sweeps-swept-line-survives-the-cut-of-its-account
  ;; A sweep that found nothing said so in prose, inside the middle the cut
  ;; removes; the next warden filed its conclusion as "cannot be read".
  (let [fix     (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :id "h1" :sweep true}]})
        account (str "**Repair:** changed the guard\n"
                     "**Sweep:** " (apply str (repeat 3000 "x")) "\n"
                     "SWEPT h1 — searched every POST handler; dismissed src/api.clj:88 because it is scoped\n"
                     "VERIFIED nothing — no REPL")
        out     (prompts/prior-fixes-block [{:round 1 :commit "c1" :findings [{:title "t"}]
                                             :account account}])]
    (is (str/includes? fix "SWEPT <id> — searched <what>; dismissed <file>:<line> because <why>, per <file>:<line>")
        "the fixer is asked for the sweep's negative result as a typed line")
    (is (str/includes? out "chars elided") "the prose is still cut")
    (is (str/includes? out "SWEPT h1 — searched every POST handler; dismissed src/api.clj:88 because it is scoped"))))

(deftest a-swept-dismissal-on-an-unread-premise-is-a-sibling-not-a-dismissal
  ;; A sweep dismissed a site because the value "comes from" a sibling function
  ;; nobody read; that function placed it elsewhere, and a later round found the
  ;; site broken. The dismissal must cite the deriving line, or stay open.
  (let [fix (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :id "h1" :sweep true}]})]
    (is (str/includes? fix "names after `per` the file:line you READ that\ndoes the deriving")
        "a derivation premise cites the line that derives it")
    (is (str/includes? fix "A premise about code you did not read, even in the\nsame file, dismisses nothing: write that site as a SIBLING")
        "an unread premise leaves the site open as a SIBLING")))

(deftest a-warden-is-shown-whole-the-account-section-a-standing-item-cites
  ;; A warden held a question unverifiable two rounds running because the prior
  ;; fixer account it cited was middle-cut; the answer was in the cut.
  (let [answer  "so `bytes-hash` computes it from its bytes for a hashless row"
        account (str "**Repair:** " (apply str (repeat 1500 "r")) "\n"
                     "**Profile:** " (apply str (repeat 800 "p")) " " answer " "
                     (apply str (repeat 800 "q")) "\n"
                     "**Notes:** " (apply str (repeat 1500 "n")) "\n")
        outcome [{:outcome :landed :layer "l" :round 2 :commit "c2"
                  :findings [{:title "t"}] :account account}]
        cut     (prompts/warden-prompt {:findings [] :history [] :fix-outcomes outcome})
        carried (prompts/warden-prompt
                 {:findings [] :fix-outcomes outcome
                  :history [{:iter 3 :warden {:standing [{:what "whether bytes-hash reads bytes for a hashless row; the account is elided"}]}}]})
        lasting (prompts/warden-prompt
                 {:findings [] :history [] :fix-outcomes outcome
                  :inherited-standing [{:what "the round-2 profile account cannot be read"}]})]
    (is (not (str/includes? cut answer)) "uncited, the section is cut as before")
    (is (str/includes? carried answer) "an earlier round's standing item names `bytes-hash`")
    (is (str/includes? lasting answer) "the last run's standing item names the Profile section")
    (is (str/includes? carried "chars elided") "a section nothing cites is still cut")))

(deftest the-warden-rules-on-what-a-landed-fixer-left-open
  ;; A fixer that partly refused a finding in prose and reported it fixed had
  ;; the refused part re-raised a round later, and the warden parked it as a
  ;; failed repair rather than ruling on the refusal.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :fix-outcomes [{:outcome :declined :layer "core" :round 2 :commit "c9"
                              :findings [{:id "f94e0553" :title "owners omitted"
                                          :answer :partial
                                          :evidence "the draft-door part does not hold"}]
                              :account "Repaired the scanner."}]})]
    (is (str/includes? out "A FIXER LANDED AN EDIT AND LEFT THESE OPEN"))
    (is (not (str/includes? out "CHANGED NOTHING\nIt read the finding"))
        "it wrote an edit, so it is no fixer that changed nothing")
    (is (str/includes? out "PARTIAL: the draft-door part does not hold")
        "the refused part and why, whole, is what the ruling is on")
    (is (str/includes? out "landed c9"))))

(deftest a-reviewer-sees-which-handed-findings-a-landed-fix-did-not-repair
  (let [out (prompts/prior-fixes-block
             [{:outcome :landed :round 1 :commit "c1"
               :findings [{:title "repaired one"} {:title "left one" :answer :residual}]}
              {:outcome :declined :round 1 :commit "c1"
               :findings [{:id "x" :title "left one" :answer :residual}]}])]
    (is (str/includes? out "left one  [RESIDUAL — not repaired]"))
    (is (not (str/includes? out "ARGUED"))
        "the decline beside a landed edit is that edit's row, not a fixer that wrote nothing")))

(deftest a-round-no-fixer-refused-anything-in-says-so-by-silence
  (let [out (prompts/warden-prompt {:findings findings :history []})]
    (is (not (str/includes? out "A FIXER WAS HANDED THESE")))))

(deftest the-warden-is-told-a-repair-exists-that-the-stack-refused
  ;; Same handle, same `fix` ruling, no commit: a refused repair reads to the
  ;; warden exactly like a defect no fixer could move, and back a third time it
  ;; reads as ground (b) — over a repair sitting in the operation log.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :fix-outcomes [{:outcome :refused :layer "resume-across-connections"
                              :round 1 :commit "797b4fef" :conflicted ["sptvtsxnvzzu"]
                              :findings [{:id "71ca41c9" :title "the first connection is guessed"}]
                              :account "repaired; recording_test.clj:453 fails without it"}]})]
    (is (str/includes? out "A FIXER REPAIRED THESE AND THE REPAIR WAS PUT BACK")
        "put back, not refused: the block beside it says `refused` of a fixer,
         and one verb for two actors is a warden conflating them")
    (is (str/includes? out "resume-across-connections, round 1, conflicted sptvtsxnvzzu")
        "the layer, the round and what the rebase collided with")
    (is (str/includes? out "71ca41c9 the first connection is guessed")
        "by id, so it joins to a finding below")
    (is (str/includes? out "recording_test.clj:453 fails without it")
        "the account is the evidence the repair was written and what it proved")
    (is (str/includes? out "That is not ground (b)")
        "the misreading the block exists to prevent, named against its rule")
    (is (str/includes? out "What is in question is the layer\norder")
        "a fact about where the obstacle is — and no remedy, which is a decision
         still open"))
  (is (not (str/includes? (prompts/warden-prompt {:findings findings :history []})
                          "THE REPAIR WAS PUT BACK"))
      "an empty heading reads as refusals the warden failed to be shown"))

(deftest the-warden-is-told-a-fixer-never-started-and-what-that-does-not-mean
  ;; Recurring with the same handle, the same ruling and no commit, a finding
  ;; whose fixer never took a turn reads exactly like one a fixer failed to move
  ;; — ground (b) for a park, about a defect nobody tried to repair.
  (let [out (prompts/warden-prompt
             {:findings findings :history []
              :fix-outcomes [{:outcome :unstarted :layer "resume-across-connections"
                              :round 2 :findings [{:id "71ca41c9"}] :exit-code 1}]})]
    (is (str/includes? out "NEVER STARTED"))
    (is (str/includes? out "resume-across-connections, round 2 (exit 1): 71ca41c9")
        "the layer, the round, the exit and the findings, so it joins to a finding below")
    (is (str/includes? out "not ground (b)")
        "the misreading the block exists to prevent, named against the rule it
         would otherwise be read under"))
  (is (not (str/includes? (prompts/warden-prompt {:findings findings :history []})
                          "NEVER STARTED"))
      "an empty heading reads as launches the warden failed to be shown"))

(deftest the-reviewer-is-told-its-jj-commands-are-the-whole-set
  ;; A skill whose description demands first activation on anything VCS-shaped
  ;; gets opened before any code is read, and this reviewer never writes a
  ;; revision — so the prohibition has to name it, and has to be paid for by the
  ;; prompt still carrying the commands it calls complete.
  (let [out prompts/review-prompt]
    (is (str/includes? out "COMPLETE set"))
    (is (str/includes? out "jujutsu")
        "a prohibition that does not name the skill does not reach the one that gets opened")
    (is (str/includes? out "jj --ignore-working-copy diff")
        "calling a set complete is a lie the moment the prompt stops carrying it")))

(deftest a-standing-verdicts-item-is-put-to-the-reviewer-as-a-question
  ;; The verdict read a different tree than the one the reviewer is shown, so
  ;; whether it is still true is what is being asked. A reviewer that reports it
  ;; back on the strength of the text has laundered an old claim into a fresh
  ;; finding, and the round after it inherits a defect nobody looked at.
  (let [out (prompts/standing-needs-block
             {:round 4 :verdict :strained
              :needs "close-turn!'s when-open? still tests (empty? open)"})]
    (is (str/includes? out "close-turn!'s when-open? still tests (empty? open)"))
    (is (str/includes? out "round 4"))
    (is (str/includes? out "strained")
        "one round's judgment, not a standing truth — a reviewer told something
         authoritative stops reading the diff")
    (is (str/includes? out "report it as a finding")
        "a finding is the only currency a fixer can be handed")
    (is (str/includes? out "say nothing")
        "out of range is the commonest answer and it is a silence, not a miss")))

(deftest a-set-aside-the-verdict-dismissed-reaches-the-next-runs-reviewer-with-why
  ;; A set-aside is ruled only by the verdict. A reviewer never told of the
  ;; dismissal raised the same observation again as a fresh finding.
  (let [out (prompts/standing-needs-block
             {:round 3 :verdict :sound
              :dismissed [{:observation "does not forward Range requests"
                           :evidence "viewer.clj:40 — the proxy streams whole files only"}]})]
    (is (str/includes? out "does not forward Range requests\n  dismissed: viewer.clj:40"))
    (is (str/includes? out "disagrees with a recorded call"))
    (is (not (str/includes? out "LEFT THIS OUTSTANDING"))
        "a verdict that left only dismissals asks the reviewer about nothing else")))

(deftest a-run-with-no-standing-item-tells-the-reviewer-nothing
  (is (nil? (prompts/standing-needs-block nil)))
  (is (nil? (prompts/standing-needs-block {:round 1 :verdict :sound}))
      "saying \"nothing outstanding\" invites a reviewer to look for one"))

(deftest an-earlier-runs-unmet-obligation-is-put-to-the-layers-reviewer
  ;; Nothing else in a run knows the defect was ever ruled on, so the reviewer
  ;; is asked to answer it by id rather than left to say nothing.
  (let [out (prompts/prior-open-block
             [{:id "cc56069f" :title "Preserve tagged-literal identity when reading extents"
               :where "extraction/core.clj:122" :disposition :fix
               :because "the reader drops the tag"}])]
    (is (str/includes? out "Preserve tagged-literal identity when reading extents"))
    (is (str/includes? out "extraction/core.clj:122")
        "a reviewer sent to check a claim needs the site the claim was made at")
    (is (str/includes? out "ruled fix"))
    (is (str/includes? out "the reader drops the tag")
        "the warden's reason is what says which defect this is, not just where")
    (is (str/includes? out "still true is a question, not a fact")
        "that run read a different tree; a reviewer that copies it back
         unverified launders a stale claim into a fresh finding")
    (is (str/includes? out "report it as a finding")
        "a finding is the only currency a fixer can be handed")
    (is (str/includes? out "- cc56069f  Preserve")
        "under the id the answer has to name")
    (is (str/includes? out "silence is not an answer")
        "the reviewer used to be told that silence meant repaired while the loop
         read it as owed, so a clean run ended unresolved and re-carried the row")))

(deftest a-run-inheriting-nothing-tells-the-reviewer-nothing
  (is (nil? (prompts/prior-open-block nil)))
  (is (nil? (prompts/prior-open-block []))
      "an empty list rendered as a heading invites a reviewer to look for one"))

(deftest layer-brief-block-shows-a-settled-deviation-as-settled
  ;; The reviewer is told to attack the claim, so a claim already known to be too
  ;; strong is what it is likeliest to find — and a deviation is the ruling that
  ;; this one will not be repaired. Withheld, the round rediscovers it.
  (let [b (prompts/layer-brief-block
           {:subject "feat(x): y" :claims "the rename is uniform"
            :deviations ["three sites got special handling"]})]
    (is (str/includes? b "ALREADY KNOWN NOT TO HOLD"))
    (is (str/includes? b "three sites got special handling"))
    (is (str/includes? b "do not report them again"))))

(deftest layer-brief-block-with-no-deviation-says-nothing-about-one
  (let [b (prompts/layer-brief-block {:subject "s" :claims "c"})]
    (is (not (str/includes? b "ALREADY KNOWN NOT TO HOLD")))))

(deftest manifest-block-carries-the-mandate-over-its-own-list
  (let [b (prompts/manifest-block "src/a.clj\nsrc/b.clj")]
    (is (str/includes? b "Changed files:"))
    (is (str/includes? b "src/a.clj"))
    ;; The mandate is scoped to the list it is a mandate over. In the shared
    ;; prompt it reached the composition pass, which gets no list.
    (is (str/includes? b "MUST actually pull each changed file"))))

;; ── the design a reviewer is given ──────────────────────────────────────────

(def ^:private a-design
  {:shape      "One recorder owns the timeline; connections attach to it."
   :invariants ["a caller never holds a connection across a reconnect"]
   :seams      [{:what "audio arriving during a reconnect does not reach the model"
                 :visible-how "the recorder emits :dropped-audio for the gap"
                 :closed-by :permanent :why "no provider supports it"}]
   :rejected   [{:what "buffer the audio and replay it" :why "unbounded memory"}]
   :layers     [{:claim "carry the timeline" :mode :mechanical}]})

(deftest a-reviewer-is-given-the-design-to-validate-against
  ;; The reviewer used to be told outright that it had NOT been given the design,
  ;; and `reach` was the workaround for that blindness: a field for flagging
  ;; "I cannot judge this" so a later reader could. Its whole job is validating
  ;; the implementation against the design, so it gets the design.
  (let [out (prompts/design-yardstick-block a-design)]
    (is (str/includes? out "THE DESIGN THIS CHANGE COMMITTED TO"))
    (is (str/includes? out "One recorder owns the timeline") "the shape")
    (is (str/includes? out "a caller never holds a connection across a reconnect")
        "the invariants, which are what a finding can contradict")))

(deftest a-reviewer-is-shown-the-seams-and-what-they-do-not-cover
  ;; Same reason `layer-brief-block` shows settled deviations: unshown, the
  ;; deliberate gap is reported every round and the warden closes it every round.
  ;; The bound is what makes it safe to show.
  (let [out (prompts/design-yardstick-block a-design)]
    (is (str/includes? out "KNOWN GAPS"))
    (is (str/includes? out "the recorder emits :dropped-audio for the gap")
        "how the gap is visible is the half a reviewer can check")
    (is (str/includes? out "do not COVER is still yours")
        "a defect outside what the gap declares is not settled by it")))

(deftest a-reviewer-is-not-shown-the-remedies-that-were-refused
  ;; :rejected settles a finding for the WARDEN. For a reviewer it is an
  ;; invitation to suppress a real defect because its obvious fix was ruled out —
  ;; and a reviewer reports defects, not remedies.
  (let [out (prompts/design-yardstick-block a-design)]
    (is (not (str/includes? out "buffer the audio")))
    (is (not (str/includes? out "unbounded memory")))))

(deftest a-reviewer-is-not-shown-the-claimed-decomposition
  ;; A claim about how the branch was CUT, which the collapse erases. The warden
  ;; holds it; a reviewer bounded to one layer cannot see the stack anyway.
  (is (not (str/includes? (prompts/design-yardstick-block a-design)
                          "carry the timeline"))))

(deftest a-design-block-for-a-reviewer-demands-a-verbatim-citation
  ;; The loop checks the field against this same list, so a paraphrase licenses
  ;; nothing — and saying so is what stops a reviewer restating an invariant into
  ;; a wider rule that the readers downstream then act on.
  (let [out (prompts/design-yardstick-block a-design)]
    (is (str/includes? out "`contradicts`"))
    (is (str/includes? out "VERBATIM"))
    (is (str/includes? out "Most findings contradict nothing"))))

(deftest no-design-record-renders-no-yardstick
  (is (nil? (prompts/design-yardstick-block nil)))
  (is (nil? (prompts/design-yardstick-block {}))))

(deftest the-warden-is-told-a-citation-is-a-claim-and-not-a-ruling
  ;; The reviewer read the code against the clause, which is the one reading the
  ;; warden cannot redo. Whether the departure is real, and what follows from it,
  ;; stays the warden's.
  (let [out (prompts/warden-prompt
             {:findings [{:id "aa11" :title "t" :body "b"
                          :contradicts "a caller never holds a connection across a reconnect"}]
              :design a-design})]
    (is (str/includes? out "CONTRADICTS an invariant") "flagged on the finding row")
    (is (str/includes? out "That is a CLAIM and\nnot a ruling"))
    (is (str/includes? out "design SPEAKS and the code disagrees")
        "and it is distinguished from `structural`, which says the design is silent")))

(deftest the-warden-owns-a-repair-where-its-fixer-may-write-it
  ;; The warden attributed by where a defect was caused while the fixer is fenced
  ;; by where it may write, and nothing told the warden the fence. Repairs went
  ;; to fixers forbidden to make them — declined, or made and rolled back — and
  ;; the next round routed them to the same layer again.
  (let [out (prompts/warden-prompt {:findings findings :history [] :toc a-toc})]
    (is (str/includes? out "the layer whose fixer\nmay WRITE the repair")
        "owner_layer is defined by the fence, not by the cause")
    (is (str/includes? out "HIGHEST layer touching every file it must edit")
        "the rule the loop enforces for the finding's own file, stated for the rest")
    (is (str/includes? out "never a ground\nfor `park`")
        "an edit in another layer's file is a re-attribution, which one warden parked four rounds running")
    (is (str/includes? out "a `deviation`\nagainst the claim of the layer that reported it")
        "moving a finding up onto a head that already holds the remedy sends a fixer after nothing")))

(deftest a-fixer-is-handed-what-the-fixers-below-it-said-about-its-files
  ;; A lower fixer names the change it may not make; the upper fixer runs minutes
  ;; later in the same stage and was never shown it, so each hop cost a round.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "core" :files ["a.clj"]}
                      {:label "wiring" :files ["b.clj"]}]
              :layer {:label "wiring" :files ["b.clj"]}
              :handoffs [{:layer "core" :handed 1
                          :account "Still needed in b.clj: pass the id down."}]})]
    (is (str/includes? out "WHAT THE FIXERS BELOW YOURS SAID THIS ROUND"))
    (is (str/includes? out "- core said: Still needed in b.clj: pass the id down.")
        "the lower fixer's own words are what name the change")
    (is (str/includes? out "their CLAIM, not a ruling")
        "nobody has ruled on it, so the upper fixer checks it rather than obeys it"))
  (testing "and a fixer nobody below spoke to is shown no block"
    (is (not (str/includes? (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b"}]})
                            "WHAT THE FIXERS BELOW")))))

(deftest a-fixer-is-told-a-file-it-shares-with-a-layer-above-is-fenced-too
  ;; Two fixers read the fence opposite ways about a file both their layer and a
  ;; higher one touch; the obedient one wrote a third copy of a private helper.
  (let [out (prompts/fix-prompt
             {:findings [{:priority 1 :title "t" :body "b"}]
              :stack [{:label "bench" :files ["bench.clj" "doc.md"]}
                      {:label "doc" :files ["doc.md"]}]
              :layer {:label "bench" :files ["bench.clj" "doc.md"]}})]
    (is (str/includes? out "even one your own layer touches too"))
    (is (str/includes? out "never handed to you")
        "the fence and the routing say the same thing, so the finding's own file is never behind it")))

(deftest a-fixer-repairs-against-every-claim-not-only-the-cited-one
  (let [out (prompts/fix-prompt {:findings findings
                                 :design (assoc design :strata ["record" "view"])})]
    (is (str/includes? out "a total is rounded exactly once")
        "a fixer never shown the record repairs against the one clause the ruling quoted")
    (is (str/includes? out "THE STRATA")
        "a repair is the one edit that moves code between levels without anyone asking")
    (is (str/includes? out "UNREPAIRED <id> disputes")
        "a repair that cannot hold beside a claim is answered in a line the stage parses"))
  (is (not (str/includes? (prompts/fix-prompt {:findings findings}) "COMMITTED TO"))
      "no record, no block — a heading over nothing reads as a lookup that failed"))

(deftest a-sweep-is-over-the-invariant-and-its-owned-siblings-are-fixed
  (let [out (prompts/fix-prompt {:findings [{:priority 1 :title "t" :body "b" :sweep true}]})]
    (is (str/includes? out "INVARIANT this defect breaks"))
    (is (str/includes? out "other INPUTS")
        "a family living in one function's inputs was found one member per round by grepping call sites")
    (is (str/includes? out "file you may edit is REPAIRED")
        "a fixer that named two siblings in its own file and left both cost a round")))

(deftest reviewers-hold-the-strata-and-the-swept-claims
  (let [out (prompts/design-yardstick-block (assoc design :strata ["domain" "ui"])
                                            ["a total is rounded exactly once"])]
    (is (str/includes? out "THE STRATA THIS CHANGE WRITES IN")
        "a domain namespace requiring a UI one passed every in-loop reading")
    (is (str/includes? out "ALREADY BROKEN AND SWEPT THIS RUN"))
    (is (str/includes? out "EVERY X goes through Y")
        "an unmoved call site breaks a quantified claim the change makes true"))
  (is (not (str/includes? (prompts/design-yardstick-block design) "ALREADY BROKEN"))))

(deftest the-warden-links-a-class-without-welding-it
  (let [out (prompts/warden-prompt {:findings findings :history [] :design design})]
    (is (str/includes? out "\"sibling_of\""))
    (is (str/includes? out "Name the class as the INVARIANT the defect breaks")
        "a sweep phrased by mechanism is searched by exactly that mechanism")
    (is (str/includes? out "FIX ACROSS A BOUNDARY"))
    (is (str/includes? out "The loop counts these links. A finding whose class already has two swept")
        "the links are what the escalation is counted from, so the warden is told they carry weight")
    (is (not (str/includes? out "Before you `park`, count"))
        "a count the warden makes only before a park is one it skips under every `fix`")))

(deftest the-warden-sees-the-repair-history-of-what-it-already-raised
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :seen [{:round 2 :id "aa11" :title "one" :swept true}
                     {:round 3 :id "bb22" :title "two" :made-by 2 :class-of "aa11"}]})]
    (is (str/includes? out "r2 aa11  one  [swept]"))
    (is (str/includes? out "[made by r2's repair]  [class of aa11]")
        "without the markers a warden cannot count the history it is told to count")))

(deftest the-warden-counts-landed-repairs-and-last-rulings-off-the-rows
  ;; A warden counted a PARTIAL hand-off as a failed repair because the rows
  ;; gave it titles to reconstruct a history from. The rows carry the count and
  ;; the ruling.
  (let [out (prompts/warden-prompt
             {:findings findings :history [] :design design
              :seen [{:round 1 :id "aa11" :title "one" :repaired 2
                      :last {:disposition :fix}}
                     {:round 2 :id "bb22" :title "two" :class-of "aa11"
                      :last {:disposition :closed :authority "false-positive"}}]})]
    (is (str/includes? out "r1 aa11  one  [repaired 2×]  (last ruled fix)"))
    (is (str/includes? out "[class of aa11]  (last ruled closed: false-positive)"))))

(deftest recurrence-parks-on-the-loops-own-repair-budget
  ;; Ground (b) parked after one returned repair while saying "two fixes", and
  ;; the give-up counter budgets three: the warden is now told the one budget.
  (let [b (some #(when (= :park (:disposition %)) (:means %)) prompts/disposition-vocabulary)]
    (is (= 3 rloop/repair-budget))
    (is (str/includes? b "after three repairs landed in earlier rounds"))
    (is (str/includes? b "`repaired 3×`"))
    (is (not (str/includes? b "two fixes")))))

(deftest a-brief-deferring-an-always-claim-is-raised-for-a-person
  (let [with-toc (prompts/warden-prompt {:findings findings :history [] :design design
                                         :toc a-toc})]
    (is (str/includes? with-toc "A BRIEF THAT DEFERS AN INVARIANT"))
    (is (not (str/includes? (prompts/warden-prompt {:findings findings :history []
                                                    :design design})
                            "A BRIEF THAT DEFERS"))
        "a flat branch has no brief to defer anything")))

(def ^:private an-envisioned-design
  {:format :design :envisioned true :intent {:seq 1} :summary "one reader of the address"
   :scope ["shop.address"] :serves {"address-read" [1]}
   :argue [{:element "address-read" :part 1 :premises ["one-reader"] :because "b"}]
   :holds {"one-reader" :on-completion}
   :phases [{:claim "p1"} {:claim "p2"}]
   :rested-on [{:id "one-reader" :statement "Exactly one reader reads the address." :owner "address-read"}]})

(deftest a-reviewer-is-shown-the-claims-an-envisioned-design-rests-on
  ;; The record names its claims and states none of them: shown only it, a reviewer had no design.
  (let [out (prompts/design-yardstick-block an-envisioned-design)]
    (is (str/includes? out "Summary: one reader of the address"))
    (is (str/includes? out "[one-reader] Exactly one reader reads the address. (owner: address-read)"))
    (is (str/includes? out "ON COMPLETION"))
    (is (str/includes? out "put THAT claim's id in the finding's") "cited by id")))

(deftest the-warden-is-shown-the-claims-an-envisioned-design-rests-on
  (let [out (#'prompts/design-block an-envisioned-design)]
    (is (str/includes? out "Summary: one reader of the address"))
    (is (str/includes? out "Claims:\n"))
    (is (str/includes? out "[one-reader] Exactly one reader reads the address."))
    (is (str/includes? out "by its [bracketed id]"))))
