;; test/nido/coordinator/lane/pipeline_test.clj
(ns nido.coordinator.lane.pipeline-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as model]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.lane.reentry :as reentry]
   [nido.coordinator.lane.pipeline :as p]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.work.core :as wcore]
   [nido.platform.project :as project]))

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

(defn- a-decision
  "A decision record. :checks is non-empty and every non-:proceed recommendation
   carries findings, because the write schema requires both — a round that
   decided nothing and found nothing is not a record the ledger will take."
  [design-seq recommend]
  (cond-> {:format :design-decision :recommend recommend :design-seq design-seq
           :reason "r"
           :checks [{:check :relation-honest :status :held :note "n"}]
           :asks "is it worth it?"}
    (not= :proceed recommend)
    (assoc :findings [{:cites ["decomposable"] :claim "the cut does not hold"}])))

(def ^:private a-triage
  {:format :triage-report :ticket-key "BR-1" :determination :bug
   :title "t" :summary "s"
   :confidence {:level :high :reason "reproduced"}
   :questions [{:question "Which fix should be built?" :context "" :after "The work resumes once you answer." :directions [{:label "d" :shape "sh" :effort :S
                 :confidence {:level :high :reason "clear"}}]}]
   :notion-writes nil
   :trail []})

(defn- as-the-round-writes
  "A clearance of a design the way the round writes one: its premises (`model/premises`) recorded
   as confirmed against the survey the design cites — unless the record says otherwise."
  [id record]
  (let [design (ws/entry-at-seq :brian id (get-in record [:design :seq]))
        bseq   (get-in design [:baseline :seq])]
    (cond-> record
      (and bseq (not (contains? record :premises)))
      (assoc :premises {:baseline {:seq bseq}
                        :confirmed (model/premises (ws/entry-at-seq :brian id bseq) design)}))))

(defn- ledger
  "An OPEN workstream with nothing on it. Returns [ws-id add!], where add!
   appends one entry and hands back the :seq the ledger gave it — read back
   rather than counted, so a test cannot drift from the store."
  []
  (let [id (:id (ws/create! :brian {:external-refs []}))]
    [id (fn [kind record]
          ;; A clearance is written at a position — the one way the ledger
          ;; takes one.
          (if (= :design-cleared kind)
            (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id)))
                                 {:kind kind} (pr-str (as-the-round-writes id record)))
            (if (= :design-decision kind) (ws/append-entry! :brian id {:kind :design-decision} (pr-str record)) (ws/append-entry! :brian id {:kind kind} (pr-str record))))
          (count (:entries (ws/read-ws :brian id))))]))

(defn- clear!
  "A clearance of the design at `design-seq`, through `append-entry-at!` — the
   only writer the ledger takes one from — at the position it compares."
  [id design-seq]
  (let [at (count (:entries (ws/read-ws :brian id)))]
    (ws/append-entry-at! :brian id at {:kind :design-cleared}
                         (pr-str (as-the-round-writes id {:format :design-cleared :design {:seq design-seq}})))))

(defn- decide-and-clear!
  "A proceeding decision round on the design at `design-seq`, and the clearance it writes."
  [add! design-seq]
  (add! :design-decision (a-decision design-seq :proceed))
  (add! :design-cleared {:format :design-cleared :design {:seq design-seq}}))

(defn- intent! [add!] (add! :intent {:format :intent :goal "g" :done-when ["d"]}))

(defn- stray-intent!
  "A second, independent goal — the shape a mistaken second intent takes once
   the append asks which it means."
  [add!]
  (add! :intent {:format :intent :goal "g" :done-when ["d"] :independent true}))

;; ── The arc ─────────────────────────────────────────────────────────────────

(deftest an-empty-ledger-is-intake-and-asks-for-an-intent
  (with-tmp
    (fn [_]
      (let [[id _] (ledger)
            r (p/of :brian id)]
        (is (= :intake (:at r)))
        (is (= :establish-intent (:stage (:next r))))
        (is (= :authoring (:mode (:next r))))))))

(deftest the-arc-advances-one-position-per-record
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (is (= :intent-stated (:at (p/of :brian id))))
        (is (= :design (:stage (:next (p/of :brian id)))))

        (let [b (add! :baseline a-baseline)]
          (is (= :baselined (:at (p/of :brian id))))
          (is (= {:stage :design :mode :authoring} (select-keys (:next (p/of :brian id)) [:stage :mode]))
              "a survey owes its design: no review of it stands between")

          (let [d (add! :design (a-design b))]
            (is (= :design-predates-fabric (:at (p/of :brian id))))
            (is (= {:stage :design :mode :authoring} (select-keys (:next (p/of :brian id)) [:stage :mode]))
                "an older design nothing cleared is envisioned again: converging reads none other")

            (add! :design-decision (a-decision d :proceed))
            (is (= :design-predates-fabric (:at (p/of :brian id)))
                "a decision no clearance followed lets nothing be built, and nothing now writes one")

            (add! :design-cleared {:format :design-cleared :design {:seq d}})
            (is (= :design-cleared (:at (p/of :brian id))))
            (is (= {:stage :implement :mode :working-copy} (select-keys (:next (p/of :brian id)) [:stage :mode])))))))))

(deftest an-envisioned-design-converges-and-an-older-one-is-envisioned-again
  ;; Converging reads only a design in the shape the Design stage writes. An older one nothing
  ;; cleared owes that design; once it is written the arc converges it.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            i (intent! add!)
            b (add! :baseline a-baseline)
            old (add! :design (a-design b))]
        (is (= :design-predates-fabric (:at (p/of :brian id))))
        (is (= {:stage :design :mode :authoring} (select-keys (:next (p/of :brian id)) [:stage :mode])))
        (let [d (add! :design {:format :design :envisioned true :intent {:seq i}
                               :summary "one summing path" :scope ["shop.totals"]
                               :serves {"totals" [1]}
                               :argue [{:element "totals" :part 1 :premises ["one-path"]
                                        :because "one path agrees with itself"}]
                               :supersedes {:seq old :why "envisioned on the fabric"}})]
          (is (= :designed (:at (p/of :brian id))))
          (is (= {:stage :decide-design :mode :mechanical}
                 (select-keys (:next (p/of :brian id)) [:stage :mode])))
          (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                               (pr-str {:format :design-cleared :design {:seq d}
                                        :fabric {:fukan "pin" :records 0} :claims []}))
          (is (= :design-cleared (:at (p/of :brian id)))))))))

;; ── clearance-needs-confirmed-premises, on the arc ─────────────────────────

(deftest a-clearance-short-of-a-premise-places-the-work-as-before
  ;; The arc places work on a design something let be built; only the landing waits on the
  ;; premises a round confirmed. A clearance written before premises were recorded — or one a
  ;; round wrote short of a premise it could not check — does not send the work back a stage.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)
              d (add! :design (a-design b))]
          (add! :design-decision (a-decision d :proceed))
          (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                               (pr-str {:format :design-cleared :design {:seq d}}))
          (let [st (standing/of-design :brian id (ws/entry-at-seq :brian id d))]
            (is (seq (get-in st [:premises :unconfirmed])) "the design rests on a premise no round confirmed")
            (is (false? (:cleared? st)) "so it cannot land")
            (is (true? (:buildable? st))))
          (is (= :design-cleared (:at (p/of :brian id))) "and the arc places it where it was")
          (is (= :implement (:stage (:next (p/of :brian id))))))))))

;; ── Precedence ──────────────────────────────────────────────────────────────

(deftest a-retraction-outranks-the-record-trail-under-it
  ;; The whole point of ordering by precedence: this workstream also holds a
  ;; verified baseline and a design, and reporting :designed would send a driver
  ;; forward over a premise somebody found untrue.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "it holds"})
          (add! :design (a-design b))
          (is (= :design-predates-fabric (:at (p/of :brian id))))
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "a second summing path exists"
                             :evidence ["src/b.clj:9"]})
          (is (= :premise-retracted (:at (p/of :brian id))))
          (is (= {:stage :design :mode :authoring} (select-keys (:next (p/of :brian id)) [:stage :mode]))))))))

(deftest a-superseding-baseline-repairs-the-retraction
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "wrong" :evidence ["src/b.clj:9"]})
          (is (= :premise-retracted (:at (p/of :brian id))))
          (add! :baseline (assoc a-baseline :supersedes {:seq b :why "corrected"}))
          (is (= :baselined (:at (p/of :brian id)))
              "the ledger moved past it, so it is no longer the fact that matters"))))))

(deftest a-retracted-intent-is-answered-by-an-intent-superseding-it
  ;; The shape brian ws-20260921-82071b was pinned by: a second, independent
  ;; goal, then retracted. A baseline or design cannot supersede
  ;; an intent, so the only record that can answer the retraction is an intent —
  ;; and the position has to send the author to write one.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [forked (stray-intent! add!)]
          (add! :retraction {:format :retraction :retracts {:seq forked}
                             :because "this goal was meant to amend the first"
                             :evidence ["entry 1"]})
          (let [r (p/of :brian id)]
            (is (= :intent-retracted (:at r)))
            (is (= {:stage :establish-intent :mode :authoring}
                   (select-keys (:next r) [:stage :mode]))
                "the advised stage writes the one kind that can answer it"))
          (add! :intent {:format :intent :goal "g2" :done-when ["d"]
                         :supersedes {:seq forked :why "restated"}})
          (is (not (#{:intent-retracted :premise-retracted :design-retracted}
                    (:at (p/of :brian id))))
              "the ledger moved past it"))))))

(deftest a-later-retraction-does-not-hide-an-earlier-one
  ;; brian ws-20260921-82071b left a retracted intent behind by retracting an
  ;; unrelated baseline. What a retraction unseats is standing's answer about the
  ;; records the work stands on, so appending another retraction changes nothing
  ;; about the first.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [stray (stray-intent! add!)
              b     (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "it holds"})
          (add! :design (a-design b))
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "a second summing path exists"
                             :evidence ["src/b.clj:9"]})
          (is (= :premise-retracted (:at (p/of :brian id))))
          (add! :retraction {:format :retraction :retracts {:seq stray}
                             :because "opened by mistake" :evidence ["entry 1"]})
          (is (= :premise-retracted (:at (p/of :brian id)))
              "the survey the design stands on is still untrue"))))))

(deftest a-retraction-nothing-rests-on-holds-no-position
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [stray (stray-intent! add!)
              b     (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "it holds"})
          (add! :design (a-design b))
          (let [before (:at (p/of :brian id))]
            (add! :retraction {:format :retraction :retracts {:seq stray}
                               :because "opened by mistake" :evidence ["entry 1"]})
            (is (= before (:at (p/of :brian id)))
                "no baseline or design cites that goal, so there is nothing to redo")))))))

