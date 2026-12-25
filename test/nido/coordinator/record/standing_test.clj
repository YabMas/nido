;; test/nido/coordinator/record/standing_test.clj
(ns nido.coordinator.record.standing-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.io :as io]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private a-baseline
  ;; :intent names entry 1, which `ledger` appends before anything else — the
  ;; survey says which goal it was scoped for, and the append boundary checks it.
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order"
   :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order"
                       :interface "an order's total"}]
           :claims [{:id "c1" :about ["agg"]
                     :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines"
                     :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(defn- a-design [baseline-seq]
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "agg" :sort :module}]
           :claims [{:id "one-summing-path" :about ["agg"]
                     :statement "one summing path"
                     :falsified-by "a second path that sums lines"
                     :evidence {:by :round}}]}
   :standing {:relation :conforms}
   :baseline {:seq baseline-seq :relation :within}
   :intent {:seq 1} :effort :S})

(defn- ledger
  "A workstream with an intent at seq 1, then whatever `entries` says.
   Returns [ws-id (fn add [kind record] -> seq)]."
  []
  (let [w  (ws/create! :brian {:external-refs []})
        id (:id w)]
    (ws/append-entry! :brian id {:kind :intent}
                      (pr-str {:format :intent :goal "g" :done-when ["d"]}))
    ;; The seq comes back from the ledger rather than a counter here, so a test
    ;; that also writes an entry another way cannot get out of step with it.
    [id (fn [kind record]
          (if (= :design-decision kind) (ws/append-entry! :brian id {:kind :design-decision} (pr-str record)) (ws/append-entry! :brian id {:kind kind} (pr-str record)))
          (count (:entries (ws/read-ws :brian id))))]))

(deftest a-design-on-a-verified-baseline-is-decidable-and-not-yet-decided
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "it holds"})
            d (add :design (a-design b))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st)))
        (is (false? (:decided? st)))
        (is (false? (:cleared? st)) "nothing has said it may be built")
        (is (nil? (:blocked st)) "the missing clearance is NOT a decidability blocker")))))

(deftest a-grant-an-older-ledger-holds-decides-it-and-confirms-no-premise
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            d (add :design (a-design b))
            a (history/grant! :brian id d d)
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st)))
        (is (true? (:buildable? st)) "a grant still lets the design be built")
        (is (false? (:cleared? st))
            "but it does not stand in for confirming the premise it rests on")
        (is (= ["c1"] (get-in st [:premises :unconfirmed])))
        (is (= a (:approved-by st)))))))

(deftest a-grant-over-a-design-resting-on-nothing-clears-it
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            d (add :design (assoc (a-design b) :model {:elements [{:id "elsewhere" :sort :module
                                                                          :hides "h" :interface "i"}]
                                                              :claims [{:id "x" :about ["elsewhere"]
                                                                        :statement "s" :falsified-by "f"
                                                                        :evidence {:by :round}}]}))
            _ (history/grant! :brian id d d)
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (= [] (get-in st [:premises :derived])) "it names nothing the survey claims about")
        (is (true? (:cleared? st)) "a design with no premises needs none confirmed")))))

(defn- clear-at!
  "A clearance of design `d`, written at its position, carrying `premises` when given."
  [id d premises]
  (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                       (pr-str (cond-> {:format :design-cleared :design {:seq d}}
                                 premises (assoc :premises premises)))))

(deftest a-clearance-counts-only-once-it-confirms-every-premise
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            d  (add :design (a-design b))
            _  (add :design-decision {:format :design-decision :recommend :proceed :design-seq d
                                      :reason "r" :checks [{:check :relation-honest :status :held :note "n"}]})
            st #(standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (= ["c1"] (get-in (st) [:premises :derived]))
            "the survey's claim about the element the design names is its premise")
        (clear-at! id d nil)
        (is (true? (:buildable? (st))))
        (is (false? (:cleared? (st)))
            "a clearance recording no premises counts only for a design that has none")
        (clear-at! id d {:baseline {:seq 999} :confirmed ["c1"]})
        (is (false? (:cleared? (st))) "a confirmation against another survey confirms nothing here")
        (clear-at! id d {:baseline {:seq b} :confirmed ["c1"]})
        (is (true? (:cleared? (st))))
        (is (= {:derived ["c1"] :confirmed ["c1"] :out-of-reach [] :unconfirmed []} (:premises (st))))))))

