(ns nido.coordinator.record.workstream-test
  (:require
   [nido.test.phases :as phases]
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.session :as sess]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.lane.reentry :as reentry]
   [nido.coordinator.record.workstream :as ws]
   [nido.core.client :as client]
   [nido.platform.io :as io]
   [nido.test.units :as units]))

(use-fixtures :each old-records/writes-old-records)

(def example-ws
  {:id            "ws-20260605-a1b2c3"
   :project       :brian
   :external-refs [{:adapter :notion :id "BR-4659"
                    :page-id "p" :url "u" :title "Firefox loading"}]
   :created-at    "2026-06-05T09:00:00Z"
   :entries       []})

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(defn- choices [ws-id]
  (mapv #(select-keys % [:stage :by]) (ws/entries-of :brian ws-id :stage-set)))

;; Another process's mint is committed, and this one's copy of the core has not heard of it yet.
(deftest a-mint-by-ref-answers-the-workstream-its-copy-does-not-hold-yet
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-77"}] :activated? true})]
        (with-redefs [ws/find-by-ref-id (constantly nil)]
          (is (= (:id w) (:id (ws/find-or-mint-by-ref! :brian "BR-77")))))
        (is (= [(:id w)] (ws/list-ids :brian)))))))

(deftest schema-accepts-valid-workstream
  (is (m/validate ws/Workstream example-ws)))

(deftest schema-rejects-missing-id
  (is (not (m/validate ws/Workstream (dissoc example-ws :id)))))

(deftest schema-holds-no-stored-status
  ;; Where a workstream is lives on its ledger; a record carrying a stage, a close or a findings
  ;; tracker is one write! sheds them from rather than one it accepts.
  (doseq [k [:stage :closed :findings :stage-history]]
    (is (not (m/validate ws/Workstream (assoc example-ws k nil))) (str k " is not a field"))))

(deftest advance-stage-rejects-a-stage-outside-the-vocabulary
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      ;; :implementing is a TICKET status, not a stage. Recorded, it would be ignored by every
      ;; reader, and the workstream would go missing from the board.
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown workstream stage"
                            (ws/advance-stage! :brian (:id example-ws) :implementing)))
      (is (empty? (choices (:id example-ws))) "the refused stage is not recorded"))))

(deftest every-storable-stage-may-be-chosen
  (with-tmp
    (fn [_]
      (doseq [stage sess/storable-stages]
        (let [w (ws/create! :brian {:external-refs []})]
          (ws/advance-stage! :brian (:id w) stage)
          (is (= stage (:stage (ws/newest-choice (ws/read-ws :brian (:id w)))))
              (str stage " may be chosen")))))))

(deftest mint-id-has-ws-prefix-and-is-unique
  (with-redefs [clock/now-iso (constantly "2026-06-05T09:00:00Z")]
    (let [a (ws/mint-id) b (ws/mint-id)]
      (is (str/starts-with? a "ws-20260605-"))
      (is (not= a b)))))

(deftest round-trip
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (history/write! example-ws)
        (is (= example-ws (ws/read-ws :brian (:id example-ws)))))
      (finally (fs/delete-tree tmp)))))

(deftest read-ws-returns-nil-when-missing
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (is (nil? (ws/read-ws :brian "nope"))))
      (finally (fs/delete-tree tmp)))))

(deftest create-mints-an-id-and-holds-no-status
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    clock/now-iso (constantly "2026-06-05T09:00:00Z")]
        (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-1"}]})]
          (is (str/starts-with? (:id w) "ws-"))
          (is (= "2026-06-05T09:00:00Z" (:created-at w)))
          (is (= [] (:entries w)))
          (is (nil? (ws/closure w)))
          (is (nil? (ws/newest-choice w)))
          (is (= w (ws/read-ws :brian (:id w))))))
      (finally (fs/delete-tree tmp)))))

(deftest advance-stage-records-the-choice
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      (ws/advance-stage! :brian (:id example-ws) :ready)
      (is (= [{:stage :ready :by :nido}] (choices (:id example-ws))))
      (is (= :ready (:stage (ws/newest-choice (ws/read-ws :brian (:id example-ws)))))))))

(deftest advance-stage-records-nothing-when-the-choice-stands
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      (ws/advance-stage! :brian (:id example-ws) :ready)
      (ws/advance-stage! :brian (:id example-ws) :ready)
      (is (= 1 (count (choices (:id example-ws)))) "a repeated event does not litter the ledger")
      (ws/advance-stage! :brian (:id example-ws) :ready :person)
      (is (= 2 (count (choices (:id example-ws))))
          "a person's choice is recorded even then — it is a decision"))))

(deftest close-records-the-outcome
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      (ws/close! :brian (:id example-ws) :dropped)
      (is (= :dropped (:outcome (ws/closure (ws/read-ws :brian (:id example-ws)))))))))

(deftest append-entry-commits-the-entry-and-its-row
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    clock/now-iso (constantly "2026-06-05T12:00:00Z")]
        (history/write! example-ws)
        (let [path (ws/append-entry! :brian (:id example-ws)
                                     {:kind :note :session "sx"}
                                     "# Triage report\nbody")
              w    (ws/read-ws :brian (:id example-ws))
              e    (last (:entries w))]
          (is (= 1 path))
          (is (= "# Triage report\nbody" (ws/entry-text w 1)))
          (is (= 1 (:seq e)))
          (is (= :note (:kind e)))
          (is (= "sx" (:session e)))
          (is (= "md" (:ext e)))
          (is (= "2026-06-05T12:00:00Z" (:at e)))))
      (finally (fs/delete-tree tmp)))))

(deftest an-amenders-entry-is-told-apart-on-the-index
  ;; A person's reply written as a superseding design read exactly like an amender's rewrite: the
  ;; payloads carry the same keys, so nothing could say which of them answered a question.
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      (ws/append-entry! :brian (:id example-ws) {:kind :note} "a person's")
      (ws/append-entry! :brian (:id example-ws) {:kind :note :amended-by "run-7"} "the amender's")
      (is (= #{2} (ws/amended-seqs :brian (:id example-ws)))
          "only the index row the loop stamped names its amender")
      (is (= #{} (ws/amended-seqs :brian "ws-absent"))))))

(deftest an-entry-under-a-claim-is-written-only-while-the-core-holds-it
  ;; A review paused past its lease works on until the core's refusal reaches it: the fence is
  ;; the core's claim read at the append, never the run's own view of it.
  (with-tmp
    (fn [_]
      (history/write! example-ws)
      (let [id   (:id example-ws)
            k    (client/ws-key :brian id)
            now  (System/currentTimeMillis)
            take (fn [run] (client/command! k (str "take/" run)
                                            {:command :take-review-claim :loop run :kind :diff-review
                                             :now now :lease-ms 60000}))]
        (is (= {:refused :claim-not-held :holder nil}
               (ws/append-entry-holding-claim! :brian id "review-old" {:kind :note} "unclaimed")))
        (take "review-old")
        (is (int? (ws/append-entry-holding-claim! :brian id "review-old" {:kind :note} "held")))
        ;; its claim lapses and a newer review takes it
        (client/command! k "release/review-old" {:command :release-review-claim :loop "review-old"})
        (take "review-new")
        (is (= {:refused :claim-not-held :holder "review-new"}
               (ws/append-entry-holding-claim! :brian id "review-old" {:kind :note} "stale")))
        (is (= 1 (count (filter #(= :note (:kind %)) (:entries (ws/read-ws :brian id)))))
            "the refused entries wrote nothing")))))

(deftest append-entry-increments-seq
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    clock/now-iso (constantly "2026-06-05T12:00:00Z")]
        (history/write! example-ws)
        (ws/append-entry! :brian (:id example-ws) {:kind :note} "a")
        (let [p2 (ws/append-entry! :brian (:id example-ws) {:kind :plan} "b")]
          (is (= 2 p2))
          (is (= 2 (count (:entries (ws/read-ws :brian (:id example-ws))))))))
      (finally (fs/delete-tree tmp)))))

(deftest add-ref-appends-and-dedupes
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [w0 (ws/create! :brian {:external-refs []})
              w1 (ws/add-ref! :brian (:id w0) {:adapter :notion :id "BR-9"})
              w2 (ws/add-ref! :brian (:id w0) {:adapter :notion :id "BR-9"})]
          (is (= 1 (count (:external-refs w1))))
          (is (= 1 (count (:external-refs w2))))))
      (finally (fs/delete-tree tmp)))))

(deftest find-by-ref-locates-the-workstream
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-42"}]})]
          (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-99"}]})
          (is (= (:id w) (:id (ws/find-by-ref :brian :notion "BR-42"))))
          (is (nil? (ws/find-by-ref :brian :notion "BR-nope")))))
      (finally (fs/delete-tree tmp)))))

(deftest create-persists-intake
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian
                {:external-refs [{:adapter :slack-message :id "slack-C-1.0"}]
                 :intake {:trigger :triage-slack-bugs
                          :payload {:id "slack-C-1.0" :text "it broke"}}})]
        (is (= :triage-slack-bugs (-> w :intake :trigger)))
        (is (= "it broke" (-> w :intake :payload :text)))
        ;; round-trips through validation on read
        (is (= w (ws/read-ws :brian (:id w))))))))

(deftest create-without-intake-is-valid
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {})]
        (is (nil? (:intake w)))
        (is (= w (ws/read-ws :brian (:id w))))))))

(deftest schema-accepts-facets
  (is (m/validate ws/Workstream (assoc example-ws :facets {:app-domain ["Teacher"] :type "bug"}))))

(deftest schema-omits-facets-ok
  (is (m/validate ws/Workstream example-ws)))

(deftest create-threads-facets
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [w (ws/create! :brian {:external-refs []
                                    :facets {:type "bug"}})]
          (is (= {:type "bug"} (:facets (ws/read-ws :brian (:id w)))))))
      (finally (fs/delete-tree tmp)))))

(deftest set-facets-updates-existing
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [w (ws/create! :brian {:external-refs []})]
          (ws/set-facets! :brian (:id w) {:app-domain ["Teacher"]})
          (is (= {:app-domain ["Teacher"]} (:facets (ws/read-ws :brian (:id w)))))))
      (finally (fs/delete-tree tmp)))))

(deftest set-facets-throws-on-absent
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/set-facets! :brian "ws-nonexistent" {:type "bug"}))))
      (finally (fs/delete-tree tmp)))))

(deftest set-facets-empty-map-removes-key
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [w (ws/create! :brian {:external-refs []
                                    :facets {:type "bug"}})]
          (ws/set-facets! :brian (:id w) {})
          (is (nil? (:facets (ws/read-ws :brian (:id w)))))))
      (finally (fs/delete-tree tmp)))))

(deftest append-entry-validates-and-stores-typed-event
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    clock/now-iso (constantly "2026-06-05T12:00:00Z")]
        (history/write! example-ws)
        (let [path (ws/append-entry! :brian (:id example-ws) {:kind :implementation-plan}
                                     (pr-str {:format :implementation-plan :summary "x"
                                              :direction "Round once" :effort :S}))]
          (is (= 1 path))
          (let [text (ws/entry-text (ws/read-ws :brian (:id example-ws)) 1)]
            (is (str/includes? text ":implementation-plan"))
            (is (str/includes? text "Round once")))))
      (finally (fs/delete-tree tmp)))))

(deftest append-entry-rejects-malformed-typed-event
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    clock/now-iso (constantly "2026-06-05T12:00:00Z")]
        (history/write! example-ws)
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/append-entry! :brian (:id example-ws) {:kind :blocker} "not a map"))))
      (finally (fs/delete-tree tmp)))))

(deftest append-to-ref-routes-to-existing-workstream
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-1"}]})]
        (ws/append-to-ref! :brian "BR-1" {:kind :note} "hi")
        (let [w2 (ws/read-ws :brian (:id w))]
          (is (= (:id w) (:id (ws/find-by-ref-id :brian "BR-1"))) "found by ref id")
          (is (= "BR-1" (:id (first (:external-refs w2)))))
          (is (= 1 (count (:entries w2))) "entry appended to the workstream, not a ticket store")
          (is (= :note (:kind (last (:entries w2))))))))))

(deftest append-to-ref-mints-minimal-workstream-when-absent
  (with-tmp
    (fn [_]
      (ws/append-to-ref! :brian "BR-9" {:kind :note} "hi")
      (let [w (ws/find-by-ref-id :brian "BR-9")]
        (is (some? w) "a workstream was minted for the ref")
        (is (= "BR-9" (:id (first (:external-refs w)))))
        (is (= [:activated :note] (mapv :kind (:entries w)))
            "born running nido's recipe, then the entry appended")
        (is (= :notion (:adapter (first (:external-refs w))))
            "non-slack id infers a :notion adapter")))))