(deftest a-retracted-goal-under-a-design-sends-the-work-to-the-intent
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            goal (intent! add!)
            b    (add! :baseline a-baseline)]
        (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                :baseline-seq b :reason "it holds"})
        (add! :design (a-design b))
        (add! :retraction {:format :retraction :retracts {:seq goal}
                           :because "aimed at the wrong surface" :evidence ["PROD log"]})
        (let [r (p/of :brian id)]
          (is (= :intent-retracted (:at r)))
          (is (= :establish-intent (:stage (:next r)))))
        (add! :intent {:format :intent :goal "g2" :done-when ["d"]
                       :supersedes {:seq goal :why "restated"}})
        (is (not (#{:intent-retracted :premise-retracted :design-retracted}
                  (:at (p/of :brian id))))
            "restated: what is owed now is the survey under the new goal")))))

(deftest an-unanswered-blocker-halts-and-an-answered-one-does-not
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [blk (add! :blocker {:format :blocker :summary "which branch"
                                  :needs "a call?"
                                  :options [{:label "A" :summary "a"}
                                            {:label "B" :summary "b"}] :after "The work resumes once you answer."})]
          (is (= :blocked (:at (p/of :brian id))))
          (is (= :human (:mode (:next (p/of :brian id)))))
          (add! :blocker-answered {:format :blocker-answered :blocker-seq blk
                                   :letter "A" :label "do a"
                                   :summary "took branch A"})
          (is (= :intent-stated (:at (p/of :brian id)))
              "answered, so the arc resumes where the records left it"))))))

;; ── Keyed on seq, never on recency ──────────────────────────────────────────

(deftest a-review-of-a-survey-changes-nothing-on-the-arc
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b1 (add! :baseline a-baseline)]
          (is (= {:at :baselined :stage :design}
                 (let [r (p/of :brian id)] {:at (:at r) :stage (:stage (:next r))})))
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b1 :reason "it holds"})
          (is (= {:at :baselined :stage :design}
                 (let [r (p/of :brian id)] {:at (:at r) :stage (:stage (:next r))}))
              "a sufficient review places the survey where it was: the arc routes on no review")
          (add! :baseline (assoc a-baseline :area "a different area"))
          (is (= :baselined (:at (p/of :brian id)))))))))

;; ── Terminals and refusal ───────────────────────────────────────────────────

(deftest terminal-positions-name-no-next-action
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :pr-opened {:format :pr-opened :url "https://example.test/pr/1"
                          :title "t"})
        (is (= :published (:at (p/of :brian id))))
        (is (= {:stage :review-implementation :mode :mechanical} (:next (p/of :brian id)))
            "the opened draft PR owes its implementation review before a person is offered its landing")))))