(deftest a-premise-ruled-out-of-the-code-s-reach-is-owed-by-no-round-and-named-for-the-landing
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            d  (add :design (a-design b))
            _  (add :design-decision {:format :design-decision :recommend :proceed :design-seq d
                                      :reason "r" :checks [{:check :relation-honest :status :held :note "n"}]})
            st #(standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (clear-at! id d {:baseline {:seq b} :confirmed [] :out-of-reach ["c1"]})
        (is (true? (:cleared? (st))) "no round can confirm it, so none is waited on")
        (is (= {:derived ["c1"] :confirmed [] :out-of-reach ["c1"] :unconfirmed []} (:premises (st))))
        (clear-at! id d {:baseline {:seq b} :confirmed ["c1"] :out-of-reach ["c1"]})
        (is (= {:derived ["c1"] :confirmed ["c1"] :out-of-reach [] :unconfirmed []} (:premises (st)))
            "a premise confirmed is no longer named as out of reach")))))

(deftest retracting-the-premise-stops-a-design-that-was-already-decided
  ;; The case the whole change exists for.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            _ (history/grant! :brian id d d)
            st0 (standing/of-design :brian id (ws/entry-at-seq :brian id d))
            r (add :retraction {:format :retraction :retracts {:seq b}
                                :because "the invoice renderer sums independently"
                                :evidence ["src/order/invoice.clj:88"]
                                :found-during :implementation})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st0)) "decided before the retraction")
        (is (false? (:decidable? st)) "and undecidable after it")
        (is (false? (:decided? st)))
        (is (= :premise-retracted (:reason (:blocked st))))
        (is (= r (:seq (:blocked st))) "the refusal names the entry responsible")))))

(deftest a-corrected-baseline-does-not-block-and-is-reported-as-the-way-back
  ;; Supersession never blocks: a baseline corrected but not retracted still
  ;; stands. The correction only tells a stuck design what would re-establish it.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            d  (add :design (a-design b1))
            b2 (add :baseline (assoc a-baseline :area "corrected"
                                     :supersedes {:seq b1 :why "refuted"}))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (= :premise-superseded (:reason (:blocked st)))
            "re-surveyed after the design was written: the design stands on a reading nobody holds")
        (is (= b2 (:replaced-by (:blocked st)))
            "and it says which record a superseding design would cite")
        (is (nil? (:retracted-by (:premise st))) "correction is not retraction")))))

(deftest a-replacement-is-followed-through-the-chain-and-never-inferred
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            d  (add :design (a-design b1))
            b2 (add :baseline (assoc a-baseline :area "second"
                                     :supersedes {:seq b1 :why "r"}))
            b3 (add :baseline (assoc a-baseline :area "third"
                                     :supersedes {:seq b2 :why "r"}))
            _  (add :baseline (assoc a-baseline :area "an unrelated later baseline"))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (= b3 (:replaced-by (:premise st)))
            "the chain is followed to its end")
        (is (not= b3 (inc b3)))
        (testing "and a baseline citing nothing yields no replacement, however new"
          (let [st2 (standing/of-design
                     :brian id (assoc (a-design 999) :seq 999))]
            (is (nil? (:replaced-by (:premise st2))))))))))

(deftest standing-fails-closed-when-a-record-it-depends-on-will-not-read
  ;; Alone among this ledger's readers. Everything else degrades to nil on an
  ;; entry it cannot parse; an unreadable retraction that silently does not
  ;; retract turns a safety check into a formality.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            r (add :retraction {:format :retraction :retracts {:seq b}
                                :because "x" :evidence ["src/a.clj:1"]})]
        (history/rewrite! :brian id r "{:format :retraction :this-will-not")
        (let [st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
          (is (true? (:indeterminate? st)))
          (is (= :unreadable-ledger (:reason (:blocked st))))
          (is (not (:decidable? st)) "and an indeterminate standing blocks"))))))