(deftest append-to-ref-infers-slack-adapter
  (with-tmp
    (fn [_]
      (ws/append-to-ref! :brian "slack-C1-100.5" {:kind :note} "hi")
      (let [w (ws/find-by-ref-id :brian "slack-C1-100.5")]
        (is (some? w) "a workstream was minted for the ref")
        (is (= "slack-C1-100.5" (:id (first (:external-refs w)))))
        (is (= :slack-message (:adapter (first (:external-refs w))))
            "slack- prefixed id infers a :slack-message adapter")))))

;; ── A design's intent ref has to resolve ───────────────────────────────────
;; The schema sees one record and cannot join it to the ledger, so this is the
;; one place the citation can be checked. A dangling :seq reads downstream
;; exactly like a real one — the design would look aimed at a goal nobody stated.

(def ^:private a-baseline
  {:format       :baseline :strata []
   ;; Entry 1 on every ledger here: `seed-baseline!` appends the goal before the
   ;; survey, which is the order the append boundary requires of a citation.
   :intent       {:seq 1}
   :area         "order totalling"
   :bounded-by   "everything that reads or writes a money amount on an order"
   :shape        "The aggregate is the only thing that sums lines."
   :model        {:elements [{:id "mod-the-order-aggregate" :sort :module
                              :hides "the order in which lines are summed"
                              :interface "an order's total"}]
                  :claims   [{:id "c1" :about ["mod-the-order-aggregate"]
                              :statement "the aggregate is the only summing path"
                              :falsified-by "a caller outside the aggregate that reads lines and sums them"
                              :evidence {:by :round}
                              :readings [{:lens :parnas/dependency :verdict :on-interface
                                          :because "callers take the total, never the lines"}]
                              :read-at ["src/order/aggregate.clj:12"]}
                             {:id "composition" :about ["mod-the-order-aggregate"]
                              :statement "Only the aggregate can see the lines, so only it can sum them."
                              :falsified-by "a module other than the aggregate that can see an order's lines"
                              :evidence {:by :round}}]}
   :read         ["src/order/aggregate.clj"]})

(def ^:private a-triage
  {:format :triage-report :ticket-key "BR-7" :determination :bug
   :title "Checkout off by a cent" :summary "Rounding applied per line."
   :confidence {:level :high :reason "reproduced"}
   :questions [{:question "Which fix should be built?" :context "" :after "The work resumes once you answer." :directions [{:label "A" :shape "round once on the total" :effort :M
                 :confidence {:level :medium :reason "money math"}}]}]
   :notion-writes nil
   :trail [{:ref "src/order.clj:88" :note "per-line round here"}]})

(def ^:private an-intent
  {:format    :intent
   :goal      "Totals match the invoice."
   :done-when ["a multi-line order's total equals the sum of its invoice lines"]})

(defn- design-citing
  "A design citing baseline `n` and, unless overridden, the intent this suite
   seeds at seq 1 — `seed-baseline!` writes the goal before the survey."
  ([n] (design-citing n 1))
  ([n intent-seq]
   (cond-> {:format     :design :strata []
            :summary    "Round on the total."
            :shape      "One rounding boundary at the aggregate."
            :model      {:elements [{:id "order-aggregate" :sort :module
                                     :hides "where a total is rounded"
                                     :interface "a total rounded once"}]
                         :claims   [{:id "rounded-once" :about ["order-aggregate"]
                                     :statement "a total is rounded exactly once"
                                     :falsified-by "a total rounded twice on one path"
                                     :evidence {:by :round}}]}
            :standing   {:relation :conforms}
            :baseline   {:seq n :relation :within}
            :effort     :M}
     intent-seq (assoc :intent {:seq intent-seq}))))

(defn- seed-baseline!
  "An :intent at seq 1 and the :baseline scoped for it at seq 2 — the order the
   append boundary requires, since a survey now cites the goal it was scoped for
   and a citation can only name an entry already on the ledger.

   One helper rather than two calls at every site, because the ORDER is the part
   a caller must not get wrong and a helper is where an order belongs."
  ([w] (seed-baseline! w a-baseline))
  ([w baseline]
   (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
   (ws/append-entry! :brian (:id w) {:kind :baseline} (pr-str baseline))))

;; ── Checking an entry without appending it ─────────────────────────────────

(deftest checking-an-entry-refuses-what-the-append-would-and-writes-nothing
  ;; An amender told only that nido validates its file either reverse-engineers the validators
  ;; or skips validation and loses the amendment at the append. The check is the append's own
  ;; refusals, so the two cannot disagree about a record.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (is (thrown-with-msg? Exception #"99"
                              (ws/check-entry :brian (:id w) {:kind :design}
                                              (pr-str (design-citing 2 99))))
            "a citation of an entry that does not exist is refused exactly as the append refuses it")
        (is (nil? (ws/check-entry :brian (:id w) {:kind :design} (pr-str (design-citing 2))))
            "a record the append would take checks clean")
        (is (= 2 (count (:entries (ws/read-ws :brian (:id w)))))
            "a check is not an append — neither answer may reach the ledger")))))

(deftest design-may-cite-a-real-baseline-on-the-same-workstream
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :design} (pr-str (design-citing 2)))
        (is (= 2 (get-in (ws/latest-entry :brian (:id w) :design) [:baseline :seq])))
        (is (= 1 (get-in (ws/latest-entry :brian (:id w) :design) [:intent :seq])))))))

(deftest a-baseline-cites-the-intent-it-was-scoped-for
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian (:id w) {:kind :baseline} (pr-str a-baseline))
        (is (= 1 (get-in (ws/latest-entry :brian (:id w) :baseline) [:intent :seq]))
            "the survey records which goal bounded it, instead of that being
             remembered by whoever ran the round")))))

(deftest a-baseline-citing-an-entry-that-states-no-intent-is-refused
  ;; The same rule a design's intent citation is held to, and for the same
  ;; reason: a :seq pointing at the wrong kind reads downstream exactly like one
  ;; pointing at a real goal, so the survey would look scoped for something it
  ;; was not.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :note} "just a note")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Baseline :intent cites entry 1"
             (ws/append-entry! :brian (:id w) {:kind :baseline} (pr-str a-baseline))))
        (is (= 1 (count (:entries (ws/read-ws :brian (:id w)))))
            "refused before anything is written")))))

(deftest a-baseline-may-not-cite-a-triage-entry-as-its-intent
  ;; A triage report is not a goal. It proposes candidate DIRECTIONS, so one
  ;; report stands for several possible units and belongs to the workstream that
  ;; holds them; a unit begins where somebody states what this change is for.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :triage} (pr-str a-triage))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Baseline :intent cites entry 1"
             (ws/append-entry! :brian (:id w) {:kind :baseline}
                               (pr-str a-baseline))))))))

(deftest an-intent-may-supersede-an-earlier-one
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
        (is (some? (ws/append-entry!
                    :brian (:id w) {:kind :intent}
                    (pr-str (assoc an-intent :goal "a wider goal"
                                   :supersedes {:seq 1 :why "implementation found the scope wrong"})))))))))

(deftest a-record-standing-on-a-replaced-goal-is-refused
  ;; The direction the sequence guard cannot close. `standing` unseats records
  ;; that already exist when a goal moves; a record written AFTERWARDS resolves
  ;; every citation, agrees on kind and has nothing postdating it — so nothing
  ;; unseats it and it would stand on a goal nobody holds.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian (:id w) {:kind :intent}
                          (pr-str (assoc an-intent :goal "a wider goal"
                                         :supersedes {:seq 1 :why "the scope moved"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"stands on the goal at entry 1"
             (ws/append-entry! :brian (:id w) {:kind :baseline} (pr-str a-baseline)))
            "a survey may not be scoped for a goal already replaced")
        (is (some? (ws/append-entry! :brian (:id w) {:kind :baseline}
                                     (pr-str (assoc a-baseline :intent {:seq 2}))))
            "naming the live goal is fine")))))

(deftest a-record-reaching-a-replaced-goal-through-its-citations-is-refused
  ;; Naming the live goal is not enough when something the record rests on was
  ;; scoped for the one it replaced — the design would read decidable because
  ;; its own goal predates it, while the survey under it bounds another goal.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)                                        ; 1 intent, 2 baseline
        (ws/append-entry! :brian (:id w) {:kind :design} (pr-str (design-citing 2)))
        (ws/append-entry! :brian (:id w) {:kind :intent}          ; 4 replaces 1
                          (pr-str (assoc an-intent :goal "a wider goal"
                                         :supersedes {:seq 1 :why "the scope moved"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"stands on the goal at entry 1"
             (ws/append-entry! :brian (:id w) {:kind :design} (pr-str (design-citing 2 4))))
            "a design naming the live goal over a survey scoped for the replaced one")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"stands on the goal at entry 1"
             (ws/append-entry! :brian (:id w) {:kind :baseline-review}
                               (pr-str {:format :baseline-review :baseline-seq 2
                                        :verdict :sufficient :reason "holds"})))
            "a review of that survey")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"stands on the goal at entry 1"
             (ws/append-entry! :brian (:id w) {:kind :design-decision}
                               (pr-str {:format :design-decision :recommend :proceed
                                        :design-seq 3 :reason "r" :asks "worth it?"
                                        :checks [{:check :relation-honest :status :held
                                                  :note "n"}]})))
            "a decision on a design that served it")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"stands on the goal at entry 1"
             (ws/append-entry! :brian (:id w) {:kind :review}
                               (pr-str {:format :fabric-review :status :converged :base "main" :rounds 1 :at-stake [] :live [] :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0 :design {:seq 3}})))
            "a review judged against that design")
        (is (some? (ws/append-entry! :brian (:id w) {:kind :baseline}
                                     (pr-str (assoc a-baseline :intent {:seq 4}
                                                    :supersedes {:seq 2 :why "the goal moved"}))))
            ":supersedes names what it replaces and is not walked")))))

(deftest an-amendment-naming-an-already-replaced-goal-is-refused
  ;; A chain with two answers is a walk with two answers. `replacement` follows
  ;; one edge per record, so a fork leaves it unable to say which goal is live.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian (:id w) {:kind :intent}
                          (pr-str (assoc an-intent :supersedes {:seq 1 :why "first"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"forks the chain"
             (ws/append-entry! :brian (:id w) {:kind :intent}
                               (pr-str (assoc an-intent :supersedes {:seq 1 :why "second"})))))))))

(deftest a-second-intent-says-how-it-stands-to-the-goal
  ;; Only the author knows whether a second intent amends the goal or opens
  ;; another unit, and a bare one used to be accepted as the second — to be
  ;; refused later, on the next design reaching both roots, while it stood.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            id  (:id w)
            add #(ws/append-entry! :brian id {:kind :intent} (pr-str %))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"first intent"
             (add (assoc an-intent :independent true)))
            "a first intent has no goal to stand beside")
        (is (thrown? clojure.lang.ExceptionInfo
                     (add (assoc an-intent :supersedes {:seq 1 :why "w"})))
            "nor one to amend")
        (is (empty? (:entries (ws/read-ws :brian id))) "nothing refused was written")
        (add an-intent)                                                        ; 1
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"add :supersedes \{:seq 1 :why.*:independent true"
             (add (assoc an-intent :goal "a wider goal")))
            "a bare second intent is refused, naming the goal it likely amends")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"never both"
             (add (assoc an-intent :supersedes {:seq 1 :why "w"} :independent true))))
        (is (= 1 (count (:entries (ws/read-ws :brian id)))) "nothing refused was written")
        (add (assoc an-intent :goal "a second story" :independent true))       ; 2
        (add (assoc an-intent :goal "a wider goal" :supersedes {:seq 1 :why "moved"})) ; 3
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"entries 2, 3\).*:supersedes \{:seq 3"
             (add (assoc an-intent :goal "a fourth")))
            "with several live goals, the newest is the one named")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"forks the chain; the live goal is entry 3"
             (add (assoc an-intent :supersedes {:seq 1 :why "late"})))
            "an amendment of a replaced goal names the live one")
        (let [w (ws/read-ws :brian id)]
          (is (= [1 2 1] (mapv #(ws/unit-of w %) [1 2 3]))
              "an independent intent roots a unit; one superseding a goal continues it"))))))

