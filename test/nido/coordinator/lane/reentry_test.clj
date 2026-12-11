;; test/nido/coordinator/lane/reentry_test.clj
(ns nido.coordinator.lane.reentry-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.reentry :as reentry]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private a-baseline
  ;; :intent names entry 1: these fixtures append the goal to a fresh
  ;; workstream before the survey, which is the order the boundary now requires.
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

(defn- a-design [b & [sup]]
  (cond-> {:format :design :strata [] :summary "s" :shape "sh"
           :model {:elements [{:id "agg" :sort :module}]
                   :claims [{:id "one-summing-path" :about ["agg"]
                             :statement "one summing path"
                             :falsified-by "a second path that sums lines"
                             :evidence {:by :round}}]}
           :standing {:relation :conforms}
           :baseline {:seq b :relation :within}
           :intent {:seq 1} :effort :S}
    sup (assoc :supersedes {:seq sup :why "the cut moved"})))

(defn- ledger []
  (let [id (:id (ws/create! :brian {:external-refs []}))]
    (ws/append-entry! :brian id {:kind :intent}
                      (pr-str {:format :intent :goal "g" :done-when ["d"]}))
    [id (fn [kind record]
          (if (= :design-decision kind) (ws/append-entry! :brian id {:kind :design-decision} (pr-str record)) (ws/append-entry! :brian id {:kind kind} (pr-str record)))
          (count (:entries (ws/read-ws :brian id))))]))

(defn- decide-and-clear!
  "A proceeding decision round on the design at `d`, and the clearance it writes at its position."
  [id add d]
  (add :design-decision {:format :design-decision :recommend :proceed :design-seq d :reason "r"
                         :checks [{:check :relation-honest :status :held :note "n"}]})
  (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                       (pr-str {:format :design-cleared :design {:seq d}})))

(defn- cleared!
  "A workstream standing on a verified baseline with a design its round cleared.
   Returns [id add design-seq]."
  []
  (let [[id add] (ledger)
        b (add :baseline a-baseline)
        _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                 :baseline-seq b :reason "holds"})
        d (add :design (a-design b))]
    (decide-and-clear! id add d)
    [id add d]))

;; ── generation, which is the whole of the trail question ────────────────────