(deftest no-baseline-review-decides-whether-a-design-may-be-judged
  ;; A survey no baseline round reviewed, or one a review falsified, is no reason a design cannot
  ;; be judged: the design round checks the claims the design rests on.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            b2 (add :baseline (assoc a-baseline :area "a different area"))
            d  (add :design (a-design b1))
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b2 :reason "the other one holds"})
            _  (add :baseline-review {:format :baseline-review :verdict :falsified
                                      :baseline-seq b1 :reason "this one does not"
                                      :findings [{:cites ["c"] :claim "x"}]})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st)) "a falsified review blocks nothing")
        (is (nil? (:blocked st)))
        (is (= ["c1"] (get-in st [:premises :unconfirmed]))
            "what it rests on is still to be confirmed — by a design round")))))

(deftest a-survey-nobody-reviewed-is-decidable
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            d  (add :design (a-design b))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st)))
        (is (nil? (:blocked st)) "no :premise-unverified: the reason is gone")))))

(defn- add-from-an-older-era!
  "Write an entry the write contract no longer accepts, the way a ledger from that era holds it.
   `append-entry!` cannot: it validates against what is writable NOW, which is the point of the
   read eras."
  [ws-id kind record]
  (history/append-past-the-refusal! :brian ws-id kind record "2026-01-01T00:00:00Z"))

(deftest a-baseline-checked-under-the-older-question-was-still-checked
  ;; :accurate is what :sufficient replaced, and it is read-only now — a ledger
  ;; carrying one was verified, and re-asking it under the newer question is the
  ;; baseline loop's business, not a reason to refuse to decide against it.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add-from-an-older-era! id :baseline-review
                                      {:format :baseline-review :verdict :accurate
                                       :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st)))))))

;; ── An invalidating verdict, and a premise re-surveyed under a live design ────

(defn- a-verdict
  "A verdict of `v` against `design-seq`. :invariants-broken and :needs are what
   the write schema demands of a decision, which is the bar this reads as
   evidence somebody could check."
  [design-seq v]
  {:format :design-verdict :verdict v :round 1 :design-seq design-seq
   :reason "a second path sums lines"
   :invariants-broken [{:invariant "one summing path"
                        :finding "the invoice renderer sums independently"}]
   :needs "redesign the totalling seam"})

(deftest an-invalidating-verdict-unseats-a-design-that-was-already-approved
  ;; The case this change exists for: the round that reviewed the implementation
  ;; judged the DESIGN wrong, and until now nothing read that back.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            _ (history/grant! :brian id d d)
            st0 (standing/of-design :brian id (ws/entry-at-seq :brian id d))
            v (add :design-verdict (a-verdict d :invalidated))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st0)) "decided before the round ran")
        (is (false? (:decidable? st)) "and undecidable after it")
        (is (= :design-invalidated (:reason (:blocked st))))
        (is (= v (:seq (:blocked st))) "the refusal names the round responsible")))))

(deftest a-standing-challenged-verdict-counts-and-a-strained-one-does-not
  ;; :strained exists so the gap between fine and wrong is not rounded to fine.
  ;; It is a reading, not a decision, and rounding it UP would stop a branch on
  ;; the expected outcome of a healthy round — ten of the eleven verdicts ever
  ;; written are :strained.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            _ (add :design-verdict (dissoc (a-verdict d :strained) :needs))
            st1 (standing/of-design :brian id (ws/entry-at-seq :brian id d))
            _ (add :design-verdict (a-verdict d :standing-challenged))
            st2 (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st1)) ":strained is a reading, not a decision")
        (is (false? (:decidable? st2)) ":standing-challenged is a decision")
        (is (= :design-invalidated (:reason (:blocked st2))))))))

(deftest an-approval-after-the-verdict-answers-it-and-one-before-does-not
  ;; A grant an older ledger holds, answering an invalidating verdict. Ordering
  ;; is the whole content: a grant made before the round ran was made against a reading the
  ;; round has since contradicted, so presence alone cannot be the test.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            _ (history/grant! :brian id d d)
            v (add :design-verdict (a-verdict d :invalidated))
            st0 (standing/of-design :brian id (ws/entry-at-seq :brian id d))
            a2 (history/grant! :brian id d v {:note "the round misread the renderer"})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (false? (:decidable? st0)) "the earlier grant does not answer it")
        (is (true? (:decidable? st)) "a grant made after it does")
        (is (true? (:decided? st)))
        (is (= a2 (:approved-by st)) "and it is the later grant that decides it")))))