(deftest a-retracted-goal-is-answered-by-superseding-it
  ;; A retraction is answered only by a replacement citing what it replaces, so
  ;; a bare restatement after it would leave the retraction standing for good.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (ws/append-entry! :brian id {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian id {:kind :retraction}
                          (pr-str {:format :retraction :retracts {:seq 1}
                                   :because "untrue" :evidence ["src/a.clj:1"]}))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #":supersedes \{:seq 1"
             (ws/append-entry! :brian id {:kind :intent}
                               (pr-str (assoc an-intent :goal "restated"))))))))) 

(deftest an-amendment-owes-what-still-stands-on-the-replaced-goal
  ;; Amending a goal something was built on owes a replacement for each record
  ;; still standing on the old goal. The reading names them by citation, and a
  ;; refusal carries it so whoever prints the refusal can name the whole chain.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            id  (:id w)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))
            now #(ws/goal-amendment (ws/read-ws :brian id) %)]
        (seed-baseline! w)                                                     ; 1, 2
        (add :design (design-citing 2))                                        ; 3
        (is (nil? (now 1)) "nothing is owed while the goal holds")
        (add :intent (assoc an-intent :goal "a wider goal"
                            :supersedes {:seq 1 :why "the scope moved"}))      ; 4
        (is (= {:goal 4 :replaces 1 :baseline 2 :baseline-stale? true :design 3 :design-stale? true}
               (now 1) (now 4))
            "named from the replaced goal or the live one alike")
        (let [e (try (add :design (assoc (design-citing 2 4) :supersedes {:seq 3 :why "moved"}))
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (re-find #"stands on the goal at entry 1.*amending it to entry 4 still owes a replacement for the baseline at entry 2 and the design at entry 3"
                       (ex-message e)))
          (is (= (now 1) (:amendment (ex-data e))) "the refusal carries the whole reading"))
        (add :baseline (assoc a-baseline :intent {:seq 4}
                              :supersedes {:seq 2 :why "the goal moved"}))     ; 5
        (is (= {:goal 4 :replaces 1 :baseline 5 :baseline-stale? false :design 3 :design-stale? true}
               (now 4))
            "the replacement survey is read by the goal it cites")
        (add :design (assoc (design-citing 5 4) :supersedes {:seq 3 :why "moved"})) ; 6
        (is (= {:goal 4 :replaces 1 :baseline 5 :baseline-stale? false :design 6 :design-stale? false}
               (now 4))
            "and so is the replacement design; whether either was judged is the arc's to read")))))

(deftest an-amendment-is-read-in-its-own-unit
  ;; A workstream may hold several units, so what one amendment owes is read in
  ;; the unit its goal roots — never off whichever goal moved most recently.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            id  (:id w)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))
            now #(ws/goal-amendment (ws/read-ws :brian id) %)]
        (seed-baseline! w)                                                     ; 1, 2
        (add :intent (assoc an-intent :goal "b" :independent true))            ; 3
        (add :baseline (assoc a-baseline :intent {:seq 3}))                    ; 4
        (add :intent (assoc an-intent :supersedes {:seq 1 :why "moved"}))      ; 5
        (add :intent (assoc an-intent :goal "b2" :supersedes {:seq 3 :why "moved"})) ; 6
        (is (= {:goal 5 :replaces 1 :baseline 2 :baseline-stale? true :design-stale? false} (now 1)))
        (is (= {:goal 6 :replaces 3 :baseline 4 :baseline-stale? true :design-stale? false} (now 3)))))))

(deftest a-long-arc-reads-each-entry-once-per-amendment-reading
  ;; Every design supersedes the one before it and cites its survey, and every
  ;; survey supersedes the one before it, so the citations share most of their
  ;; paths. Walked without a memo, the reading re-read each entry once per path
  ;; reaching it — 11s on a real 200-entry ledger, paid on every board poll.
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs []})
            id    (:id w)
            add   #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))
            reads (atom 0)
            real  @#'ws/read-entry-at]
        (seed-baseline! w)                                                     ; 1, 2
        (add :design (design-citing 2))                                        ; 3
        (doseq [i (range 12)]
          (let [b (+ 4 (* 2 i))]
            (add :baseline (assoc a-baseline :intent {:seq 1}
                                  :supersedes {:seq (- b 2) :why "again"}))    ; b
            (add :design (assoc (design-citing b) :supersedes {:seq (- b 1) :why "again"})))) ; b+1
        (add :intent (assoc an-intent :goal "wider" :supersedes {:seq 1 :why "moved"}))
        (let [w (ws/read-ws :brian id)
              n (count (:entries w))]
          (with-redefs [ws/read-entry-at (fn [& args] (swap! reads inc) (apply real args))]
            (is (= 1 (:replaces (ws/goal-amendment w 1)))))
          (is (<= @reads (* 2 n))
              (str "each entry is read a bounded number of times, not once per citation path — "
                   @reads " reads for " n " entries")))))))

(deftest a-goal-amended-before-anything-was-built-on-it-owes-nothing
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (ws/append-entry! :brian id {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian id {:kind :intent}
                          (pr-str (assoc an-intent :supersedes {:seq 1 :why "sharper"})))
        (is (nil? (ws/goal-amendment (ws/read-ws :brian id) 2)))))))

(deftest a-design-may-not-cite-a-triage-entry-as-its-intent
  ;; A goal is one kind on every edge — citation, rooting and amendment — so a goal that
  ;; can be stated can always be amended rather than only abandoned.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :triage} (pr-str a-triage))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"not an :intent entry"
             (ws/append-entry! :brian (:id w) {:kind :design}
                               (pr-str (design-citing 2 3)))))))))

(deftest a-design-citing-an-entry-that-states-no-intent-is-refused
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :blocker}
                          (pr-str {:format :blocker :summary "s" :needs "n?" :after "The work resumes once you answer."}))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"not an :intent entry"
             (ws/append-entry! :brian (:id w) {:kind :design}
                               (pr-str (design-citing 2 3)))))
        (is (= 3 (count (:entries (ws/read-ws :brian (:id w)))))
            "refused before anything is written")))))

(deftest a-design-citing-an-intent-that-does-not-exist-is-refused
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"not an :intent entry"
             (ws/append-entry! :brian (:id w) {:kind :design}
                               (pr-str (design-citing 2 9)))))))))

(defn- phased-design-citing
  "A two-phase design on baseline `n`, with a seam that `phase` closes. Same
   shape as design-citing, one axis over: the ledger has to check a claim inside
   the record against another field of it, which Malli cannot express."
  [n phase]
  {:format     :design :strata []
   :summary    "The address moves to its own column."
   :shape      "Two writers during the migration; one reader throughout."
   :model      {:elements [{:id "address-column" :sort :module
                            :hides "which column holds an order's address"
                            :interface "an order's address"}]
                :claims   [{:id "no-unmaintained-read" :about ["address-column"]
                            :statement "no request reads a column no writer maintains"
                            :falsified-by "a request reading the new column before both writers maintain it"
                            :evidence {:by :round}}]}
   :holds      {"no-unmaintained-read" :always}
   :standing   {:relation :conforms}
   :intent     {:seq 1}
   :baseline   {:seq n :relation :within}
   :phases     [{:claim     "both writers maintain the new column"
                 :habitable "nothing reads the new column yet"
                 :exit      {:kind :observation :criterion "discrepancy counter flat at zero for 7 days"}
                 :undo      {:how :revert :by "stop dual-writing"}}
                {:claim     "the old column is dropped"
                 :habitable "one writer, one reader — the end state"
                 :exit      {:kind :completion :criterion "nothing follows"}
                 :undo      {:how :none :why "the data is gone"}}]
   :seams      [{:what "the old column is still written through phase 1"
                 :visible-how "both writers sit side by side in one namespace"
                 :closed-by :phase :phase phase}]
   :effort     :L})

(deftest a-seam-may-name-a-phase-that-is-in-the-plan
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :design}
                          (pr-str (phased-design-citing 2 "the old column is dropped")))
        (is (= 2 (count (:phases (ws/latest-entry :brian (:id w) :design)))))))))

(deftest a-seam-naming-a-phase-that-is-not-in-the-plan-is-refused
  ;; A seam pointing at a phantom phase reads downstream exactly like one
  ;; pointing at a real phase — the seam looks scheduled for closure when
  ;; nothing schedules it. Same failure as a dangling :baseline :seq.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/append-entry! :brian (:id w) {:kind :design}
                                       (pr-str (phased-design-citing 2 "some later phase")))))
        (is (= 2 (count (:entries (ws/read-ws :brian (:id w)))))
            "refused before anything is written — only the baseline is on the ledger")))))

(deftest a-seam-cannot-promise-a-phase-on-a-record-with-no-phase-plan
  ;; The rule the schema deliberately does not encode: with no plan there is
  ;; nothing for the claim to match, so the promise is refused rather than left
  ;; standing as a closure nobody scheduled.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/append-entry! :brian (:id w) {:kind :design}
                                       (pr-str (-> (phased-design-citing 2 "the old column is dropped")
                                                   (dissoc :phases :holds))))))))))

(deftest a-legacy-design-entry-on-disk-still-reads-back
  ;; The migration case, at the level that matters: a record written before
  ;; :baseline existed is still there, and latest-entry must not quietly stop
  ;; seeing it. It validates on read and swallows the failure, so the symptom of
  ;; getting this wrong is not an error — it is the design silently going absent.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            old {:format     :design
                 :summary    "Round on the total."
                 :shape      "One rounding boundary at the aggregate."
                 :invariants ["a total is rounded exactly once"]
                 :standing   {:relation :conforms}
                 :assumes    [{:about "totals are per-item" :read ["src/order/calc.clj"]}]
                 :effort     :M}]
        ;; planted: append-entry! would refuse it now, which is the point
        (history/append-past-the-refusal! :brian (:id w) :design old "2026-01-01T00:00:00Z")
        (is (= old (dissoc (ws/latest-entry :brian (:id w) :design) :seq :at))
            "the pre-baseline record is still readable, :assumes and all")))))

;; ── Following a citation ───────────────────────────────────────────────────

(deftest entry-at-seq-follows-the-citation-not-the-latest
  ;; A workstream may baseline twice. The design was judged against ONE of them,
  ;; and handing a later baseline to the review would check the change against a
  ;; yardstick its author never saw.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :baseline}
                          (pr-str (assoc a-baseline :area "a second, wider baseline")))
        (is (= "order totalling" (:area (ws/entry-at-seq :brian (:id w) 2))))
        (is (= "a second, wider baseline" (:area (ws/entry-at-seq :brian (:id w) 3))))
        (is (= "a second, wider baseline" (:area (ws/latest-entry :brian (:id w) :baseline)))
            "latest and cited genuinely differ here — which is why the reader
             following a :seq cannot be latest-entry")
        (is (nil? (ws/entry-at-seq :brian (:id w) 9))
            "a reader following a citation must find nothing without crashing")))))

;; ── The edges standing walks ───────────────────────────────────────────────

(deftest every-edge-standing-walks-must-resolve
  ;; A :seq pointing at nothing reads downstream exactly like one pointing at a
  ;; real record, so a retracted premise reached through a dangling edge would
  ;; answer "no retraction found" rather than "this edge is broken".
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            id  (:id w)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))]
        (add :intent an-intent)                                       ; seq 1
        (add :baseline a-baseline)                                    ; seq 2
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Retraction cites entry 99"
             (add :retraction {:format :retraction :retracts {:seq 99}
                               :because "b" :evidence ["src/a.clj:1"]}))
            "a retraction naming no entry")
        (is (some? (add :retraction {:format :retraction :retracts {:seq 2}
                                     :because "b" :evidence ["src/a.clj:1"]}))
            "and one naming a real baseline is fine")                 ; seq 3
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Clearance cites entry 2, which is a :baseline"
             (ws/append-entry-at! :brian id 3 {:kind :design-cleared}
                                  (pr-str {:format :design-cleared :design {:seq 2}})))
            "a clearance must name a design, and the refusal says what it found")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Baseline :supersedes cites entry 3"
             (add :baseline (assoc a-baseline :supersedes {:seq 3 :why "corrected"})))
            "a baseline correcting a retraction is not a correction")
        (is (some? (add :baseline (assoc a-baseline :supersedes {:seq 2 :why "corrected"})))
            "a baseline correcting a baseline is")))))

(deftest only-a-kind-something-supersedes-may-be-retracted
  ;; A retraction is answered by a later record superseding what it named, and
  ;; nothing supersedes a triage — so retracting one would hold the workstream
  ;; at the retraction with no append that could ever release it.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            id  (:id w)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} %2) (ws/append-entry! :brian id {:kind %1} %2))
            r   #(pr-str {:format :retraction :retracts {:seq %}
                          :because "b" :evidence ["src/a.clj:1"]})]
        (add :triage (pr-str a-triage))                               ; seq 1
        (add :intent (pr-str an-intent))                              ; seq 2
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"entry 1, a :triage, which nothing can supersede"
             (add :retraction (r 1)))
            "a triage is refused, and the refusal says why")
        (is (some? (add :retraction (r 2)))
            "an intent is retractable, because an intent can supersede it")))))

