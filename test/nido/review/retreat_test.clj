;; test/nido/review/retreat_test.clj
(ns nido.review.retreat-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.review.retreat :as retreat]))

(defn- whats [rs] (set (map :what rs)))

(def modular-baseline
  {:format :baseline
   :area "order totalling" :bounded-by "b" :shape "s"
   :modules [{:id "mod-calc" :module "calc" :hides "how money is represented" :interface "amounts"}
             {:id "mod-aggregate" :module "aggregate" :hides "summing order" :interface "a total"}]
   :composition "only the aggregate sees lines, so only it sums them"
   :load-bearing [{:id "c1" :property "amounts are never rounded in place"
                   :falsified-by "a write of a rounded amount"
                   :readings [{:lens :tarpit/state :verdict :essential :because "cannot be recomputed"}]}
                  {:id "c2" :property "the aggregate is the only summing path"
                   :falsified-by "an outside caller that sums lines"
                   :readings [{:lens :parnas/dependency :verdict :on-interface :because "callers take the total"}
                              {:lens :tarpit/control :verdict :required :because "a total cannot precede its lines"}]}
                  {:id "c3" :property "a total is derived, never stored"
                   :falsified-by "a stored total edited independently"
                   :readings [{:lens :tarpit/state :verdict :derived :because "computable by summation"}]}]
   :read ["src/order/aggregate.clj"]})

(def base-baseline
  {:format :baseline
   :load-bearing [{:id "c4" :property "one" :evidence ["src/a.clj:1"]}
                  {:id "c5" :property "two" :evidence ["src/b.clj:2"]}]
   :health [{:id "h1" :axis :design :observation "o1" :evidence ["src/a.clj:9"]
             :invisibly-incomplete? true}
            {:id "h2" :axis :implementation :observation "o2" :evidence ["src/b.clj:9"]}]
   :read ["src/a.clj" "src/b.clj"]})

(deftest an-unchanged-baseline-retreats-nothing
  (is (= [] (retreat/baseline-retreats base-baseline base-baseline))))

(def model-baseline
  {:format :baseline :strata [] :area "a" :bounded-by "b" :shape "s"
   :model {:elements [{:id "canvas.x/m" :sort :module :hides "h"}]
           :claims   [{:id "k1" :about ["canvas.x/m"] :statement "one" :falsified-by "f1"
                       :evidence {:by :round} :read-at ["src/a.clj:1"]}
                      {:id "k2" :about ["canvas.x/m"] :statement "two" :falsified-by "f2"
                       :evidence {:by :round} :read-at ["src/b.clj:2"]}]}
   :read ["src/a.clj"]})