(deftest a-verdict-against-a-superseded-design-says-nothing-about-this-one
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "ok"})
            d1 (add :design (a-design b))
            _  (add :design-verdict (a-verdict d1 :invalidated))
            d2 (add :design (assoc (a-design b) :supersedes {:seq d1 :why "recut"}))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d2))]
        (is (true? (:decidable? st))
            "the redesign is the answer to the verdict, not another thing it blocks")))))

(deftest a-premise-re-surveyed-after-the-design-unseats-it
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b1 :reason "ok"})
            d  (add :design (a-design b1))
            _  (history/grant! :brian id d d)
            st0 (standing/of-design :brian id (ws/entry-at-seq :brian id d))
            b2 (add :baseline (assoc a-baseline :area "re-surveyed"
                                     :supersedes {:seq b1 :why "the seam moved"}))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st0)))
        (is (false? (:decidable? st)))
        (is (= :premise-superseded (:reason (:blocked st))))
        (is (= b2 (:replaced-by (:blocked st))) "and it names what to cite instead")))))

(deftest a-premise-superseded-BEFORE-the-design-is-the-ordinary-authoring-round
  ;; The guard that makes the rule survivable. A design round appends three to six
  ;; superseding baselines in a normal run and the design is written last, so
  ;; every one of them predates it. Firing on those would switch the rule off.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            b2 (add :baseline (assoc a-baseline :area "round 2"
                                     :supersedes {:seq b1 :why "falsified"}))
            b3 (add :baseline (assoc a-baseline :area "round 3"
                                     :supersedes {:seq b2 :why "falsified"}))
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b3 :reason "holds"})
            d  (add :design (a-design b3))
            _  (history/grant! :brian id d d)
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st))
            "three supersessions, all before the design — nothing is unseated")
        (is (nil? (:superseded-after (:premise st))))))))

(deftest an-unrelated-later-baseline-supersedes-nothing-and-unseats-nothing
  ;; Measured on a live ledger: a second, narrower survey of a different area
  ;; written beside the first carries no :supersedes at all. Recency is exactly
  ;; what the citations exist to refuse.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b1 (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b1 :reason "ok"})
            d  (add :design (a-design b1))
            _  (history/grant! :brian id d d)
            _  (add :baseline (assoc a-baseline :area "a different area entirely"))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? st)))
        (is (nil? (:superseded-after (:premise st))))))))

(deftest an-unreadable-verdict-makes-standing-indeterminate
  ;; :design-verdict joins the kinds standing depends on, so it joins the ones it
  ;; fails closed on. A verdict that silently does not invalidate is the same
  ;; formality an unreadable retraction would be.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            v (add :design-verdict (a-verdict d :invalidated))]
        (history/rewrite! :brian id v "{:format :design-verdict :truncated")
        (let [st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
          (is (true? (:indeterminate? st)))
          (is (= :unreadable-ledger (:reason (:blocked st)))))))))

(deftest a-verdict-carrying-a-key-this-reader-predates-still-counts
  ;; The daemon loads src/ once and reads what newer sessions append. A verdict
  ;; holding a key added since is no less readable for it: here an approved
  ;; design stayed "awaiting approval" for a day because one verdict carried a
  ;; :run-id the running code had never heard of.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "ok"})
            d (add :design (a-design b))
            _ (history/grant! :brian id d d)
            v (add :design-verdict (dissoc (a-verdict d :strained) :needs))
            from-a-newer-writer (fn [verdict]
                                  (history/rewrite! :brian id v (pr-str (-> (a-verdict d verdict)
                                                                   (assoc :added-later "r-1")
                                                                   (assoc-in [:invariants-broken 0 :added-later] true)))))]
        (from-a-newer-writer :strained)
        (let [st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
          (is (not (:indeterminate? st)) "an unknown key is not an unreadable entry")
          (is (true? (:decided? st)) "and the grant still decides the design"))
        (from-a-newer-writer :invalidated)
        (let [st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
          (is (= :design-invalidated (:reason (:blocked st)))
              "read, not skipped: what the verdict says still binds"))))))