(deftest a-citation-standing-never-reads-is-left-alone
  ;; Validating every number in the ledger is a different change, and one the
  ;; design turned down: :blocker-seq is not an edge standing follows.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (is (some? (ws/append-entry!
                    :brian (:id w) {:kind :blocker-answered}
                    (pr-str {:format :blocker-answered :blocker-seq 99
                             :letter "a" :label "go ahead"
                             :summary "the option the human picked"}))))))))

;; ── Concurrent appends ──────────────────────────────────────────────────────

(deftest concurrent-appends-each-take-their-own-sequence-number
  ;; The failure this guards is a LOST UPDATE, not a torn write. Two writers read
  ;; the same ledger and both take the next :seq — the second over the first. One
  ;; append vanishes and the ledger looks consistent afterwards, which is what
  ;; makes it worth a test: nothing downstream can notice.
  ;;
  ;; Threads rather than processes, deliberately. A file lock is held PER JVM, so
  ;; threads are the half it does not cover on its own — without the interned
  ;; monitor beside it the second thread raises OverlappingFileLockException
  ;; instead of queueing.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [id  (:id (ws/create! :brian {:external-refs []}))
              n   12
              res (->> (range n)
                       (mapv (fn [i]
                               (future
                                 (try (ws/append-entry! :brian id
                                                        {:kind (keyword (str "note" i))}
                                                        (str "body " i))
                                      (catch Throwable t (str "THREW " (ex-message t)))))))
                       (mapv deref))
              w   (ws/read-ws :brian id)]
          (is (empty? (filter string? (filter #(str/starts-with? (str %) "THREW") res)))
              "no writer was refused")
          (is (= n (count (:entries w))))
          (is (= n (count (distinct (map :seq (:entries w)))))
              "every append took its own sequence number")
          (is (= (set (range 1 (inc n))) (set (map :seq (:entries w))))
              "the sequence is dense — no number skipped, none reused")
          (is (= (set (map #(str "body " %) (range n)))
                 (set (map #(ws/entry-text w (:seq %)) (:entries w))))
              "one entry per append, none written over")
          (is (= (set (map #(keyword (str "note" %)) (range n)))
                 (set (map :kind (:entries w))))
              "every writer's own payload survived")))
      (finally (fs/delete-tree tmp)))))

(deftest only-one-answer-to-the-same-question-is-appended
  ;; What append-entry-at! exists for. A decision names the ledger position it
  ;; was read at; if the check and the write are two operations, two clicks
  ;; answering the SAME question both read the same latest, both find it
  ;; current, and both append. Serialising the writes does not help — what needs
  ;; protecting is not the file but the claim that this answer was given to this
  ;; question.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [id (:id (ws/create! :brian {:external-refs []}))
              _  (ws/append-entry! :brian id {:kind :note} "the question")
              n  8
              ;; every writer answers position 1, which is genuinely current
              res (->> (range n)
                       (mapv (fn [i]
                               (future
                                 (ws/append-entry-at! :brian id 1
                                                      {:kind (keyword (str "note" i))}
                                                      (str "answer " i)))))
                       (mapv deref))
              won (remove map? res)
              w   (ws/read-ws :brian id)]
          (is (= 1 (count won))
              "exactly one answer to position 1 is appended, however many raced")
          (is (= (dec n) (count (filter #(= :stale (:refused %)) res)))
              "every other is refused as stale rather than silently dropped")
          (is (= 2 (count (:entries w)))
              "the question and one answer — no second answer landed")))
      (finally (fs/delete-tree tmp)))))

(deftest an-answer-with-no-position-is-refused-rather-than-guessed
  ;; nil means the caller did not thread the reading position through. Treating
  ;; it as "don't care" would append a decision against whatever the ledger holds
  ;; now, which is the failure the position exists to prevent — so it fails
  ;; closed. This is the shape the web approve path got wrong for real: a nil
  ;; position that reached a resolver.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [id (:id (ws/create! :brian {:external-refs []}))]
          (ws/append-entry! :brian id {:kind :note} "a")
          (is (= :stale (:refused (ws/append-entry-at! :brian id nil {:kind :note} "b"))))
          (is (= :stale (:refused (ws/append-entry-at! :brian id 99 {:kind :note} "b")))
              "a position past the end is stale too, not an error")
          (is (= 1 (count (:entries (ws/read-ws :brian id))))
              "neither refusal wrote anything")))
      (finally (fs/delete-tree tmp)))))

(deftest an-append-identified-by-what-it-records-happens-once
  ;; An append whose reply was lost left a record its writer never learned of, and retrying the
  ;; same append wrote a second copy beside it.
  (with-tmp
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            landed (fn [pr] {:format :merged :pr pr :url (str "https://x/" pr) :title "t"})
            once   (fn [pr] (ws/append-entry-once! :brian id {:kind :merged} (pr-str (landed pr))
                                                   #(= pr (:pr %))))]
        (is (contains? (once "o/r#1") :appended) "nothing matches, so it appends")
        (is (contains? (once "o/r#1") :existing) "a match, so it writes nothing")
        (is (= 1 (count (:entries (ws/read-ws :brian id)))))
        (let [real client/command!]
          (with-redefs [client/command! (fn [k key c]
                                          (let [o (real k key c)]
                                            (if (= :append-entry (:command c))
                                              (throw (ex-info "connection reset" {}))
                                              o)))]
            (is (thrown? Exception (once "o/r#2")) "the reply is lost after the core committed")))
        (is (contains? (once "o/r#2") :existing) "the committed append is read, not written again")
        (is (= [1 2] (mapv :seq (:entries (ws/read-ws :brian id)))))
        (is (= "o/r#2" (:pr (ws/latest-entry :brian id :merged))))))))

(deftest an-entry-that-cannot-be-read-is-not-taken-for-another
  (with-tmp
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            landed (fn [pr] (pr-str {:format :merged :pr pr :url (str "https://x/" pr) :title "t"}))
            once   (fn [pr] (ws/append-entry-once! :brian id {:kind :merged} (landed pr) #(= pr (:pr %))))
            forget #(run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])]
        (ws/append-entry! :brian id {:kind :merged} (landed "o/r#1"))
        (doseq [[how reply] [["the core answers an error" {:error {:message "a blob the log names is not held"} :entries {}}]
                             ["the core does not answer" {:unavailable {:message "no core" :socket "s"}}]]]
          (testing how
            (forget)
            (with-redefs [client/entry-contents (constantly reply)]
              (is (thrown? clojure.lang.ExceptionInfo (once "o/r#1")) "the same entry")
              (is (thrown? clojure.lang.ExceptionInfo (once "o/r#2")) "or one that may be another"))
            (is (= 1 (count (:entries (ws/read-ws :brian id)))) "nothing is appended")))
        (testing "and the refusal names the entry"
          (forget)
          (with-redefs [client/entry-contents (constantly {:entries {}})]
            (is (= {:reason :entry-unread :project :brian :ws-id id :seq 1 :kind :merged}
                   (try (once "o/r#1") (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
        (forget)
        (is (= {:existing 1} (once "o/r#1")) "read again, it is found")))))

(deftest the-entry-refused-is-the-one-that-could-not-be-read
  ;; The core builds a reply whole: one content lost fails the request that asks for it, whatever
  ;; else the request asks for.
  (with-tmp
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            landed (fn [n] (pr-str {:format :merged :pr (str "o/r#" n) :url (str "https://x/" n) :title "t"}))
            real   client/entry-contents
            asked  (atom [])
            losing (fn [reply f]
                     (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
                     (reset! asked [])
                     (with-redefs [client/entry-contents (fn [k seqs]
                                                           (swap! asked conj (vec seqs))
                                                           (if (some #{3} seqs) reply (real k seqs)))]
                       (try (f) (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e))))))
            w      (do (doseq [n [1 2 3 4]] (ws/append-entry! :brian id {:kind :merged} (landed n)))
                       (ws/read-ws :brian id))]
        (doseq [[how reply] [["an error" {:error {:message "a blob the log names is not held"} :entries {}}]
                             ["no reply" {:unavailable {:message "no reply" :socket "s"}}]]]
          (testing how
            (is (= [:entry-unread 3 :merged] (losing reply #(entry/every-of w :merged))))
            (is (= [:entry-unread 3 :merged]
                   (losing reply #(binding [entry/*deciding* true] (entry/parsed-of w :merged)))))
            (is (= [:entry-unread 3 :merged]
                   (losing reply #(ws/append-entry-once! :brian id {:kind :merged} (landed 5) (constantly false)))))
            (is (= [1 2 4] (losing reply #(mapv :seq (entry/parsed-of w :merged))))
                "and the others read as they are")))
        (is (= 4 (count (:entries (ws/read-ws :brian id)))) "nothing is appended")
        (testing "with none lost, a kind is still read in one request"
          (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
          (reset! asked [])
          (with-redefs [client/entry-contents (fn [k seqs] (swap! asked conj (vec seqs)) (real k seqs))]
            (is (= 4 (count (entry/every-of w :merged)))))
          (is (= [[1 2 3 4]] @asked)))))))

(deftest whoever-appends-what-is-not-there-yet-refuses-an-entry-it-cannot-read
  (with-tmp
    (fn [_]
      (let [mint     #(:id (ws/create! :brian {:external-refs []}))
            add!     (fn [id kind body] (ws/append-entry! :brian id {:kind kind} (pr-str (assoc body :format kind))))
            entries  #(mapv :kind (:entries (ws/read-ws :brian %)))
            refused  (fn [id f]
                       (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
                       (let [before (entries id)
                             data   (with-redefs [client/entry-contents (constantly {:entries {}})]
                                      (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
                         (is (= before (entries id)) "nothing is appended")
                         ((juxt :reason :seq :kind) data)))
            answered {:blocker-seq 1 :summary "yes"}]
        (testing "a stage nido chose already"
          (let [id (mint)]
            (ws/advance-stage! :brian id :triage)
            (is (= [:entry-unread 1 :stage-set] (refused id #(ws/advance-stage! :brian id :triage))))
            (is (= [:entry-unread 1 :stage-set] (refused id #(ws/reopen! :brian id :triage))))))
        (testing "a person's start, which is made once while it holds"
          (let [id     (mint)
                start! #(ws/advance-stage! :brian id :in-progress :person)]
            (start!)
            (is (= [:entry-unread 1 :stage-set] (refused id start!)))
            (start!)
            (is (= [:stage-set] (entries id)) "whatever its caller could not read, it reads here")
            (ws/advance-stage! :brian id :ready :person)
            (start!)
            (is (= 3 (count (entries id))) "one another choice replaced is made anew")
            (testing "and one work moved past, which no longer says where the work is"
              (add! id :blocker {:summary "Two ways are open." :needs "Which one?" :after "It is built that way."})
              (is (= :in-progress (:stage (ws/newest-choice (ws/read-ws :brian id)))))
              (start!)
              (start!)
              (is (= [:blocker :stage-set] (subvec (entries id) 3)) "recorded, once")
              (is (= {:stage :in-progress :by :person} (peek (choices id)))))))
        (testing "a dismissal, which leaves the core as it was too"
          (let [id (mint)]
            (ws/close! :brian id :dismissed)
            (is (= [:entry-unread 1 :closed] (refused id #(ws/dismiss! :brian id))))
            (ws/reopen! :brian id :triaging)
            (is (= [:entry-unread 2 :reopened] (refused id #(ws/restore! :brian id))))))
        (testing "a blocker's answer, whatever its caller read"
          (let [id (mint)]
            (ws/append-entry! :brian id {:kind :note} "a note")
            (add! id :blocker-answered answered)
            (is (= [:entry-unread 2 :blocker-answered] (refused id #(add! id :blocker-answered answered))))))
        (testing "an acceptance"
          (let [id (mint)]
            (add! id :triage-accepted {})
            (is (= [:entry-unread 1 :triage-accepted] (refused id #(add! id :triage-accepted {}))))))
        (testing "a drain's exit observed, against the same census of the same opening"
          (let [id       (mint)
                observe! (fn [census] (ws/appending-drain! :brian id (fn [{:keys [append!]}]
                                                                       (append! {:format :exit-observed :census census :by :person}))))
                said     (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e)))))]
            (ws/append-entry! :brian id {:kind :note} "a note")
            (observe! 1)
            (is (= [:entry-unread 2 :exit-observed] (refused id #(observe! 1))))
            (is (= [:entry-already-said 2 :exit-observed] (said #(observe! 1))))
            (ws/reopen! :brian id :triaging)
            (is (nil? (said #(observe! 1))) "observed anew once reopened")))
        (testing "one its caller could not read and the append can"
          (let [id   (mint)
                said (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e)))))]
            (dotimes [_ 2] (ws/append-entry! :brian id {:kind :note} "a note"))
            (add! id :blocker-answered answered)
            (add! id :triage-accepted {})
            (is (= [:entry-already-said 3 :blocker-answered] (said #(add! id :blocker-answered answered))))
            (is (= [:entry-already-said 4 :triage-accepted] (said #(add! id :triage-accepted {}))))
            (is (= 4 (count (entries id))) "nothing is appended")
            (is (nil? (said #(add! id :blocker-answered (assoc answered :blocker-seq 2)))) "another blocker's answer is")
            (ws/close! :brian id :dismissed)
            (ws/reopen! :brian id :triaging)
            (is (nil? (said #(add! id :triage-accepted {}))) "and an acceptance after a restored dismissal")))
        (testing "what an append made under one lock was decided from"
          (let [id (mint)]
            (add! id :merged {:pr "o/r#1" :url "https://x/1" :title "t"})
            (is (= [:entry-unread 1 :merged]
                   (refused id #(ws/appending! :brian id
                                               (fn [{:keys [append!]}]
                                                 (when (empty? (ws/entries-of :brian id :merged))
                                                   (append! {:kind :note} "again")))))))))
        (testing "while a reader is still answered without it"
          (let [id (mint)]
            (add! id :triage-accepted {})
            (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
            (with-redefs [client/entry-contents (constantly {:entries {}})]
              (is (= [] (ws/entries-of :brian id :triage-accepted))))))))))

;; A dispatch cut off after its commit is made again under the same write key: were its append refused
;; for what it appended itself, what follows from it — a grant, a drive, a drain's close — would never be done.
(deftest an-append-made-again-under-its-write-key-is-answered-as-it-was-the-first-time
  (with-tmp
    (fn [_]
      (let [entries #(mapv :kind (:entries (ws/read-ws :brian %)))
            add!    (fn [id kind body] (ws/append-entry! :brian id {:kind kind} (pr-str (assoc body :format kind))))
            said    (fn [f] (try (f) (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e)))))]
        (doseq [[kind append!]
                {:blocker-answered #(add! % :blocker-answered {:blocker-seq 1 :summary "yes"})
                 :triage-accepted  #(add! % :triage-accepted {})
                 :exit-observed    #(ws/appending-drain! :brian % (fn [{:keys [append!]}]
                                                                    (append! {:format :exit-observed :census 1 :by :nido})))}]
          (testing (name kind)
            (let [id       (:id (ws/create! :brian {:external-refs []}))
                  refusals (atom {})
                  store    {:refusals (fn [k] (get @refusals k)) :refused! (fn [k] (swap! refusals update k (fnil inc 0)))}
                  dispatch (fn [event] (said #(ws/with-write-key event store (fn [] (append! id)))))
                  real     client/command!]
              (ws/append-entry! :brian id {:kind :note} "a note")
              (with-redefs [client/command! (fn [k key c & more]
                                              (apply real k key c more)
                                              (throw (ex-info "the answer is lost" {})))]
                (is (thrown-with-msg? Exception #"the answer is lost"
                                      (ws/with-write-key "event/1" store #(append! id)))))
              (is (= [:note kind] (entries id)) "committed all the same")
              (is (= 2 (dispatch "event/1")) "made again, it is answered the seq it was committed at")
              (ws/append-entry! :brian id {:kind :note} "what follows")
              (is (= 2 (dispatch "event/1")) "and when more was recorded since")
              (is (= [:entry-already-said 2 kind] (dispatch "event/2")) "another event's is refused")
              (is (= [:entry-already-said 2 kind] (dispatch "event/2")) "however often it is made")
              (is (= [:entry-already-said 2 kind] (said #(append! id))) "and one made under no key")
              (is (= [:note kind :note] (entries id)) "none is appended twice"))))))))

;; What is read under the append lock decides an append, whichever verb took it.
(deftest a-target-is-not-chosen-from-an-entry-that-could-not-be-read
  (with-tmp
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            kept   (atom {})
            store  {:refusals (constantly 0) :refused! (constantly nil)
                    :choice   (fn [t k] (get @kept [t k])) :choose! (fn [t k ids] (swap! kept assoc [t k] ids))}
            choose #(ws/chosen-targets id :landing-outcome
                                       (fn [] (map :pr (ws/entries-of :brian id :merged))))
            blind  (fn [f]
                     (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
                     (with-redefs [client/entry-contents (constantly {:entries {}})]
                       (try (f) (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e))))))]
        (ws/append-entry! :brian id {:kind :merged} (pr-str {:format :merged :pr "o/r#1" :url "https://x/1" :title "t"}))
        (is (= [:entry-unread 1 :merged] (blind #(ws/with-write-key "event/1" store choose))))
        (is (= {} @kept) "nothing is kept to act on")
        (is (= ["o/r#1"] (ws/with-write-key "event/1" store choose)))
        (is (= [:entry-unread 1 :merged]
               (blind #(ws/holding-ledger :brian id (fn [w] (count (entry/parsed-of w :merged)))))))))))

(deftest a-persons-entry-is-appended-as-their-input
  (with-tmp
    (fn [_]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            real client/command!
            sent (atom [])
            input? (fn [act!]
                     (reset! sent [])
                     (with-redefs [client/command! (fn [k key c & [opts]] (swap! sent conj (boolean (:input? opts))) (real k key c))]
                       (act!))
                     @sent)]
        (is (= [true] (input? #(ws/append-entry! :brian id {:kind :activated} (pr-str {:format :activated :by :person})))))
        (is (= [true] (input? #(ws/append-entry! :brian id {:kind :landing} (pr-str {:format :landing :step :renewed})))))
        (is (= [true] (input? #(ws/append-entry! :brian id {:kind :triage-accepted} (pr-str {:format :triage-accepted})))))
        (is (= [true] (input? #(ws/append-entry! :brian id {:kind :findings}
                                                 (pr-str {:format :findings :round 1
                                                          :items [{:id "f1" :severity :tweak :summary "The date wraps"}]})))))
        (is (= [false] (input? #(ws/append-entry! :brian id {:kind :note} "read the code")))
            "what an agent writes waits its turn")
        (testing "a finding's resolution is theirs when its writer says so, which its row leaves out"
          (let [done (pr-str {:format :findings-resolved :round 1 :items ["f1"] :by "#812"})]
            (is (= [false] (input? #(ws/append-entry! :brian id {:kind :findings-resolved} done))))
            (is (= [true] (input? #(ws/append-entry! :brian id {:kind :findings-resolved :person? true} done))))
            (is (not (contains? (peek (vec (:entries (ws/read-ws :brian id)))) :person?)))
            (is (= [true] (input? #(ws/append-entry-at! :brian id (ws/latest-seq :brian id)
                                                        {:kind :findings-resolved :person? true} done))))
            (is (not (contains? (peek (vec (:entries (ws/read-ws :brian id)))) :person?)))))
        (testing "what they decide on a drain or an Establish workstream is theirs; its coordinator's is not"
          (let [drain!     (fn [e] #(ws/appending-drain! :brian id (fn [{:keys [append!]}] (append! e))))
                establish! (fn [e] #(ws/appending-establish! :brian id (fn [{:keys [append!]}] (append! e))))]
            (is (= [true] (input? (drain! {:format :recipe-rejected :proposal 1 :reason "Too broad" :by :person}))))
            (is (= [true] (input? (drain! {:format :autonomy-revoked :by :person}))))
            (is (= [false] (input? (drain! {:format :slice-withdrawn :plan 1 :why "Superseded" :by :coordinator}))))
            (is (= [true] (input? (establish! {:format :establish-rejected :proposal 1 :reason "Not it" :by :person}))))))
        (testing "a re-cut is theirs when stamped as written by them"
          (let [recut! (fn [by] #(ws/append-stamped! :brian id {:format :recut :by by :ids ["agg"] :why "split it"}))]
            (is (= [false] (input? (recut! {:as :session :session "s"}))))
            (is (= [true] (input? (recut! {:as :person}))))))
        (testing "a stage choice, a close or a reopen is theirs when it says so"
          (is (= [true] (input? #(ws/close! :brian id :done nil :person))))
          (is (= [true] (input? #(ws/reopen! :brian id :triaging :person))))
          (is (= [false] (input? #(ws/close! :brian id :dropped nil :nido)))))))))

(defn- decide!
  "A decision round's record on the design at `n`, recommending `recommend`."
  ([id n] (decide! id n :proceed))
  ([id n recommend]
   (ws/append-entry! :brian id {:kind :design-decision}
                     (pr-str (cond-> {:format :design-decision :recommend recommend
                                      :design-seq n :reason "r" :asks "worth it?"
                                      :checks [{:check :relation-honest :status :held
                                                :note "n"}]}
                               (not= :proceed recommend)
                               (assoc :findings [{:cites ["decomposable"]
                                                  :claim "the cut does not hold"}]))))))

(defn- clear!
  "A clearance of the design at `n`, through the only writer that takes one and
   at the position it compares.

   The record stores no position of its own: the append succeeds only while the
   reading's position is still the ledger's latest, so the entry's own place in
   the ledger IS the snapshot it was written against."
  [id n]
  (let [at (count (:entries (ws/read-ws :brian id)))]
    (ws/append-entry-at! :brian id at {:kind :design-cleared}
                         (pr-str {:format :design-cleared :design {:seq n}}))))

(deftest a-clearance-short-of-a-premise-still-admits-the-round-that-confirms-it
  ;; clearance-needs-confirmed-premises: a design cleared before its premises were checked is owed
  ;; a round, and the boundary must take that round's decision.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                         ; 1, 2
        (ws/append-entry! :brian id {:kind :design}                                ; 3
                          (pr-str (assoc (design-citing 2) :summary "Round on the total, as [c1] allows.")))
        (decide! id 3)                                                             ; 4
        (clear! id 3)                                                              ; 5
        (is (int? (decide! id 3)) "a clearance recording no premise confirmed nothing")))))

;; ── Implementing what nothing cleared ───────────────────────────────────────

(def ^:private an-implementation
  {:format    :implementation-completed
   :summary   "Rounded the total at the aggregate."
   :artifacts [{:kind :commit :ref "abc1234"}]})

(deftest a-trail-record-names-the-design-it-was-made-under
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                     ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"must name the design it was made under"
             (ws/append-entry! :brian id {:kind :implementation-completed}
                               (pr-str an-implementation)))
            "append order is not evidence once a design exists")
        (ws/append-entry! :brian id {:kind :implementation-completed}
                          (pr-str (assoc an-implementation :design {:seq 3})))
        (is (= 3 (:under (last (:entries (ws/read-ws :brian id)))))
            "and the citation is mirrored onto the index, so the re-entry clamp
             reads it without parsing every trail entry")))))

(deftest a-trail-record-after-deactivation-cites-nothing
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (ws/activate! :brian id nil)
        (ws/deactivate! :brian id nil)
        (ws/append-entry! :brian id {:kind :implementation-completed} (pr-str an-implementation))
        (is (= :implementation-completed (:kind (last (:entries (ws/read-ws :brian id)))))
            "work done after the recipe was taken off was made under no design")))))

(deftest a-trail-record-on-a-workstream-with-no-design-cites-nothing
  ;; The refusal `reentry/generation` already makes, at the boundary: work done
  ;; before any design exists cannot be attributed to one, and demanding a
  ;; citation there would be inventing a generation to blame.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (is (some? (ws/append-entry! :brian (:id w) {:kind :implementation-completed}
                                     (pr-str an-implementation))))
        (is (nil? (:under (last (:entries (ws/read-ws :brian (:id w)))))))))))

(deftest a-supplied-citation-must-resolve-even-where-none-is-required
  ;; Only the REQUIREMENT is conditional on the ledger. A citation naming nothing
  ;; would be stored as `:under`, and the moment a real design is written
  ;; `trail-standing`'s `>=` reads it as work done under that design.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Implementation-completed :design cites entry 999, which is not on this workstream"
             (ws/append-entry! :brian (:id w) {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 999})))))
        (is (empty? (:entries (ws/read-ws :brian (:id w))))
            "refused before anything is written")))))

(deftest every-trail-kind-records-on-a-ledger-that-holds-a-design
  ;; Every trail writer cites the design its work named, and `holds-design?` is
  ;; only the presence check that says a citation was owed — never a citation
  ;; source. An append that throws once a design exists would cost each writer
  ;; its event — the merge poller's for good, since it marks the PR seen
  ;; afterwards. :pr-opened goes through its real writer, `add-ref!`, citing what
  ;; its publisher names.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                     ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (is (ws/holds-design? (ws/read-ws :brian id)))
        (ws/append-entry! :brian id {:kind :implementation-completed}
                          (pr-str (assoc an-implementation :design {:seq 3})))
        (ws/append-entry! :brian id {:kind :review}
                          (pr-str {:format :fabric-review :status :converged :base "main" :rounds 1 :at-stake [] :live [] :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0 :design {:seq 3}}))
        (ws/add-ref! :brian id {:adapter :github :id "o/r#1"
                                :url "https://gh/1" :title "Round the total"}
                     {:design 3})
        (ws/append-entry! :brian id {:kind :merged}
                          (pr-str {:format :merged :pr "o/r#1" :url "https://gh/1"
                                   :title "Round the total" :merged-at "2026-09-11T10:00:00Z"
                                   :design {:seq 3}}))
        (is (= {:implementation-completed 3 :review 3 :pr-opened 3 :merged 3}
               (into {} (keep #(when (:under %) [(:kind %) (:under %)]))
                     (:entries (ws/read-ws :brian id)))))))))

(deftest a-pr-cites-the-design-its-work-was-done-under-not-the-newest
  ;; D1's work, published after D2 was appended. D2 is the newest design, and
  ;; citing it would record D1's work as published under D2 — and, once the
  ;; merge poller copies the citation, as shipped under it.
  (with-tmp
    (fn [_]
      (let [pr     {:adapter :github :id "o/r#1" :url "https://gh/1" :title "Round the total"}
            d1-d2! (fn [impl]
                     (let [w  (ws/create! :brian {:external-refs []})
                           id (:id w)]
                       (seed-baseline! w)                                                      ; 1, 2
                       (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3 — D1
                       (decide! id 3)
                       (clear! id 3)
                       (when impl
                         (ws/append-entry! :brian id {:kind :implementation-completed} (pr-str impl)))
                       (ws/append-entry! :brian id {:kind :design}                             ; D2
                                         (pr-str (assoc (design-citing 2)
                                                        :supersedes {:seq 3 :why "the shape could not hold"})))
                       id))
            opened (fn [id] (first (filter #(= :pr-opened (:kind %))
                                           (:entries (ws/read-ws :brian id)))))
            named  (d1-d2! nil)
            listed (d1-d2! (assoc an-implementation :design {:seq 3}
                                  :artifacts [{:kind :pr :ref "o/r#1"}]))
            none   (d1-d2! nil)]
        (ws/add-ref! :brian named pr {:design 3})
        (is (= 3 (:under (opened named))) "the design its publisher names")
        (ws/add-ref! :brian listed pr)
        (is (= 3 (:under (opened listed))) "the design the implementation listing it names")
        (ws/add-ref! :brian none pr)
        (is (nil? (opened none)) "nothing names one, so the event is skipped, not guessed")
        (is (= [pr] (:external-refs (ws/read-ws :brian none)))
            "and the ref the merge poller correlates on is stamped regardless")))))

;; The record listing the PR names the design its mark is compared by: unread, an older record's design,
;; already marked, would answer for it, and the PR go unmarked with nobody told.
(deftest a-pr-whose-implementation-record-cannot-be-read-is-not-marked-and-the-entry-is-named
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs []})
            id    (:id w)
            pr    (fn [n] {:adapter :github :id (str "o/r#" n) :url (str "https://gh/" n) :title "Round the total"})
            built (fn [n] (ws/append-entry! :brian id {:kind :implementation-completed}
                                            (pr-str (assoc an-implementation :design {:seq 3}
                                                           :artifacts [{:kind :pr :ref (str "o/r#" n)}]))))
            marks #(count (filter (comp #{:pr-opened} :kind) (:entries (ws/read-ws :brian id))))]
        (seed-baseline! w)                                                      ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)
        (clear! id 3)
        (let [lost (built 1)
              real client/entry-contents
              err  (java.io.StringWriter.)]
          (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
          (with-redefs [client/entry-contents (fn [k seqs] (if (some #{lost} seqs)
                                                             {:error {:message "a blob the log names is not held"} :entries {}}
                                                             (real k seqs)))]
            (binding [*err* (java.io.PrintWriter. err true)]
              (ws/add-ref! :brian id (pr 1))))
          (is (zero? (marks)) "nothing is recorded")
          (is (str/includes? (str err) (str "Entry " lost " of " id)) "and the entry is named")
          (is (= [(pr 1)] (:external-refs (ws/read-ws :brian id))) "the ref is stamped all the same")
          (built 2)
          (ws/add-ref! :brian id (pr 2))
          (is (= 1 (marks)) "read again, the PR is marked"))))))

;; An unread record keeps a PR unmarked only while it leaves the PR's design unknown.
(deftest an-unread-implementation-record-costs-no-mark-another-record-settles
  (with-tmp
    (fn [_]
      (let [pr     {:adapter :github :id "o/r#1" :url "https://gh/1" :title "Round the total"}
            ;; the implementation records of `under`, oldest first, each made under design :d1 or :d2;
            ;; the one at index `lost` cannot be read, and all but it list the PR
            marked (fn [under lost]
                     (let [w     (ws/create! :brian {:external-refs []})
                           id    (:id w)
                           _     (seed-baseline! w)                                  ; 1, 2
                           _     (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
                           _     (decide! id 3)
                           _     (clear! id 3)
                           built (fn [d i]
                                   (ws/append-entry! :brian id {:kind :implementation-completed}
                                                     (pr-str (assoc an-implementation :design {:seq d}
                                                                    :artifacts [{:kind :pr :ref (if (= i lost) "o/r#9" "o/r#1")}]))))
                           d2    (delay (let [n (inc (ws/latest-seq :brian id))]
                                          (ws/append-entry! :brian id {:kind :design}
                                                            (pr-str (assoc (design-citing 2)
                                                                           :supersedes {:seq 3 :why "the shape could not hold"})))
                                          (decide! id n)
                                          (clear! id n)
                                          n))
                           seqs  (vec (map-indexed (fn [i u] (built (if (= :d1 u) 3 @d2) i)) under))
                           gone  (seqs lost)
                           real  client/entry-contents]
                       (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
                       (with-redefs [client/entry-contents (fn [k seqs] (if (some #{gone} seqs)
                                                                          {:error {:message "a blob the log names is not held"} :entries {}}
                                                                          (real k seqs)))]
                         (binding [*err* (java.io.PrintWriter. (java.io.StringWriter.) true)]
                           (ws/add-ref! :brian id pr)))
                       (mapv #(cond (= 3 (:under %)) :d1 (= @d2 (:under %)) :d2)
                             (filter #(= :pr-opened (:kind %)) (:entries (ws/read-ws :brian id))))))]
        (is (= [:d2] (marked [:d1 :d2] 0)) "a newer readable record answers over an older unread one")
        (is (= [:d1] (marked [:d1 :d1] 1)) "a newer unread one made under the same design changes no answer")
        (is (= [] (marked [:d1 :d2] 1)) "a newer unread one made under another design leaves it unknown")))))

(deftest a-pr-under-a-newer-design-is-a-new-shipment
  ;; An earlier design's PR still open does not swallow the mark of a rebuild
  ;; under a newer one: the trail counts only marks citing the current design,
  ;; so a suppressed mark would leave the workstream owing publication for ever.
  ;; Layers of one design's stack still mark it once.
  (with-tmp
    (fn [_]
      (let [w      (ws/create! :brian {:external-refs []})
            id     (:id w)
            pr     (fn [n] {:adapter :github :id (str "o/r#" n)
                            :url (str "https://gh/" n) :title (str "layer " n)})
            marks  (fn [] (mapv :under (filter #(= :pr-opened (:kind %))
                                               (:entries (ws/read-ws :brian id)))))]
        (seed-baseline! w)                                                      ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3 — D1
        (decide! id 3)
        (clear! id 3)
        (ws/add-ref! :brian id (pr 1) {:design 3})
        (ws/add-ref! :brian id (pr 2) {:design 3})
        (is (= [3] (marks)) "a stack under one design marks its shipment once")
        (let [d2 (inc (ws/latest-seq :brian id))]
          (ws/append-entry! :brian id {:kind :design}                           ; D2
                            (pr-str (assoc (design-citing 2)
                                           :supersedes {:seq 3 :why "the shape could not hold"})))
          (decide! id d2)
          (clear! id d2)
          (ws/add-ref! :brian id (pr 3) {:design d2})
          (is (= [3 d2] (marks))
              "the rebuild's PR, though D1's is still outstanding, is marked under D2")
          (ws/add-ref! :brian id (pr 4) {:design d2})
          (ws/add-ref! :brian id (pr 5) {:design 3})
          (is (= [3 d2] (marks))
              "and later layers of either design's stack add no second mark")
          (is (contains? (:current (reentry/trail-standing (ws/read-ws :brian id) d2)) :pr-opened)
              "so the trail reads the workstream as published under its current design"))))))

(deftest a-trail-record-citing-something-that-is-not-a-design-is-refused
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Implementation-completed :design cites entry 2"
             (ws/append-entry! :brian id {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 2})))))))))

(deftest a-workstream-may-hold-two-units-and-every-record-is-in-one
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)
            add #(do (if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))
                     (count (:entries (ws/read-ws :brian id))))]
        ;; unit A, rooted at 1
        (add :intent an-intent)                                          ; 1
        (add :baseline a-baseline)                                       ; 2
        (add :design (design-citing 2))                                  ; 3
        ;; unit B, rooted at 4 — an independent second goal opens one
        (add :intent (assoc an-intent :goal "a different story"
                            :independent true))     ; 4
        (add :baseline (assoc a-baseline :intent {:seq 4}))              ; 5
        (add :design (assoc (design-citing 5) :intent {:seq 4}))         ; 6
        (let [w (ws/read-ws :brian id)]
          (is (= [1 1 1 4 4 4] (mapv #(ws/unit-of w %) [1 2 3 4 5 6]))
              "every record is in exactly one unit, and the two are told apart
               by the goal each descends from")))))) 

(deftest a-landing-names-a-design-and-belongs-to-no-unit
  ;; Naming a unit's design is not belonging to that unit. `/land` collapses a
  ;; reviewed stack into a SINGLE PR, so one landing may carry work from several
  ;; units — and the arc reports a landing as the workstream's. A walk that
  ;; seated it in the unit its citation reaches would give one record two owners.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                     ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (ws/append-entry! :brian id {:kind :implementation-completed}           ; 6
                          (pr-str (assoc an-implementation :design {:seq 3})))
        (ws/add-ref! :brian id {:adapter :github :id "o/r#1"                    ; 7 — :pr-opened
                                :url "https://gh/1" :title "Round the total"}
                     {:design 3})
        (ws/append-entry! :brian id {:kind :merged}                            ; 8
                          (pr-str {:format :merged :pr "o/r#1" :url "https://gh/1"
                                   :title "Round the total" :merged-at "2026-09-11T10:00:00Z"
                                   :design {:seq 3}}))
        (let [w (ws/read-ws :brian id)]
          (is (= 1 (ws/unit-of w 6))
              "the implementation is the unit's own work")
          (is (= [nil nil] (mapv #(ws/unit-of w %) [7 8]))
              "and neither landing is, though both name the same design"))))))

(deftest a-record-reaching-two-goals-is-refused
  ;; Reaching a root is not reaching exactly one. Every citation resolves, every
  ;; kind is right — and nothing else can see it, because every other check reads
  ;; one citation at a time.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))]
        (add :intent an-intent)                                          ; 1
        (add :baseline a-baseline)                                       ; 2  roots at 1
        (add :intent (assoc an-intent :goal "a different story"
                            :independent true))     ; 3  roots at 3
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"reaches 2 goals"
             (add :design (assoc (design-citing 2) :intent {:seq 3})))
            "a design over one unit's survey serving another unit's goal
             belongs to neither")))))

(defn- amended-mid-design!
  "A ledger holding what a goal amendment looked like before an intent could
   cite what it replaces: goal 1 with its design at 3, a bare second goal at 4,
   and a design at 5 serving goal 4 while superseding 3 — so it reaches both.

   Entries 4 and 5 are written by hand: the append boundary refuses both, and
   live ledgers hold them anyway. Returns the workstream id."
  []
  (let [w    (ws/create! :brian {:external-refs []})
        id   (:id w)]
    (seed-baseline! w)                                                         ; 1, 2
    (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))    ; 3
    (history/append-past-the-refusal! :brian id :intent                       ; 4
                                      (assoc an-intent :goal "Totals match the invoice, in cents.")
                                      "2026-09-11T16:25:00Z")
    (history/append-past-the-refusal! :brian id :design                       ; 5
                                      (assoc (design-citing 2 4) :supersedes {:seq 3 :why "the goal moved"})
                                      "2026-09-11T16:26:00Z")
    id))

(deftest a-record-may-inherit-the-goals-a-pre-contract-design-reaches
  ;; Everything written against the design at 5 reaches both goals through no
  ;; choice of its own. Refusing it strands that design with no decision, no
  ;; review and no successor — the only record that would unstick it is one
  ;; misstating what the work stands on.
  (with-tmp
    (fn [_]
      (let [id  (amended-mid-design!)
            add #(do (if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))
                     (count (:entries (ws/read-ws :brian id))))]
        (is (some? (ws/entry-at-seq :brian id 5)) "the hand-written design reads back")
        (add :design-decision {:format :design-decision :recommend :proceed    ; 6
                               :design-seq 5 :reason "r" :asks "worth it?"
                               :checks [{:check :relation-honest :status :held :note "n"}]})
        (is (= 7 (add :review {:format :fabric-review :status :converged :base "main" :rounds 1 :at-stake [] :live [] :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0 :design {:seq 5}}))
            "its decision and its review may be written")
        (is (= 8 (add :design (assoc (design-citing 2 4) :supersedes {:seq 5 :why "amended"})))
            "and so may the design that supersedes it")
        (let [rec (ws/read-ws :brian id)]
          (is (= [1 4] (mapv #(ws/unit-of rec %) [3 4])))
          (is (= [nil nil nil nil] (mapv #(ws/unit-of rec %) [5 6 7 8]))
              "none of them is either goal's — each reaches both, so each is the
               workstream's rather than seated in whichever goal a set yields first"))))))

(deftest a-record-may-not-add-a-goal-to-what-it-inherits
  ;; Inheriting is the only way to reach several goals, so the pre-contract
  ;; region stays a boundary: nothing in it can be made, and nothing citing it
  ;; may widen it.
  (with-tmp
    (fn [_]
      (let [id  (amended-mid-design!)
            add #(if (= :design-decision %1) (ws/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"reaches 2 goals"
             (add :design (assoc (design-citing 2 4) :supersedes {:seq 3 :why "again"})))
            "a design like the one at 5 cannot be appended — it cites nothing
             that already reaches both goals")
        (add :intent (assoc an-intent :goal "a third story"
                            :independent true))            ; 6
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"reaches 3 goals"
             (add :design (assoc (design-citing 2 6) :supersedes {:seq 5 :why "moved"})))
            "and a successor serving a goal its predecessor never reached joins
             a third unit to the two it inherits")))))

(deftest a-triage-roots-no-unit
  ;; The kinds a survey's and a design's :intent may cite are the kinds the walk
  ;; roots at, and that rule is unchanged — what changed is the set. It is
  ;; `#{:intent}` on both sides, so a triage roots nothing and cannot be cited as
  ;; a goal: one report proposes several candidate DIRECTIONS, so it stands for
  ;; several possible units and belongs to the workstream that holds them.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (ws/append-entry! :brian id {:kind :triage} (pr-str a-triage))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Baseline :intent cites entry 1"
             (ws/append-entry! :brian id {:kind :baseline} (pr-str a-baseline)))
            "a survey may not be scoped for a triage")
        (is (nil? (ws/unit-of (ws/read-ws :brian id) 1))
            "and the report itself is the workstream's — no :seq addresses it")))))
(deftest a-record-that-stands-on-nothing-is-in-the-pre-contract-region
  ;; The reachable half of `at most one admits none`. A note is beside the arc
  ;; rather than on it, so it reaches no goal and is reported as pre-contract —
  ;; never assigned to whichever unit happens to surround it, which is the error
  ;; the walk exists to refuse.
  ;;
  ;; The other half — a legacy design that roots nowhere, and the decisions and
  ;; trail records inheriting that — cannot be built through this boundary any
  ;; more, because a design must cite a rooted goal. It exists only on ledgers
  ;; written before the citation, which is exactly what makes the region a
  ;; boundary rather than a leak: nothing new can be created inside it.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (ws/append-entry! :brian (:id w) {:kind :intent} (pr-str an-intent))
        (ws/append-entry! :brian (:id w) {:kind :note} "beside the arc")
        (let [rec (ws/read-ws :brian (:id w))]
          (is (= 1 (ws/unit-of rec 1)) "the goal roots itself")
          (is (nil? (ws/unit-of rec 2))
              "and the note reaches no goal, so no :seq addresses it"))))))

(deftest a-workstream-that-never-designed-may-still-record-an-implementation
  ;; The guard, and the reason the rule is usable at all. Seven of the eighteen
  ;; implementation records in the live ledgers are on workstreams carrying no
  ;; design — scratch work, where the arc was never in play. A rule refusing
  ;; those enforces nothing and gets switched off.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (is (some? (ws/append-entry! :brian (:id w) {:kind :implementation-completed}
                                     (pr-str an-implementation))))))))

(deftest a-design-nothing-cleared-refuses-the-implementation-record
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                          ; intent 1, baseline 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Nothing clears the live design \(entry 3\)"
             (ws/append-entry! :brian id {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 3}))))
            "designed, never cleared, and the refusal names the entry")
        (is (= 3 (count (:entries (ws/read-ws :brian id))))
            "refused before anything is written")))))

(deftest a-grant-an-older-ledger-holds-lets-the-implementation-through
  ;; Nothing writes a :design-approved, but ledgers from before every design was
  ;; cleared by its round hold them, and the floor goes on reading one as it did.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))  ; 3
        (decide! id 3)                                                          ; 4
        (history/grant! :brian id 3 4)                                          ; 5
        (is (some? (ws/append-entry! :brian id {:kind :implementation-completed}
                                     (pr-str (assoc an-implementation :design {:seq 3})))))))))

(deftest a-design-superseded-after-its-clearance-needs-clearing-again
  ;; The case worth catching rather than an awkward edge: redesigning is how a
  ;; rejected commitment gets replaced, so a clearance carrying over to whatever
  ;; replaced it would admit the one thing no round judged. An older ledger's
  ;; grant carries over no further.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))  ; 3
        (decide! id 3)                                                          ; 4
        (clear! id 3)                                                           ; 5
        (history/grant! :brian id 3 4)                                          ; 6
        (ws/append-entry! :brian id {:kind :design}                              ; 7
                          (pr-str (assoc (design-citing 2)
                                         :supersedes {:seq 3 :why "the shape could not hold"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Nothing clears the live design \(entry 7\)"
             (ws/append-entry! :brian id {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 7}))))
            "the clearance and the grant name entry 3, and entry 7 is what would be implemented")))))

;; ── The gate is read, not reached ──────────────────────────────────────────

(deftest a-clearance-lets-the-implementation-through
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                      ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                          ; 4
        (clear! id 3)                                                           ; 5
        (is (some? (ws/append-entry! :brian id {:kind :implementation-completed}
                                     (pr-str (assoc an-implementation :design {:seq 3}))))
            "a round proceeded and cleared it")))))

(deftest a-clearance-is-written-only-at-a-position
  ;; Every reader that admits a design on a clearance trusts this record, so the
  ;; unguarded append would let anyone write one past the reading it stands for.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))
        (decide! id 3 :proceed)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"through append-entry-at!"
             (ws/append-entry! :brian id {:kind :design-cleared}
                               (pr-str {:format :design-cleared :design {:seq 3}}))))
        (is (= 4 (count (:entries (ws/read-ws :brian id)))) "and nothing is written")))))

(deftest a-clearance-needs-a-proceeding-decision-on-its-design
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))  ; 3
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"which no decision round has judged"
             (clear! id 3))
            "no round, so nothing judged the design")
        (decide! id 3 :proceed)                                                 ; 4
        (decide! id 3 :amend)                                                   ; 5
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"latest decision recommends amend"
             (clear! id 3))
            "the latest decision sent it back, so the earlier :proceed clears nothing")))))

(deftest a-proceeding-round-clears-a-design-whatever-it-declares
  ;; A design's :challenges or :revisit is what its decision round judges; once
  ;; the round proceeds, nothing further is owed before it is built.
  (with-tmp
    (fn [_]
      (doseq [[what design] [[":challenges" (assoc (design-citing 2)
                                                   :standing {:relation :challenges
                                                              :note "it moves the boundary"})]
                             [":revisit" (assoc (design-citing 2)
                                                :baseline {:seq 2 :relation :revisit
                                                           :breaks ["c1"] :note "n"})]]]
        (let [w  (ws/create! :brian {:external-refs []})
              id (:id w)]
          (seed-baseline! w)
          (ws/append-entry! :brian id {:kind :design} (pr-str design))           ; 3
          (decide! id 3)                                                        ; 4
          (is (some? (clear! id 3)) (str "a " what " design is cleared by its round"))
          (is (some? (ws/append-entry! :brian id {:kind :implementation-completed}
                                       (pr-str (assoc an-implementation :design {:seq 3}))))
              (str "and a " what " design so cleared may be implemented")))))))

(deftest a-design-approved-is-refused-and-leaves-the-ledger-as-it-was
  ;; A design reaches implementation through its decision round alone, so no
  ;; append may write a person's grant — whatever it names, and however well
  ;; formed it is.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2)))  ; 3
        (decide! id 3)                                                          ; 4
        (let [before (ws/read-ws :brian id)]
          (let [refused (try (ws/append-entry! :brian id {:kind :design-approved}
                                               (pr-str {:format :design-approved
                                                        :design {:seq 3} :at-seq 4}))
                             nil
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            (is (= :design-approved (:kind refused)) "a well-formed grant of a live design is refused")
            (is (str/includes? (pr-str (:explain refused)) "no longer written")
                "by the write schema, which says why"))
          (is (thrown? clojure.lang.ExceptionInfo
                       (ws/check-entry :brian id {:kind :design-approved}
                                       (pr-str {:format :design-approved :design {:seq 3}
                                                :at-seq 4 :note "granted anyway"})))
              "and checking one refuses it the same way")
          (is (= before (ws/read-ws :brian id)) "and the ledger is unchanged"))))))

(deftest a-clearance-must-name-a-design
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Clearance cites entry 2"
             (clear! id 2)))))))

(deftest a-clearance-belongs-to-the-unit-of-the-design-it-clears
  ;; `stands-on` is the exhaustive registry the unit walk reads. A kind that
  ;; validates its citation at the boundary but is absent from the registry is
  ;; reported as pre-contract — a newly authored member of a unit, placed outside
  ;; every unit.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                     ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (let [rec (ws/read-ws :brian id)]
          (is (= 1 (ws/unit-of rec 5)) "the same unit as the design it clears")
          (is (= (ws/unit-of rec 3) (ws/unit-of rec 5))))))))

(deftest a-completion-is-cleared-by-the-design-it-cites
  ;; The guard read the ledger's newest design, which comes apart from the cited
  ;; one exactly where it matters: work done under a cleared D1 while an unjudged
  ;; D2 sits above it is a fact about D1.
  (with-tmp
    (fn [_]
      (let [w  (ws/create! :brian {:external-refs []})
            id (:id w)]
        (seed-baseline! w)                                                     ; 1, 2
        (ws/append-entry! :brian id {:kind :design} (pr-str (design-citing 2))) ; 3
        (decide! id 3)                                                         ; 4
        (clear! id 3)                                                          ; 5
        (ws/append-entry! :brian id {:kind :design}                            ; 6
                          (pr-str (assoc (design-citing 2)
                                         :supersedes {:seq 3 :why "recut"})))
        (is (some? (ws/append-entry! :brian id {:kind :implementation-completed}
                                     (pr-str (assoc an-implementation :design {:seq 3}))))
            "a completion citing the cleared D1 is the truth, and is admitted")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Nothing clears the live design \(entry 6\)"
             (ws/append-entry! :brian id {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 6}))))
            "and D1's clearance does not admit a completion citing the uncleared D2")))))

(deftest a-trail-citation-is-checked-even-with-no-design-on-the-ledger
  ;; Only the REQUIREMENT is conditional. An unresolvable citation stored as
  ;; `:under` reads as CURRENT to `trail-standing`, whose comparison is `>=`, so
  ;; work recorded before any design would satisfy a design appended later.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Implementation-completed :design cites entry 999"
             (ws/append-entry! :brian (:id w) {:kind :implementation-completed}
                               (pr-str (assoc an-implementation :design {:seq 999})))))))))

;; ── phase gates ──────────────────────────────────────────────────────────────

(defn- landed-first-phase!
  "A workstream holding the two-phase design at seq 3, its first phase landed and
   the workstream closed :between-phases — the state `open-phase!` opens from."
  []
  (let [w (ws/create! :brian {:external-refs []})]
    (seed-baseline! w)
    (ws/append-entry! :brian (:id w) {:kind :design}
                      (pr-str (phased-design-citing 2 "the old column is dropped")))
    (ws/append-entry! :brian (:id w) {:kind :merged}
                      (pr-str {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq 3}}))
    (ws/close! :brian (:id w) :between-phases 3)
    w))

(def ^:private second-phase
  {:format :phase-gate :design {:seq 3} :opens "the old column is dropped"
   :evidence "discrepancy counter at zero for 7 days (dashboard, 2026-09-24)"})

(deftest open-phase-appends-the-gate-and-reopens
  (with-tmp
    (fn [_]
      (let [w  (landed-first-phase!)
            w' (ws/open-phase! :brian (:id w) second-phase)
            row (last (:entries w'))]
        (is (nil? (ws/closure w')) "the gate is what reopens it")
        (is (= [:phase-gate "the old column is dropped" 3] ((juxt :kind :opens :under) row))
            "the index row carries the phase it opens and the design it cites")))))

(deftest open-phase-refuses-a-workstream-not-between-phases
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)]
        (ws/reopen! :brian (:id w) :in-progress)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not settled between phases"
                              (ws/open-phase! :brian (:id w) second-phase)))
        (ws/close! :brian (:id w) :done)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not settled between phases"
                              (ws/open-phase! :brian (:id w) second-phase)))))))

(deftest open-phase-refuses-blank-evidence
  (with-tmp
    (fn [_]
      (let [w      (landed-first-phase!)
            before (count (:entries (ws/read-ws :brian (:id w))))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no evidence"
                              (ws/open-phase! :brian (:id w) (assoc second-phase :evidence "   "))))
        (is (= before (count (:entries (ws/read-ws :brian (:id w))))) "nothing written")))))

(deftest open-phase-opens-on-the-close-whether-or-not-the-merged-was-written
  ;; The close is the landing's record for the gate. A :merged whose best-effort
  ;; append failed strands nothing.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (seed-baseline! w)
        (ws/append-entry! :brian (:id w) {:kind :design}
                          (pr-str (phased-design-citing 2 "the old column is dropped")))
        (ws/close! :brian (:id w) :between-phases 3)
        (is (nil? (ws/closure (ws/open-phase! :brian (:id w) second-phase))))))))

(deftest open-phase-refuses-a-close-that-names-no-design
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)]
        (ws/close! :brian (:id w) :between-phases)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names no phased design"
                              (ws/open-phase! :brian (:id w) second-phase)))))))

(deftest open-phase-refuses-a-phase-that-is-not-next
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"next phase of the plan is"
                              (ws/open-phase! :brian (:id w)
                                              (assoc second-phase :opens "both writers maintain the new column"))))
        (ws/open-phase! :brian (:id w) second-phase)
        (ws/append-entry! :brian (:id w) {:kind :merged}
                          (pr-str {:format :merged :pr "o/r#2" :url "u" :title "t" :design {:seq 3}}))
        (ws/close! :brian (:id w) :between-phases 3)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"next phase of the plan is none"
                              (ws/open-phase! :brian (:id w) second-phase))
            "no phase remains after the last")))))

(deftest open-phase-refuses-a-gate-citing-another-design-than-the-close
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the plan waiting on it is the design at entry 3"
                              (ws/open-phase! :brian (:id w) (assoc second-phase :design {:seq 2}))))))))

(deftest no-design-is-written-while-a-workstream-waits-between-phases
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"waiting between phases"
                              (ws/append-entry! :brian (:id w) {:kind :design}
                                                (pr-str (phased-design-citing 2 "the old column is dropped")))))))))