(deftest a-ledger-of-unreadable-kinds-refuses-rather-than-defaulting-to-intake
  ;; The failure this guards: an empty ledger and a ledger full of pre-vocabulary
  ;; records both fall past every clause. Collapsing them tells a workstream that
  ;; has already been implemented to go and establish its intent.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (add! :impl "legacy freeform markdown")
        (let [r (p/of :brian id)]
          (is (= :unplaceable (:at r)))
          (is (nil? (:next r)))
          (is (re-find #"does not read" (:why r))))))))

(deftest a-rebase-record-leaves-a-young-workstream-placeable
  ;; :rebased and :rebase-failed record a unit's base, not the work: a ledger holding only them is
  ;; as empty of the work as one holding none [rebase-owed-is-state]
  (with-tmp
    (fn [_]
      ;; each recorded by its own command, the only way the ledger takes one
      (doseq [[kind command] [[:rebased {:command :record-rebase}]
                              [:rebase-failed {:command :record-rebase-failed :reason "main is broken"}]]]
        (let [[id _] (ledger)
              act!   (fn [c] (is (wcore/admitted? (wcore/act! :brian id c)) (str (:command c))))]
          (act! {:command :open-unit :unit "u1" :project "brian" :goal "g"})
          (act! {:command :note-main-moved :project "brian" :commit "c2" :observed-at 1 :holding []})
          (act! (assoc command :unit "u1" :onto "c2" :at "2026-12-04T01:00:00Z"))
          (is (= [kind] (map :kind (:entries (ws/read-ws :brian id)))))
          (let [r (p/of :brian id)]
            (is (= :intake (:at r)) (str kind " alone is not illegible"))
            (is (some? (:next r)))))))))

(deftest an-absent-workstream-refuses-by-name
  (with-tmp
    (fn [_]
      (let [r (p/of :brian "ws-does-not-exist")]
        (is (= :unplaceable (:at r)))
        (is (re-find #"no workstream" (:why r)))))))

;; ── How the work arrived ────────────────────────────────────────────────────

(deftest intake-kind-reads-how-the-work-arrived-not-where-it-resumed
  (with-tmp
    (fn [_]
      (testing "a bare pickup has nothing citable"
        (let [[id _] (ledger)]
          (is (= :pickup (:intake (p/of :brian id))))))

      (testing "a triage says HOW the work arrived, and states no goal"
        (let [[id add!] (ledger)]
          (add! :triage a-triage)
          (is (= :triaged (:intake (p/of :brian id)))
              "how it arrived is still read off the triage — that is what
               intake-kind is for, and it is a fact about the workstream")
          (is (= :triage-awaiting (:at (p/of :brian id)))
              "a verdict nobody has accepted owes a person the acceptance")
          (is (= {:stage :accept-triage :mode :human} (:next (p/of :brian id))))
          (add! :triage-accepted {:format :triage-accepted :triage-seq 1})
          (is (= :intake (:at (p/of :brian id)))
              "but the goal is not: a triage proposes candidate directions, so an
               accepted triage still owes an intent before a unit begins")))

      (testing "a Slack proposal is a proposal, never a decision"
        (let [[id add!] (ledger)]
          (add! :proposed-ticket
                {:format :proposed-ticket :title "t" :ticket-type "bug"
                 :source-url "https://slack.test/1" :problem "p"
                 :root-cause "rc" :fix "src/a.clj:1" :doubt "d"})
          (is (= :proposal (:intake (p/of :brian id))))
          (is (= :triage-awaiting (:at (p/of :brian id)))
              "an unaccepted proposal owes a person the acceptance, as a triage does")
          (is (= {:stage :accept-triage :mode :human} (:next (p/of :brian id))))
          (add! :triage-accepted {:format :triage-accepted :triage-seq 1})
          (is (= :intake (:at (p/of :brian id)))
              "accepting it clears the gate, and the intent is still owed")))

      (testing "the kind rides on the first stage, so one dispatch serves all four"
        (let [[id _] (ledger)
              n (:next (p/of :brian id))]
          (is (= :establish-intent (:stage n)))
          (is (= :pickup (:from n))))))))

;; ── What it must not do ─────────────────────────────────────────────────────

(deftest read-names-the-sources-the-answer-came-from
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [r (p/of :brian id)]
          (is (= 1 (:ledger (:read r))))
          (is (= #{:intent} (:kinds (:read r))))
          (is (not (contains? (:read r) :board-stage))
              "nor a stored stage: a stage choice is an entry, among the kinds it read")
          (is (not (contains? (:read r) :ticket-status))
              "the position level reads no ref, so no ticket status it would key")
          (is (contains? (:read r) :sessions))
          (is (contains? (:read r) :standing)))))))

(deftest approval-is-standings-answer-and-is-not-re-derived-here
  ;; A :design-approved entry naming a design whose premise was retracted since
  ;; must NOT read as approved: standing joins the grant with the retraction,
  ;; and a second implementation of that join is a second answer.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)
              _ (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                        :baseline-seq b :reason "holds"})
              d (add! :design (a-design b))]
          (let [dd (add! :design-decision (a-decision d :proceed))]
            (history/grant! :brian id d dd))
          (is (= :design-approved (:at (p/of :brian id))))
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "the baseline was wrong"
                             :evidence ["src/b.clj:9"]})
          (let [r (p/of :brian id)]
            (is (= :premise-retracted (:at r)))
            (is (false? (:decided? (:standing (:read r))))
                "standing withdrew the grant; the projection did not have to know how")))))))

(deftest stage-of-places-a-kind-or-refuses
  ;; Still load-bearing: deciding whether work moved on past a halt is asking
  ;; which entries are stages and which are halts.
  (is (= :design (p/stage-of :baseline)) "an older ledger's survey was design work")
  (is (= :design (p/stage-of :baseline-review)))
  (is (= :halt (p/stage-of :blocker)))
  (is (nil? (p/stage-of :impl)) "a kind this vocabulary does not read"))

;; ── The arc ─────────────────────────────────────────────────────────────────

(defn- kinds->entries
  "A ledger index from a bare kind sequence — {:kind :seq :at}, which is all `arc`
   reads. Seqs are 1-based so a failure names the position a reader would count to."
  [kinds]
  (vec (map-indexed (fn [i k] {:kind k :seq (inc i) :at (str "2026-08-28T00:00:0" (mod i 10) "Z")})
                    kinds)))

(defn- stage-map
  ([entries] (stage-map entries nil))
  ([entries at]
   (into {} (map (juxt :stage identity)) (:stages (p/arc entries {:at at})))))

(defn- states [entries at]
  (mapv :state (:stages (p/arc entries {:at at}))))

(deftest the-arc-is-the-unit-of-work
  ;; Intent, design, implementation — the unit's internals; no survey stage, since the Design
  ;; stage reads the design itself. Approval
  ;; is a halt on the design when a person is owed one, and a landing is the
  ;; workstream's, so neither is a rung here.
  (is (= [:intent :design :implementation :qa] p/unit-stages))
  (is (= p/unit-stages (mapv :stage (:stages (p/arc (kinds->entries [:intent])))))
      "every stage renders, in order, whether or not it holds anything"))

(deftest a-grant-and-a-clearance-are-records-of-the-design
  (is (= :design (p/stage-of :design-approved)))
  (is (= :design (p/stage-of :design-cleared)))
  (let [m (stage-map (kinds->entries [:intent :baseline :design :design-decision
                                      :design-approved]) :design)]
    (is (= 4 (:entries (m :design))) "an older ledger's survey counts as the design's")))

(deftest the-position-names-the-current-stage-not-the-newest-record
  ;; The defect this replaces: the marker sat on whichever stage the last record
  ;; belonged to, so a verdict appended after the review put it back on the
  ;; design, and a baseline re-reviewed after the decision put it on the baseline.
  (let [es (kinds->entries [:intent :baseline :design :design-decision
                            :implementation-completed :review :design-verdict])]
    (is (= [:done :done :current :ahead] (states es :implementation)))
    (is (= :current (:state ((stage-map es :design) :design)))
        "and the same ledger read at the design marks the design, whatever came last")))

(deftest stages-above-the-position-that-hold-records-no-longer-stand
  ;; The position is below them, so `place` found none of their records stands
  ;; under the design being built now — they happened, and are owed again.
  (let [es (kinds->entries [:intent :baseline :design :design-decision
                            :implementation-completed :baseline])]
    (is (= [:done :current :stale :ahead] (states es :design))))
  (let [es (kinds->entries [:intent :baseline :design])]
    (is (= [:done :current :ahead :ahead] (states es :design))
        "a stage the work never reached is ahead, not stale")))

(deftest arc-tells-a-skipped-stage-from-one-not-yet-reached
  (let [m (stage-map (kinds->entries [:intent :implementation-completed]) :implementation)]
    (is (= :skipped (:state (m :design)))   "no record, and the work is past it")
    (is (= :ahead   (:state (m :qa)))       "no record, and the work has not reached it")
    (is (= :current (:state (m :implementation))))))

(deftest work-past-the-spine-has-nothing-current-or-ahead
  ;; A published or merged unit, or a closed workstream: `of` names no stage.
  (let [es (kinds->entries [:intent :baseline :design :pr-opened])]
    (is (= [:done :done :skipped :skipped] (states es nil)))))

(deftest a-running-round-rides-on-its-stage-beside-the-position
  ;; A diff review over an implementation the latest design unseated: the round
  ;; runs IN the implementation while the work is back AT the design. One marker
  ;; for both would call the design done.
  (let [review {:source :claim :kind :diff-review}]
    (is (= :implementation (p/stage-active {:stage :design} review)))
    (is (= :design (p/stage-active {:stage :implementation} {:source :claim :kind :baseline-round}))
        "an older survey round is design work")
    (is (= :design (p/stage-active {:stage :design} {:source :core :activity :working :turn "t" :unit "u"}))
        "a turn the core runs, a unit's or its conductor's, is doing the position's next action")
    (is (nil? (p/stage-active {:stage :design} nil)))
    (let [a (p/arc (kinds->entries [:intent :baseline :design :implementation-completed
                                    :review :design])
                   {:at :design :active :implementation})]
      (is (= [:done :current :stale :ahead] (mapv :state (:stages a)))
          "the position still decides every state")
      (is (= [[:implementation :running]] (keep #(when (:now %) [(:stage %) (:now %)]) (:stages a)))
          "and the running round is flagged on its own stage"))))

(deftest a-stage-a-person-owes-is-awaiting-not-running
  ;; BR-6927: a design waiting on a person drew the running spinner because the
  ;; session still had an instruction pending. The person's move outranks it.
  (let [es (kinds->entries [:intent :baseline :design])
        a  (p/arc es {:at :design :active :design :awaiting :design})]
    (is (= [[:design :awaiting]] (keep #(when (:now %) [(:stage %) (:now %)]) (:stages a)))
        "the stage a person owes is awaiting, and is not also running"))
  (let [a (p/arc (kinds->entries [:intent :baseline :design :implementation-completed :review])
                 {:at :design :active :implementation :awaiting :design})]
    (is (= {:design :awaiting :implementation :running}
           (into {} (keep #(when (:now %) [(:stage %) (:now %)])) (:stages a)))
        "a round running in another stage still shows there")))

(deftest arc-counts-entries-and-visits-separately
  ;; Nine records inside one uninterrupted stretch is one visit. The two numbers
  ;; answer different questions and collapsing them loses the loop-back.
  (let [m (stage-map (kinds->entries [:design :design-decision :design :design-decision]))]
    (is (= 4 (:entries (m :design))))
    (is (= 1 (:visits  (m :design))) "one uninterrupted stretch, however many records")))

(deftest arc-counts-a-loop-back-as-a-second-visit
  (let [m (stage-map (kinds->entries [:design :design-decision
                                      :implementation-completed :review
                                      :design]))]
    (is (= 2 (:visits (m :design))) "sent back to the design once")
    (is (= 3 (:entries (m :design))))
    (is (= 2 (:entries (m :implementation))))))

(deftest arc-does-not-let-a-halt-split-a-stage
  ;; A blocker raised mid-design is an interruption, not a departure. Counting it
  ;; as one would inflate every visit count on any workstream that ever parked.
  (let [a (p/arc (kinds->entries [:design :blocker :blocker-answered :design]))
        m (into {} (map (juxt :stage identity)) (:stages a))]
    (is (= 1 (:visits (m :design))) "the halt interrupted design; it did not leave it")
    (is (= [:halt] (mapv :stage (:excursions a))))
    (is (= 2 (:entries (first (:excursions a)))))))

(deftest arc-keeps-excursions-out-of-the-spine
  (let [a (p/arc (kinds->entries [:intent :baseline :retraction :findings
                                  :review-analysis :pr-opened :merged]))]
    (is (every? (set p/unit-stages) (map :stage (:stages a)))
        "a halt is something that happens to a unit, not a place it reaches")
    (is (= [:retraction :findings :analysis :publication :shipping]
           (mapv :stage (:excursions a))))))

(deftest arc-drops-a-kind-it-cannot-place
  (let [a (p/arc (kinds->entries [:intent :impl :resolution]))
        m (into {} (map (juxt :stage identity)) (:stages a))]
    (is (= 1 (:entries (m :intent))) "the two legacy kinds are not bucketed anywhere")
    (is (= 0 (reduce + (map :entries (rest (:stages a))))))))

(deftest arc-survives-a-ledger-it-can-place-nothing-in
  (let [a (p/arc [] {:at :intent})]
    (is (= [:current :ahead :ahead :ahead] (mapv :state (:stages a))))
    (is (empty? (:excursions a)))))

(deftest arc-carries-the-seqs-a-reader-would-open
  (let [m (stage-map (kinds->entries [:intent :baseline :baseline-review :design]) :design)]
    (is (= [2 3 4] (:seqs (m :design))) "an older ledger's survey opens with its design")
    (is (= 4 (:last-seq (m :design))))
    (is (nil? (:seqs (m :implementation))) "a stage holding nothing carries no coordinates")))

;; ── What a finished stage means ─────────────────────────────────────────────

(defn- ledger-review-statuses
  "The diff loop's terminals, read off the schema that stores them rather than
   copied into this test. A hand-kept list is the thing that drifts."
  []
  (->> (m/children report/ReviewReport)
       (some (fn [[k _ s]] (when (= :status k) (m/children s))))))

(deftest every-diff-loop-terminal-is-classified
  ;; Not via the fallback — the fallback exists for a status nobody has thought
  ;; about, and every status in the ledger's own enum has been thought about.
  (doseq [s (ledger-review-statuses)]
    (is (contains? p/dispositions (p/disposition s)) (str s " must classify"))
    (is (contains? @#'p/disposition-of-status s)
        (str s " is in the ledger enum and must be named in the table, not defaulted"))))

(deftest every-record-loop-terminal-is-classified
  ;; The record pipelines' statuses and the outcomes a round that could not run
  ;; reports in their place. Gathered from what the loops actually set.
  (doseq [s [:sufficient :asked :cleared :clearance-contended :nothing-to-clear
             :disputed :underivable :nothing-to-amend :unrecorded :retreated
             :amend-noop :amend-launch-failed :usage-limited :amend-invalid :amend-touched-code :amend-unreadable
             :canvas-unverified
             :codex-failed :reviewer-unavailable :no-output :round-crashed :unusable-answer
             :nothing-to-check :no-record :no-workstream
             :premise-unverified :premise-unconfirmed :premise-retracted :design-retracted
             :premise-superseded :premise-goal-superseded :goal-superseded
             :premise-predates-merge :survey-predates-merge
             :no-premise :unreadable-ledger :dry-run
             :subjects-undeclared :declaration-unreadable :owed-second-reading]]
    (is (contains? @#'p/disposition-of-status s)
        (str s " must be named in the table"))))

(deftest the-diff-loops-yardstick-refusals-park-rather-than-loop
  ;; `tasks.nido-review/no-yardstick` refuses to review an implementation with no
  ;; design record to judge it against. Route-back is the tempting reading — an
  ;; earlier record is at fault and the stage to go back to is nameable — but it
  ;; derives its target by re-reading the ledger next tick, and the refusal
  ;; writes nothing, so the position re-read is the one that just fired the
  ;; review. The driver would fire, be refused, and fire again forever.
  (doseq [s [:no-design-record :design-delivered :no-workstream]]
    (is (= :escalate (p/disposition s)) (str s " parks rather than re-firing"))
    (is (contains? @#'p/disposition-of-status s)
        (str s " is classified, not defaulted"))))

(deftest a-holder-that-left-no-terminal-is-retried-not-escalated
  (testing "a mechanical stage shares its workstream with whatever a person is
            running by hand, so it can attach to a holder that ends without a
            readable terminal. Nothing was answered and the claim is gone —
            defaulted, it would park a blocker saying the stage escalated
            because somebody else was reviewing"
    (is (= :retry (p/disposition :detached)))))

(deftest a-contended-clearance-advances-rather-than-retrying-the-round
  (is (= :advance (p/disposition :clearance-contended))
      "contention is not a person's question, so it never parks as the design
       round's ask — and not :retry, which re-runs a round whose decision is already on
       the ledger and parks when the attempts run out")
  (is (= :advance (p/disposition :nothing-to-clear))
      "the ledger moved on after the clearance stage was fired; the next tick
       reads where"))

(deftest an-unknown-terminal-escalates-rather-than-advancing
  ;; The fail-safe direction. Advancing on an outcome nobody has understood is
  ;; how a pipeline steps forward over a thing that went wrong.
  (is (= :escalate (p/disposition :something-nobody-has-classified)))
  (is (= :escalate (p/disposition nil))))

(deftest the-four-kinds-of-silence-stay-apart
  ;; outcome-tagged, carried into the driver: a round that could not run must
  ;; never mean what a round that ran and found nothing means.
  (is (= :advance    (p/disposition :sufficient)))
  (is (= :retry      (p/disposition :codex-failed)))
  (is (= :route-back (p/disposition :premise-unverified)))
  (is (= :escalate   (p/disposition :disputed))))

(deftest a-finding-that-contradicts-an-invariant-routes-back-rather-than-escalating
  ;; The warden already makes this derivation every round — a finding that
  ;; contradicts a named invariant puts the DESIGN in question, not its
  ;; execution — and until now nothing consumed it.
  (is (= :route-back (p/disposition :escalated))))

;; ── A halt the work moved past ──────────────────────────────────────────────

(deftest only-an-answer-naming-a-halt-answers-it
  ;; Work appended after a halt does not answer it: an agent that halted and then wrote anything
  ;; would otherwise clear its own gate. An answer given in chat is recorded as one
  ;; (`bb nido:workstream:blocker:answer`), and that record is what clears the halt.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            b1 (add! :blocker {:format :blocker :summary "a product decision"
                               :needs "which way to name it?" :after "The work resumes once you answer."})]
        (is (= :blocked (:at (p/of :brian id))))
        (intent! add!)
        (is (= :blocked (:at (p/of :brian id))) "work going on is not an answer")
        (let [b2 (add! :blocker {:format :blocker :summary "another" :needs "and this?" :after "The work resumes once you answer."})]
          (add! :blocker-answered {:format :blocker-answered :blocker-seq b2 :summary "this way"})
          (is (= :blocked (:at (p/of :brian id)))
              "answering the newer halt leaves the older one holding the workstream"))
        (add! :blocker-answered {:format :blocker-answered :blocker-seq b1 :summary "name it so"})
        (is (= :intent-stated (:at (p/of :brian id))))))))

(deftest a-halt-with-nothing-after-it-is-still-a-halt
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :blocker {:format :blocker :summary "stuck" :needs "a key?" :after "The work resumes once you answer."})
        (is (= :blocked (:at (p/of :brian id))))))))

(deftest another-halt-is-not-an-answer-to-the-first
  ;; A later blocker is a NEW question, not a resolution of the old one — and it
  ;; is the one that should be reported.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :blocker {:format :blocker :summary "first" :needs "a?" :after "The work resumes once you answer."})
        (let [second-seq (add! :blocker {:format :blocker :summary "second" :needs "b?" :after "The work resumes once you answer."})]
          (is (= :blocked (:at (p/of :brian id))))
          (is (= "second" (:summary (ws/latest-entry :brian id :blocker)))
              "and it is the later question that stands")
          (is (some? second-seq)))))))

(deftest an-explicit-answer-still-answers
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [blk (add! :blocker {:format :blocker :summary "which branch"
                                  :needs "a call?"
                                  :options [{:label "A" :summary "a"}
                                            {:label "B" :summary "b"}] :after "The work resumes once you answer."})]
          (is (= :blocked (:at (p/of :brian id))))
          (add! :blocker-answered {:format :blocker-answered :blocker-seq blk
                                   :letter "A" :label "do a" :summary "took A"})
          (is (= :intent-stated (:at (p/of :brian id)))
              "answered explicitly, with no other work since"))))))