;; ── A goal that moved ──────────────────────────────────────────────────────
;; The half `standing` owns: records that ALREADY EXIST when the goal moves.
;; The other half — a record written afterwards that stands on the replaced
;; goal, however many citations away — is refused at the append boundary, and
;; is tested there.

(deftest a-design-serving-a-goal-superseded-after-it-does-not-stand
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "it holds"})
            d (add :design (a-design b))
            i2 (add :intent {:format :intent :goal "a wider goal" :done-when ["d"]
                             :supersedes {:seq 1 :why "implementation found the scope wrong"}})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (false? (:decidable? st)))
        (is (= :goal-superseded (:reason (:blocked st))))
        (is (= 1 (:seq (:blocked st))) "it names the goal that moved")
        (is (str/includes? (:detail (:blocked st)) "a goal nobody holds"))
        (is (= i2 (:goal-replaced-by (:premise st)))
            "the survey was scoped for the same goal, so it is owed too — which
             :blocked, naming the design's own goal first, cannot say")))))

(deftest a-goal-superseded-before-the-design-leaves-it-standing
  ;; The sequence guard, on the goal edge. A design written after the amendment
  ;; cites the live goal; the replaced one is history, not a debt.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            i2 (add :intent {:format :intent :goal "a wider goal" :done-when ["d"]
                             :supersedes {:seq 1 :why "the scope moved"}})
            b  (add :baseline (assoc a-baseline :intent {:seq i2}))
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "it holds"})
            d  (add :design (assoc (a-design b) :intent {:seq i2}))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decidable? st)) "nothing supersedes the goal it serves")))))

(deftest a-design-whose-baselines-goal-moved-does-not-stand
  ;; Reached through the survey rather than directly: a baseline is scoped FOR a
  ;; goal, so a design standing on one whose goal moved stands on a boundary
  ;; drawn for something else. The design cites a SECOND, untouched goal here so
  ;; its own edge stays live and only the premise's can fire.
  ;;
  ;; Written the way a ledger from before root agreement holds it, because that
  ;; is the only ledger this can be read on — and every one of them is still on
  ;; disk. Root agreement refuses the shape on APPEND and says nothing about the
  ;; records already written, so it cannot stand in for this reading: dropping
  ;; the reading would hand such a design its standing back.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            i2 (add :intent {:format :intent :goal "a second goal" :done-when ["d"]
                             :independent true})
            b  (add :baseline a-baseline)            ; scoped for goal 1
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "it holds"})
            d  (add-from-an-older-era! id :design (assoc (a-design b) :intent {:seq i2}))
            _  (add :intent {:format :intent :goal "a wider goal" :done-when ["d"]
                             :supersedes {:seq 1 :why "the scope moved"}})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (false? (:decidable? st)))
        (is (= :premise-goal-superseded (:reason (:blocked st))))
        (is (= b (:seq (:blocked st))) "it names the survey, not the goal")))))

(deftest a-moved-goal-is-reported-once-where-both-edges-name-it
  ;; The two goal edges — the design's own, and the one its baseline was scoped
  ;; for — are one chain for every design root agreement admitted, since a design
  ;; whose baseline roots elsewhere is refused on append. So the reading that
  ;; asks both reports ONE reason here, naming the design's own goal, and the
  ;; premise carries the rest.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)             ; scoped for goal 1
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "it holds"})
            d (add :design (a-design b))             ; serves goal 1
            _ (add :intent {:format :intent :goal "a wider goal" :done-when ["d"]
                            :supersedes {:seq 1 :why "the scope moved"}})
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (false? (:decidable? st)))
        (is (= :goal-superseded (:reason (:blocked st)))
            "one reason, naming the goal — the survey beneath it was scoped for
             the same goal, so there is no second thing to report")
        (is (= 1 (:seq (:blocked st))))
        (is (some? (:goal-replaced-by (:premise st)))
            "and the premise still says the survey is owed too")))))