(deftest the-plan-is-the-closes-then-the-gates-then-the-newest
  (with-tmp
    (fn [_]
      (let [w  (landed-first-phase!)
            id (:id w)]
        (is (= 3 (:seq (standing/governing-design :brian id))) "waiting: the design the close names")
        (ws/open-phase! :brian id second-phase)
        (is (= 3 (:seq (standing/governing-design :brian id))) "opened: the design the gate cites")
        (ws/append-entry! :brian id {:kind :design}
                          (pr-str (phased-design-citing 2 "the old column is dropped")))
        (is (= (count (:entries (ws/read-ws :brian id))) (:seq (standing/governing-design :brian id)))
            "a design written after the gate takes over")))))

(deftest the-generic-appends-refuse-a-phase-gate
  (with-tmp
    (fn [_]
      (let [w (landed-first-phase!)
            n (count (:entries (ws/read-ws :brian (:id w))))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only through open-phase!"
                              (ws/append-entry! :brian (:id w) {:kind :phase-gate} (pr-str second-phase))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only through open-phase!"
                              (ws/append-entry-at! :brian (:id w) n {:kind :phase-gate} (pr-str second-phase))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only through open-phase!"
                              (ws/append-entry-once! :brian (:id w) {:kind :phase-gate} (pr-str second-phase)
                                                     (constantly false))))
        (is (= n (count (:entries (ws/read-ws :brian (:id w))))))))))