(deftest a-trail-record-belongs-to-the-newest-design-before-it
  (let [w {:entries [{:kind :design :seq 5}
                     {:kind :implementation-completed :seq 7}
                     {:kind :design :seq 9}
                     {:kind :review :seq 11}]}]
    (let [{:keys [current stale]} (reentry/trail-standing w 9)]
      (is (= [{:kind :implementation-completed :seq 7 :under 5}] stale)
          "the implementation predates design 9; the review does not")
      (is (= #{:review} current)))
    (is (= [] (:stale (reentry/trail-standing w 5)))
        "and against design 5 nothing is BEHIND — the review at 11 sits under a
         later design, which callers never ask about but which must not read as
         rotten if they do")))

(deftest a-stage-is-current-when-ANY-of-its-records-is
  ;; The rule that lets a workstream escape. Asking that EVERY record be current
  ;; makes the first stale one permanent: a workstream that redesigned,
  ;; re-cleared and re-implemented would still be held at the implementation by
  ;; the entry it had just superseded, and could never reach the review again.
  (let [w {:entries [{:kind :design :seq 1}
                     {:kind :implementation-completed :seq 2}
                     {:kind :design :seq 3}
                     {:kind :implementation-completed :seq 4}]}
        {:keys [current stale]} (reentry/trail-standing w 3)]
    (is (= #{:implementation-completed} current)
        "the redone work counts, whatever the superseded entry beside it says")
    (is (= [{:kind :implementation-completed :seq 2 :under 1}] stale)
        "and the old record is still reported — history, not a debt")))

(deftest a-trail-record-with-no-design-before-it-is-not-attributed
  ;; The refusal to guess. Work done before any design exists cannot be blamed on
  ;; one, and inventing a generation for it would report every pre-design branch
  ;; as stale forever.
  (let [w {:entries [{:kind :pr-opened :seq 2}
                     {:kind :design :seq 4}]}]
    (is (= [] (:stale (reentry/trail-standing w 4))))
    (is (= #{} (:current (reentry/trail-standing w 4))))))

(deftest every-trail-kind-is-checked
  (let [w {:entries (into [{:kind :design :seq 1}]
                          (map-indexed (fn [i k] {:kind k :seq (+ 2 i)})
                                       [:implementation-completed :review
                                        :pr-opened :merged]))}]
    ;; design 1 is current, so nothing is stale and all four stand…
    (is (= [] (:stale (reentry/trail-standing w 1))))
    (is (= 4 (count (:current (reentry/trail-standing w 1)))))
    ;; …and against a design appended after all of them, all four are behind.
    (let [w2 (update w :entries conj {:kind :design :seq 9})]
      (is (= 4 (count (:stale (reentry/trail-standing w2 9))))
          "all four kinds place a stage by presence, so all four need a generation")
      (is (= #{} (:current (reentry/trail-standing w2 9)))))))

;; ── the composed answer ─────────────────────────────────────────────────────

(deftest a-cleared-design-with-a-current-trail-needs-no-re-entry
  (with-tmp
    (fn [_]
      (let [[id _ d1] (cleared!)]
        (is (nil? (reentry/of :brian id)))
        (testing "and still none once work is done UNDER that design"
          (ws/append-entry! :brian id {:kind :implementation-completed}
                            (pr-str {:format :implementation-completed
                                     :summary "done" :artifacts []
                                     :design {:seq d1}}))
          (is (nil? (reentry/of :brian id))))))))

(deftest a-workstream-with-no-design-has-nothing-to-come-back-to
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)]
        (add :baseline a-baseline)
        (is (nil? (reentry/of :brian id))
            "placed by its record trail exactly as before")))))

(deftest an-uncleared-design-sends-it-back-to-the-clearance
  (with-tmp
    (fn [_]
      (let [[id add] (ledger)
            b (add :baseline a-baseline)
            _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                     :baseline-seq b :reason "holds"})
            d (add :design (a-design b))
            r (reentry/of :brian id)]
        (is (= :clearance (:stage r)))
        (is (= :not-cleared (:reason (:because r))))
        (is (= d (:seq (:because r))))))))

(deftest an-unseated-design-sends-it-back-to-the-design
  (with-tmp
    (fn [_]
      (let [[id add d] (cleared!)]
        (is (nil? (reentry/of :brian id)))
        (add :design-verdict {:format :design-verdict :verdict :invalidated
                              :round 1 :design-seq d :reason "a second path sums"
                              :invariants-broken [{:invariant "one summing path"
                                                   :finding "the renderer sums"}]
                              :needs "redesign the seam"})
        (let [r (reentry/of :brian id)]
          (is (= :design (:stage r)))
          (is (= :design-invalidated (:reason (:because r)))
              "and it carries standing's own reason rather than a translation"))))))

(deftest implementation-done-under-a-superseded-design-sends-it-back-to-implement
  ;; The live case. fukan/ws-20260831-1ba009 holds exactly this shape: decided at
  ;; 83, implemented at 84, then six more designs — and it reported :implemented.
  (with-tmp
    (fn [_]
      (let [[id add d1] (cleared!)]
        (let [impl (add :implementation-completed {:format :implementation-completed
                                                   :summary "done" :artifacts []
                                                   :design {:seq d1}})]
          (is (nil? (reentry/of :brian id)) "current while the design is")
          (let [b (get-in (ws/latest-entry :brian id :design) [:baseline :seq])
                d2 (add :design (a-design b d1))
                _ (decide-and-clear! id add d2)
                r (reentry/of :brian id)]
            (is (= :implementation (:stage r))
                "the new design is cleared, so the design and its clearance are fine —
                 what is stale is the code written against the old one")
            (is (= #{} (:trail r)) "and no trail stage may be reported")
            (is (= :trail-superseded (:reason (:because r))))
            (is (= [{:kind :implementation-completed :seq impl :under d1}]
                   (:records (:because r)))
                "and it names the record and the design it was attributed to")))))))

(deftest the-design-question-outranks-the-trail-question
  ;; Precedence is a claim: a workstream whose design does not stand AND whose
  ;; trail is stale has one answer, and it is the innermost one. Reporting
  ;; :implementation would send somebody to rewrite code against a design nobody
  ;; has re-established.
  (with-tmp
    (fn [_]
      (let [[id add d1] (cleared!)]
        (add :implementation-completed {:format :implementation-completed
                                        :summary "done" :artifacts []
                                        :design {:seq d1}})
        (let [b  (get-in (ws/latest-entry :brian id :design) [:baseline :seq])
              d2 (add :design (a-design b d1))]
          (is (= :clearance (:stage (reentry/of :brian id)))
              "the trail is stale too, and the clearance is the nearer answer")
          (add :design-verdict {:format :design-verdict :verdict :invalidated
                                :round 1 :design-seq d2 :reason "no"
                                :invariants-broken [{:invariant "i" :finding "f"}]
                                :needs "redesign"})
          (is (= :design (:stage (reentry/of :brian id)))
              "and the design is nearer still"))))))

(deftest of*-is-pure-and-answers-the-same-as-of
  ;; The arity the render path uses. It must not be able to disagree with the one
  ;; that reads for itself — that would be the two-answers defect, one level down.
  (with-tmp
    (fn [_]
      (let [[id add d1] (cleared!)]
        (add :implementation-completed {:format :implementation-completed
                                        :summary "done" :artifacts []
                                        :design {:seq d1}})
        (let [b  (get-in (ws/latest-entry :brian id :design) [:baseline :seq])
              d2 (add :design (a-design b d1))
              _  (decide-and-clear! id add d2)
              w   (ws/read-ws :brian id)
              d   (ws/latest-entry :brian id :design)
              st  (standing/of-design :brian id d)
              bst (standing/of-baseline :brian id (ws/latest-entry :brian id :baseline))]
          (is (= (reentry/of :brian id) (reentry/of* w d st bst))))))))

(deftest an-indeterminate-standing-sends-it-back-to-the-design
  ;; Fails closed, like the standing under it: a ledger nobody can read is not a
  ;; workstream anybody may advance.
  (let [r (reentry/of* {:entries []} {:seq 3}
                       {:indeterminate? true
                        :blocked {:reason :unreadable-ledger}}
                       nil)]
    (is (= :design (:stage r)))
    (is (true? (:indeterminate? r))
        "and says so, so the fold does not read it as a design merely owed again")))

(deftest redoing-the-work-clears-the-stage-and-leaves-the-ones-above-it-owed
  ;; The escape. Found by walking the whole arc rather than by a unit test: an
  ;; earlier rule asked that EVERY trail record be current, so a workstream that
  ;; had redesigned, re-cleared and re-implemented was still held at the
  ;; implementation by the entry it had just superseded.
  (with-tmp
    (fn [_]
      (let [[id add d1] (cleared!)]
        (add :implementation-completed {:format :implementation-completed
                                        :summary "first" :artifacts []
                                        :design {:seq d1}})
        (add :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d1}})
        (let [b  (get-in (ws/latest-entry :brian id :design) [:baseline :seq])
              d2 (add :design (a-design b d1))]
          (decide-and-clear! id add d2)
          (is (= :implementation (:stage (reentry/of :brian id)))
              "both the implementation and the PR are behind")
          (add :implementation-completed {:format :implementation-completed
                                          :summary "redone" :artifacts []
                                          :design {:seq d2}})
          (let [r (reentry/of :brian id)]
            (is (= :publication (:stage r))
                "the implementation is current again, so the PR is what is owed")
            (is (= #{:implementation-completed} (:trail r))
                "and the fold may report the implementation, but nothing above it")))))))

(deftest the-newest-record-the-work-rests-on-answers-for-it
  ;; One choice, made here: a record beneath the newest one speaks through it,
  ;; and a record the work does not rest on does not speak.
  (let [d {:blocked {:reason :design-retracted}}
        b {:blocked {:reason :premise-retracted}}
        i {:blocked {:reason :goal-retracted}}]
    (is (= d (reentry/current-standing d b i)) "a design answers over its survey")
    (is (= b (reentry/current-standing nil b i)) "a survey over its goal")
    (is (= i (reentry/current-standing nil nil i)) "a goal alone, when nothing cites it")
    (is (nil? (reentry/current-standing nil nil nil)))))