(deftest a-design-may-not-root-elsewhere-than-its-baseline
  ;; What makes the two edges coincide from here on — and only from here on,
  ;; which is why the reading goes on asking both.
  (with-tmp
    (fn [_]
      (let [[_id add] (ledger)
            i2 (add :intent {:format :intent :goal "a second goal" :done-when ["d"]
                             :independent true})
            b  (add :baseline a-baseline)]          ; scoped for goal 1
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"reaches 2 goals"
             (add :design (assoc (a-design b) :intent {:seq i2}))))))))

(deftest a-verified-baseline-whose-goal-moved-is-verified-no-longer
  ;; With NO design on the ledger, which is the case only the baseline can be
  ;; asked about. The arc owes a design, and the append boundary refuses every
  ;; design over this survey — so a sufficient verdict that went on counting
  ;; would keep asking for the one record nothing may write.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b      (add :baseline a-baseline)                     ; scoped for goal 1
            _      (add :baseline-review {:format :baseline-review :verdict :sufficient
                                          :baseline-seq b :reason "it holds"})
            before (standing/of-baseline :brian id (ws/entry-at-seq :brian id b))
            i2     (add :intent {:format :intent :goal "a wider goal" :done-when ["d"]
                                 :supersedes {:seq 1 :why "the scope moved"}})
            st     (standing/of-baseline :brian id (ws/entry-at-seq :brian id b))]
        (is (true? (:verified? before)))
        (is (true? (:sufficient? st)) "the verdict is still on the ledger")
        (is (false? (:verified? st)) "and no longer verifies footing anyone needs")
        (is (= :goal-superseded (:reason (:blocked st))))
        (is (= i2 (:replaced-by (:blocked st)))
            "it names the live goal — the citation the next survey carries")
        (testing "a survey citing the amended goal is written, and verifies"
          (let [b2  (add :baseline (assoc a-baseline :intent {:seq i2}
                                          :supersedes {:seq b :why "the goal moved"}))
                _   (add :baseline-review {:format :baseline-review :verdict :sufficient
                                           :baseline-seq b2 :reason "it holds"})
                st2 (standing/of-baseline :brian id (ws/entry-at-seq :brian id b2))]
            (is (true? (:verified? st2)))
            (is (nil? (:blocked st2)))))))))

;; ── What a retraction unseats ───────────────────────────────────────────────

(defn- retract! [add n]
  (add :retraction {:format :retraction :retracts {:seq n}
                    :because "found untrue" :evidence ["src/a.clj:1"]}))

(deftest a-retracted-goal-unseats-the-design-serving-it
  ;; The land gate and the design round read this answer, so a design standing
  ;; on a retracted goal would land — the intent's retraction has to reach it.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "ok"})
            d  (add :design (a-design b))
            _  (history/grant! :brian id d d)
            st #(standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (true? (:decided? (st))))
        (let [r (retract! add 1)]
          (is (false? (:decidable? (st))))
          (is (= {:reason :goal-retracted :seq r :intent 1}
                 (select-keys (:blocked (st)) [:reason :seq :intent]))
              "no replacement: the goal itself is what is owed")
          (is (= :goal-retracted (:reason (:blocked (standing/of-baseline
                                                     :brian id (ws/entry-at-seq :brian id b)))))
              "and the survey scoped for it is not footing either"))
        (let [i2 (add :intent {:format :intent :goal "g2" :done-when ["d"]
                               :supersedes {:seq 1 :why "restated"}})]
          (is (= {:reason :goal-superseded :replaced-by i2}
                 (select-keys (:blocked (st)) [:reason :replaced-by]))
              "restated: the design is sent to the replacement"))))))

(deftest a-retracted-survey-is-not-footing-and-names-its-correction
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "ok"})
            b2 (add :baseline (assoc a-baseline :supersedes {:seq b :why "corrected"}))
            r  (retract! add b)
            bst (standing/of-baseline :brian id (ws/entry-at-seq :brian id b))]
        (is (false? (:verified? bst)) "sufficient, but retracted")
        (is (= {:reason :premise-retracted :seq r :replaced-by b2}
               (select-keys (:blocked bst) [:reason :seq :replaced-by])))))))