(deftest own-pr-is-a-github-ref-the-workstream-records
  (let [w {:external-refs [{:adapter :github :id "Brian-Study/brian#412"}
                           {:adapter :github :id "a/x#7"} {:adapter :github :id "b/y#7"}
                           {:adapter :notion :id "BR-9"}]}]
    (is (= "Brian-Study/brian#412" (:id (ws/own-pr w "brian-study/brian#412"))) "slugs compare as GitHub compares them")
    (is (= "Brian-Study/brian#412" (:id (ws/own-pr w "412"))) "a bare number names the one ref that has it")
    (is (nil? (ws/own-pr w "7")) "a number two repositories share names neither")
    (is (nil? (ws/own-pr w "brian-study/brian#41")) "nor does a prefix")
    (is (nil? (ws/own-pr w "BR-9")) "a ref of another adapter is no PR")
    (is (nil? (ws/own-pr {:external-refs []} "412")))))

(deftest delete-removes-the-workstream-directory
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})
            d (cstate/workstream-dir :brian (:id w))]
        (fs/create-dirs (fs/path d "sessions" "s1"))
        (fs/create-dirs (fs/path d "runs"))
        (spit (str (fs/path d "runs" "run-1")) "")
        (spit (str (fs/path d "anything-else.edn")) "{}")
        (ws/delete! :brian (:id w))
        (is (nil? (ws/read-ws :brian (:id w))) "the core holds it discarded")
        (is (not (fs/exists? d)) "and its directory is gone, with everything in it")
        (ws/delete! :brian (:id w))
        (is (not (fs/exists? d)) "and a second discard is a no-op")))))