;; ── The clamp ───────────────────────────────────────────────────────────────

(defn- cleared-and-implemented!
  "A workstream with a verified baseline, a design its round cleared and an
   implementation done under it. Returns [id add! baseline-seq design-seq]."
  [add!]
  (intent! add!)
  (let [b (add! :baseline a-baseline)]
    (add! :baseline-review {:format :baseline-review :verdict :sufficient
                            :baseline-seq b :reason "holds"})
    (let [d (add! :design (a-design b))]
      (add! :design-decision (a-decision d :proceed))
      (add! :design-cleared {:format :design-cleared :design {:seq d}})
      (add! :implementation-completed {:format :implementation-completed
                                       :summary "done" :artifacts []
                                       :design {:seq d}})
      [b d])))

(deftest an-implementation-under-a-superseded-design-no-longer-reads-as-implemented
  ;; THE defect. fukan/ws-20260831-1ba009 held exactly this: approved at 83,
  ;; implemented at 84, then six more designs — and it reported :implemented with
  ;; :review-implementation as the next stage, while bb nido:land:check refused
  ;; the same ledger.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [b d1] (cleared-and-implemented! add!)]
        (is (= :implemented (:at (p/of :brian id))) "before the design moves")
        (let [d2 (add! :design (assoc (a-design b) :supersedes {:seq d1 :why "recut"}))]
          (add! :design-decision (a-decision d2 :proceed))
          (add! :design-cleared {:format :design-cleared :design {:seq d2}})
          (let [r (p/of :brian id)]
            (is (= :design-cleared (:at r))
                "the new design is cleared, so it is back at the implementation")
            (is (= {:stage :implement :mode :working-copy} (select-keys (:next r) [:stage :mode])))
            (is (= :implementation (:stage (:re-entry r))))
            (is (= :trail-superseded (:reason (:because (:re-entry r)))))))))))

(deftest a-publication-places-by-the-record-under-the-governing-design
  ;; A later :pr-opened may cite an older design. The workstream is published by the one under
  ;; the design that governs, and that is the record the position names as what placed it.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [b d1] (cleared-and-implemented! add!)
            d2 (add! :design (assoc (a-design b) :supersedes {:seq d1 :why "recut"}))]
        (add! :design-decision (a-decision d2 :proceed))
        (add! :design-cleared {:format :design-cleared :design {:seq d2}})
        (add! :implementation-completed {:format :implementation-completed :summary "done"
                                         :artifacts [] :design {:seq d2}})
        (let [pr2 (add! :pr-opened {:format :pr-opened :url "https://x/2" :title "under d2"
                                    :design {:seq d2}})]
          (add! :pr-opened {:format :pr-opened :url "https://x/1" :title "under d1"
                            :design {:seq d1}})
          (let [r (p/of :brian id)]
            (is (= :published (:at r)))
            (is (= pr2 (:placed-by r))
                "the publication under the governing design placed it, not the newest one")))))))

(deftest the-record-a-person-owes-a-move-over-is-named
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [blk (add! :blocker {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."})]
          (add! :note "later")
          (is (= blk (:placed-by (p/of :brian id))) "a halt names its blocker"))))))

(deftest a-decided-design-cannot-be-reported-past-its-clearance
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          ;; :challenges, which the clearance writes over all the same.
          (let [d (add! :design (assoc (a-design b)
                                       :standing {:relation :challenges :note "n"}))]
            (add! :design-decision (a-decision d :proceed))
            ;; Through the back door on purpose: the ledger refuses an
            ;; implementation record on a design nothing cleared.
            (history/append-past-the-refusal! :brian id :implementation-completed
                                              {:format :implementation-completed
                                               :summary "done" :artifacts []
                                               :design {:seq d}})
            (add! :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d}})
            (let [r (p/of :brian id)]
              (is (= :design-predates-fabric (:at r))
                  "a draft PR does not stand in for the clearance nobody wrote")
              (is (= {:stage :design :mode :authoring}
                     (select-keys (:next r) [:stage :mode]))
                  "and what is owed is the design envisioned again, never a person's grant"))))))))

(deftest the-halts-and-terminals-above-the-trail-are-never-clamped
  ;; The clamp reaches the four record-trail clauses and stops. A closed
  ;; workstream is closed and a blocked one is blocked, whatever the design
  ;; underneath did — reopening finished work on a ledger nobody is acting on is
  ;; the one thing this must not do.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [_ _] (cleared-and-implemented! add!)]
        (add! :design (a-design 2))            ; undecided: the clamp bites
        (is (= :design-predates-fabric (:at (p/of :brian id))) "clamped while open")
        (ws/close! :brian id :done)
        (is (= :shipped (:at (p/of :brian id)))
            "and closure still outranks it")))))

(deftest an-invalidated-design-sends-the-workstream-back-to-the-design
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [_ d] (cleared-and-implemented! add!)]
        (add! :design-verdict {:format :design-verdict :verdict :invalidated
                               :round 1 :design-seq d :reason "a second path sums"
                               :invariants-broken [{:invariant "one summing path"
                                                    :finding "the renderer sums"}]
                               :needs "redesign the totalling seam"})
        (let [r (p/of :brian id)]
          (is (= :design-invalidated (:at r)))
          (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode]))
              "a superseding design answers it, with no person in between"))))))

(deftest the-newest-designs-standing-speaks-for-its-position-over-the-baselines
  (with-tmp
    (fn [_]
      (testing "an invalidated design over a retracted premise stays invalidated"
        ;; The design's standing reports the judgement, above the premise; a
        ;; fall-through to the baseline's :premise-retracted would send the
        ;; workstream to :rebaseline and bury the judgement the redesign answers.
        (let [[id add!] (ledger)
              [b d] (cleared-and-implemented! add!)]
          (add! :design-verdict {:format :design-verdict :verdict :invalidated
                                 :round 1 :design-seq d :reason "a second path sums"
                                 :invariants-broken [{:invariant "one summing path"
                                                      :finding "the renderer sums"}]
                                 :needs "redesign the totalling seam"})
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "the survey was wrong"
                             :evidence ["src/a.clj:1"] :found-during :review})
          (let [r (p/of :brian id)]
            (is (= :design-invalidated (:at r)))
            (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode]))))))
      (testing "a later survey the design does not cite unseats nothing"
        (let [[id add!] (ledger)
              _      (cleared-and-implemented! add!)
              before (:at (p/of :brian id))
              b2     (add! :baseline a-baseline)]
          (add! :retraction {:format :retraction :retracts {:seq b2}
                             :because "the survey was wrong"
                             :evidence ["src/a.clj:1"] :found-during :review})
          (let [r (p/of :brian id)]
            (is (= before (:at r)))
            (is (not= :baseline (:stage (:re-entry r))))))))))

(deftest a-retracted-design-goes-back-to-the-design-and-a-retracted-baseline-to-the-survey
  ;; Both answered :premise-retracted before, whose next action is :rebaseline —
  ;; so a retracted DESIGN sent its author off to re-survey an area nobody had
  ;; questioned.
  (with-tmp
    (fn [_]
      (testing "a retracted design"
        (let [[id add!] (ledger)
              [_ d] (cleared-and-implemented! add!)]
          (add! :retraction {:format :retraction :retracts {:seq d}
                             :because "the cut does not hold"
                             :evidence ["src/a.clj:1"] :found-during :review})
          (let [r (p/of :brian id)]
            (is (= :design-retracted (:at r)))
            (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode]))))))
      (testing "a retracted baseline"
        (let [[id add!] (ledger)
              [b _] (cleared-and-implemented! add!)]
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "the survey was wrong"
                             :evidence ["src/a.clj:1"] :found-during :review})
          (let [r (p/of :brian id)]
            (is (= :premise-retracted (:at r)))
            (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode])))))))))

(declare a-review)