(deftest an-intent-is-live-until-retracted-and-says-how-it-was-answered
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            it #(standing/of-intent :brian id (ws/entry-at-seq :brian id 1))]
        (is (= {:live? true} (it)))
        (let [r (retract! add 1)]
          (is (= {:reason :goal-retracted :seq r :intent 1}
                 (select-keys (:blocked (it)) [:reason :seq :intent]))))
        (let [i2 (add :intent {:format :intent :goal "g2" :done-when ["d"]
                               :supersedes {:seq 1 :why "restated"}})]
          (is (= {:reason :goal-superseded :replaced-by i2}
                 (select-keys (:blocked (it)) [:reason :replaced-by]))))))))

(deftest a-goal-restated-before-its-retraction-has-not-answered-it
  ;; A restatement written before the retraction was written without knowing the
  ;; goal was false. Only one written after it answers it.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "ok"})
            d  (add :design (a-design b))
            i2 (add :intent {:format :intent :goal "g2" :done-when ["d"]
                             :supersedes {:seq 1 :why "narrowed"}})
            st #(standing/of-design :brian id (ws/entry-at-seq :brian id d))]
        (is (= :goal-superseded (:reason (:blocked (st)))) "moved, before anyone retracted it")
        (let [r (retract! add 1)]
          (is (= {:reason :goal-retracted :seq r}
                 (select-keys (:blocked (st)) [:reason :seq]))
              "the earlier restatement does not answer the retraction"))
        (let [i3 (add :intent {:format :intent :goal "g3" :done-when ["d"]
                               :supersedes {:seq i2 :why "restated knowing why"}})]
          (is (= {:reason :goal-superseded :replaced-by i3}
                 (select-keys (:blocked (st)) [:reason :replaced-by]))
              "a restatement after it does, wherever the chain began"))))))

(deftest proceeding-is-the-newest-decision-naming-the-design
  (let [decisions (atom [])]
    (with-redefs [ws/read-ws   (fn [_ id] {:id id :entries (vec (map-indexed (fn [i _] {:seq (inc i) :kind :design-decision}) @decisions))})
                  entry/parsed-row (fn [_ {n :seq}] (some-> (get @decisions (dec n)) (assoc :seq n)))]
      (is (false? (standing/proceeding? :brian "ws-1" 5)) "no round named it")
      (reset! decisions [{:design-seq 5 :recommend :proceed}])
      (is (true? (standing/proceeding? :brian "ws-1" 5)))
      (is (false? (standing/proceeding? :brian "ws-1" 4)) "a decision on another design says nothing")
      (swap! decisions conj {:design-seq 5 :recommend :recut})
      (is (false? (standing/proceeding? :brian "ws-1" 5))
          "a later sendback retracts the proceed before it"))))

(deftest a-new-generation-is-governed-only-by-its-own-designs
  ;; A re-cut opens a span the earlier generation's approval does not reach: the design that
  ;; governs is read over the current span, and its standing from what that span holds.
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b  (add :baseline a-baseline)
            _  (add :baseline-review {:format :baseline-review :verdict :sufficient
                                      :baseline-seq b :reason "ok"})
            marked #(assoc-in % [:model :elements 0 :defines-generation] true)
            d1 (add :design (marked (a-design b)))
            _  (history/grant! :brian id d1 d1)
            _  (is (= d1 (:seq (standing/governing-design :brian id))))
            _  (is (true? (:decided? (:standing (standing/governing :brian id)))))
            _  (ws/append-stamped! :brian id {:format :recut :by {:as :person} :ids ["agg"]
                                              :why "the summing order is two secrets"})
            r  (count (:entries (ws/read-ws :brian id)))]
        (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "split it"
                                        :ids ["agg"] :base-rev "abc"})
        (is (nil? (standing/governing-design :brian id))
            "a span holding no design has none governing, however the last one stood")
        (is (nil? (standing/governing :brian id)))
        (let [d2 (add :design (marked (assoc (a-design b) :supersedes {:seq d1 :why "re-cut"})))
              {:keys [design standing]} (standing/governing :brian id)]
          (is (= d2 (:seq design)))
          (is (true? (:decidable? standing)) "the baseline's review belongs to every generation")
          (is (false? (:decided? standing)) "the first generation's approval decides nothing here"))))))