(deftest a-model-baseline-is-measured-by-its-claim-ids
  (is (= [] (retreat/baseline-retreats model-baseline model-baseline)))
  (let [rs (retreat/baseline-retreats model-baseline (update-in model-baseline [:model :claims] pop))]
    (is (some #(= "claim k2 is no longer made" (:detail %)) rs) "a dropped claim is named")
    (is (contains? (whats rs) :evidence-dropped) "and the place only it cited is reported"))
  (is (= [] (retreat/baseline-retreats
             model-baseline (assoc-in model-baseline [:model :claims 0 :statement] "one, reworded")))
      "a claim reworded under its id is not a loss"))

(deftest a-model-design-that-drops-a-claim-names-it
  (let [d  {:format :design :strata [] :effort :M :standing {:relation :conforms}
            :baseline {:seq 1 :relation :within}
            :model {:elements [{:id "canvas.x/m" :sort :module}]
                    :claims   [{:id "k1" :about ["canvas.x/m"] :statement "one" :falsified-by "f"
                                :evidence {:by :round}}
                               {:id "k2" :about ["canvas.x/m"] :statement "two" :falsified-by "f"
                                :evidence {:by :round}}]}}
        rs (retreat/design-retreats d (update-in d [:model :claims] pop))]
    (is (= #{:claim-dropped} (whats rs))
        "the dropped id is the whole fall, so the count would report the same loss twice")
    (is (some #(= "claim k2 is no longer made" (:detail %)) rs))))

(deftest a-dropped-property-is-a-retreat-and-names-the-evidence-nothing-cites
  (let [curr (update base-baseline :load-bearing pop)
        rs   (retreat/baseline-retreats base-baseline curr)]
    (is (= #{:evidence-dropped :claim-dropped} (whats rs))
        "named by id, and its orphaned evidence named too — not counted again as a fall")
    (is (some #(= {:claim-id "c5" :places ["src/b.clj:2"]} (select-keys % [:claim-id :places])) rs))))

(deftest a-claim-withdrawn-with-a-reason-is-reported-once-with-that-reason
  ;; The removal was the repair — a claim reworded and refuted again that nothing rested on. Told
  ;; as load-bearing-fewer, claim-dropped and evidence-dropped it reads as three unexplained
  ;; weakenings, which is exactly what sent a person to make the same removal by hand.
  (let [curr (update base-baseline :load-bearing pop)
        rs   (retreat/baseline-retreats base-baseline curr {"c5" "refuted each round; nothing rests on it"})]
    (is (= [{:what :claim-withdrawn :id "c5"
             :detail "claim c5 was removed: refuted each round; nothing rests on it"}]
           rs)
        "one withdrawal carrying its reason, and nothing it took with it reported again")))

(deftest a-reason-withdraws-only-what-the-record-actually-removed
  (testing "a reason for a claim still made changes nothing"
    (is (= [] (retreat/baseline-retreats base-baseline base-baseline {"c5" "gone"}))))
  (testing "a second claim dropped beside a withdrawn one is still a plain drop"
    (let [curr (assoc base-baseline :load-bearing [])
          rs   (retreat/baseline-retreats base-baseline curr {"c5" "gone"})]
      (is (= #{:claim-withdrawn :claim-dropped :evidence-dropped} (whats rs)))
      (is (some #(= "claim c4 is no longer made" (:detail %)) rs)
          "the reason given for one removal does not excuse another")
      (is (some #(= {:claim-id "c4" :places ["src/a.clj:1"]} (select-keys % [:claim-id :places])) rs))
      (is (not-any? #(= "src/b.clj:2 is cited by no load-bearing property any more" (:detail %)) rs)))))

(deftest a-model-claim-can-be-withdrawn
  (let [rs (retreat/baseline-retreats model-baseline (update-in model-baseline [:model :claims] pop)
                                      {"k2" "no derivation reads it"})]
    (is (= #{:claim-withdrawn} (whats rs)))
    (is (= #{"k1" "k2"} (retreat/claim-ids model-baseline)))))

(deftest rewording-a-property-is-not-a-retreat
  ;; The whole point of comparing evidence rather than prose: a baseline that
  ;; corrects how it states a property, while still pointing at the same code,
  ;; has repaired the record — not weakened it.
  (let [curr (assoc-in base-baseline [:load-bearing 0 :property]
                       "one, stated correctly this time")]
    (is (= [] (retreat/baseline-retreats base-baseline curr)))))

(deftest a-dropped-health-observation-is-named
  (let [curr (update base-baseline :health (comp vec rest))
        rs   (retreat/baseline-retreats base-baseline curr)]
    (is (contains? (whats rs) :health-dropped))
    (is (some #(re-find #"h1" (:detail %)) rs))))

(deftest clearing-the-spin-out-veto-is-its-own-retreat
  ;; The flag is the only thing standing between an observation and a deferral,
  ;; so losing it silently is the highest-value edit an amender could make.
  (let [curr (assoc-in base-baseline [:health 0 :invisibly-incomplete?] false)
        rs   (retreat/baseline-retreats base-baseline curr)]
    (is (= #{:veto-lifted} (whats rs))))
  (testing "dropping the key entirely counts the same as setting it false"
    (let [curr (update-in base-baseline [:health 0] dissoc :invisibly-incomplete?)]
      (is (= #{:veto-lifted} (whats (retreat/baseline-retreats base-baseline curr)))))))

(deftest adding-to-a-baseline-is-never-a-retreat
  (let [curr (-> base-baseline
                 (update :load-bearing conj {:id "c6" :property "three" :evidence ["src/c.clj:3"]})
                 (update :health conj {:id "h3" :axis :design :observation "o3"
                                       :evidence ["src/c.clj:9"]}))]
    (is (= [] (retreat/baseline-retreats base-baseline curr)))))

(def base-design
  {:format :design
   :effort :L
   :standing {:relation :challenges :note "n"}
   :baseline {:seq 1 :relation :revisit :breaks ["p"] :note "n"}
   :invariants [{:invariant "i1" :holds :always}
                {:invariant "i2" :holds :always}]
   :rejected [{:alternative "a" :why-not "w"}]
   :phases [{:claim "p1"} {:claim "p2"}]
   :routes [{:health-id "h1" :to :fix-here}
            {:health-id "h2" :to :spin-out :why "w" :ref "FU-1"}]})

(deftest an-unchanged-design-retreats-nothing
  (is (= [] (retreat/design-retreats base-design base-design))))

(deftest softening-any-of-the-three-ordinals-is-a-retreat
  (is (= #{:effort-lowered}
         (whats (retreat/design-retreats base-design (assoc base-design :effort :M)))))
  (is (= #{:baseline-relation-softened}
         (whats (retreat/design-retreats
                 base-design (assoc base-design :baseline {:seq 1 :relation :within})))))
  (is (= #{:standing-softened}
         (whats (retreat/design-retreats
                 base-design (assoc base-design :standing {:relation :conforms}))))))

(deftest raising-an-ordinal-is-not-a-retreat
  (is (= [] (retreat/design-retreats (assoc base-design :effort :M) base-design))))

(deftest an-unknown-relation-is-not-reported-as-a-retreat
  ;; A vocabulary this namespace does not know is not evidence of anything, and
  ;; guessing would put a false alarm in front of a human on every schema change.
  (is (= [] (retreat/design-retreats
             base-design (assoc base-design :standing {:relation :something-new})))))

(deftest dropping-the-phase-plan-is-a-retreat
  (is (contains? (whats (retreat/design-retreats base-design (dissoc base-design :phases)))
                 :phases-dropped)))

(deftest deferring-work-you-said-you-would-do-is-a-retreat
  (let [curr (assoc base-design :routes [{:health-id "h1" :to :declined :why "w"}
                                         {:health-id "h2" :to :spin-out :why "w" :ref "FU-1"}])]
    (is (= #{:route-deferred} (whats (retreat/design-retreats base-design curr))))))

(deftest promising-more-work-is-not-a-retreat
  ;; :fix-here is the conservative destination. Moving TO it quiets
  ;; design-round-worth-running?, which is the caller's problem to catch — but
  ;; calling it a retreat would misstate which way the doctrine points.
  (let [curr (assoc base-design :routes [{:health-id "h1" :to :fix-here}
                                         {:health-id "h2" :to :fix-here}])]
    (is (= [] (retreat/design-retreats base-design curr)))))

(deftest summary-renders-nothing-for-nothing
  (is (nil? (retreat/summary [])))
  (is (re-find #"! effort-lowered — :L → :M"
               (retreat/summary (retreat/design-retreats
                                 base-design (assoc base-design :effort :M))))))

;; ── Evidence is compared by place, not by text ──────────────────────────────

(defn- with-evidence [& refs]
  (assoc base-baseline :load-bearing [{:id "c7" :property "p" :evidence (vec refs)}]))

(deftest annotating-a-citation-is-not-losing-it
  ;; Seen live: one round enriched eight references and the detector called every
  ;; one a weakening. A human reading eight non-events is a human who misses the
  ;; ninth.
  (let [prev (with-evidence "src/a/time_series.clj:669")
        curr (with-evidence "src/a/time_series.clj:669 (period_dialogue_time groups on dcs.created_at)")]
    (is (= [] (retreat/baseline-retreats prev curr)))))

(deftest a-label-in-front-of-a-citation-is-not-losing-it
  (let [prev (with-evidence "src/a/learner.clj:25")
        curr (with-evidence "denominator: src/a/learner.clj:25 progress-denominator, which delegates")]
    (is (= [] (retreat/baseline-retreats prev curr)))))

(deftest widening-a-line-into-the-range-around-it-is-not-losing-it
  (let [prev (with-evidence "src/a/discussion.clj:202")
        curr (with-evidence "src/a/discussion.clj:198-205")]
    (is (= [] (retreat/baseline-retreats prev curr)))))

(deftest a-bare-line-inside-an-annotation-still-counts-as-a-citation
  ;; `foo.clj:732 ... joined to :746 at :760-765` points at three places in
  ;; foo.clj, and reading only the first calls the other two lost.
  (let [prev (with-evidence "src/a/t.clj:746" "src/a/t.clj:762")
        curr (with-evidence "src/a/t.clj:732 (ladder inlined) joined to :746 at :760-765")]
    (is (= [] (retreat/baseline-retreats prev curr)))))

(deftest a-place-nothing-points-at-any-more-is-still-reported
  (let [prev (with-evidence "src/a/t.clj:729" "src/a/t.clj:800")
        curr (with-evidence "src/a/t.clj:800 (still here)")
        rs   (retreat/baseline-retreats prev curr)]
    (is (= [:evidence-dropped] (map :what rs)))
    (is (= "claim c7 no longer cites src/a/t.clj:729, and no finding at it this round asked it to"
           (:detail (first rs))))))

(deftest a-citation-re-pointed-within-its-file-is-not-a-loss
  ;; Seen live: a cite moved seven lines onto the judge's own site while the claim grew from three
  ;; cites to five, and it was the run's only counted weakening. A claim still citing every file it
  ;; cited, as many times, has claimed nothing less.
  (let [prev (with-evidence "src/a/progress.clj:386")
        curr (with-evidence "src/a/progress.clj:390")]
    (is (= [] (retreat/baseline-retreats prev curr))))
  (let [prev (with-evidence "src/c.clj:410" "src/c.clj:417" "src/c.clj:430")
        curr (with-evidence "src/c.clj:410" "src/c.clj:424" "src/c.clj:430" "src/c.clj:440" "src/c.clj:450")]
    (is (= [] (retreat/baseline-retreats prev curr)))))

(deftest fewer-cites-is-a-loss-even-when-the-rest-moved
  (let [prev (with-evidence "src/a/t.clj:386" "src/a/t.clj:500")
        curr (with-evidence "src/a/t.clj:390")
        rs   (retreat/baseline-retreats prev curr)]
    (is (= ["claim c7 no longer cites src/a/t.clj:386, and no finding at it this round asked it to"
            "claim c7 no longer cites src/a/t.clj:500, and no finding at it this round asked it to"]
           (map :detail rs))
        "nothing tells which of the two the new line replaced, so both are named")))

(deftest a-file-the-claim-stops-citing-is-a-loss-whatever-the-count
  (let [prev (with-evidence "src/a.clj:10" "src/b.clj:20")
        curr (with-evidence "src/a.clj:10" "src/a.clj:15")]
    (is (= ["claim c7 no longer cites src/b.clj:20, and no finding at it this round asked it to"]
           (map :detail (retreat/baseline-retreats prev curr))))))

(deftest a-cite-moved-onto-the-judges-site-answers-for-the-one-it-replaced
  ;; The count fell, so something was given up — but the move onto the site the judge named is the
  ;; repair the finding asked for, and only the place nothing replaced is a loss.
  (let [prev   (with-evidence "reporting.clj:166" "reporting.clj:216" "reporting.clj:300")
        curr   (with-evidence "reporting.clj:159" "reporting.clj:216")
        found  [{:claim-id "c7" :evidence ["reporting.clj:159 (the post happens before prep)"]}]]
    (is (= [["reporting.clj:300"]]
           (map :places (retreat/baseline-retreats prev curr nil found))))
    (is (= [["reporting.clj:166"] ["reporting.clj:300"]]
           (map :places (retreat/baseline-retreats prev curr nil [{:claim-id "other"
                                                                    :evidence ["reporting.clj:159"]}])))
        "the judge's evidence against a different claim excuses nothing here")))

;; ── Which claim gave a citation up, and whether anyone asked it to ──────────

(deftest one-citation-naming-three-places-is-one-retreat
  ;; Seen live: one grep line on one claim named three call sites, and the headline counted three
  ;; weakenings with no claim id between them — one decision the amender made, reported as three
  ;; it did not.
  (let [prev (with-evidence "src/a.clj:1" "content/ingest.clj:105, :161 and :178 call the blob API")
        curr (with-evidence "src/a.clj:1")
        rs   (retreat/baseline-retreats prev curr)]
    (is (= [:evidence-dropped] (map :what rs)))
    (is (= "c7" (:claim-id (first rs))) "the claim that gave it up is named")
    (is (= ["content/ingest.clj:105" "content/ingest.clj:161" "content/ingest.clj:178"]
           (:places (first rs))))))

(deftest a-narrowing-the-judge-asked-for-says-so
  ;; A requested narrowing and an over-narrowing read the same unless the retreat carries the
  ;; request; a reader then has to re-derive from the run which of the two each one was.
  (let [prev  (with-evidence "src/a.clj:1" "src/out.clj:40")
        curr  (with-evidence "src/a.clj:1")
        asked [{:claim-id "c7" :evidence ["src/a.clj:1"]
                :needs "drop the outside-caller clause; it is a client conformance claim"}]
        [r]   (retreat/baseline-retreats prev curr nil asked)]
    (is (= ["drop the outside-caller clause; it is a client conformance claim"] (:answering r)))
    (is (re-find #"narrowed at its finding's request" (:detail r)))
    (is (not (:relocation-dropped? r)) "it was asked to go, not to move")
    (is (nil? (:answering (first (retreat/baseline-retreats prev curr nil [{:claim-id "c4"
                                                                            :needs "elsewhere"}]))))
        "a finding at another claim requested nothing of this one")))

(deftest a-drop-at-a-claim-a-finding-objected-to-is-not-called-unasked
  ;; Seen live: every drop at a refuted claim read "no finding at it this round asked it to", and
  ;; the headline's weakenings were narrowings the judge had asked for.
  (let [prev (with-evidence "src/a.clj:1" "src/out.clj:40")
        curr (with-evidence "src/a.clj:1")
        [r]  (retreat/baseline-retreats prev curr nil [{:claim-id "c7" :evidence ["src/a.clj:1"]}])]
    (is (= "claim c7 no longer cites src/out.clj:40, and a finding at it this round objected to the claim"
           (:detail r)))
    (is (nil? (:answering r)) "it answers an objection, not a stated request")))

(deftest evidence-the-judge-asked-to-move-and-the-amender-deleted-is-flagged
  ;; Seen live: the finding asked for three surfaces to be restated as bounded evidence or health,
  ;; and the amended record mentioned none of them anywhere — dropped, not relocated.
  (let [prev  (with-evidence "src/a.clj:1" "src/sse_adapter.clj:293")
        asked [{:claim-id "c7" :needs "restate the surfaces as bounded evidence or health"}]
        moved (update (with-evidence "src/a.clj:1") :health conj
                      {:id "h9" :axis :design :observation "o" :evidence ["src/sse_adapter.clj:293"]})]
    (is (:relocation-dropped? (first (retreat/baseline-retreats
                                      prev (with-evidence "src/a.clj:1") nil asked))))
    (let [[r] (filter (comp #{:evidence-dropped} :what)
                      (retreat/baseline-retreats prev moved nil asked))]
      (is (not (:relocation-dropped? r)) "a citation the record still makes in its health was moved")
      (is (re-find #"still cites it outside the load-bearing claims" (:detail r))))))

(deftest a-drop-made-while-answering-a-need-for-an-addition-is-not-called-requested
  ;; Seen live (aa3d15): the finding asked to name the text/rtf alias as another MIME rewrite; the
  ;; amender added no RTF and deleted the CSV-by-filename citation, and the retreat read 'narrowed
  ;; at its finding's request'. Every weakening of the run carried that wording, so the one real
  ;; unrequested erasure was hidden among them.
  (let [prev  (with-evidence "src/a.clj:1" "file_management.clj:507")
        curr  (with-evidence "src/a.clj:1")
        add   [{:claim-id "c7" :evidence ["src/a.clj:1"]
                :needs "Name the text/rtf → application/rtf alias normalization as another read-time MIME rewrite"}]
        [r]   (retreat/baseline-retreats prev curr nil add)]
    (is (not (re-find #"at its finding's request" (:detail r)))
        "the need asked for more, so the drop is not what it asked for")
    (is (re-find #"while answering a finding that asked for: Name the text/rtf" (:detail r))
        "the need is still quoted, so a reader can judge the drop against it")
    (is (= [r] (retreat/unasked [r])) "and it counts among the weakenings a reader acts on"))
  (let [prev (with-evidence "src/a.clj:1" "file_management.clj:507")
        curr (with-evidence "src/a.clj:1")]
    (is (:ordered (first (retreat/baseline-retreats
                          prev curr nil [{:claim-id "c7" :evidence ["file_management.clj:505-510"]
                                          :needs "say what the CSV branch actually checks"}])))
        "a finding that cited the dropped place asked about it, whatever its need says")
    (is (:ordered (first (retreat/baseline-retreats
                          prev curr nil [{:claim-id "c7" :needs "qualify the claim to the upload path"}])))
        "a need asking the claim to say less asked for the drop")))

(deftest the-headline-count-is-split-by-class
  ;; Seen live (c12ee6): 7 retreats, 6 of them citations the record still made elsewhere and 1 asked
  ;; for, and the headline said '7 weakenings'.
  (let [rs (concat (repeat 6 {:what :evidence-dropped :relocated true})
                   [{:what :evidence-dropped :ordered true}])]
    (is (= {:unasked 0 :requested 1 :relocated 6 :declared 0} (retreat/classes rs)))
    (is (= "0 weakenings (1 requested, 6 relocated)" (retreat/tally (retreat/classes rs)))
        "'weakenings' names only what nobody accounts for")
    (is (= "1 weakening" (retreat/tally (retreat/classes [{:what :claim-dropped}]))))))

(deftest a-narrowing-the-amender-declared-under-stale-is-counted-with-its-reason
  ;; Seen live (965c2b): the amender narrowed a claim and said so only under :stale-because, the
  ;; text moved no narrowing signal, and the headline said 0 weakenings.
  (let [why  "the migration may re-mark it. Narrowed to the contents the marker named when the migration ran"
        prev (with-evidence "src/a.clj:1")
        curr (assoc-in prev [:load-bearing 0 :property] "p, for the contents the marker named")
        [r]  (retreat/declared :baseline prev curr {"c7" why "other" "its evidence moved with the fix"} [])]
    (is (= :narrowing-declared (:what r)))
    (is (= "c7" (:id r)))
    (is (str/includes? (:detail r) "Narrowed to the contents") "the reason is what the line says")
    (is (= {:unasked 0 :requested 0 :relocated 0 :declared 1} (retreat/classes [r])))
    (is (= "0 weakenings (1 narrowing declared)" (retreat/tally (retreat/classes [r]))))
    (is (re-find #"\[declared\]$" (retreat/line r)))
    (is (= [] (retreat/declared :baseline prev curr {"c7" "narrowed to the write path"}
                                [{:what :narrowed :id "c7"}]))
        "a narrowing the text already showed is not counted again")))

(deftest a-stale-sibling-asked-about-another-claims-narrowing-gave-nothing-up
  ;; Seen live (design-loop e264e1bc, b89ca3ea, a8d78d46): the sweep asks of each stale sibling
  ;; whether a finding's narrowing reaches it, the question names that narrowing, and six siblings
  ;; whose text no amendment touched were each counted as a narrowing declared.
  (let [prev (with-evidence "src/a.clj:1")]
    (is (= [] (retreat/declared :baseline prev prev
                                {"c7" "unaffected?: finding 1 narrowed [other-claim] to the write path"} []))
        "an unchanged subject gave nothing up, whatever its reason says")
    (is (= ["c7"] (map :id (retreat/declared :baseline prev (assoc prev :load-bearing [])
                                             {"c7" "narrowed out of the record"} [])))
        "a subject the amendment no longer states changed")))

(deftest evidence-that-names-no-file-is-not-a-place
  (is (= [] (retreat/baseline-retreats (with-evidence "the schema comment")
                                       (with-evidence "the schema comment, reworded")))))

;; ── Giving up the decomposition ─────────────────────────────────────────────

(deftest dropping-a-module-is-a-retreat-and-names-it
  (let [curr (update modular-baseline :modules pop)
        rs   (retreat/baseline-retreats modular-baseline curr)]
    (is (contains? (whats rs) :module-dropped))
    (is (some #(re-find #"mod-aggregate" (:detail %)) rs)
        "named by id, which a rename cannot move")))

(deftest renaming-a-module-while-the-decomposition-grows-is-not-a-loss
  ;; Watched live: "codex — the judge launch" became "codex — the read-only judge
  ;; launch" while two modules were ADDED, and comparing the name strings called
  ;; that a module dropped. A module's identity is its own description, which the
  ;; amender rewrites like everything else; the count is what survives a
  ;; rewording.
  (let [curr (-> modular-baseline
                 (assoc-in [:modules 0 :module] "calc — the money representation")
                 (update :modules conj
                         {:id "mod-invoice" :module "invoice" :hides "layout" :interface "renders a total"}))]
    (is (= [] (retreat/baseline-retreats modular-baseline curr)))))

(deftest a-rename-that-hides-a-real-drop-is-still-caught-by-id
  ;; Seen live: one dropped module reported as module-dropped AND modules-fewer 13 → 12, one
  ;; decision counted as two weakenings.
  (let [curr (-> modular-baseline
                 (update :modules pop)
                 (assoc-in [:modules 0 :module] "calc — reworded"))
        rs   (retreat/baseline-retreats modular-baseline curr)]
    (is (= #{:module-dropped} (whats rs))
        "the id names the drop whatever the rename did, and the count adds nothing to it")))

(deftest dropping-a-reading-is-dropping-analysis
  ;; A reading is where the analysis lives, so losing one loses analysis whatever
  ;; the prose still says. No id on a claim would track a reading through a
  ;; rewrite; the count and the set of perspectives survive one.
  (let [curr (update-in modular-baseline [:load-bearing 1] dissoc :readings)
        rs   (retreat/baseline-retreats modular-baseline curr)]
    (is (contains? (whats rs) :readings-fewer))))

(deftest abandoning-a-perspective-entirely-is-named
  (let [curr (update modular-baseline :load-bearing
                     (fn [lb] (mapv #(update % :readings
                                             (fn [rs] (vec (remove (comp #{:tarpit/control} :lens) rs))))
                                    lb)))
        rs   (retreat/baseline-retreats modular-baseline curr)]
    (is (contains? (whats rs) :lens-abandoned))
    (is (some #(re-find #"tarpit/control" (:detail %)) rs))))

(deftest changing-a-verdict-is-a-re-judgement-not-a-retreat
  ;; Reading something as accidental that was read as essential is what a baseline
  ;; SHOULD do when it finds the derivation. The reading is still there.
  (let [curr (assoc-in modular-baseline [:load-bearing 0 :readings 0 :verdict] :accidental)]
    (is (= [] (retreat/baseline-retreats modular-baseline curr)))))

(deftest rewording-every-claim-while-keeping-the-readings-is-not-a-retreat
  ;; What survives an amender rewriting every word is the count and the set of
  ;; perspectives, which is why those are what is counted.
  (let [curr (update modular-baseline :load-bearing
                     (fn [lb] (mapv #(assoc % :property (str (:property %) ", restated")
                                            :falsified-by (str (:falsified-by %) ", restated"))
                                    lb)))]
    (is (= [] (retreat/baseline-retreats modular-baseline curr)))))

(deftest adding-a-reading-is-not-a-retreat
  (let [curr (update-in modular-baseline [:load-bearing 0 :readings] conj
                        {:lens :parnas/dependency :verdict :on-interface :because "nothing reaches past calc"})]
    (is (= [] (retreat/baseline-retreats modular-baseline curr)))))

(deftest adding-a-module-is-not-a-retreat
  (let [curr (update modular-baseline :modules conj
                     {:id "mod-invoice" :module "invoice" :hides "layout" :interface "renders a total"})]
    (is (= [] (retreat/baseline-retreats modular-baseline curr)))))

(deftest a-claim-rewritten-beyond-recognition-is-still-the-same-claim
  ;; The whole reason ids exist. Before them, an amendment rewrote property text
  ;; AND evidence, so a claim that had been corrected and was still wrong looked
  ;; like a claim nobody had ever seen.
  (let [curr (update modular-baseline :load-bearing
                     (fn [lb] (mapv #(assoc % :property "completely different words"
                                            :falsified-by "and a different counterexample"
                                            :evidence ["src/somewhere/else.clj:1"])
                                    lb)))]
    (is (empty? (filter (comp #{:claim-dropped} :what)
                        (retreat/baseline-retreats modular-baseline curr)))
        "same ids, so no claim was dropped however much the wording moved")))

;; ── Prose that stops saying anything ────────────────────────────────────────

(def ^:private full-baseline
  {:format :baseline :area "orders" :bounded-by "money on an order"
   :shape "one rounding boundary" :composition "only the aggregate sees the lines"
   :read ["src/a.clj"]
   :modules [{:id "m1" :module "the aggregate" :hides "the summing order"
              :interface "an order's total"}]
   :load-bearing [{:id "c1" :property "the aggregate is the only summing path"
                   :falsified-by "a second path that sums lines"
                   :evidence ["src/a.clj:1"]}]})

(deftest a-field-that-stops-saying-anything-is-a-retreat
  ;; Every other detector counts something. Prose has no cardinality, the schema
  ;; types these `string?` so "" validates, and the ledger accepts it — so
  ;; blanking a field claimed less in the one way nothing measured, and the next
  ;; round had nothing left to refute.
  (let [curr (-> full-baseline
                 (assoc :composition "")
                 (assoc-in [:modules 0 :hides] "")
                 (assoc-in [:load-bearing 0 :falsified-by] ""))
        details (map :detail (filter #(= :emptied (:what %))
                                     (retreat/baseline-retreats full-baseline curr)))]
    (is (= ["the baseline's composition now says nothing"
            "module m1's hides now says nothing"
            "claim c1's falsified-by now says nothing"]
           details))))

(deftest shortening-prose-is-not-a-retreat
  ;; An amender tightening a claim is doing the job. Only blank-from-non-blank
  ;; is unambiguous; a length threshold would report the good edit too.
  (let [curr (assoc full-baseline :composition "only the aggregate sums")]
    (is (empty? (filter #(= :emptied (:what %))
                        (retreat/baseline-retreats full-baseline curr))))))

(deftest a-dropped-module-is-not-also-reported-as-emptied
  ;; It is already named as dropped; saying it twice reads as two losses.
  (let [curr (assoc full-baseline :modules [])
        whats (set (map :what (retreat/baseline-retreats full-baseline curr)))]
    (is (contains? whats :module-dropped))
    (is (not (contains? whats :emptied)))))

(deftest a-design-that-stops-saying-anything-is-a-retreat-too
  ;; Same hole, same fields typed `string?`. It does not even quiet the round —
  ;; the worth-running gate reads the relations — so it is pure loss.
  (let [prev {:format :design :summary "rounding moves to one point"
              :shape "one rounding boundary" :effort :M
              :standing {:relation :extends :note "n"}
              :baseline {:seq 1 :relation :within :note "m"}}
        curr (-> prev (assoc :shape "") (assoc-in [:baseline :note] ""))
        details (map :detail (filter #(= :emptied (:what %))
                                     (retreat/design-retreats prev curr)))]
    (is (= ["the design's shape now says nothing"
            "the design's baseline relation note now says nothing"]
           details))
    (is (empty? (filter #(= :emptied (:what %))
                        (retreat/design-retreats prev prev))))))

;; ── A multi-file citation is several files ──────────────────────────────────

(deftest every-file-in-a-citation-anchors-its-own-lines
  ;; Seen live: `google.clj:2534, login_code.clj:219,664,786, …` reported as google.clj:219,
  ;; google.clj:616 … — places nobody cited — while the ones really dropped went unreported.
  (let [cite "google.clj:2534, login_code.clj:219,664,786, email.clj:616,638, result_boundary.clj:163"
        prev (with-evidence "src/a.clj:1" cite)
        curr (with-evidence "src/a.clj:1")
        [r]  (retreat/baseline-retreats prev curr)]
    (is (= ["google.clj:2534" "login_code.clj:219" "login_code.clj:664" "login_code.clj:786"
            "email.clj:616" "email.clj:638" "result_boundary.clj:163"]
           (:places r))
        "each bare line belongs to the nearest file before it")))

(deftest a-citation-widened-across-files-is-not-a-drop
  ;; Seen live: `(content/ingest.clj:105, 178-179)` widened to cite execute.clj as well was read as
  ;; one file, execute.clj, and both ingest.clj places reported dropped.
  (let [prev (with-evidence "(content/ingest.clj:105, 178-179)" "content/ingest.clj:161")
        curr (with-evidence "the job (execute.clj:1426-1427), and content/ingest.clj (content/ingest.clj:103-113, 160-226)")]
    (is (= [] (retreat/baseline-retreats prev curr))
        "every place the old citation named is inside a range the new one names")))

(deftest a-judge-citing-the-full-path-re-points-the-short-one
  (let [prev  (with-evidence "content/ingest.clj:166" "content/ingest.clj:300")
        curr  (with-evidence "content/ingest.clj:159")
        found [{:claim-id "c7" :evidence ["src/main/brian/content/ingest.clj:159"]}]]
    (is (= [["content/ingest.clj:300"]]
           (map :places (retreat/baseline-retreats prev curr nil found)))
        "the judge's path and the record's name one file, so the move answers for :166")))

;; ── Narrowing in place, by id ────────────────────────────────────────────────

(def ^:private model-design
  {:format :design :strata [] :effort :M :standing {:relation :conforms}
   :baseline {:seq 1 :relation :extends}
   :shape "Every passage is read whole. Page breaks are marked inline."
   :model {:elements [{:id "canvas.x/store" :sort :module :hides "how rows are keyed and stored"}]
           :claims   [{:id "one-analysis" :about ["canvas.x/store"] :evidence {:by :round}
                       :statement "at most one analysis of a blob runs at a time"
                       :falsified-by "two analyses of one blob in flight at once"}
                      {:id "no-furniture" :about ["canvas.x/store"] :evidence {:by :round}
                       :statement "no page furniture reaches a passage"
                       :falsified-by "furniture text that lands in a block, or furniture text that lands in a passage"}]}})

(defn- narrowed [rs] (filter (comp #{:narrowed} :what) rs))

(deftest an-exception-added-to-a-kept-claim-is-a-narrowing
  ;; Seen live, run after run: a claim kept its id while its :falsified-by gained 'other than after
  ;; the first job's lease lapsed', and the headline said 0 weakenings.
  (let [curr (assoc-in model-design [:model :claims 0 :falsified-by]
                       "two analyses of one blob in flight at once other than after the first job's lease lapsed")
        [r]  (narrowed (retreat/design-retreats model-design curr))]
    (is (= "one-analysis" (:id r)))
    (is (= [:exception-added] (:signals r)))
    (is (re-find #"claim one-analysis's falsified-by gained an exception" (:detail r)))
    (is (= [r] (retreat/unasked [r])) "nothing asked for it, so it is an unasked weakening")))

(deftest a-lost-disjunct-is-a-narrowing
  (let [curr (assoc-in model-design [:model :claims 1 :falsified-by] "furniture text that lands in a passage")]
    (is (= [[:disjunct-lost]] (map :signals (narrowed (retreat/design-retreats model-design curr)))))))

(deftest an-or-dropped-inside-one-counterexample-loses-no-disjunct
  ;; Seen live (design-loop-f53a0d1b): the amender dropped 'launch! or any other' from inside one
  ;; counterexample — the fragment the judge had objected to — and was held for losing a disjunct.
  (let [before "a claude process nido runs through launch! or any other --print invocation; or a --print turn that resumes a session"
        after  "a claude process nido runs through anything but dispatch!; or a --print turn that resumes a session"
        prev   (assoc-in model-design [:model :claims 0 :falsified-by] before)
        curr   (assoc-in model-design [:model :claims 0 :falsified-by] after)]
    (is (not-any? #{:disjunct-lost} (mapcat :signals (narrowed (retreat/design-retreats prev curr))))
        "both counterexamples are still named")))

(deftest a-falsifier-is-cut-only-between-counterexamples
  (is (= ["A reader in variations that takes pages from one extraction and joined text or a slice key from another"
          "a page/text reader that awaits extraction while serving-extraction finds something stored."]
         (retreat/counterexamples
          "A reader in variations that takes pages from one extraction and joined text or a slice key from another, or a page/text reader that awaits extraction while serving-extraction finds something stored."))
      "X and Y or a Z from another: a bare `or` before an article is inside the counterexample")
  (is (= ["A call to heading-pass/label! or the figure describer reachable from rag/build!, document-structure/document or structure-chunker/build."]
         (retreat/counterexamples
          "A call to heading-pass/label! or the figure describer reachable from rag/build!, document-structure/document or structure-chunker/build."))
      "A call to F or G reachable from H keeps its scope on both")
  (is (= ["a caller that sums lines" "a second path that writes totals"]
         (retreat/counterexamples "a caller that sums lines, or a second path that writes totals"))
      "a comma-led `or` between two predicated counterexamples cuts")
  (is (= ["serving a blank text view as content" "a null page"]
         (retreat/counterexamples "serving a blank text view as content, or a null page"))
      "a noun phrase after a comma-led `or` is a counterexample of its own")
  (is (= ["a process that reads the row, or one that writes it, unless the lease lapsed"]
         (retreat/counterexamples "a process that reads the row, or one that writes it, unless the lease lapsed"))
      "a trailing comma-led `unless` spans the `or`, so the sentence is one counterexample"))

(deftest entry-104-and-107-falsifiers-are-cut-at-their-semicolons
  ;; Seen live (design-loop-a27d8c3a, -f53a0d1b): both were cut at 'launch! or any other', each
  ;; half losing the other's qualifier, and the judges refuted the fragments.
  (is (= ["a claude process that is not a one-shot agent call as one-shot-calls-stay-calls defines it and is started through launch! or any other --print invocation, unless it is a lane-resume turn continuing a conversation whose session record carries no :claude facet;"
          "a --print turn that resumes a session whose record carries a :claude facet;"
          "a conversation nido starts, as this claim bounds it, that is not started through dispatch! and is not a conversation whose session record carries no :claude facet that lane-resume continues"]
         (retreat/counterexamples
          "a claude process that is not a one-shot agent call as one-shot-calls-stay-calls defines it and is started through launch! or any other --print invocation, unless it is a lane-resume turn continuing a conversation whose session record carries no :claude facet; a --print turn that resumes a session whose record carries a :claude facet; or a conversation nido starts, as this claim bounds it, that is not started through dispatch! and is not a conversation whose session record carries no :claude facet that lane-resume continues"))
      "entry 104: three counterexamples, the third without its leading `or`")
  (is (= ["a claude process nido runs through launch! or any other --print invocation that is neither a one-shot agent call as one-shot-calls-stay-calls defines it nor a lane-resume turn continuing a conversation whose session record has no :claude facet;"
          "a --print turn that resumes a session whose record has a :claude facet"]
         (retreat/counterexamples
          "a claude process nido runs through launch! or any other --print invocation that is neither a one-shot agent call as one-shot-calls-stay-calls defines it nor a lane-resume turn continuing a conversation whose session record has no :claude facet; or a --print turn that resumes a session whose record has a :claude facet"))
      "entry 107: the `neither … nor` stays on the counterexample it qualifies"))

(deftest a-bang-named-function-mid-sentence-ends-no-clause
  ;; Seen live (analysis ws-20261013-7105af, round 2): 'create-job! on…' was cut as a sentence end, so a
  ;; rewording that no longer named create-job! read as losing a clause.
  (let [before "One durable-job worker runs per handler type. Each enqueuer calls create-job! on the ambient pool, and create-job! inserts the row."
        after  "Every job worker runs per handler type. Each enqueuer inserts its row on the ambient pool."
        prev   (assoc-in model-design [:model :claims 0 :statement] before)
        curr   (assoc-in model-design [:model :claims 0 :statement] after)]
    (is (not-any? #{:clause-lost} (mapcat :signals (narrowed (retreat/design-retreats prev curr))))
        "two sentences before, two after")))

(deftest a-narrowing-the-round-asked-for-is-linked-to-its-finding
  ;; The narrowing is still reported — the record claims less — but a reader can see the judge
  ;; asked for it, and the unasked count, which is the one to act on, leaves it out.
  (let [curr     (assoc-in model-design [:model :claims 1 :falsified-by]
                           "furniture text outside table and figure spans")
        findings [{:claim-ids ["no-furniture"] :check :goal-served :cites ["x"]
                   :claim "the guarantee is too broad: tables legitimately carry headers"}]
        [r]      (narrowed (retreat/design-retreats model-design curr findings))]
    (is (:ordered r))
    (is (= ["the guarantee is too broad: tables legitimately carry headers"] (:finding r)))
    (is (= [] (retreat/unasked [r])))
    (is (re-find #"\[asked for\]$" (retreat/line r)))))

(deftest a-rewording-that-claims-no-less-is-not-a-narrowing
  (let [curr (assoc-in model-design [:model :claims 0 :statement]
                       "no two analyses of one blob ever run at the same time")]
    (is (= [] (retreat/design-retreats model-design curr)))))

(deftest a-hides-that-concedes-a-decision-is-a-narrowing
  (let [curr (assoc-in model-design [:model :elements 0 :hides]
                       "how rows are keyed; the storage is not hidden here")]
    (is (= [["element" :hides]]
           (map (juxt #(re-find #"^element" (:detail %)) :field)
                (narrowed (retreat/design-retreats model-design curr)))))))

(deftest a-shape-commitment-moved-into-open-is-relocated-not-lost
  ;; Seen live: a sentence dropped from a record was restated as something it does not know.
  ;; Declared, not dropped — and indistinguishable from deleted unless the detector looks.
  (let [moved   (-> model-design
                    (assoc :shape "Every passage is read whole.")
                    (assoc :open ["whether page breaks are marked inline in every passage"]))
        deleted (assoc model-design :shape "Every passage is read whole.")
        rm      (first (narrowed (retreat/design-retreats model-design moved)))
        rd      (first (narrowed (retreat/design-retreats model-design deleted)))]
    (is (= [:clause-lost] (:signals rm) (:signals rd)))
    (is (:relocated rm) "the clause reappears in :open")
    (is (not (:relocated rd)) "the clause is nowhere")
    (is (= [rd] (retreat/unasked [rm rd])))))

(deftest a-baseline-claim-narrowed-in-place-is-reported
  ;; Seen live: a refuted claim's :falsified-by dropped 'reads' from what it forbade, and the
  ;; headline said 0 weakenings.
  (let [curr (assoc-in model-baseline [:model :claims 0 :falsified-by] "f1 except where locked")
        rs   (retreat/baseline-retreats model-baseline curr nil [{:claim-id "k1" :claim "k1 is too broad"
                                                                   :needs "say which writes"}])
        [r]  (narrowed rs)]
    (is (= "k1" (:id r)))
    (is (:ordered r))
    (is (= ["say which writes"] (:answering r)))))

(def ^:private strata-baseline
  (assoc-in model-baseline [:model :elements 0]
            {:id "canvas.x/m" :sort :stratum :hides "h"
             :readings [{:lens :stratified/level :verdict :sound
                         :because "everything above reads prompt materials through its interface"}]}))

(deftest a-reading-that-keeps-its-verdict-and-gains-an-exception-is-a-narrowing
  ;; Seen live (baseline-loop-5277c195 round 2): a stratum stayed :sound while its reason gained
  ;; 'the viewer, which reads files by raw id, is outside this reading', and no retreat was reported.
  (let [curr (assoc-in strata-baseline [:model :elements 0 :readings 0 :because]
                       "everything above reads prompt materials through its interface; the viewer, which reads files by raw id, is outside this reading")
        [r]  (narrowed (retreat/baseline-retreats strata-baseline curr))]
    (is (= "canvas.x/m" (:id r)))
    (is (some #{:exception-added} (:signals r)))))

(deftest a-reading-whose-verdict-changed-is-not-a-narrowed-reason
  (let [curr (update-in strata-baseline [:model :elements 0 :readings 0] assoc
                        :verdict :bypassed
                        :because "the viewer reads files by raw id, outside this level")]
    (is (empty? (narrowed (retreat/baseline-retreats strata-baseline curr))))))

;; ── Polarity, scope and moved commitments ────────────────────────────────────

(deftest a-counterexample-added-to-a-falsifier-is-no-narrowing
  ;; Seen live twice (design-loop-f2435022, baseline-loop-4a3055b1): a falsifier gained a
  ;; counterexample — a stronger claim — and was reported a weakening, because 'other than' inside
  ;; the new counterexample read as an exception to the old ones.
  (doseq [[id before after]
          [["summaries-match-their-tree"
            "A set whose node summary was produced from a tree with different ordinals, titles or passages than the set's own."
            "A set whose node summary was produced from a tree with different ordinals, titles or passages than the set's own, or a build or summary job that composes a parse, facts and a chunker into a tree other than through document-tree."]
           ["kb-two-node-kinds"
            "a node kind other than section or passage, a section titled by anything other than the heading or slide title that opened it, a passage whose blocks belong to two sections, or a section whose descendants are not a contiguous ordinal run"
            "a node kind other than section or passage, a section titled by anything other than the heading or slide title that opened it, a passage whose blocks belong to two sections, a section whose descendants are not a contiguous ordinal run, or a stored node field other than blob, recipe, ordinal, parent, kind, title, level, page range and blocks"]]]
    (let [prev (assoc-in model-design [:model :claims 0] {:id id :about ["canvas.x/store"] :evidence {:by :round}
                                                          :statement "s" :falsified-by before})
          curr (assoc-in prev [:model :claims 0 :falsified-by] after)]
      (is (= [] (retreat/design-retreats prev curr))
          (str id ": every old counterexample still refutes it, and one more does")))))

(deftest a-condition-on-a-falsifiers-whole-list-is-still-a-narrowing
  (let [curr (assoc-in model-design [:model :claims 0 :falsified-by]
                       "two analyses of one blob in flight at once, unless the first job's lease lapsed")]
    (is (= [[:exception-added]] (map :signals (narrowed (retreat/design-retreats model-design curr))))
        "an appended item that opens with the exception qualifies every counterexample, not itself")))

(deftest a-scope-put-on-an-absolute-commitment-is-a-narrowing
  ;; Seen live (design-loop-f2435022 round 4): 'gets exactly today's tool answers' became 'a search,
  ;; outline or read whose scope holds no summaries answers exactly as today', and no signal moved.
  (let [before "A degraded tree built under the current recipe is summarised like any other. Content without summaries — served from a set of an earlier recipe (a legacy set among them), a build before its summaries exist, a failed summary job — gets exactly today's tool answers and no overview, and no chat turn waits on a summary."
        after  "A degraded tree built under the current recipe is summarised like any other. Content without summaries — served from a set of an earlier recipe (a legacy set among them), a build before its summaries exist, a failed summary job — has its nodes presented as today, with no summary and no place in the overview, and no chat turn waits on a summary. A search, outline or read whose scope holds no summaries answers exactly as today; a semantic search whose scope also spans content with summaries ranks this content's passages against those summary rows (collapsed-semantic-search)."
        prev   (assoc-in model-design [:model :claims 0 :statement] before)
        curr   (assoc-in model-design [:model :claims 0 :statement] after)]
    (is (= [[:scope-restricted]] (map :signals (narrowed (retreat/design-retreats prev curr)))))))

(defn- statement-signals
  [before after]
  (let [prev (assoc-in model-design [:model :claims 0 :statement] before)
        curr (assoc-in model-design [:model :claims 0 :statement] after)]
    (mapcat :signals (narrowed (retreat/design-retreats prev curr)))))

(deftest a-clause-appended-to-kept-clauses-is-no-narrowing-whatever-its-words
  ;; Seen live (design-loop-1bd47b52): the amender added a wake source to a person's claim, '…,
  ;; and once for each refused :landing step … marks', and was held twice as scope-restricted for
  ;; the `once` of a count.
  (let [before "A slice lands by a :merge grant on the slice's own workstream — the person's, or nido's on an autonomous drain — whose conductor directs the landing; the drain's conductor hears of that landing's outcome as a notice — once for the slice when it lands, once for each of its unit turns [landing-turn-marked] marks."
        after  (str/replace before #"marks\.$" "marks, and once for each refused :landing step [landing-refusal-marked] marks.")]
    (is (= [] (statement-signals before after))))
  (is (= [] (statement-signals "Every widget renders." "Every widget renders. It renders again whenever its data changes."))
      "a sentence of its own is one more commitment"))

(deftest a-condition-a-kept-clause-gains-is-still-a-narrowing
  (is (= [:scope-restricted] (statement-signals "Every widget renders." "Every widget renders, when visible."))
      "an addition opening with a condition conditions the clause before it")
  (is (= [:exception-added]
         (statement-signals "Every view reads through the interface." "Every view reads through the interface; the viewer is outside this reading."))
      "an appended exception carves what came before, wherever it stands")
  ;; Seen in the recorded put-backs (design-loop-bfd6b753): 'The one exception is a start whose
  ;; request no core answers' was held only for its `whose`; read by its clause, the exception is
  ;; what says it.
  (is (= [:exception-added]
         (statement-signals "Every scheduled start waits for a grant." "Every scheduled start waits for a grant. The one exception is a start no core answers."))))

(deftest a-condition-word-counts-against-the-clause-it-changed
  ;; Seen live (design-loop-39d31cdb): 'the gate records no history' became 'nido keeps no record of
  ;; when a wait for memory ended' and was held as scope-restricted, the `when` read against the
  ;; `exactly` and `any` of clauses the amender left alone.
  (let [head   "A workstream's elapsed span runs from its first ledger entry to its landing or closing, or to now. Each moment of it counts as exactly one of three things, at the grain of the window's tier. It is working where any of its conversations' busy time rose. Otherwise it is neither. The three therefore sum to the span. "
        before (str head "The admission wait is unavailable, saying that the gate records no history.")
        after  (str head "The admission wait is unavailable, saying that nido keeps no record of when a wait for memory ended.")]
    (is (= [] (statement-signals before after))))
  (is (= [:scope-restricted]
         (statement-signals "Reports are kept. Every read answers today." "Reports are kept. Every read whose scope is full answers today."))
      "a condition put on the clause that held the absolute still restricts it"))

(deftest an-absolute-quantifier-lost-is-a-narrowing
  (let [curr (assoc-in model-design [:model :claims 1 :statement] "page furniture rarely reaches a passage")
        prev (assoc-in model-design [:model :claims 1 :statement] "no page furniture ever reaches any passage")]
    (is (= [[:quantifier-lost]] (map :signals (narrowed (retreat/design-retreats prev curr)))))))

(deftest a-commitment-moved-into-a-claim-it-now-cites-is-not-lost
  ;; Seen live (design-loop-347d19cc): the shape replaced the scoring rule it restated with '(see
  ;; one-covering-rule)', and was reported as losing a disjunct and a clause it still makes there.
  (let [kept   "Resolution turns each region into a word extent in page text."
        rule   "A cell is covered when the delivered text covers at least the coverage threshold of its words, or when the agent was delivered a proxy for a unit whose pages contain the cell."
        cited  {:id "one-covering-rule" :about ["canvas.x/store"] :evidence {:by :round}
                :statement "Every region is scored by one rule. A cell is covered when the verbatim text delivered covers at least the coverage threshold of its words, or when a delivered proxy's pages contain all of it."
                :falsified-by "a met-ness that depends on anything but the deliveries"}
        prev   (-> model-design (assoc :shape (str kept " " rule)) (update-in [:model :claims] conj cited))
        moved  (assoc prev :shape (str kept " Scoring has one rule (see one-covering-rule)."))
        cut    (assoc prev :shape (str kept " Scoring has one rule."))]
    (is (= [] (narrowed (retreat/design-retreats prev moved)))
        "the record still makes the commitment, under the id the shape now points at")
    (is (seq (narrowed (retreat/design-retreats prev cut)))
        "the same cut with no citation is a loss")))

(deftest an-id-taken-off-breaks-is-a-retreat
  ;; Seen live (design-loop-cb1a5ed5 round 3): s-facts left :breaks while the design restated it to
  ;; include the selection that breaks it; nothing counted it, and the next round re-found it.
  (let [prev (assoc model-design :baseline {:seq 1 :relation :revisit :breaks ["content-keyed" "s-facts"]})
        curr (assoc-in prev [:baseline :breaks] ["content-keyed" "fact-producers"])
        rs   (retreat/design-retreats prev curr)]
    (is (= [[:breaks-dropped "s-facts"]] (map (juxt :what :id) rs))
        "the design newly claims s-facts holds, which quiets relation-honest as softening would")
    (is (= [] (retreat/design-retreats curr (update-in curr [:baseline :breaks] conj "s-facts")))
        "adding to :breaks claims more")
    (is (:ordered (first (retreat/design-retreats prev curr [{:claim-id "s-facts" :check :relation-honest
                                                              :claim "s-facts holds"}])))
        "a removal the judge ruled for is the repair it asked")))

(deftest stripping-the-reason-off-a-breaks-entry-drops-nothing
  (let [prev (assoc model-design :baseline {:seq 1 :relation :revisit
                                            :breaks ["content-keyed — the key is now the path"]})
        curr (assoc-in prev [:baseline :breaks] ["content-keyed"])]
    (is (= [] (retreat/design-retreats prev curr))
        "the same id still listed is no property the design newly claims holds")))

(deftest losing-mostly-widens-a-claim
  ;; Seen live (29c064): the hand edit that dropped `mostly` is the sentence round 1 refuted.
  (let [[prev curr] (for [s ["It lives mostly in its claims rather than its own row."
                             "Everything else known about an entity is in its claims, not its own row."]]
                      (assoc-in model-baseline [:model :claims 0 :statement] s))]
    (is (= [:hedge-lost] (mapcat :signals (retreat/widened :baseline prev curr ["k1"]))))))

(deftest a-spent-claim-stated-more-broadly-is-widened
  ;; Seen live (baseline-loop-1bb66448 round 4): a claim refuted twice was offered weakening,
  ;; splitting or withdrawal; the amender said it weakened it, widened it instead, and round 5
  ;; refuted exactly the clause it added.
  (let [before "The no-text verdict is an ex-info {:type ::document-intelligence/no-extractable-text :page-count n}, declared to be produced by throw-no-extractable-text!; at extraction it is raised only when a non-empty page vector is all blank."
        after  "The no-text verdict is an ex-info whose :type is ::document-intelligence/no-extractable-text. Extraction raises it only through throw-no-extractable-text!, for a text view it finds blank (a page vector, fresh or cached, whose every page is blank, or a blank cached joined-text derivative)."
        prev   (assoc-in model-baseline [:model :claims 0 :statement] before)
        curr   (assoc-in model-baseline [:model :claims 0 :statement] after)
        [w :as ws] (retreat/widened :baseline prev curr ["k1"])]
    (is (= 1 (count ws)))
    (is (= ["k1" :statement] [(:id w) (:field w)]))
    (is (some #{:disjunct-gained} (:signals w)) "it gained 'or a blank cached joined-text derivative'")
    (is (= [] (retreat/widened :baseline prev curr ["k2"])) "only a spent claim is held to its offer")
    (is (= [] (retreat/widened :baseline curr
                                     (assoc-in curr [:model :claims 0 :statement]
                                               (str/replace after ", or a blank cached joined-text derivative" ""))
                                     ["k1"]))
        "narrowing a spent claim is what it was offered")))

;; ── What the round asked for ─────────────────────────────────────────────────

(deftest a-relation-the-broken-check-corrected-is-ordered
  ;; Seen live: relation-honest broke and said the relation needed correcting; the amender did, and
  ;; the headline counted it as the run's one weakening.
  (let [prev (assoc-in base-design [:baseline :relation] :extends)
        curr (assoc-in base-design [:baseline :relation] :within)
        rs   (retreat/design-retreats prev curr [{:check :relation-honest :cites ["x"]
                                                  :claim "the relation label needs correction"}])]
    (is (= [:baseline-relation-softened] (map :what rs)))
    (is (= [:relation-honest] (:checks (first rs))))
    (is (= [] (retreat/unasked rs)))
    (testing "a broken check that judges something else orders nothing"
      (is (= 1 (count (retreat/unasked (retreat/design-retreats prev curr [{:check :routing-coherent
                                                                             :cites ["x"] :claim "c"}]))))))))

(deftest a-deferred-route-carries-its-reason-and-ref
  (let [curr (assoc base-design :routes [{:health-id "h1" :to :spin-out :why "a different story" :ref "FU-353"}
                                         {:health-id "h2" :to :spin-out :why "w" :ref "FU-1"}])
        [r]  (retreat/design-retreats base-design curr)]
    (is (= "FU-353" (:ref r)))
    (is (re-find #"FU-353.*a different story" (:detail r)))))

(deftest a-breaks-drop-a-finding-cites-by-id-is-ordered
  ;; Seen live (design-loop-d870071f round 1): relation-honest named the overclaimed id only in its
  ;; cites, under no claim-id; the removal it demanded headlined as the run's one weakening.
  (let [prev (assoc model-design :baseline {:seq 1 :relation :revisit :breaks ["content-keyed" "s-facts"]})
        curr (assoc-in prev [:baseline :breaks] ["content-keyed"])
        at   (fn [cites] (retreat/design-retreats prev curr [{:check :relation-honest :claim-ids []
                                                              :cites cites :claim "s-facts is overclaimed"}]))]
    (is (= [] (retreat/unasked (at ["[s-facts] the fact producers still read it"])))
        "the judge prompt's bracketed subject")
    (is (= [] (retreat/unasked (at ["s-facts"])))
        "nido's own :breaks-vs-rulings finding, which cites the ids it is about bare")
    (is (= ["s-facts is overclaimed"] (:finding (first (at ["s-facts"])))))
    (is (= 1 (count (retreat/unasked (at ["[content-keyed] still keyed by content"]))))
        "a finding about another id orders nothing")))

(deftest a-deferred-route-is-keyed-on-its-health-id
  (let [curr (assoc base-design :routes [{:health-id "h1" :to :declined :why "w"}
                                         {:health-id "h2" :to :fix-here}])
        defer #(retreat/design-retreats base-design curr %)]
    (is (= ["h1"] (map :id (defer nil))))
    (testing "a finding at the route's health-id orders it, whatever its check"
      (is (= [] (retreat/unasked (defer [{:check :goal-served :claim-id "h1" :claim "route h1 away"}])))))
    (testing "the amender's sweep attributing it to the finding that demanded it orders it"
      ;; Seen live (design-loop-3933b29e round 4): goal-served on a claim asked for the route to be
      ;; declined; the sweep listed the route under that finding and it still read as unasked.
      (let [findings [{:check :goal-served :claim-id "c-goal" :claim "route h1 to declined"}]]
        (is (= [] (retreat/unasked (retreat/attributed (defer findings) findings
                                                       [{:finding 1 :amended ["h1"]}] {}))))))
    (testing "a broken routing-coherent naming no id still orders it"
      (is (= [] (retreat/unasked (defer [{:check :routing-coherent :cites ["x"] :claim "c"}])))))))

(deftest a-health-observation-the-judge-refuted-is-dropped-at-its-request
  (let [curr (update base-baseline :health (comp vec rest))
        [r]  (retreat/baseline-retreats base-baseline curr {"h1" "the function is absent"}
                                        [{:claim-id "h1" :claim "h1 is false"}])]
    (is (= :health-dropped (:what r)))
    (is (re-find #"the function is absent" (:detail r)) "the amender's reason travels with it")
    (is (:ordered r))))

(deftest a-citation-still-made-elsewhere-is-relocated
  (let [prev  (with-evidence "src/a.clj:1" "src/sse_adapter.clj:293")
        moved (update (with-evidence "src/a.clj:1") :health conj
                      {:id "h9" :axis :design :observation "o" :evidence ["src/sse_adapter.clj:293"]})
        rs    (filter (comp #{:evidence-dropped} :what) (retreat/baseline-retreats prev moved))]
    (is (every? :relocated rs))
    (is (= [] (retreat/unasked rs)))))

(deftest a-drop-at-a-refuted-claim-is-ordered
  (let [prev (with-evidence "src/a.clj:1" "src/out.clj:40")
        curr (with-evidence "src/a.clj:1")
        rs   (retreat/baseline-retreats prev curr nil [{:claim-id "c7" :claim "the writer list is wrong"}])]
    (is (:ordered (first rs)))
    (is (= ["the writer list is wrong"] (:finding (first rs))))
    (is (= [] (retreat/unasked rs)))))

;; ── Growth, by id ────────────────────────────────────────────────────────────

(deftest a-claim-that-grew-past-checking-is-named
  ;; Seen live: a claim's statement went from 171 characters to 959 across four rounds while the
  ;; record-wide fields stayed put, and nothing reported growth.
  (let [long (apply str (repeat 60 "and also this "))
        curr (assoc-in model-design [:model :claims 0 :statement] long)
        g    (retreat/growth model-design curr)]
    (is (= [{:field :statement :id "one-analysis" :from 45 :to (count long)}] g))
    (is (re-find #"one-analysis's statement" (retreat/growth-summary g)))))

;; ── A retreat linked to the finding that ordered it ──────────────────────────

(def ^:private two-way-shape
  "Rows are sorted into ordinary or last-life. A crash-exhausted row is taken like any other.")

(deftest a-refuted-shape-narrowed-at-its-findings-request-is-ordered
  ;; Seen live in eight runs (01ca8f, 571ddd, 7105af, 7b0d1d, cc74eb, f787bf, ffb221, b2bbe6): the
  ;; judge filed 'shape#3 is false' under claim-id "shape", the amender cut the clause, and the
  ;; headline's one unasked weakening was that repair — the shape had no id to be asked for by.
  (let [findings [{:claim-id "shape" :claim "shape#2 is false: a crash-exhausted row is skipped"
                   :needs "drop the crash-exhausted sentence"}]]
    (doseq [[kind prev retreats] [[:baseline (assoc model-baseline :shape two-way-shape)
                                   #(retreat/baseline-retreats %1 %2 nil findings)]
                                  [:design (assoc model-design :shape two-way-shape)
                                   #(retreat/design-retreats %1 %2 findings)]]]
      (let [curr (assoc prev :shape "Rows are sorted into ordinary or last-life.")
            [r]  (narrowed (retreats prev curr))]
        (is (= "shape" (:id r)) (str kind ": the shape is reported under the id judges file it by"))
        (is (:ordered r) (str kind ": the repair the finding asked for is not a weakening nobody asked for"))
        (is (= ["drop the crash-exhausted sentence"] (:answering r)))
        (is (= [] (retreat/unasked [r])))
        (is (re-find #"^the \w+'s shape lost a clause" (:detail r))
            (str kind ": the shape is still named as the record's own, not as a claim"))))))

(deftest a-shape-restated-around-a-claim-the-round-found-against-is-ordered
  ;; Seen live (b2bbe6, ffb221): the finding was on claim-reclaims-expired-unbounded, and the
  ;; amender carried its repair by rewriting the shape to name that claim.
  (let [prev     (assoc model-design :shape (str two-way-shape " Each is reclaimed or failed."))
        curr     (assoc prev :shape (str two-way-shape " Each is handled by [claim-reclaims]."))
        findings [{:claim-id "claim-reclaims" :claim "claim-reclaims#3 is false"}]
        [r]      (narrowed (retreat/design-retreats prev curr findings))]
    (is (:ordered r) "the shape now carries the repair under the claim the finding named")
    (is (= ["claim-reclaims#3 is false"] (:finding r)))
    (is (not (:ordered (first (narrowed (retreat/design-retreats prev curr [{:claim-id "elsewhere" :claim "x"}])))))
        "a finding at a claim the shape does not name orders nothing")))

(deftest a-narrowing-the-amenders-sweep-puts-under-a-finding-is-ordered
  ;; Seen live (f8b578, 3153e0, f787bf): the amender's :swept listed the subject under the finding
  ;; it answered — as amended, or as stale with a stated cause — and the narrowing read as unasked.
  (let [findings [{:claim-id "image-spend-tracked" :claim "spend is not tracked per image"
                   :needs "split the token and cost counterexamples"}]
        rs       [{:what :narrowed :id "shape" :field :shape}
                  {:what :narrowed :id "k1" :field :statement}
                  {:what :narrowed :id "k2" :field :statement}]
        swept    [{:finding 1 :amended ["shape"] :stale ["k1" "k2"]}]
        [s k1 k2] (retreat/attributed rs findings swept {"k1" "Finding 1: its words now depend on the windows"})]
    (is (:ordered s) "swept as amended by finding 1")
    (is (= ["spend is not tracked per image"] (:finding s)) "linked to the finding it names")
    (is (:ordered k1) "swept as stale by finding 1, with the reason it gave")
    (is (not (:ordered k2)) "stale with no reason says nothing about what ordered it")
    (is (= [k2] (retreat/unasked [s k1 k2]))))
  (is (= [{:what :narrowed :id "k1"}]
         (retreat/attributed [{:what :narrowed :id "k1"}] [{:claim-id "k1"}] [{:finding 2 :amended ["k1"]}] {}))
      "a sweep entry naming no listed finding attributes nothing")
  (let [rs (retreat/attributed [{:what :narrowed :id "k1"}] [{:claim-id "x" :claim "c"}]
                               [{:finding 1 :stale ["k1"]}] {"k1" "narrowed to the write path"})]
    (is (= [] (retreat/declared :baseline (with-evidence) (assoc-in (with-evidence) [:load-bearing 0 :id] "k1")
                                {"k1" "narrowed to the write path"} rs))
        "a narrowing the text already reported is ordered, not declared a second time")))

(deftest a-narrowing-late-in-a-long-field-shows-the-words-that-changed
  ;; Seen live: three weakenings whose before and after read character-identical, because the
  ;; edit sat past the 140 characters each side was clipped to, and the person reading the
  ;; trajectory could not see what had been given up.
  (let [lead   (str "two analyses of one blob in flight at once, observed by the lease table, the job log, "
                    "the worker heartbeat and the analysis store taken together, ")
        prev   (assoc-in model-design [:model :claims 0 :falsified-by] (str lead "at any time"))
        curr   (assoc-in model-design [:model :claims 0 :falsified-by]
                         (str lead "at any time other than after the first job's lease lapsed"))
        [r]    (narrowed (retreat/design-retreats prev curr))
        [_ before after] (re-find #": \"([^\"]*)\" → \"([^\"]*)\"$" (:detail r))]
    (is (< 140 (count lead)) "the edit sits past what one clipped side can hold")
    (is (not= before after) "the two sides differ where the field did, or the line shows no change")
    (is (str/includes? after "other than after the first job's lease lapsed")
        "the words the record gave up are the ones a reader has to see")
    (is (str/starts-with? before "…") "an elided common prefix is marked, not silently dropped")
    (is (str/includes? before "taken together, at any time")
        "a few words ahead of the change stay, so it reads in place")))

;; ── Every retreat linked to the repair a finding named ───────────────────────

(deftest a-withdrawal-or-a-drop-a-finding-ordered-is-linked-to-it
  ;; Seen live (a9c4ea): a claim withdrawn with a finding at it, and a module the sweep listed under
  ;; a finding, read as two unasked weakenings, and the module's reading was counted a third time.
  (let [withdrawn (retreat/baseline-retreats base-baseline (update base-baseline :load-bearing pop)
                                             {"c5" "refuted three readings running"}
                                             [{:claim-id "c5" :claim "c5 has come back unchecked"}])]
    (is (= [{:what :claim-withdrawn :id "c5" :ordered true :finding ["c5 has come back unchecked"]
             :detail "claim c5 was removed: refuted three readings running"}]
           withdrawn)
        "a withdrawal at a found claim answers that finding"))
  (let [curr  (-> modular-baseline
                  (update :modules pop)
                  (update :load-bearing (fn [lb] (mapv #(dissoc % :readings) lb)))
                  (assoc-in [:load-bearing 0 :readings] [{:lens :tarpit/state :verdict :essential :because "x"}]))
        prev  (-> modular-baseline
                  (update :load-bearing (fn [lb] (mapv #(dissoc % :readings) lb)))
                  (assoc-in [:load-bearing 0 :readings] [{:lens :tarpit/state :verdict :essential :because "x"}])
                  (assoc-in [:modules 1 :readings] [{:lens :tarpit/state :verdict :essential :because "y"}]))
        rs    (retreat/baseline-retreats prev curr)
        [m]   (filter (comp #{:module-dropped} :what) rs)
        [a]   (retreat/attributed [m] [{:claim-id "elsewhere" :claim "the read surface is stale"}]
                                  [{:finding 1 :stale ["mod-aggregate"]}]
                                  {"mod-aggregate" "finding 1: it no longer reads the surface"})]
    (is (= "mod-aggregate" (:id m)) "a dropped module carries the id the sweep names it by")
    (is (not-any? (comp #{:readings-fewer} :what) rs)
        "the reading that left with the module is that drop, not a second weakening")
    (is (:ordered a) "the sweep put the module under the finding it answered")
    (is (= ["the read surface is stale"] (:finding a)))))

(def ^:private privacy-design
  (assoc-in model-design [:model :claims 0 :statement]
            "look-up privacy is the page's own: the teacher view hides pupil names; every view that lists a pupil shows the look-up"))

(deftest a-narrowing-past-every-repair-the-judge-named-is-not-counted-as-asked
  ;; Seen live (6240f2): the judge offered 'the stricter of both modes' or 'limit #2 to views that
  ;; name students'; the amender dropped #2 outright and it read as one requested narrowing.
  (let [findings [{:claim-id "one-analysis"
                   :claim "#2 is false in assistant mode: take the stricter of both modes, or limit #2 to views that name students"}]
        dropped  (assoc-in privacy-design [:model :claims 0 :statement]
                           "look-up privacy is the page's own: the teacher view hides pupil names")
        limited  (assoc-in privacy-design [:model :claims 0 :statement]
                           "look-up privacy is the page's own: the teacher view hides pupil names; a view that names students shows the look-up")
        [d]      (narrowed (retreat/design-retreats privacy-design dropped findings))
        [l]      (narrowed (retreat/design-retreats privacy-design limited findings))]
    (is (= [(get-in findings [0 :claim])] (:answering d)) "the repair the judge stated is what it answered")
    (is (:past-repair d) "dropped outright, where both repairs kept a limited #2")
    (is (= [d] (retreat/unasked [d])))
    (is (re-find #"\[past the repair asked for\]$" (retreat/line d)))
    (is (and (:ordered l) (not (:past-repair l))) "a narrowing carrying a named repair is asked for")
    (is (= [] (retreat/unasked [l])))))

(def ^:private course-design
  (-> model-design
      (assoc :shape (str "Courses resolve one at a time [candidates-share-a-course]. "
                         "A course view reflects every decision on its documents, whichever course's resolve made it. "
                         "Completeness is read per course [course-view-shows-completeness]."))
      (update-in [:model :claims] conj
                 {:id "candidates-share-a-course" :about ["canvas.x/store"] :evidence {:by :round}
                  :statement "two candidates for one course share it" :falsified-by "a candidate alone"}
                 {:id "course-view-shows-completeness" :about ["canvas.x/store"] :evidence {:by :round}
                  :statement "a course view shows every decision on its documents, whichever course's resolve made it"
                  :falsified-by "a decision a course view omits"})))

(def ^:private course-cut
  (assoc course-design :shape (str "Courses resolve one at a time [candidates-share-a-course]. "
                                   "Completeness is read per course [course-view-shows-completeness].")))

(def ^:private unrelated-findings
  [{:check :relation-honest :cites ["baseline"] :claim "the baseline strips the year from the premise"}
   {:claim-id "candidates-share-a-course" :claim "candidates and replay have no stated precedence"}])

(deftest a-shape-sentence-a-cited-claim-still-states-is-relocated
  ;; Seen live (e17226): the dropped sentence survived in a claim the shape already cited, and it
  ;; was marked ordered by an unrelated relation-honest finding.
  (let [[r] (narrowed (retreat/design-retreats course-design course-cut unrelated-findings))]
    (is (:relocated r))
    (is (= [] (retreat/unasked [r])))))

(deftest a-shape-narrowing-is-ordered-only-by-a-finding-that-touches-what-it-dropped
  ;; Seen live (e17226, 0e0c00): any broken relation-honest check, or a finding at any claim the
  ;; shape names, excused the sentence, and the link named a finding about something else.
  (let [prev (update-in course-design [:model :claims] (comp vec butlast))
        curr (update-in course-cut [:model :claims] (comp vec butlast))
        [u]  (narrowed (retreat/design-retreats prev curr unrelated-findings))
        touching (conj unrelated-findings
                       {:check :relation-honest :cites ["shape"]
                        :claim "a course view cannot reflect a decision another course's resolve made"})
        [o]  (narrowed (retreat/design-retreats prev curr touching))]
    (is (not (:relocated u)) "no cited claim states the sentence any more")
    (is (not (:ordered u)) "neither finding concerns the sentence the shape dropped")
    (is (= [u] (retreat/unasked [u])))
    (is (:ordered o))
    (is (= ["a course view cannot reflect a decision another course's resolve made"] (:finding o))
        "ordered only by the check, so the check's finding is the one it names")))