(deftest turn-ws-reads-the-core-turns-environment
  (is (= [:brian "ws-1"] (ws/turn-ws {"NIDO_CORE_WS" "brian/ws-1"})))
  (is (nil? (ws/turn-ws {})) "outside every turn")
  (is (nil? (ws/turn-ws {"NIDO_CORE_WS" "no-slash"}))))

(deftest a-workstreams-sessions-are-its-units
  (with-tmp
    (fn [_]
      (let [id (:id (ws/create! :brian {:external-refs []}))]
        (is (= [] (ws/sessions :brian id)) "no unit, no session")
        (units/open-unit! :brian id "u1" {:session "fix-drift"})
        (units/open-unit! :brian id "u2")
        (is (= [{:name "fix-drift" :unit "u1" :open? true :status :ready :cwd "/worktrees/fix-drift"}
                {:name "u2" :unit "u2" :open? true :status :none :cwd nil}]
               (ws/sessions :brian id))
            "named for its worktree once it has one, for its unit before")))))

(deftest a-units-granted-landing-reads-failed-only-under-the-grant-held-now
  ;; [landing-refusal-marked]: units answers a failed landing off the core's marks alone.
  (with-tmp
    (fn [_]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            cmd! (fn [k c] (client/command! (client/ws-key :brian id) k c))
            u    #(first (ws/units :brian id))]
        (units/open-unit! :brian id "u1" {:session "s1"})
        (is (= {:granted? false :landing-failed? false :merged? false}
               (select-keys (u) [:granted? :landing-failed? :merged?])) "no grant, nothing failed")
        (cmd! "g1" {:command :give-grant :grant :merge :by "nido"})
        (is (= {:granted? true :grant-by "nido" :landing-failed? false}
               (select-keys (u) [:granted? :grant-by :landing-failed?])))
        (ws/append-entry! :brian id {:kind :landing}
                          (pr-str {:format :landing :step :refused :words "the PR conflicts"}))
        (is (true? (:landing-failed? (u))) "a :landing step refused under the grant fails it")
        (cmd! "s1" {:command :spend-grant :grant :merge})
        (cmd! "g2" {:command :give-grant :grant :merge :by "person"})
        (is (= {:granted? true :grant-by "person" :landing-failed? false}
               (select-keys (u) [:granted? :grant-by :landing-failed?]))
            "given again, the old refusal names a grant no longer held")))))