(deftest the-position-names-the-stage-the-work-is-in
  (with-tmp
    (fn [_]
      (testing "a design nobody has decided is work in the design"
        (let [[id add!] (ledger)]
          (intent! add!)
          (let [b (add! :baseline a-baseline)]
            (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                    :baseline-seq b :reason "holds"})
            (add! :design (a-design b))
            (is (= :design (:stage (p/of :brian id)))))))
      (testing "an implemented unit is in its implementation"
        (let [[id add!] (ledger)]
          (cleared-and-implemented! add!)
          (is (= :implementation (:stage (p/of :brian id))))))
      (testing "a blocked unit reads at the stage it halted in"
        (let [[id add!] (ledger)]
          (cleared-and-implemented! add!)
          (add! :blocker {:format :blocker :summary "stuck" :needs "a key?" :after "The work resumes once you answer."})
          (let [r (p/of :brian id)]
            (is (= :blocked (:at r)))
            (is (= :implementation (:stage r))))))
      (testing "a retracted baseline sends the arc back to the survey, and what
                stood on it no longer stands"
        (let [[id add!] (ledger)
              [b _] (cleared-and-implemented! add!)]
          (add! :retraction {:format :retraction :retracts {:seq b}
                             :because "the survey was wrong"
                             :evidence ["src/a.clj:1"] :found-during :review})
          (let [r (p/of :brian id)
                a (p/arc (:entries (ws/read-ws :brian id)) {:at (:stage r)})]
            (is (= :design (:stage r)))
            (is (= [:done :current :stale :ahead] (mapv :state (:stages a)))))))
      (testing "a published unit is in its implementation until its review passes, then past the spine"
        (let [[id add!] (ledger)
              [_ d] (cleared-and-implemented! add!)]
          (add! :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d}})
          (is (= :implementation (:stage (p/of :brian id))))
          (add! :review (assoc (a-review :converged) :design {:seq d}))
          (let [r (p/of :brian id)]
            (is (= :release-candidate (:at r)))
            (is (nil? (:stage r)))))))))

(deftest redoing-the-work-lets-the-position-climb-again
  ;; The clamp must not be a one-way door. Reported by walking the arc: a
  ;; workstream that redesigned, re-cleared and re-implemented stayed pinned at
  ;; its clearance, because the rule asked that every trail record be current
  ;; rather than that the stage hold one.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [b d1] (cleared-and-implemented! add!)]
        (add! :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d1}})
        (is (= :published (:at (p/of :brian id))))
        (let [d2 (add! :design (assoc (a-design b) :supersedes {:seq d1 :why "recut"}))]
          (add! :design-decision (a-decision d2 :proceed))
          (add! :design-cleared {:format :design-cleared :design {:seq d2}})
          (is (= :design-cleared (:at (p/of :brian id))) "back to the implementation")
          (add! :implementation-completed {:format :implementation-completed
                                           :summary "redone" :artifacts []
                                           :design {:seq d2}})
          (let [r (p/of :brian id)]
            (is (= :implemented (:at r))
                "and the redone work counts — the superseded entry beside it is
                 history, not a debt that can never be paid")
            (is (= :review-implementation (:stage (:next r))))))))))

;; ── A unit spans intent to implementation ──────────────────────────────────

(deftest a-landing-is-not-a-stage-of-the-unit-that-produced-it
  ;; `/land` collapses a reviewed stack into ONE PR, so a landing can carry
  ;; several units; `reopen!` clears :closed for the next one while every earlier
  ;; :merged stays in the ledger. A stage a unit may hold zero, one or many of,
  ;; about work that is not only its own, is not a stage of that unit.
  (is (not-any? #{:publication :shipping} p/unit-stages)
      "neither landing stage lies on the unit's spine")
  ;; Whose a stage is, is a fact about its SUBJECT and not about its name, so the
  ;; landing kinds keep saying which landing they are — a workstream reader wants
  ;; Publication and Shipping apart, and a single :landing stage would have hidden
  ;; that from both readings to keep it from one.
  (is (= [:publication :shipping :shipping :shipping]
         (map p/stage-of [:pr-opened :ship-submitted :landing :merged])))
  (is (not-any? (set p/unit-stages) (map p/stage-of [:pr-opened :ship-submitted :landing :merged]))
      "and no stage on the unit's spine is one a landing maps to — a landing's steps included")
  (is (not-any? #{:land} (mapv :stage (:stages (p/arc (kinds->entries [:intent :landing :merged])))))
      "a merge is no stage of the arc"))

(deftest a-cleared-design-hands-straight-to-the-implementation
  ;; The gate stops being unconditional. A round decided it, its declarations
  ;; owed nobody, and the clearance it appended is what the fold reads — not the
  ;; declarations, which would be a record trusted about itself.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (let [d (add! :design (a-design b))]
            (add! :design-decision (a-decision d :proceed))
            (is (= :design-predates-fabric (:at (p/of :brian id)))
                "decided, and still at the gate until something clears it")
            (clear! id d)
            (let [r (p/of :brian id)]
              (is (= :design-cleared (:at r)))
              (is (= {:stage :implement :mode :working-copy} (select-keys (:next r) [:stage :mode]))
                  "and no person is asked"))))))))

(deftest a-grant-an-older-ledger-holds-still-outranks-a-clearance
  ;; Nothing writes a grant, but a ledger holding one keeps its own position:
  ;; :design-approved is what the landing check and the surfaces report for it.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (let [d (add! :design (a-design b))]
            (let [dd (add! :design-decision (a-decision d :proceed))]
              (clear! id d)
              (history/grant! :brian id d dd))
            (is (= :design-approved (:at (p/of :brian id))))))))))

(deftest a-cleared-design-lets-the-work-advance-rather-than-looping
  ;; The defect the re-entry clamp caused: it returned an empty trail whenever
  ;; :approved-by was nil, so `place` ignored a completed implementation, handed
  ;; back :design-cleared and pointed at :implement again — for ever, at the gate
  ;; the clearance was supposed to have removed.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (let [d (add! :design (a-design b))]
            (add! :design-decision (a-decision d :proceed))
            (clear! id d)
            (add! :implementation-completed {:format :implementation-completed
                                             :summary "done" :artifacts []
                                             :design {:seq d}})
            (let [r (p/of :brian id)]
              (is (= :implemented (:at r))
                  "the completed work counts, with no grant anywhere")
              (is (= :review-implementation (:stage (:next r)))))))))))

(deftest a-clearance-naming-another-design-does-not-clear-this-one
  ;; A bare presence test passed any workstream holding any clearance. Clear D1,
  ;; then append a :challenges D2: D2 would place as :design-cleared and be sent
  ;; to :implement without its own decision or grant.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (let [d1 (add! :design (a-design b))]
            (add! :design-decision (a-decision d1 :proceed))
            (clear! id d1)
            (add! :design (assoc (a-design b)
                                 :standing {:relation :challenges
                                            :note "it moves the boundary"}
                                 :supersedes {:seq d1 :why "recut"}))
            (is (not= :design-cleared (:at (p/of :brian id)))
                "the clearance names the design it cleared, and only that one")))))))

;; ── A goal that moved under the survey ─────────────────────────────────────

(defn- amend-goal!
  "Replace the goal at entry 1, as an intent amendment does."
  [add!]
  (add! :intent {:format :intent :goal "g2" :done-when ["d2"]
                 :supersedes {:seq 1 :why "the goal moved"}}))

(deftest a-replaced-goal-sends-the-arc-back-to-the-survey-with-no-design
  ;; A sufficient review of a survey whose goal has since moved verifies nothing:
  ;; the boundary refuses a design over it and a review of it alike, so reading
  ;; the review alone sent the arc to write the one record nobody may.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (is (= :baselined (:at (p/of :brian id))) "before the goal moves")
          (let [g2 (amend-goal! add!)
                r  (p/of :brian id)]
            (is (false? (p/baseline-verified? :brian id))
                "verification is standing's answer, and the goal it was scoped for moved")
            (is (= :goal-superseded (:at r)))
            (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode]))
                "a new survey, not a design over the old one and not a review of it")
            (is (= g2 (get-in r [:re-entry :because :replaced-by]))
                "the goal the new survey cites, read rather than taken from recency")
            (is (= b (get-in r [:re-entry :because :baseline]))
                "and the survey it supersedes")))))))

(deftest a-replaced-goal-sends-the-arc-back-to-the-survey-under-a-design-too
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :baseline a-baseline)]
          (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                  :baseline-seq b :reason "holds"})
          (let [d (add! :design (a-design b))]
            (add! :design-decision (a-decision d :proceed))
            (let [g2 (amend-goal! add!)
                  r  (p/of :brian id)]
              (is (= :goal-superseded (:at r))
                  "not the design that cites the survey, and not a grant over it")
              (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode])))
              (testing "and once the survey is re-done under the live goal"
                (add! :baseline (assoc a-baseline :intent {:seq g2}
                                       :supersedes {:seq b :why "the goal moved"}))
                (let [r (p/of :brian id)]
                  (is (= :baselined (:at r))
                      "a design is owed: the one that stood on the old goal does not
                       stand, so nothing it was decided on places the workstream")
                  (is (= {:stage :design :mode :authoring} (select-keys (:next r) [:stage :mode]))
                      "and no review of the new survey stands before it"))))))))))

;; ── Phases ──────────────────────────────────────────────────────────────────

(defn- a-phased-design [baseline-seq]
  (assoc (a-design baseline-seq)
         :holds  {"one-summing-path" :on-completion}
         :phases [{:claim "both paths sum; only the old one is read"
                   :habitable "readers unchanged" :exit {:kind :soak :criterion "a week"}
                   :undo {:how :revert :by "stop the new path"}}
                  {:claim "the old path is removed"
                   :habitable "one path" :exit {:kind :completion :criterion "done"}
                   :undo {:how :none :why "gone"}}]))

(defn- landed-phase-one!
  "A phased, cleared design with its first phase implemented, published and
   merged, closed as the landing path closes it."
  []
  (let [[id add!] (ledger)]
    (intent! add!)
    (add! :baseline a-baseline)
    (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
    (let [d (add! :design (a-phased-design 2))]
      (decide-and-clear! add! d)
      (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}})
      (add! :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d}})
      (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq d}})
      (ws/close! :brian id :between-phases d)
      [id add! d])))

(deftest a-landed-phase-with-more-to-come-awaits-its-gate
  (with-tmp
    (fn [_]
      (let [[id] (landed-phase-one!)
            r    (p/of :brian id)]
        (is (= :awaiting-gate (:at r)))
        (is (= {:stage :assert-gate :mode :human} (:next r)))))))

(deftest there-is-no-phase-landed-position
  (is (not-any? #{:phase-landed} p/positions)))

(deftest an-opened-phase-owes-its-implementation-again
  (with-tmp
    (fn [_]
      (let [[id add! d] (landed-phase-one!)]
        (ws/open-phase! :brian id {:format :phase-gate :design {:seq d}
                                   :opens "the old path is removed" :evidence "a quiet week"})
        (is (= :design-cleared (:at (p/of :brian id)))
            "phase one's implementation, PR and merge are history, not stages passed")
        (is (= :implement (:stage (:next (p/of :brian id)))))
        (add! :implementation-completed {:format :implementation-completed :summary "s2" :artifacts [] :design {:seq d}})
        (is (= :implemented (:at (p/of :brian id))) "what phase two writes places it as before")))))

(deftest a-resolved-findings-round-is-placed-by-what-was-written-since
  ;; What :phase-landed used to do for a reopened workstream — send it back to
  ;; work — now comes from the trail restarting at the round.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [d (add! :design (a-design 2))]
          (decide-and-clear! add! d)
          (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}})
          (add! :pr-opened {:format :pr-opened :url "u" :title "t" :design {:seq d}})
          (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq d}})
          (add! :findings {:format :findings :round 1 :items [{:id "f1" :summary "s" :severity :tweak}]})
          (is (= :findings-open (:at (p/of :brian id))) "the round's item is owed")
          (add! :findings-resolved {:format :findings-resolved :round 1 :items ["f1"] :by "c1"})
          (is (= :design-cleared (:at (p/of :brian id))) "resolved, and nothing since the round: its fix is owed")
          (add! :pr-opened {:format :pr-opened :url "u2" :title "fix" :design {:seq d}})
          (is (= :published (:at (p/of :brian id))) "its own fix PR, not the landed one's"))))))

(deftest an-amendment-owes-every-stage-it-has-not-passed
  ;; Each rung the arc would advance one at a time, named at once — and no survey among them: the
  ;; Design stage reads the design itself.
  (let [owed #(#'p/owed-stages %1 %2)
        none {:decided? false}]
    (is (= [{:stage :design :intent 4 :supersedes 3}
            {:stage :decide-design :intent 4 :design nil}]
           (owed {:goal 4 :replaces 1 :baseline 2 :baseline-stale? true
                  :design 3 :design-stale? true}
                 none)))
    (is (= [{:stage :design :intent 4 :supersedes 3}
            {:stage :decide-design :intent 4 :design nil}]
           (owed {:goal 4 :replaces 1 :baseline 5 :baseline-stale? false
                  :design 3 :design-stale? true}
                 none))
        "a design the amended goal left behind is envisioned again, superseding it")
    (is (not-any? #(= :verify-baseline (:stage %))
                  (owed {:goal 4 :replaces 1 :baseline 2 :baseline-stale? true
                         :design 3 :design-stale? true}
                        {:verified? false :decided? false}))
        "an unreviewed survey owes no review: there is no such stage")
    (is (= [{:stage :decide-design :intent 4 :design 7}]
           (owed {:goal 4 :replaces 1 :baseline 5 :baseline-stale? false
                  :design 7 :design-stale? false}
                 none)))
    (is (= [] (owed {:goal 4 :replaces 1 :baseline 5 :baseline-stale? false
                     :design 7 :design-stale? false}
                    {:decided? true}))
        "nothing is owed once the arc has passed every rung")))

(deftest an-amendment-is-owed-to-the-unit-asked-about
  ;; One function of a goal: a caller naming one unit is told that unit's chain,
  ;; whichever unit's survey the position reads.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            _  (intent! add!)                                                   ; 1
            b  (add! :baseline a-baseline)                                      ; 2
            _  (add! :intent {:format :intent :goal "other" :done-when ["d"]
                              :independent true})                               ; 3
            _  (add! :baseline (assoc a-baseline :intent {:seq 3}))             ; 4
            _  (add! :intent {:format :intent :goal "wider" :done-when ["d"]
                              :supersedes {:seq 1 :why "moved"}})               ; 5
            r  (p/of :brian id)]
        (is (= [:design :decide-design]
               (mapv :stage (p/amendment-owed :brian id 1)))
            "the amended unit owes its chain")
        (is (= {:stage :design :intent 5} (first (p/amendment-owed :brian id 5)))
            "asked by the live goal or the replaced one alike")
        (is (= [] (p/amendment-owed :brian id 3)) "the other unit owes nothing")
        (is (nil? (:owed (:next r)))
            "the position reads the newest survey, the other unit's, and carries nothing")))))

(deftest an-amended-goal-rides-beside-the-stage-it-fires
  ;; The driver fires one stage; the rest of the chain rides beside it, and only
  ;; while the stage fired is the chain's first.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            _  (intent! add!)                                                   ; 1
            b  (add! :baseline a-baseline)                                      ; 2
            _  (add! :baseline-review {:format :baseline-review :verdict :sufficient
                                       :baseline-seq b :reason "it holds"})     ; 3
            _  (add! :intent {:format :intent :goal "wider" :done-when ["d"]
                              :supersedes {:seq 1 :why "moved"}})               ; 4
            r  (p/of :brian id)]
        (is (= :goal-superseded (:at r)))
        (is (= :design (:stage (:next r))))
        (is (every? #(= 4 (:intent %)) (:owed (:next r))) "every stage serves the live goal")
        (is (= [:design :decide-design]
               (mapv :stage (:owed (:next r)))))
        (add! :baseline (assoc a-baseline :intent {:seq 4} :supersedes {:seq b :why "moved"})) ; 5
        (let [r (p/of :brian id)]
          (is (= :baselined (:at r)))
          (is (= :design (:stage (:next r))))
          (is (= [:design :decide-design] (mapv :stage (:owed (:next r))))
              "the replacement owes its design next, and no review of it"))
        (add! :baseline-review {:format :baseline-review :verdict :falsified
                                :baseline-seq 5 :reason "untrue"
                                :findings [{:cites ["c1"] :claim "c" :evidence ["e"]}]}) ; 6
        (is (= [:design :decide-design]
               (mapv :stage (:owed (:next (p/of :brian id)))))
            "a review run on demand, even one that did not hold, routes nothing")
        (add! :blocker {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."})
        (is (nil? (:owed (:next (p/of :brian id))))
            "a blocker outranks it, and nothing rides beside another stage")))))

(deftest a-retraction-naming-the-amendments-stage-carries-none-of-it
  ;; :premise-retracted fires a :rebaseline, the amendment's own first rung. The
  ;; action is the retraction's, so the chain does not ride beside it.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            _  (intent! add!)                                                   ; 1
            b  (add! :baseline a-baseline)                                      ; 2
            _  (add! :intent {:format :intent :goal "wider" :done-when ["d"]
                              :supersedes {:seq 1 :why "moved"}})               ; 3
            _  (add! :retraction {:format :retraction :retracts {:seq b}
                                  :because "wrong" :evidence ["src/b.clj:9"]})  ; 4
            r  (p/of :brian id)]
        (is (= :premise-retracted (:at r)))
        (is (= :design (:stage (:next r))))
        (is (= :design (:stage (first (p/amendment-owed :brian id 3))))
            "the amendment does owe the same stage")
        (is (nil? (:owed (:next r)))
            "a retraction outranks the amendment, and nothing rides beside its action")))))

;; ── Layers, closure off the ledger, and status ─────────────────────────────

(deftest finished-layers-place-a-workstream-implementing
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [d (add! :design (a-design 2))]
          (decide-and-clear! add! d)
          (is (= :design-cleared (:at (p/of :brian id))))
          (add! :layer-completed {:format :layer-completed :design {:seq d} :layer 1 :of 3})
          (add! :layer-completed {:format :layer-completed :design {:seq d} :layer 1 :of 3})
          (let [r (p/of :brian id)]
            (is (= :implementing (:at r)))
            (is (= {:stage :implement :mode :working-copy} (:next r)))
            (is (= {:done 1 :of 3} (:layers r)) "a layer recorded twice is one layer"))
          (testing "a blocker outranks the layers"
            (let [b (add! :blocker {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."})]
              (is (= :blocked (:at (p/of :brian id))))
              (add! :blocker-answered {:format :blocker-answered :blocker-seq b :summary "go"})))
          (testing "a findings round does not erase the progress the layers made"
            (add! :findings {:format :findings :round 1 :items [{:id "f1" :summary "s" :severity :tweak}]})
            (is (= {:done 1 :of 3} (:layers (p/of :brian id))))
            (add! :findings-resolved {:format :findings-resolved :round 1 :items ["f1"] :by "c1"})
            (let [r (p/of :brian id)]
              (is (= {:done 1 :of 3} (:layers r)))
              (is (= :implementing (:at r)) "once the round's halt clears, the layers still place it")))
          (testing "an implementation record moves past them"
            (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}})
            (is (= :implemented (:at (p/of :brian id)))))
          (testing "after the implementation, a resolved findings round does not put the layers back"
            (add! :findings {:format :findings :round 2 :items [{:id "f2" :summary "s" :severity :tweak}]})
            (add! :findings-resolved {:format :findings-resolved :round 2 :items ["f2"] :by "c2"})
            (let [r (p/of :brian id)]
              (is (not= :implementing (:at r)))
              (is (= {:done 1 :of 3} (:layers r)) "the layers still report their progress"))))))))

(deftest an-earlier-designs-late-record-leaves-the-newer-designs-layers-placing
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [d1 (add! :design (a-design 2))
              _  (decide-and-clear! add! d1)
              d2 (add! :design (assoc (a-design 2) :supersedes {:seq d1 :why "amended"}))]
          (decide-and-clear! add! d2)
          (add! :layer-completed {:format :layer-completed :design {:seq d2} :layer 1 :of 3})
          (is (= :implementing (:at (p/of :brian id))))
          (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts []
                                           :design {:seq d1}})
          (is (= :implementing (:at (p/of :brian id)))
              "work recorded under the earlier design says nothing about the newer one's layers"))))))

(deftest layers-under-an-uncleared-design-do-not-walk-past-the-decision
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [d (add! :design (a-design 2))]
          (add! :layer-completed {:format :layer-completed :design {:seq d} :layer 1 :of 3})
          (let [r (p/of :brian id)]
            (is (not= :implementing (:at r)) "no clearance: the layer does not place it")
            (is (not= :implement (get-in r [:next :stage])))))))))

(deftest seats-layers-are-counted-within-each-seat
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [d     (add! :design (a-design 2))
              layer (fn [seat n of] (add! :layer-completed {:format :layer-completed :design {:seq d}
                                                             :seat seat :layer n :of of}))]
          (decide-and-clear! add! d)
          (layer "ledger" 1 2)
          (layer "seats" 1 3)
          (is (= {:done 2 :of 5} (:layers (p/of :brian id)))
              "two seats' layers at one position are two layers, of the two seats' counts")
          (layer "ledger" 2 2)
          (layer "ledger" 2 2)
          (is (= {:done 3 :of 5} (:layers (p/of :brian id))) "a seat's layer recorded twice is one"))))))