(deftest a-session-belongs-to-the-open-workstream-whose-unit-has-it
  (with-tmp
    (fn [_]
      (let [open-id   (:id (ws/create! :brian {:external-refs []}))
            closed-id (:id (ws/create! :brian {:external-refs []}))]
        (units/open-unit! :brian open-id "u1" {:session "fix-drift"})
        (units/open-unit! :brian closed-id "u1" {:session "old-work"})
        (ws/close! :brian closed-id :done)
        (is (= open-id (ws/of-session :brian "fix-drift")))
        (is (nil? (ws/of-session :brian "old-work")) "a closed workstream's sessions are torn down")
        (is (nil? (ws/of-session :brian "my-exploration")) "a person's own session is no workstream's")))))

(deftest an-envisioned-design-s-claims-are-the-ones-a-trail-record-may-name
  (with-tmp
    (fn [_]
      (let [id (:id (ws/create! :brian {:external-refs []}))]
        (ws/append-entry! :brian id {:kind :intent} (pr-str {:format :intent :goal "g" :done-when ["d"]}))
        (ws/append-entry! :brian id {:kind :design}
                          (pr-str {:format :design :envisioned true :intent {:seq 1} :summary "s"
                                   :scope ["a.b"] :serves {"e" [1]}
                                   :argue [{:element "e" :part 1 :premises ["one-reader"] :because "b"}]
                                   :design {:claims {"no-loss" {:doc "d" :owner "e" :reads ["e"]}}}}))
        (is (= #{"one-reader" "no-loss"} (ws/design-claim-ids (ws/read-ws :brian id) 2)))))))

(deftest landed-is-landed-to-the-last-phase
  ;; [landed-means-its-last-phase]
  (with-tmp
    (fn [_]
      (let [w       (:id (ws/create! :brian {:external-refs []}))
            landed? #(ws/stands-landed? :brian w)
            d       (phases/two-phased! :brian w)]
        (is (not (landed?)))
        (phases/merged! :brian w d)
        (is (not (landed?)) "the first phase merged, before its close is written")
        (ws/close! :brian w :between-phases d)
        (is (ws/between-phases? (ws/read-ws :brian w)))
        (is (not (landed?)) "between phases")
        (phases/second-opened! :brian w d)
        (is (not (landed?)) "the last phase open, an earlier one's merge on the ledger")
        (is (not (ws/reopened? (ws/read-ws :brian w))) "opened by its gate, not reopened")
        (phases/merged! :brian w d)
        (is (landed?) "the last phase merged")
        (ws/close! :brian w :done)
        (is (landed?))
        (ws/reopen! :brian w :implementation)
        (is (landed?) "reopened, its work is on main still")
        (is (ws/reopened? (ws/read-ws :brian w)))
        (phases/merged! :brian w d)
        (is (not (ws/reopened? (ws/read-ws :brian w))) "landed again"))
      (testing "with no phases, any merge lands it, and so does a close done"
        (let [m (:id (ws/create! :brian {:external-refs []}))
              c (:id (ws/create! :brian {:external-refs []}))
              x (:id (ws/create! :brian {:external-refs []}))]
          (ws/append-entry! :brian m {:kind :merged} (pr-str {:format :merged :pr "o/r#1" :url "u" :title "t"}))
          (ws/close! :brian c :done)
          (ws/close! :brian x :dropped)
          (is (= [true true false] (map #(ws/stands-landed? :brian %) [m c x]))))))))