(deftest a-new-generation-re-enters-at-the-design-round
  ;; A re-cut changes the design, never the goal or the survey: the trail the first generation
  ;; built places nothing in the second, and its first owed stage is a design.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :baseline a-baseline)
        (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
        (let [marked (assoc-in (a-design 2) [:model :elements 0 :defines-generation] true)
              d1     (add! :design marked)
              stamp  (fn [r] (ws/append-stamped! :brian id r) (count (:entries (ws/read-ws :brian id))))]
          (decide-and-clear! add! d1)
          (add! :layer-completed {:format :layer-completed :design {:seq d1} :layer 1 :of 2})
          (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts []
                                           :design {:seq d1}})
          (is (= :implemented (:at (p/of :brian id))))
          (let [r (stamp {:format :recut :by {:as :person} :ids ["agg"] :why "two secrets"})]
            (is (= :implemented (:at (p/of :brian id))) "a proposed re-cut moves nothing")
            (old-records/open-generation! :brian id {:format :generation :recut {:seq r} :words "split it"
                                            :ids ["agg"] :base-rev "abc"}))
          (let [r (p/of :brian id)]
            (is (= :baselined (:at r)))
            (is (= :design (:stage (:next r))))
            (is (nil? (:layers r)) "the first generation's layers are not this one's progress"))
          (let [d2 (add! :design (assoc marked :supersedes {:seq d1 :why "re-cut"}))]
            (is (= :design-predates-fabric (:at (p/of :brian id))))
            (decide-and-clear! add! d2)
            (is (= :design-cleared (:at (p/of :brian id)))
                "and its own clearance, not the first generation's, lets it be built")))))))

(deftest closure-is-read-off-the-ledger
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (history/write! (assoc (ws/read-ws :brian id) :closed {:at "t" :outcome :done}))
        (is (= :intent-stated (:at (p/of :brian id))) "a stored close no entry records is not read")
        (ws/close! :brian id :done)
        (is (= :shipped (:at (p/of :brian id))))
        (ws/reopen! :brian id :in-progress)
        (is (= :intent-stated (:at (p/of :brian id))))))))

(deftest an-unreadable-newest-close-is-not-an-older-one
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (ws/close! :brian id :between-phases)
        (ws/reopen! :brian id :in-progress)
        (ws/close! :brian id :done)
        (let [w      (ws/read-ws :brian id)
              newest (last (filter #(= :closed (:kind %)) (:entries w)))]
          (history/rewrite! :brian id (:seq newest) "{:not edn")
          (let [c (ws/closure (ws/read-ws :brian id))]
            (is (= (:seq newest) (:seq c)))
            (is (nil? (:outcome c)) "the older :between-phases is not revived"))
          (is (= :shipped (:at (p/of :brian id))) "unreadable, and still closed"))))))

(deftest notion-settlement-does-not-answer-a-blocker
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [b (add! :blocker {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."})]
          (add! :notion-status {:format :notion-status :page-id "abc" :status "Done" :by :poller})
          (let [r (p/of :brian id)]
            (is (= :blocked (:at r)) "only an answer naming the blocker clears it")
            (is (nil? (:settled-in-notion r))))
          (add! :blocker-answered {:format :blocker-answered :blocker-seq b :summary "go"})
          (is (= "Done" (:settled-in-notion (p/of :brian id))) "answered, the settlement places it"))))))

(deftest status-says-who-owes-the-move
  ;; Whether anything runs is the core's, not a record fact: nido.coordinator.view.activity reads it.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (let [s (p/status :brian id)]
          (is (= :intake (get-in s [:position :at])))
          (is (= :agent (:owed-by s)) "establishing intent is an agent's authoring turn")
          (is (false? (:paused s)))
          (is (= #{:position :owed-by :activated? :drain? :paused} (set (keys s)))
              "record facts alone: what runs and what stalls are the core's"))
        (testing "a blocker is a person's"
          (add! :blocker {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."})
          (is (= :person (:owed-by (p/status :brian id)))))))))

(deftest an-unanswered-blocker-outranks-open-findings
  (is (= :blocked (#'p/place {:ks #{:intent} :findings-open? true :blocker-seq 7})))
  (is (= :findings-open (#'p/place {:ks #{:intent} :findings-open? true}))))

(deftest an-issue-arrival-is-read-by-kind
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (add! :issue {:format :issue :id "o/r#7" :title "t"})
        (let [r (p/of :brian id)]
          (is (= :issue (:intake r)) "how it arrived is the :issue entry, not a ref")
          (is (= :intake (:at r)) "an arrival alone carries no position"))))))

(deftest a-granted-landing-is-the-seats-until-it-lands
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (add! :pr-opened {:format :pr-opened :url "https://example.test/pr/1" :title "t"})
        (add! :grant {:format :grant :grants [:merge] :words "Land"})
        (is (= :land-granted (:at (p/of :brian id))))
        (is (= {:stage :land :mode :working-copy} (:next (p/of :brian id)))
            "the seat lands it on nido's instruction, so a person owes nothing")
        (add! :grant {:format :grant :grants [:intent] :words "amend"})
        (is (= :land-granted (:at (p/of :brian id))) "a grant of another kind changes nothing")))))

(deftest a-grant-without-a-published-pr-places-nothing
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)]
        (intent! add!)
        (let [before (:at (p/of :brian id))]
          (add! :grant {:format :grant :grants [:merge] :words "Land"})
          (is (= before (:at (p/of :brian id)))))))))

(deftest a-converged-review-makes-a-release-candidate-the-persons-to-land
  (testing "a project that lands no PR is a candidate once its review passed"
    (is (= :release-candidate (#'p/place {:ks #{:intent :review} :review-passed? true :lands-pr? false}))))
  (testing "a PR-landing project is a candidate only once its PR is open"
    (is (= :reviewed (#'p/place {:ks #{:intent :review} :review-passed? true :lands-pr? true})))
    (is (= :release-candidate (#'p/place {:ks #{:intent :review :pr-opened} :review-passed? true :lands-pr? true}))))
  (testing "a review that did not pass makes no candidate"
    (is (= :published (#'p/place {:ks #{:intent :review} :review-passed? false :lands-pr? false}))
        "but where no PR is landed it owes no draft PR: its review again")
    (is (= :review-implementation (:stage (p/next-action :published :pickup)))
        "which owes the review, never a Land")
    (is (= :reviewed (#'p/place {:ks #{:intent :review} :review-passed? false :lands-pr? true})))
    (is (= :published (#'p/place {:ks #{:intent :review :pr-opened} :review-passed? false :lands-pr? true}))))
  (testing "a granted landing outranks the candidate"
    (is (= :land-granted (#'p/place {:ks #{:intent :review} :review-passed? true :lands-pr? false :merge-granted? true}))))
  (testing "its landing is offered, not asked: the person's move, but no gate"
    (is (= {:stage :land :mode :release} (p/next-action :release-candidate :pickup)))
    (is (= :person (#'p/owed-by-mode :release)))))

(defn- a-review [status]
  {:format :fabric-review :status status :base "main" :rounds 1 :at-stake [] :live [] :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0})

(defn- placed-after-review
  "Where workstream `id` of a project landing by `landing` stands after a review of `status` over
   its cleared and built design, and again after a person's Land grant: [after-review after-grant
   review-seq]. No QA is declared, so nothing but the landing decides."
  [landing status]
  (with-redefs [project/landing (constantly landing)
                project/qa      (constantly nil)]
    (let [[id add!] (ledger)
          [_ d]     (cleared-and-implemented! add!)
          rv        (add! :review (assoc (a-review status) :design {:seq d}))
          before    (p/of :brian id)]
      (add! :grant {:format :grant :grants [:merge] :words "Land"})
      [before (p/of :brian id) rv])))

(deftest a-push-main-workstream-goes-from-its-review-to-its-landing-with-no-pr
  (with-tmp
    (fn [_]
      (doseq [status [:converged]]
        (let [[r granted rv] (placed-after-review :push-main status)
              passed?        (= :converged status)]
          (testing (str "a " status " review on a project that lands no PR")
            (is (= (if passed? :release-candidate :published) (:at r))
                "landable as it stands: never :reviewed, which owes a draft PR")
            (is (= :land (:stage (:next r))) "its next stage is the person's Land")
            (is (not= :publish-draft-pr (:stage (:next r))))
            (is (= rv (:placed-by r)) "the review placed it: what Land is offered from")
            (is (= :person (#'p/owed-by-mode (:mode (:next r))))
                "Land is the person's move, offered rather than asked")
            (is (= :land-granted (:at granted)) "under the grant the seat lands it")
            (is (= {:stage :land :mode :working-copy} (:next granted))
                "the seat runs the declared procedure through pr:land, and no person is asked")))))))

(deftest a-review-owing-the-agent-is-the-agents-before-any-landing
  ;; an :agent review found what the design is missing: the agent settles it and reviews again,
  ;; and no landing is offered meanwhile, whatever the landing declaration or a grant say
  (with-tmp
    (fn [_]
      (doseq [landing [:push-main :pr-auto]]
        (testing (str landing " after an :agent review")
          (let [[r granted rv] (placed-after-review landing :agent)]
            (is (= :review-owed (:at r)))
            (is (= {:stage :address-findings :mode :working-copy} (:next r)))
            (is (nil? (:placed-by r)) "the move is the agent's, not a person's")
            (is (some? rv))
            (is (= :review-owed (:at granted)) "a grant lands nothing the review owes")))))))

(deftest a-pr-landing-workstream-is-placed-as-before
  (with-tmp
    (fn [_]
      (doseq [landing [:pr-auto :pr-squash]
              status  [:converged]]
        (testing (str landing " after a " status " review")
          (let [[r granted] (placed-after-review landing status)]
            (is (= :reviewed (:at r)) "no PR is open, so the draft PR is owed")
            (is (= :publish-draft-pr (:stage (:next r))))
            (is (not= :land-granted (:at granted)) "a grant with no PR open lands nothing")))
        (testing (str landing " once its PR is open after a " status " review")
          (with-redefs [project/landing (constantly landing)
                        project/qa      (constantly nil)]
            (let [[id add!] (ledger)
                  [_ d]     (cleared-and-implemented! add!)
                  _         (add! :review (assoc (a-review status) :design {:seq d}))
                  pr        (add! :pr-opened {:format :pr-opened :url "https://example.test/pr/1" :title "t"
                                                :design {:seq d}})
                  r         (p/of :brian id)]
              (is (= :release-candidate (:at r)))
              (is (some? pr)))))))))

(deftest a-late-passing-review-of-a-superseded-design-passes-nothing
  ;; D2 is built and its review did not pass; a converged review citing D1 is appended after it.
  ;; The span's newest review passed, but it is not the one standing: the D2 review is owed again.
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            [b d1] (cleared-and-implemented! add!)
            d2 (add! :design (assoc (a-design b) :supersedes {:seq d1 :why "recut"}))]
        (decide-and-clear! add! d2)
        (add! :implementation-completed {:format :implementation-completed :summary "redone"
                                         :artifacts [] :design {:seq d2}})
        (add! :review (assoc (a-review :agent) :design {:seq d2}))
        (add! :review (assoc (a-review :converged) :design {:seq d1}))
        (with-redefs [project/qa (constantly :browser)]
          (let [r (p/of :brian id)]
            (is (= :review-owed (:at r)) "the standing review is D2's, and it owes the agent")
            (is (= :address-findings (:stage (:next r))))))))))

(deftest only-the-newest-review-over-the-built-change-passes-it
  (with-tmp
    (fn [_]
      (let [[id add!] (ledger)
            w #(ws/read-ws :brian id)]
        (intent! add!)
        (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts []})
        (is (false? (p/implementation-review-passed? (w))) "no review yet")
        (add! :review (a-review :converged))
        (is (true? (p/implementation-review-passed? (w))))
        (add! :implementation-completed {:format :implementation-completed :summary "more" :artifacts []})
        (is (false? (p/implementation-review-passed? (w))) "built again since: the review judged an older change")
        (add! :review (a-review :agent))
        (is (false? (p/implementation-review-passed? (w))) "a newer review that did not pass withdraws the pass")
        (add! :review (a-review :clean))
        (is (true? (p/implementation-review-passed? (w))))))))

(deftest a-ready-slice-owes-the-person-its-land
  (doseq [at [:slice-reviewed :slice-cleared]]
    (let [nx (get @#'p/next-by-position at)]
      (is (= :land (:stage nx)) (str at " is landed next, not cleared"))
      (is (= :person (p/owed-by {:at at :next nx})) (str at " is the person's")))))

(deftest a-slice-runs-the-recipe-until-a-person-takes-it-off
  (let [slice {:entries [{:seq 1 :kind :slice}]}]
    (is (p/activated? slice) "a slice runs the slice recipe from its start")
    (is (not (p/activated? (update slice :entries conj {:seq 2 :kind :deactivated})))
        "a person's deactivation is heard as on any workstream")
    (is (p/activated? (update slice :entries conj {:seq 2 :kind :deactivated} {:seq 3 :kind :activated}))))
  (is (not (p/activated? {:entries [{:seq 1 :kind :scratch}]})) "anything else needs an :activated entry")
  (is (p/activated? {:entries [{:seq 1 :kind :scratch} {:seq 2 :kind :activated}]})))

;; ── an Establish workstream ─────────────────────────────────────────────────

(def ^:private an-established-outcome
  {:outcome    :established
   :pattern    "every reader goes through the door"
   :edge-cases ["a reader inside the door"]
   :leverages  {:own-landing? true :commits []}
   :counter    {:command "bb countdown"}})

(deftest an-establish-workstream-is-placed-by-the-standard-arc-until-a-proposal-is-decidable
  (with-tmp
    (fn [_]
      (let [id (establish/start-establish! :nido "readers go through the door")]
        (is (= :intake (:at (p/of :nido id))) "stress-testing: the standard arc places it")
        (let [n (:seq (establish/propose-outcome! :nido id an-established-outcome))]
          (is (= :intake (:at (p/of :nido id)))
              "a proposal leveraging a landing not yet recorded is not the person's to decide")
          (ws/append-entry! :nido id {:kind :merged}
                            (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
          (ws/close! :nido id :done)
          (let [pos (p/of :nido id)]
            (is (= :establish-proposed (:at pos))
                "landed and closed, its decidable proposal is the person's move, not shipped")
            (is (= {:stage :decide-establish :mode :human} (select-keys (:next pos) [:stage :mode])))
            (is (= n (:placed-by pos)))))))))

(deftest no-other-workstream-reads-establish-proposed
  (with-tmp
    (fn [_]
      (let [id (:id (ws/create! :nido {:external-refs []}))]
        (ws/close! :nido id :done)
        (is (= :shipped (:at (p/of :nido id))))))))

;; ── A survey from before the workstream's own merge ─────────────────────────
;; brian ws-20261125-c094c2: the change merged, a findings round reopened it, and every design
;; written after rested on the pre-merge survey — cited directly, then "re-stated unchanged"
;; under new seqs with a post-merge :surveyed-at — so a round cleared building again the feature
;; that had already landed.

(defn- merged-design!
  "A cleared design over a survey, implemented and merged. Returns [id add! baseline design]."
  []
  (let [[id add!] (ledger)]
    (intent! add!)
    (let [b (add! :baseline a-baseline)
          d (add! :design (a-design b))]
      (decide-and-clear! add! d)
      (add! :implementation-completed {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}})
      (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq d}})
      [id add! b d])))

(deftest a-design-written-after-the-merge-over-the-pre-merge-survey-owes-a-fresh-survey
  (with-tmp
    (fn [_]
      (let [[id add! b d] (merged-design!)
            d2 (add! :design (assoc (a-design b) :supersedes {:seq d :why "findings"}))
            st (standing/of-design :brian id (ws/entry-at-seq :brian id d2))
            r  (p/of :brian id)]
        (is (= :premise-predates-merge (get-in st [:blocked :reason])))
        (is (false? (:decidable? st)) "no round may clear it")
        (is (= :survey-predates-merge (:at r)))
        (is (= :design (get-in r [:next :stage])))))))

(deftest recording-another-landing-changes-no-designs-standing
  (with-tmp
    (fn [_]
      (let [[id add! b d] (merged-design!)
            d2 (add! :design (assoc (a-design b) :supersedes {:seq d :why "findings"}))
            st #(let [s (standing/of-design :brian id (ws/entry-at-seq :brian id %))]
                  [(:decidable? s) (:blocked s)])
            before (mapv st [d d2])]
        (add! :merged {:format :merged :pr "o/r#2" :url "u" :title "t" :design {:seq d2}})
        (is (= before (mapv st [d d2])))
        (is (= :premise-predates-merge (:reason (second (st d2)))) "still blocked by the merge it was written after")))))

(deftest a-restated-pre-merge-survey-is-still-the-pre-merge-survey
  (with-tmp
    (fn [_]
      (let [[id add! b d] (merged-design!)
            b2 (add! :baseline (assoc a-baseline :supersedes {:seq b :why "re-stated unchanged"}
                                      :surveyed-at "abc1234def"))
            bst (standing/of-baseline :brian id (ws/entry-at-seq :brian id b2))]
        (is (= {:reason :survey-predates-merge :surveyed b}
               (select-keys (:blocked bst) [:reason :surveyed])))
        (add! :design (assoc (a-design b2) :supersedes {:seq d :why "findings"}))
        (is (= :survey-predates-merge (:at (p/of :brian id))))))))

(deftest a-fresh-survey-after-the-merge-is-the-way-out
  (with-tmp
    (fn [_]
      (let [[id add! b d] (merged-design!)
            d2 (add! :design (assoc (a-design b) :supersedes {:seq d :why "findings"}))
            b2 (add! :baseline a-baseline)]
        (is (nil? (:blocked (standing/of-baseline :brian id (ws/entry-at-seq :brian id b2)))))
        (is (= :design (get-in (p/of :brian id) [:next :stage]))
            "the design still cites the stale survey, so a design over the fresh one is owed — not another survey")
        (let [d3 (add! :design (assoc (a-design b2) :supersedes {:seq d2 :why "re-surveyed"}))]
          (is (true? (:decidable? (standing/of-design :brian id (ws/entry-at-seq :brian id d3))))))))))

(deftest the-records-written-before-the-merge-still-stand
  ;; The design that landed, and a phased design's later phases, rest on the survey as they should.
  (with-tmp
    (fn [_]
      (let [[id _ b d] (merged-design!)]
        (is (nil? (:blocked (standing/of-design :brian id (ws/entry-at-seq :brian id d)))))
        (is (nil? (:blocked (standing/of-baseline :brian id (ws/entry-at-seq :brian id b)))))))))

(deftest a-registry-edit-moves-no-workstream-already-bound
  (with-tmp
    (fn [_]
      (let [id (:id (with-redefs [project/landing (constantly :push-main)
                                  project/qa      (constantly :browser)]
                      (ws/create! :brian {})))]
        (is (= {:qa :browser :landing :push-main} (ws/recipe-binding :brian id))
            "bound to what the registry declared as it opened")
        (with-redefs [project/landing (constantly :pr-auto)
                      project/qa      (constantly nil)]
          (is (= {:qa :browser :landing :push-main} (ws/recipe-binding :brian id))
              "an edit to the registry leaves it bound as it was")
          (is (= :owed (:state (p/qa :brian id))) "and QA is read from the binding, owed rather than off")
          (ws/activate! :brian id nil)
          (is (= {:qa nil :landing :pr-auto} (ws/recipe-binding :brian id))
              "an activation binds it to what the registry declares then"))))))

(deftest a-workstream-bound-to-nothing-is-backfilled-from-the-registry
  (with-tmp
    (fn [_]
      (let [id (:id (with-redefs [ws/registry-binding (constantly nil)] (ws/create! :brian {})))]
        (is (= [id] (ws/unbound :brian)) "a create that carried no binding left it unbound")
        (is (nil? (ws/recipe-binding :brian id)) "which reads as bound to nothing, never as a default")
        (testing "an unbound workstream is not placed, and no QA reading lets it land"
          (let [pos (p/of :brian id)]
            (is (= :unplaceable (:at pos)))
            (is (re-find #"bound to no recipe yet .*bindings :backfill true" (:why pos))
                "the reason names the backfill"))
          (let [qa (p/qa :brian id)]
            (is (= :owed (:state qa)))
            (is (= :unbound (get-in qa [:blocked :reason])))))
        (with-redefs [project/landing (constantly :push-main)
                      project/qa      (constantly nil)]
          (is (= {:bound 1 :refused 0} (ws/backfill-bindings! :brian)))
          (is (= {:qa nil :landing :push-main} (ws/recipe-binding :brian id)))
          (is (not= :unplaceable (:at (p/of :brian id))) "once bound it places as any workstream does")
          (is (= :off (:state (p/qa :brian id))) "and its QA reads what it is bound to")
          (is (= {:bound 0 :refused 0} (ws/backfill-bindings! :brian)) "a second run binds nothing")
          (is (empty? (ws/unbound :brian))))))))
