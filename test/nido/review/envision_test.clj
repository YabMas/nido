(ns nido.review.envision-test
  "The Design stage on the fabric: the workstream's facts, who a reading routes each item to, and
   the records a judgement writes."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.drain :as drain]
            [nido.design.check]
            [nido.platform.jj]
            [nido.review.envision :as ev]))

(def ^:private ws "ws-1")

(def ^:private intent {:goal "Show runs." :done-when ["The board lists every run." "Runs sort by age."]})

(def ^:private design
  {:scope ["sim.board"]
   :serves {"board" [1]}
   :argue [{:element "board" :part 1 :premises ["board-lists"] :because "The board renders what it is given."}]})

(deftest a-workstream-puts-its-goal-parts-links-and-arguments-on-two-planes
  (let [{:strs [intent workstream]} (ev/workstream-facts ws intent design :facts)
        ids #(set (map :id %))]
    (is (= #{"ws-1:goal" "ws-1:part-1" "ws-1:part-2" "ws-1:done-when-1" "ws-1:done-when-2"} (ids intent)))
    (is (= {:owner "ws-1:part-1" :reads ["ws-1:part-1"] :kind "guarantee" :source "judged"}
           (:slots (some #(when (= "ws-1:done-when-1" (:id %)) %) intent)))
        "each part owns the claim its Done-when line makes")
    (is (= {:lower "design:board" :upper "ws-1:part-1" :formal true}
           (:slots (some #(when (= "ws-1:realizes:board:1" (:id %)) %) workstream)))
        "an element serves a part by a formal link, so the part's claim reaches it as an obligation")
    (is (= {:owner "design:board" :target "obligation:ws-1:realizes:board:1⊗ws-1:done-when-1"
            :premises ["design:board-lists"] :form "fulfilment"}
           (:slots (some #(when (= "ws-1:fulfils:board:1" (:id %)) %) workstream))))
    (testing "in a canvas project an element is named by its canvas identity, as given"
      (let [{:strs [workstream]} (ev/workstream-facts ws intent {:serves {"canvas.ui/board" [1]}} :canvas)]
        (is (= "canvas.ui/board" (get-in (first workstream) [:slots :lower])))))))

(deftest a-held-design-puts-levels-elements-claims-and-realizations-on-the-design-plane
  (let [facts (ev/design-facts {:elements {"board" {:doc "The board." :code "sim.board"}}
                                :claims {"board-lists" {:doc "Lists every run." :owner "board" :reads ["board"]}}})
        by    (into {} (map (juxt :id identity)) facts)]
    (is (= ["design:board"] (get-in by ["design:level-design" :slots :member])))
    (is (= {:lower "sim.board" :upper "design:board"} (get-in by ["design:realization:board" :slots])))
    (is (= "guarantee" (get-in by ["design:board-lists" :slots :kind])))))

(deftest a-held-design-puts-its-roles-and-generics-on-the-design-plane
  (let [facts (ev/design-facts {:elements {"board" {:doc "The board."} "rule" {:doc "The rule."}}
                                :roles {"renderers" {:doc "Render runs." :plays ["board"]}}
                                :generics {"pure" {:doc "The renderer is pure." :owner "rule"
                                                   :select '[(plays ?r ?n)]}}})
        by    (into {} (map (juxt :id identity)) facts)]
    (testing "a role names its players by their design identity"
      (is (= :fukan.common.vocab.role/Role (get-in by ["design:renderers" :sort])))
      (is (= ["design:board"] (get-in by ["design:renderers" :slots :plays]))))
    (testing "a generic carries its holder, its selection, and a guarantee judged by default"
      (is (= {:owner "design:rule" :select '[(plays ?r ?n)] :kind "guarantee" :source "judged"}
             (get-in by ["design:pure" :slots]))))
    (testing "no instance is written: fukan makes those from the selection"
      (is (not-any? #(re-find #"@" (:id %)) facts)))))

(deftest a-held-role-may-describe-its-players
  ;; CR: a role need not name every namespace it is about — fukan's role pass finds them
  (let [d     '[(is ?n :fukan.common.extraction.clojure.module/Ns) [?n :entity/name ?nm]
                [(clojure.string/starts-with? ?nm "sim.cmd.")]]
        facts (ev/design-facts {:roles {"cmds"  {:doc "Every command." :derive d}
                                        "both"  {:doc "Named and found." :plays ["board"] :derive d}}
                                :elements {"board" {:doc "The board."}}})
        by    (into {} (map (juxt :id identity)) facts)]
    (is (= {:derive d} (get-in by ["design:cmds" :slots])) "a described role names no player")
    (is (= {:plays ["design:board"] :derive d} (get-in by ["design:both" :slots])))))

(def ^:private ob "ws-1:realizes:board:1⊗ws-1:done-when-1")

(defn- reading [& rows]
  {:status :read
   :nodes (vec rows)
   :flags {:unformed [] :compound [] :unaccounted [] :unresolved []}
   :digests {"design:board-lists" "d1" "ws-1:fulfils:board:1" "d2" "sim.board/render" "d3"
             "ws-1:realizes:board:1" "d4" "ws-1:done-when-1" "d5" "rb-1" "d6" ev/rule-id "r1"}})

(def ^:private claim
  {:node "design:board-lists" :kind :claim :species :guarantee :status :due :root-cause true
   :why [{:because :no-valid-evidence}] :serves [ob] :footprint ["design:board" "sim.board/render"]
   :doc "Lists every run."})

(def ^:private argument
  {:node "ws-1:fulfils:board:1" :kind :justification :target ob :premises ["design:board-lists"]
   :status :unjudged :serves [] :doc "Renders what it is given."})

(defn- obligation [status] {:node ob :kind :obligation :status status})

(deftest a-reading-routes-each-item-to-the-one-actor-who-must-act
  (testing "a serving guarantee with no evidence goes to the judge; so does an unjudged argument"
    (let [r (ev/route (reading claim argument (obligation :due)) ws intent design)]
      (is (= ["design:board-lists"] (:judge-truth r)))
      (is (= ["ws-1:fulfils:board:1"] (:judge-just r)))
      (is (= [{:id "ws-1:part-2" :why :unserved}] (:designer r)) "a part nothing serves is the designer's")
      (is (false? (:cleared? r)))))
  (testing "a refuted claim is the designer's, not the judge's again"
    (let [r (ev/route (reading (assoc claim :why [{:because :failed} {:because :rebutted :by ["rb-1"]}])
                               argument (obligation :due))
                      ws intent design)]
      (is (empty? (:judge-truth r)))
      (is (some #(= {:id "design:board-lists" :why :refuted} %) (:designer r)))))
  (testing "a finding open against a claim with no valid failing evidence is the judge's to rule on —
            a refutation whose code or text has moved since, or a reviewer's finding"
    (let [r (ev/route (reading (assoc claim :why [{:because :rebutted :by ["rb-1"]}]) argument (obligation :due))
                      ws intent design)]
      (is (= ["design:board-lists"] (:judge-truth r)))
      (is (not-any? #(= "design:board-lists" (:id %)) (:designer r)))))
  (testing "a refuted argument is the designer's; one whose refutation no longer holds is the judge's"
    (let [refuted (ev/route (reading claim (assoc argument :status :rebutted :failed true :rebutted-by ["rb-9"])
                                     (obligation :due))
                            ws intent design)
          moved   (ev/route (reading claim (assoc argument :status :rebutted :rebutted-by ["rb-9"])
                                     (obligation :due))
                            ws intent design)]
      (is (some #(= {:id "ws-1:fulfils:board:1" :why :refuted} %) (:designer refuted)))
      (is (empty? (:judge-just refuted)))
      (is (= ["ws-1:fulfils:board:1"] (:judge-just moved)))
      (is (not-any? #(= "ws-1:fulfils:board:1" (:id %)) (:designer moved)))))
  (testing "a claim waiting on a premise is nobody's, even with a finding open against it"
    (let [r (ev/route (reading (assoc claim :root-cause false
                                      :why [{:because :rebutted :by ["rb-1"]}
                                            {:because :premise-not-met :justification "j" :premises ["p"]}])
                               argument (obligation :due))
                      ws intent design)]
      (is (empty? (:judge-truth r)))
      (is (= ["design:board-lists"] (:waiting r)))))
  (testing "the argument a claim the design rests on is due for is the judge's, though it argues for no part"
    (let [rely     (assoc claim :species :rely :assumption true :root-cause false
                          :why [{:because :argument-not-met :justifications ["discharge"]}])
          judged   (fn [status & {:as more}]
                     (:judge-just (ev/route (reading rely (assoc argument :status :holds) (obligation :due)
                                                     (merge {:node "discharge" :kind :justification
                                                             :target "design:board-lists" :premises [] :status status} more))
                                            ws intent design)))]
      (is (= ["discharge"] (judged :unjudged)))
      (is (= [] (judged :rebutted {:failed true})) "one refuted is not asked again")))
  (testing "a claim serving no obligation of this workstream is nobody's here"
    (let [r (ev/route (reading (assoc claim :serves ["other⊗x"]) argument (obligation :due)) ws intent design)]
      (is (empty? (:judge-truth r)))
      (is (= [] (:serving r)))))
  (testing "an unaccepted assumption is the person's, and does not hold clearance back"
    (let [all-served (assoc design :serves {"board" [1 2]})
          rows [(assoc claim :species :rely :assumption true :root-cause false :why [{:because :unaccepted}])
                (assoc argument :status :holds)
                (obligation :live)
                {:node "ws-1:realizes:board:2⊗ws-1:done-when-2" :kind :obligation :status :live}]
          r (ev/route (apply reading rows) ws intent
                      (assoc all-served :argue (conj (:argue design) {:element "board" :part 2 :premises []})))]
      (is (= ["design:board-lists"] (:person r)))
      (is (empty? (:awaited r)) "no part waits on it")
      (is (empty? (:designer r)))
      (is (true? (:cleared? r)))))
  (testing "an obligation nobody argued is the designer's"
    (let [r (ev/route (reading (obligation :due)) ws intent (dissoc design :argue))]
      (is (some #(= {:id ob :why :unargued} %) (:designer r)))))
  (testing "a public function in scope the design does not account for is the designer's"
    (let [r (ev/route (assoc-in (reading claim) [:flags :unaccounted] ["sim.board/stray" "sim.other/x"])
                      ws intent design)]
      (is (some #(= {:id "sim.board/stray" :why :unaccounted} %) (:designer r)))
      (is (not-any? #(= "sim.other/x" (:id %)) (:designer r)) "outside the scope it is not this change's"))))

(deftest the-judge-is-shown-what-was-raised-against-a-claim
  (let [rd     (reading (assoc claim :why [{:because :rebutted :by ["rb-1"]}]))
        routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        open   (#'ev/open-findings rd routed [{:id "rb-1" :aim "design:board-lists" :against :truth
                                               :by "reviewer" :at (java.util.Date. 1) :text "Skips archived runs."}
                                              {:id "ev-1" :subject "design:board-lists" :aspect :truth
                                               :verdict :fails :by "judge" :at (java.util.Date. 1)
                                               :trace [["design:board-lists" "d0"]]}])
        prompt (ev/judge-prompt rd routed open)]
    (is (= {"design:board-lists" ["Skips archived runs."]} open))
    (is (re-find #"raised against it: Skips archived runs\." prompt))
    (is (not (re-find #"raised against it" (ev/judge-prompt rd routed))) "nothing open, nothing shown")
    (testing "what was raised counts only while it shows the claim, as it now reads, false — not merely
              while it is true, or a reworded claim fails on every run"
      (let [rule (str/replace prompt #"\s+" " ")]
        (is (re-find #"holds only if nothing raised still shows the claim, as it now reads, false of the code as it is now" rule))
        (is (re-find #"A point that is true but agrees with the claim's current wording, or that was raised against an earlier wording the claim no longer makes, does not count against it\." rule))
        (is (not (re-find #"is not true of the code" rule)))))))

(deftest the-judge-is-shown-every-earlier-answer-of-its-own-and-as-its-own
  ;; [a-judge-is-shown-its-own-answers-as-its-own]
  (let [rd     (reading (assoc claim :why [{:because :rebutted :by ["rb-1" "rb-2" "rb-3" "rb-4"]}]))
        routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        rb     (fn [id by at text] {:id id :aim "design:board-lists" :against :truth :by by
                                    :at (java.util.Date. (long at)) :text text})
        records [(rb "rb-3" "judge" 30 "It still calls the store, line 9.")
                 (rb "rb-1" "judge" 10 "It writes the log, line 4.")
                 (rb "rb-2" "reviewer" 20 "Skips archived runs.")
                 (rb "rb-4" "judge" 25 "It still calls the store, line 9.")]
        open   (#'ev/open-findings rd routed records)
        prompt (ev/judge-prompt rd routed open)
        flat   (str/replace prompt #"\s+" " ")]
    (is (= {"design:board-lists" ["Skips archived runs." {:own ["It still calls the store, line 9." "It writes the log, line 4."]}]} open)
        "another's finding as it stands; every one of the judge's own, newest first, the same words once")
    (is (= 1 (count (re-seq #"raised against it" prompt))) "only another's is raised against the claim")
    (is (= 1 (count (re-seq #"calls the store" prompt))))
    (is (str/includes? flat "It writes the log, line 4.") "a point the newest answer leaves out is still shown")
    (is (str/includes? flat "a judge's own earlier answers, newest first — no outside objections"))
    (is (str/includes? flat "The claim holds only when none of those points still shows it false"))
    (testing "how to take them is the rule's to say, so other handling is another rule"
      ;; [a-judgement-stands-only-under-the-rule-it-read]
      (let [rule (str/replace ev/raised-rule #"\s+" " ")]
        (is (str/includes? rule "Check afresh each point any of them makes"))
        (is (str/includes? rule "a judge's own earlier answers, newest first — no outside objections"))
        (is (not (str/includes? (str/replace (str/replace prompt ev/raised-rule "") #"\s+" " ") "Check afresh"))
            "nothing outside the rule says it")))
    (testing "a hold answers every one of them, and each was shown"
      (let [rd   (update rd :digests merge {"rb-2" "d7" "rb-3" "d8" "rb-4" "d9"})
            held (ev/records rd routed [{:id "design:board-lists" :aspect "truth" :verdict "holds" :reason "ok"}]
                             (java.util.Date. 100) "judge")]
        (is (= #{"rb-1" "rb-2" "rb-3" "rb-4"} (set (map :subject (filter #(= :fails (:verdict %)) held)))))))))

(deftest the-judge-is-shown-the-coordinators-ruling-as-a-statement-to-weigh
  ;; [a-ruling-is-weighed-never-obeyed]
  (let [rd     (reading claim)
        routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        prompt (ev/judge-prompt rd routed {} {} {"design:board-lists" "regions.edn lists it under Domain."})
        flat   (str/replace prompt #"\s+" " ")]
    (is (str/includes? flat "the drain's coordinator ruled on it: regions.edn lists it under Domain."))
    (is (str/includes? flat "Check what it says in the project files it cites"))
    (is (str/includes? flat "It is no order to pass"))
    (is (not (str/includes? (ev/judge-prompt rd routed) "coordinator")) "no ruling, nothing said of one")))

(deftest a-hold-clears-what-an-earlier-judge-raised-from-its-own-failure
  (let [routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        failed (ev/records (reading claim) routed
                           [{:id "design:board-lists" :aspect "truth" :verdict "fails" :reason "QA comes from the binding."}]
                           (java.util.Date. 1000) "judge")
        rb     (some #(when (:aim %) %) failed)
        ;; the next reading: the claim reworded, the judge's own rebuttal open against it
        rd     (-> (reading (assoc claim :why [{:because :rebutted :by [(:id rb)]}]))
                   (assoc-in [:digests (:id rb)] "d7"))
        open   (#'ev/open-findings rd routed failed)
        held   (ev/records rd routed [{:id "design:board-lists" :aspect "truth" :verdict "holds"
                                       :reason "The raised point agrees with the claim's current wording."}]
                           (java.util.Date. 2000) "judge")]
    (is (= {"design:board-lists" [{:own ["QA comes from the binding."]}]} open)
        "the earlier judge's reason is shown, as the judge's own")
    (is (some #(and (= (:id rb) (:subject %)) (= :fails (:verdict %)) (= [[(:id rb) "d7"] [ev/rule-id "r1"]] (:trace %))) held)
        "holding the claim fails the earlier judge's rebuttal, so it rides forward no further")
    (is (not-any? :aim held) "a hold raises nothing new")))

(deftest a-judgement-is-traced-at-what-it-read-and-a-confirmation-clears-what-was-raised
  (let [rd     (reading (assoc claim :why [{:because :no-valid-evidence} {:because :rebutted :by ["rb-1"]}])
                        argument (obligation :due))
        routed {:judge-truth ["design:board-lists"] :judge-just ["ws-1:fulfils:board:1"] :judge-form []}
        at     (java.util.Date. 1000)
        recs   (ev/records rd routed [{:id "design:board-lists" :aspect "truth" :verdict "holds" :reason "ok"}
                                      {:id "ws-1:fulfils:board:1" :aspect "truth" :verdict "fails" :reason "no"}
                                      {:id "not-asked" :aspect "truth" :verdict "holds" :reason "?"}]
                       at "judge")
        ev-on  (fn [s] (some #(when (= s (:subject %)) %) recs))]
    (is (= [["design:board-lists" "d1"] ["sim.board/render" "d3"] [ev/rule-id "r1"]] (:trace (ev-on "design:board-lists")))
        "a claim's truth is traced at its footprint, the elements and code it reads, at the reading's digests —
         and, something raised against it, at the judge's rule for that")
    (is (= :fails (:verdict (ev-on "rb-1"))) "confirming a claim fails the finding open against it")
    (is (= [["ws-1:fulfils:board:1" "d2"] ["ws-1:realizes:board:1" "d4"] ["ws-1:done-when-1" "d5"]
            ["design:board-lists" "d1"]]
           (:trace (ev-on "ws-1:fulfils:board:1")))
        "an argument is traced at its link, the part's claim and its premises")
    (is (some #(= {:aim "ws-1:fulfils:board:1" :text "no"} (select-keys % [:aim :text])) recs)
        "a failing judgement raises a rebuttal carrying the judge's reason")
    (is (nil? (ev-on "not-asked")) "a verdict on something not asked writes nothing")))

(deftest every-reading-carries-the-judge-s-rule
  (let [planes (with-redefs [nido.coordinator.record.fabric/read-standing (constantly [])]
                 (ev/with-standing "p" :facts {"intent" []}))]
    (let [[rule words & more] (get planes "judge")]
      (is (= ev/rule-id (:id rule)) "the rule is a node of the reading, so a judgement can be traced at its digest")
      (is (= ev/raised-rule (:doc rule)))
      (is (= [(:id words)] (get-in rule [:slots :child]))
          "its words reach its digest through a child whose id names them, not through its docstring")
      (is (str/starts-with? (:id words) (str ev/rule-id ":")))
      (is (empty? more)))
    (is (not= (get (with-redefs [ev/raised-rule "other words"
                                  nido.coordinator.record.fabric/read-standing (constantly [])]
                     (ev/with-standing "p" :facts {"intent" []}))
                   "judge")
              (get planes "judge"))
        "other words name another child")
    (is (= [] (get planes "intent")))))

(deftest a-judgement-of-a-claim-something-was-raised-against-is-traced-at-the-rule
  (let [routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        held   [{:id "design:board-lists" :aspect "truth" :verdict "holds" :reason "it does"}]
        at     (java.util.Date. 1000)
        ev-on  (fn [recs s] (some #(when (= s (:subject %)) %) recs))]
    (testing "with something raised, the evidence and the failing evidence it puts on the finding read the rule"
      (let [recs (ev/records (reading (assoc claim :why [{:because :rebutted :by ["rb-1"]}])) routed held at "judge")]
        (is (= [["design:board-lists" "d1"] ["sim.board/render" "d3"] [ev/rule-id "r1"]]
               (:trace (ev-on recs "design:board-lists"))))
        (is (= [["rb-1" "d6"] [ev/rule-id "r1"]] (:trace (ev-on recs "rb-1"))))))
    (testing "with nothing raised, the rule was never shown for it, and is not traced"
      (let [recs (ev/records (reading claim) routed held at "judge")]
        (is (= [["design:board-lists" "d1"] ["sim.board/render" "d3"]] (:trace (ev-on recs "design:board-lists"))))))
    (testing "an argument is shown no finding, so it never reads the rule"
      (let [rd   (reading claim (assoc argument :status :rebutted :rebutted-by ["rb-1"]) (obligation :due))
            recs (ev/records rd {:judge-truth [] :judge-form [] :judge-just ["ws-1:fulfils:board:1"]}
                             [{:id "ws-1:fulfils:board:1" :aspect "truth" :verdict "holds" :reason "ok"}] at "judge")]
        (is (not-any? #(= ev/rule-id (first %)) (mapcat :trace recs)))))
    (testing "a reading without the rule cannot say what such a judgement read, and writes nothing"
      (is (thrown? clojure.lang.ExceptionInfo
                   (ev/records (update (reading (assoc claim :why [{:because :rebutted :by ["rb-1"]}])) :digests dissoc ev/rule-id)
                               routed held at "judge"))))))

(defn- rec-at [ms m] (assoc m :at (java.util.Date. (long ms))))

(deftest a-judgement-given-under-the-rule-stands-only-while-the-rule-does
  (let [live    (assoc claim :status :live :why [])
        rb      (rec-at 100 {:id "rb-1" :aim "design:board-lists" :against :truth :by "reviewer" :text "Skips archived runs."})
        traced  (fn [rule-digest]
                  (rec-at 200 {:id "ev-1" :subject "design:board-lists" :aspect :truth :verdict :holds :by "judge"
                               :trace [["design:board-lists" "d1"] ["sim.board/render" "d3"] [ev/rule-id rule-digest]]}))
        cleared (rec-at 200 {:id "ev-2" :subject "rb-1" :aspect :truth :verdict :fails :by "judge"
                             :trace [["rb-1" "d6"] [ev/rule-id "r1"]]})]
    (testing "under rule text A it stands while the rule reads A"
      (let [rd (ev/with-unruled (reading live) [rb (traced "r1") cleared])]
        (is (= {} (:unruled rd)))
        (is (nil? (ev/claim-actor (first (:nodes rd)) false)) "live, and nobody's")))
    (testing "a judgement traced at rule A reads as gone once the reading's rule is B: the fabric finds
              no valid evidence, so the claim is due and the judge's again"
      ;; what fukan answers for that reading: the evidence stale, the finding open again
      (let [rd (ev/with-unruled (-> (reading (assoc claim :why [{:because :no-valid-evidence} {:because :rebutted :by ["rb-1"]}]))
                                    (assoc-in [:digests ev/rule-id] "r2"))
                                [rb (traced "r1") cleared])]
        (is (= {} (:unruled rd)) "a traced judgement is the fabric's to void, not this guard's")
        (is (= :judge (ev/claim-actor (first (:nodes rd)) false)))))
    (testing "with nothing raised against it, a judgement reads no rule and a new rule moves nothing"
      (let [plain (rec-at 200 {:id "ev-1" :subject "design:board-lists" :aspect :truth :verdict :holds :by "judge"
                               :trace [["design:board-lists" "d1"] ["sim.board/render" "d3"]]})
            rd    (ev/with-unruled (assoc-in (reading live) [:digests ev/rule-id] "r2") [plain])]
        (is (= {} (:unruled rd)))
        (is (nil? (ev/claim-actor (first (:nodes rd)) false)))))))

(deftest a-judgement-traced-with-an-elements-docstring-is-current
  ;; fukan once counted an element's docstring in its digest; a record traced then is current while
  ;; the reading names that digest as the element's digest with its docstring
  (let [rb  (rec-at 100 {:id "rb-1" :aim "design:board-lists" :against :truth :by "reviewer" :text "Skips archived runs."})
        old (rec-at 200 {:id "ev-1" :subject "design:board-lists" :aspect :truth :verdict :holds :by "judge"
                         :trace [["design:board-lists" "d1"] ["sim.board/render" "d3-with-doc"]]})
        rd  (assoc (reading (assoc claim :status :live :why [])) :digests-with-doc {"sim.board/render" "d3-with-doc"})]
    (is (= {"design:board-lists" ["rb-1"]} (:unruled (ev/with-unruled rd [rb old])))
        "the old judgement decides, and was given with the finding open")
    (is (= {} (:unruled (ev/with-unruled (dissoc rd :digests-with-doc) [rb old])))
        "without it, the judgement is stale and decides nothing")))

(deftest a-judgement-recorded-before-the-rule-was-traced-does-not-stand-when-something-was-raised
  (let [routed {:judge-truth ["design:board-lists"] :judge-form [] :judge-just []}
        rb     (rec-at 100 {:id "rb-1" :aim "design:board-lists" :against :truth :by "reviewer" :text "Skips archived runs."})
        old    (fn [verdict] (rec-at 200 {:id "ev-1" :subject "design:board-lists" :aspect :truth :verdict verdict :by "judge"
                                         :trace [["design:board-lists" "d1"] ["sim.board/render" "d3"]]}))
        old-clear (rec-at 200 {:id "ev-2" :subject "rb-1" :aspect :truth :verdict :fails :by "judge" :trace [["rb-1" "d6"]]})]
    (testing "an old hold — the finding it answered was open when it was given — is asked again, shown
              that finding again though its old answer still closes it"
      (let [rd (ev/with-unruled (reading (assoc claim :status :live :why [])) [rb (old :holds) old-clear])]
        (is (= {"design:board-lists" ["rb-1"]} (:unruled rd)))
        (is (= :judge (ev/claim-actor (first (:nodes rd)) false)))
        (is (= ["design:board-lists"] (:judge-truth (ev/route (update rd :nodes conj (obligation :due)) ws intent design))))
        (is (= {"design:board-lists" ["Skips archived runs."]} (#'ev/open-findings rd routed [rb (old :holds) old-clear])))
        (testing "and the judgement it is asked for is traced at the rule, so it stands from then on"
          (let [new (ev/records rd routed [{:id "design:board-lists" :aspect "truth" :verdict "holds" :reason "ok"}]
                                (java.util.Date. 300) "judge")
                again (ev/with-unruled (reading (assoc claim :status :live :why [])) (concat [rb (old :holds) old-clear] new))]
            (is (some #(= [ev/rule-id "r1"] %) (:trace (first new))))
            (is (= {} (:unruled again)))))))
    (testing "an old failure is the judge's again, not the designer's or the fixer's"
      (let [rd (ev/with-unruled (reading (assoc claim :why [{:because :failed} {:because :rebutted :by ["rb-0"]}]))
                                [rb (old :fails)])]
        (is (= :judge (ev/claim-actor (first (:nodes rd)) false)))
        (is (not-any? #(= "design:board-lists" (:id %)) (:designer (ev/route rd ws intent design))))))
    (testing "a finding answered before the judgement was not shown to it: the judgement stands"
      (let [earlier (rec-at 150 {:id "ev-0" :subject "rb-1" :aspect :truth :verdict :fails :by "judge" :trace [["rb-1" "d6"]]})
            rd      (ev/with-unruled (reading (assoc claim :status :live :why [])) [rb earlier (old :holds)])]
        (is (= {} (:unruled rd)))))
    (testing "a finding raised by the judgement itself was not shown to it"
      (let [own (rec-at 200 {:id "rb-2" :aim "design:board-lists" :against :truth :by "judge" :text "no"})
            rd  (ev/with-unruled (reading (assoc claim :why [{:because :failed}])) [own (old :fails)])]
        (is (= {} (:unruled rd)))))
    (testing "only the judgement that decides counts: an older one given without the rule is superseded"
      (let [newer (rec-at 300 {:id "ev-3" :subject "design:board-lists" :aspect :truth :verdict :holds :by "judge"
                               :trace [["design:board-lists" "d1"] ["sim.board/render" "d3"] [ev/rule-id "r1"]]})
            rd    (ev/with-unruled (reading (assoc claim :status :live :why [])) [rb (old :fails) newer])]
        (is (= {} (:unruled rd)))))
    (testing "a judgement whose trace moved is no longer the one that decides"
      (let [rd (ev/with-unruled (assoc-in (reading claim) [:digests "sim.board/render"] "d9") [rb (old :holds)])]
        (is (= {} (:unruled rd)))))))

(deftest coverage-reads-which-elements-the-code-of-each-namespace-realizes
  (is (= {"sim.board" ["design:board"] "sim.queue" []}
         (ev/coverage {:realized {"sim.board" ["design:board"]}} ["sim.board" "sim.queue"])))
  (is (= {"sim.store" ["design:store-add" "design:store-runs"]}
         (ev/coverage {:realized {"sim.store/runs" ["design:store-runs"] "sim.store/add" ["design:store-add"]}}
                      ["sim.store"]))
      "a namespace its functions realize elements of is covered by those"))

(deftest what-an-envisioned-design-rests-on-is-read-from-the-design-the-project-holds
  ;; The record names its claims; what each says is in its delta, else the project's canvas.
  (let [dir    (fs/create-temp-dir)
        canvas (str (fs/path dir "canvas" "address.clj"))
        design {:format :design :envisioned true :intent {:seq 1} :summary "s" :scope ["shop.address"]
                :serves {"address-read" [1]}
                :argue [{:element "address-read" :part 1 :premises ["one-reader" "declared-elsewhere"]
                         :because "b"}]
                :design {:claims {"no-loss" {:doc "No address\n   is lost." :owner "address-read"
                                             :reads ["address-read"]}
                                  "gone" nil}}}]
    (try
      (fs/create-dirs (fs/parent canvas))
      (spit canvas (str "(ns canvas.address (:require [fukan.canvas.core :refer [Claim]]))\n"
                        "(Claim one-reader\n  \"Exactly one reader\n   reads the address.\"\n"
                        "  {:evidence \"test\" :owner address-read :reads [address-read]})\n"))
      (with-redefs [nido.design.check/design-of (constantly {:files [canvas]})]
        (is (= [{:id "one-reader" :statement "Exactly one reader reads the address." :owner "address-read"}
                {:id "declared-elsewhere"}
                {:id "no-loss" :statement "No address is lost." :owner "address-read"}]
               (ev/rested-on :brian nil (str dir) design))
            "argued premises first, then the delta's own claims — a removal is none — the delta's
             statement before the canvas's"))
      (finally (fs/delete-tree dir)))))

;; ── generics: what the change states, and the instances it waits on ──────────

(def ^:private gen-design {:establishes {"rule" [1]}})

(def ^:private gen-intent {:goal "Every renderer is pure." :done-when ["Every renderer is pure."]})

(defn- gen-reading [& rows]
  {:status :read :home :facts :nodes (vec rows)
   :flags {:unformed [{:claim "design:pure" :generic true}] :compound [] :unaccounted [] :unresolved []}
   :generics [{:generic "design:pure" :holder "design:rule" :doc "The renderer is pure." :instances 2}]
   :digests {"design:pure" "g1"}})

(deftest a-change-establishing-a-generic-asks-its-form-of-the-generic-once
  (let [r (ev/route (gen-reading) ws gen-intent gen-design)]
    (is (= ["design:pure"] (:judge-form r)) "the generic, never each instance")
    (is (= ["design:pure"] (:stated r)))
    (is (not-any? #(= :unserved (:why %)) (:designer r)) "an established part is not unserved")
    (is (false? (:cleared? r)) "not before the generic is judged well-formed"))
  (testing "a compound generic is the designer's to split, named once"
    (let [r (ev/route (assoc (gen-reading) :generics [{:generic "design:pure" :holder "design:rule" :compound true}]
                             :flags {:unformed [] :compound [] :unaccounted [] :unresolved []})
                      ws gen-intent gen-design)]
      (is (= [{:id "design:pure" :why :compound}] (:designer r)))))
  (testing "once it is well-formed, a change that only establishes clears: its instances are the batches' to make live"
    (let [r (ev/route (assoc (gen-reading) :flags {:unformed [] :compound [] :unaccounted [] :unresolved []})
                      ws gen-intent gen-design)]
      (is (true? (:cleared? r))))))

(deftest an-instance-of-an-element-not-built-yet-waits
  (let [inst (fn [realized] {:node "design:pure@design:feed" :kind :claim :status :due :root-cause true
                             :instance-of "design:pure" :realized realized
                             :why [{:because :no-valid-evidence}] :serves [ob]})]
    (is (nil? (ev/claim-actor (inst false) false)) "due, and no judge's until its element has code")
    (is (= :judge (ev/claim-actor (inst true) false)) "built: the judge rules on it")
    (let [r (ev/route (reading (inst false) (obligation :due)) ws intent design)]
      (is (empty? (:judge-truth r)))
      (is (= ["design:pure@design:feed"] (:waiting r))))))

(deftest a-generic-s-statement-reaches-the-judge-asked-its-form
  (is (str/includes? (ev/judge-prompt (gen-reading) {:judge-form ["design:pure"]}) "The renderer is pure.")))

(deftest establishing-a-part-links-without-an-obligation
  (let [{:strs [workstream]} (ev/workstream-facts ws intent {:establishes {"rule" [1]}} :facts)
        link (first (filter #(= "ws-1:establishes:rule:1" (:id %)) workstream))]
    (is (= {:lower "design:rule" :upper "ws-1:part-1"} (:slots link)) "no :formal, so no obligation")))

(deftest the-standing-design-is-the-intent-of-every-reading
  (is (= [] (ev/standing-facts [])))
  (let [[root & links] (ev/standing-facts ["design:rule"])]
    (is (= "standing" (:id root)))
    (is (= [{:lower "design:rule" :upper "standing"}] (map :slots links))))
  (testing "a holder a drain stood by its bare name is named as the reading names it"
    (let [lowers (fn [home stood]
                   (with-redefs [nido.coordinator.record.fabric/read-standing (constantly stood)]
                     (keep (comp :lower :slots) (get (ev/with-standing "p" home {}) "intent"))))]
      (is (= ["design:rule"] (lowers :facts ["rule"])))
      (is (= ["design:rule"] (lowers :facts ["design:rule" "rule"])) "once, however it was stood")
      (is (= ["canvas.review/rule"] (lowers :canvas ["canvas.review/rule"]))))))


;; ── the change's own claims: argued here, judged true once built ──────────────

(def ^:private one-part {:goal "Show runs." :done-when ["The board lists every run."]})

(defn- failing [c] (assoc c :why [{:because :failed} {:because :rebutted :by ["rb-1"]}]))

(defn- held-argument [] (assoc argument :status :holds))

(deftest main-s-design-says-which-claims-are-the-change-s-own
  (let [base {:nodes [] :digests {"design:kept" "k" "design:reworded" "r0"}}
        tip  {:nodes [{:node "design:kept" :kind :claim} {:node "design:reworded" :kind :claim}
                      {:node "design:new" :kind :claim} {:node "ws-1:part-1" :kind :obligation}]
              :digests {"design:kept" "k" "design:reworded" "r1" "design:new" "n"}}]
    (is (= ["design:new" "design:reworded"] (ev/own-claims base tip))
        "one main does not hold, and one whose statement moved; never one main holds as it is"))
  (let [base {:nodes [{:node "canvas.claims.a/moved" :kind :claim} {:node "canvas.claims.a/reworded" :kind :claim}]
              :digests {"canvas.claims.a/moved" "m" "canvas.claims.a/reworded" "r0"}}
        tip  {:nodes [{:node "canvas.platform.a/moved" :kind :claim} {:node "canvas.platform.a/reworded" :kind :claim}]
              :digests {"canvas.platform.a/moved" "m" "canvas.platform.a/reworded" "r1"}}]
    (is (= {"canvas.platform.a/moved" "canvas.claims.a/moved"} (ev/moved-claims base tip))
        "a claim written elsewhere under its name, its digest the base's, is the base's claim moved")
    (is (= ["canvas.platform.a/reworded"] (ev/own-claims base tip))
        "a claim only moved is not the change's own; one moved and reworded is"))
  (let [base {:nodes [{:node "canvas.claims.a/x" :kind :claim}] :digests {"canvas.claims.a/x" "x"}}
        tip  {:nodes [{:node "canvas.platform.b/x" :kind :claim} {:node "canvas.platform.c/x" :kind :claim}]
              :digests {"canvas.platform.b/x" "x" "canvas.platform.c/x" "x"}}]
    (is (= {} (ev/moved-claims base tip))
        "a name two tip statements hold exempts neither")
    (is (= ["canvas.platform.b/x" "canvas.platform.c/x"] (ev/own-claims base tip))
        "both are the change's own"))
  (testing "statements are counted, never their ids"
    (let [x    {:node "canvas.claims.a/x" :kind :claim}
          y    {:node "canvas.platform.b/x" :kind :claim}
          base {:nodes [x] :digests {"canvas.claims.a/x" "x"}}
          tip  {:nodes [y] :digests {"canvas.platform.b/x" "x"}}
          both (fn [r node] (update r :nodes conj node))]
      (is (= {"canvas.platform.b/x" "canvas.claims.a/x"} (ev/moved-claims base tip)))
      (is (= {} (ev/moved-claims base (both tip y))) "two tip statements under one id exempt neither")
      (is (= {} (ev/moved-claims (both base x) tip)) "nor do two the base holds under one")
      (is (= {} (ev/moved-claims base (both tip {:node "canvas.args.c/x" :kind :justification})))
          "a statement of another sort holds the name too")
      (is (= {"canvas.platform.b/x" "canvas.claims.a/x"}
             (ev/moved-claims base (both tip {:node "canvas.args.c/arg⊗canvas.platform.b/x" :kind :obligation})))
          "an obligation computed about the claim holds no name of its own")))
  (is (= ["sim.board/altered" "sim.board/new" "sim.board/unlinked" "sim.board/unread"]
         (ev/unaccounted-of-change
          {:flags {:unaccounted ["sim.board/old"]}
           :digests {"sim.board/old" "o" "sim.board/kept" "k" "sim.board/altered" "a1" "sim.board/unlinked" "u"}
           :realized {"sim.board/unlinked" ["design:board"]}}
          {:flags {:unaccounted ["sim.board/old" "sim.board/kept" "sim.board/altered" "sim.board/new"
                                 "sim.board/unread" "sim.board/unlinked" "sim.other/x"]}
           :digests {"sim.board/old" "o" "sim.board/kept" "k" "sim.board/altered" "a2" "sim.board/new" "n"
                     "sim.board/unlinked" "u"}}
          #(str/starts-with? % "sim.board/")))
      "added, altered, one with no digest to tell by, or one main accounted for; never one main holds
       as it is — flagged by main (`old`) or not (`kept`, its namespace not itemized there)"))

(deftest a-claim-the-change-states-is-argued-not-judged-true-and-the-design-clears
  (testing "a new claim whose truth fails today waits for the build, and the design clears"
    (let [r (ev/route (assoc (reading (failing claim) (held-argument) (obligation :due)) :own ["design:board-lists"])
                      ws one-part design)]
      (is (empty? (:judge-truth r)))
      (is (empty? (:designer r)) "never refuted at design time: its code is not built yet")
      (is (= ["design:board-lists"] (:waiting r)))
      (is (true? (:cleared? r)))))
  (testing "one nothing has judged is not asked of the judge for its truth either"
    (let [r (ev/route (assoc (reading claim (held-argument) (obligation :due)) :own ["design:board-lists"])
                      ws one-part design)]
      (is (empty? (:judge-truth r)))
      (is (true? (:cleared? r)))))
  (testing "its form is still judged, and holds clearance back until it is"
    (let [r (ev/route (-> (reading claim (held-argument) (obligation :due))
                          (assoc :own ["design:board-lists"])
                          (assoc-in [:flags :unformed] [{:claim "design:board-lists"}]))
                      ws one-part design)]
      (is (= ["design:board-lists"] (:judge-form r)))
      (is (false? (:cleared? r)))))
  (testing "a compound one is the designer's to split"
    (let [r (ev/route (-> (reading claim (held-argument) (obligation :due))
                          (assoc :own ["design:board-lists"])
                          (assoc-in [:flags :compound] [{:claim "design:board-lists"}]))
                      ws one-part design)]
      (is (= [{:id "design:board-lists" :why :compound}] (:designer r)))
      (is (false? (:cleared? r)))))
  (testing "its argument is still judged, and a refuted one is the designer's"
    (let [unjudged (ev/route (assoc (reading claim argument (obligation :due)) :own ["design:board-lists"])
                             ws one-part design)
          refuted  (ev/route (assoc (reading claim (assoc argument :status :rebutted :failed true :rebutted-by ["rb-9"])
                                             (obligation :due))
                                    :own ["design:board-lists"])
                             ws one-part design)]
      (is (= ["ws-1:fulfils:board:1"] (:judge-just unjudged)))
      (is (false? (:cleared? unjudged)))
      (is (some #(= {:id "ws-1:fulfils:board:1" :why :refuted} %) (:designer refuted)))
      (is (false? (:cleared? refuted)))))
  (testing "a claim main already holds is judged true against the code as it is, as before"
    (let [refuted (ev/route (reading (failing claim) (held-argument) (obligation :due)) ws one-part design)
          unknown (ev/route (assoc (reading claim (held-argument) (obligation :due)) :own ["design:other"])
                            ws one-part design)]
      (is (some #(= {:id "design:board-lists" :why :refuted} %) (:designer refuted)))
      (is (false? (:cleared? refuted)))
      (is (= ["design:board-lists"] (:judge-truth unknown)))
      (is (false? (:cleared? unknown)))))
  (testing "an obligation nobody argued still holds the design back"
    (let [r (ev/route (assoc (reading (failing claim) (obligation :due)) :own ["design:board-lists"])
                      ws one-part (dissoc design :argue))]
      (is (some #(= {:id ob :why :unargued} %) (:designer r)))
      (is (false? (:cleared? r)))))
  (testing "an assumption nobody accepted still holds back the obligation resting on it"
    (let [assumed (assoc claim :node "design:assumed" :species :rely :assumption true :root-cause false
                         :why [{:because :unaccepted}])
          r (ev/route (assoc (reading (failing claim) assumed
                                      (assoc (held-argument) :premises ["design:board-lists" "design:assumed"])
                                      (obligation :due))
                             :own ["design:board-lists" "design:assumed"])
                      ws one-part design)]
      (is (= ["design:assumed"] (:person r)))
      (is (= ["design:assumed"] (:awaited r)))
      (is (false? (:cleared? r)))))
  (testing "a claim main holds that waits only on the change's own premise waits with it"
    (let [own-premise (assoc claim :node "design:new" :why [{:because :no-valid-evidence}])
          waits       (assoc claim :root-cause false
                             :why [{:because :premise-not-met :justification "j" :premises ["design:new"]}])
          r (ev/route (assoc (reading waits own-premise (held-argument) (obligation :due)) :own ["design:new"])
                      ws one-part design)]
      (is (true? (:cleared? r)))
      (let [held-back (ev/route (assoc (reading waits own-premise (held-argument) (obligation :due)) :own [])
                                ws one-part design)]
        (is (false? (:cleared? held-back)) "the premise is main's, and unjudged: the judge's first")))))

;; a rely the change's part is argued through, discharged from the change's own new guarantee

(def ^:private promise
  {:node "design:promise" :kind :claim :species :guarantee :status :due :root-cause true
   :why [{:because :no-valid-evidence}] :serves [ob] :footprint ["design:store"] :doc "The store keeps every run."})

(def ^:private rely
  {:node "design:rely" :kind :claim :species :rely :assumption true :status :due :root-cause false
   :why [{:because :premise-not-met :justification "discharge" :premises ["design:promise"]}]
   :serves [ob] :footprint ["design:board"] :doc "The store the board reads keeps every run."})

(def ^:private discharge
  {:node "discharge" :kind :justification :target "design:rely" :premises ["design:promise"] :status :holds :serves []})

(defn- route-rely
  "The routing of a part argued only through `rely`, itself discharged from `promise`, both the
   change's own unless `own` says otherwise."
  [{r :rely p :promise d :discharge :keys [own more flags]
    :or {r rely p promise d discharge own ["design:rely" "design:promise"]}}]
  (ev/route (-> (apply reading (remove nil? (concat [r p d (assoc (held-argument) :premises ["design:rely"])
                                                     (obligation :due)] more)))
                (assoc :own own)
                (update :flags merge flags))
            ws one-part design))

(deftest a-rely-waits-on-the-build-only-with-the-guarantees-that-discharge-it
  (testing "its discharge holds and rests on the change's own unbuilt guarantee: the design clears"
    (let [r (route-rely {})]
      (is (true? (:cleared? r)))
      (is (= ["design:promise" "design:rely"] (:waiting r)))
      (is (= [] (:held-by r) (:awaited r) (:person r) (:judge-truth r) (:judge-just r) (:designer r))))
    (is (true? (:cleared? (route-rely {:rely (assoc rely :species :claim)}))) "a rely stated as a bare assumption")
    (is (true? (:cleared? (route-rely {:own ["design:promise"]}))) "main's own rely, waiting on the same")
    (is (true? (:cleared? (route-rely {:rely (assoc-in rely [:why 0 :premises] ["design:between"])
                                       :more [(assoc rely :node "design:between")]})))
        "through another rely between"))
  (testing "nothing discharges it: the person's"
    (let [r (route-rely {:rely (assoc rely :why [{:because :unaccepted}]) :discharge nil})]
      (is (false? (:cleared? r)))
      (is (= ["design:rely"] (:person r) (:awaited r)))))
  (testing "its discharge is not judged, or was judged not to hold"
    (let [owes     (assoc rely :why [{:because :argument-not-met :justifications ["discharge"]}])
          unjudged (route-rely {:rely owes :discharge (assoc discharge :status :unjudged)})
          refuted  (route-rely {:rely owes :discharge (assoc discharge :status :rebutted :failed true :rebutted-by ["rb-9"])})]
      (is (false? (:cleared? unjudged)))
      (is (= ["discharge"] (:judge-just unjudged)))
      (is (false? (:cleared? refuted)))
      (is (= [{:id "discharge" :status :rebutted :because []}] (:held-by refuted)))))
  (testing "a premise of its discharge is main's, and unjudged, refuted or read by nothing"
    (is (= [false ["design:promise"]] ((juxt :cleared? :judge-truth) (route-rely {:own ["design:rely"]}))))
    (let [r (route-rely {:own ["design:rely"] :promise (failing promise)})]
      (is (false? (:cleared? r)))
      (is (= [{:id "design:promise" :why :refuted}] (:designer r))))
    (is (= [false [{:id "design:promise" :status :moot :because []}]]
           ((juxt :cleared? :held-by) (route-rely {:promise (assoc promise :status :moot :why [])}))))
    (is (= [false [{:id "design:promise" :status :absent :because []}]]
           ((juxt :cleared? :held-by) (route-rely {:promise nil})))))
  (testing "a premise of its discharge is the change's own, and owed for its form"
    (is (false? (:cleared? (route-rely {:promise (assoc promise :why [{:because :compound}])
                                        :flags {:compound [{:claim "design:promise"}]}})))))
  (testing "a premise of its discharge is the change's own, and no guarantee: the build does not make it true"
    (doseq [p [(assoc promise :species :requirement) (assoc promise :species :some-new-type)]]
      (let [r (route-rely {:promise p})]
        (is (false? (:cleared? r)))
        (is (= [{:id "design:promise" :status :due :because [:no-valid-evidence]}] (:held-by r)))))
    (is (true? (:cleared? (route-rely {:promise (assoc promise :species :claim)})))
        "a guarantee by its kind alone is one")
    (is (true? (:cleared? (ev/route (assoc (reading (dissoc claim :species) (held-argument) (obligation :due))
                                           :own ["design:board-lists"])
                                    ws one-part design)))
        "so is every claim that is no assumption where the project's fukan tells no type"))
  (testing "a premise of its discharge is an assumption nobody accepted"
    (let [r (route-rely {:promise (assoc promise :species :assumption :assumption true :why [{:because :unaccepted}])})]
      (is (false? (:cleared? r)))
      (is (= ["design:promise"] (:person r) (:awaited r)))))
  (testing "something else is wrong with the rely itself"
    (doseq [b [:rebutted :failed :compound :broken :some-new-reason]]
      (let [r (route-rely {:rely (update rely :why conj {:because b})})]
        (is (false? (:cleared? r)) (str b))
        (is (some #{"design:rely"} (map :id (:held-by r))) (str b)))))
  (testing "a world assumption is met by acceptance alone, whatever argues for it"
    (is (false? (:cleared? (route-rely {:rely (assoc rely :species :assumption)})))))
  (testing "a reading that does not say what the rely waits for, or what sort of claim it is"
    (is (false? (:cleared? (route-rely {:rely (assoc rely :why [{:because :premise-not-met :justification "discharge"}])}))))
    (is (false? (:cleared? (route-rely {:rely (assoc rely :why [])}))))
    (is (false? (:cleared? (route-rely {:rely (dissoc rely :species)})))))
  (testing "relies discharged from each other"
    (let [r (route-rely {:rely (assoc-in rely [:why 0 :premises] ["design:other"])
                         :more [(assoc-in (assoc rely :node "design:other") [:why 0 :premises] ["design:rely"])]})]
      (is (false? (:cleared? r)))
      (is (= ["design:other" "design:rely" ob] (map :id (:held-by r)))))))

(deftest what-holds-a-design-back-is-named-where-nobody-is-asked-for-it
  (is (= [] (:held-by (ev/route (reading claim (held-argument) (obligation :due)) ws one-part design)))
      "the judge is asked for it")
  (is (= [] (:held-by (ev/route (assoc (reading claim argument (obligation :due)) :own ["design:board-lists"])
                                ws one-part design)))
      "and for an argument nobody judged")
  (is (= [{:id "p" :status :moot :because []}]
         (:held-by (ev/route (reading (assoc claim :root-cause false
                                             :why [{:because :premise-not-met :justification "j" :premises ["p"]}])
                                      {:node "p" :kind :claim :status :moot} (held-argument) (obligation :due))
                             ws one-part design)))
      "the premise that is not met, never the claim waiting on it"))

(deftest the-clearance-awaits-only-the-assumptions-a-part-is-argued-only-through
  (let [assumed (fn [id & whys] {:node id :kind :claim :status :due :assumption true :serves [ob]
                                 :why (mapv #(hash-map :because %) whys)})
        arg     (fn [id target premises & [m]]
                  (merge {:node id :kind :justification :target target :status :holds :premises premises} m))
        truth   (assoc claim :node "d")
        a       (assumed "a" :unaccepted)
        awaited (fn [& rows] (:awaited (ev/route (apply reading (obligation :due) rows) ws one-part design)))]
    (is (= ["a"] (awaited a (arg "j1" ob ["a"]))))
    (testing "an argument waiting only on the judge carries the part without it"
      (is (= [] (awaited a truth (arg "j1" ob ["a"]) (arg "j2" ob ["d"]))))
      (is (= [] (awaited a (assoc truth :status :live) (arg "j1" ob ["a"]) (arg "j2" ob ["d"] {:status :unjudged})))))
    (testing "a refuted argument carries nothing"
      (is (= ["a"] (awaited a truth (arg "j1" ob ["a"]) (arg "j2" ob ["d"] {:status :rebutted :failed true})))))
    (testing "two arguments, each through an assumption of its own, await both"
      (is (= ["a" "b"] (awaited a (assumed "b" :unaccepted) (arg "j1" ob ["a"]) (arg "j2" ob ["b"])))))
    (testing "it is found through the claims between, and those argued in a circle carry nothing"
      (let [r (fn [id] (assumed id :premise-not-met))]
        (is (= ["a"] (awaited a (r "r") (arg "j1" ob ["r"]) (arg "j2" "r" ["a"]))))
        (is (= [] (awaited a truth (r "r") (arg "j1" ob ["r"]) (arg "j2" "r" ["a"]) (arg "j3" "r" ["d"]))))
        (is (= ["a"] (awaited a (r "r") (r "s") (arg "j1" ob ["r"]) (arg "j2" "r" ["a"])
                              (arg "j3" "r" ["s"]) (arg "j4" "s" ["r"]))))))
    (testing "one a finding stands against is awaited, with what its own argument rests on"
      (is (= ["a"] (awaited (assumed "a" :rebutted) (arg "j1" ob ["a"]))))
      (is (= ["a" "r"] (awaited a (assumed "r" :rebutted :premise-not-met)
                                (arg "j1" ob ["r"]) (arg "j2" "r" ["a"])))))
    (testing "a compound or a broken one is awaited where the ledger says nobody accepted it"
      (doseq [why [:compound :broken]]
        (is (= [] (awaited (assumed "a" why) (arg "j1" ob ["a"]))))
        (is (= ["a"] (awaited (assoc (assumed "a" why) :unaccepted true) (arg "j1" ob ["a"]))))))))

(deftest an-assumption-only-acceptance-could-meet-is-marked-while-nobody-accepted-it
  (let [rely    (assoc claim :assumption true :species :rely :why [{:because :compound}])
        arg     (fn [& {:as m}] (merge {:node "j" :kind :justification :target (:node claim) :premises []} m))
        refuted (arg :status :rebutted :failed true)
        ac      (fn [digest] (rec-at 100 {:id "ac-1" :of (:node claim) :read digest :by "person"}))
        marked? (fn [records & rows]
                  (boolean (:unaccepted (first (:nodes (ev/with-unruled (apply reading rows) records))))))]
    (is (true? (marked? [] rely)))
    (is (true? (marked? [(ac "d-then")] rely)) "accepted as it read before")
    (is (false? (marked? [(ac "d1")] rely)))
    (is (true? (marked? [] rely refuted)))
    (is (false? (marked? [] rely refuted (arg :node "j2" :status :unjudged))) "the judge may let it stand")
    (is (true? (marked? [] (assoc rely :species :assumption) (arg :status :holds))) "no argument meets it")
    (is (false? (marked? [] (assoc rely :status :live :why []))))
    (is (false? (marked? [] claim)) "a guarantee is not accepted")))

(deftest the-designer-owes-only-what-the-change-made-unaccounted
  (let [r (ev/route (-> (reading claim)
                        (assoc-in [:flags :unaccounted] ["sim.board/stray" "sim.board/added" "sim.other/x"])
                        (assoc :main-unaccounted ["sim.board/stray"]))
                    ws intent design)]
    (is (some #(= {:id "sim.board/added" :why :unaccounted} %) (:designer r))
        "a public function the change adds in a scope namespace is owed")
    (is (not-any? #(= "sim.board/stray" (:id %)) (:designer r))
        "one main already left unaccounted for is not this change's")))

(deftest a-name-the-change-s-design-brings-for-unwritten-code-waits-on-the-build
  (is (= ["design:new" "sim.board/later"]
         (ev/unresolved-of-change {:flags {:unresolved ["sim.board/gone"]} :digests {"design:held" "h"}}
                                  {:flags {:unresolved ["sim.board/gone" "sim.board/later" "design:held" "design:new"]}}))
      "never one main leaves unanswered, nor one main holds a node by")
  (is (= []
         (ev/unresolved-of-change {:flags {:unresolved []} :names #{"sim.board/taken"}}
                                  {:flags {:unresolved ["sim.board/taken"]}}))
      "nor one main's design mentions and answered, whatever mentions it")
  (is (= ["sim.board/gone"]
         (ev/unresolved-of-main {:flags {:unresolved ["sim.board/gone" "sim.board/answered-since"]}}
                                {:flags {:unresolved ["sim.board/gone" "sim.board/later"]}})))
  (let [rd (-> (reading (assoc claim :status :live) (held-argument) (obligation :live))
               (assoc-in [:flags :unresolved] ["sim.board/later" "sim.board/gone" "sim.board/removed"])
               (assoc :own-unresolved ["sim.board/later"] :main-unresolved ["sim.board/gone"]))
        r  (ev/route rd ws one-part design)]
    (is (= [{:id "sim.board/removed" :why :unresolved}] (filter #(= :unresolved (:why %)) (:designer r)))
        "one whose answer the change took away is the designer's; main's is nobody's, the change's waits")
    (is (true? (:cleared? (ev/route (update-in rd [:flags :unresolved] (partial remove #{"sim.board/removed"}))
                                    ws one-part design))))))

(deftest an-argument-is-judged-on-its-premises-as-if-true
  (let [prompt (ev/judge-prompt (reading claim argument) {:judge-just ["ws-1:fulfils:board:1"]})]
    (is (str/includes? prompt "would suffice if true, never whether the code does this today"))))

(deftest a-drain-census-finds-the-generics-a-held-design-names-by-its-own-ids
  ;; A design nido holds reads its elements as `design:<name>`; the claim names its holders bare.
  (let [holders ["database-connection"]
        reading {:home     :facts
                 :generics [{:generic "design:reaches-database-through-a-door"
                             :holder "design:database-connection" :doc "Through a door."}]
                 :nodes    [{:node "i@domain" :kind :claim :status :due
                             :instance-of "design:reaches-database-through-a-door"
                             :why [{:because :no-valid-evidence}]}
                            {:node "i@mcp" :kind :claim :status :live
                             :instance-of "design:reaches-database-through-a-door"}]}
        hs      (#'ev/census-holders reading holders)]
    (is (= ["design:database-connection"] hs))
    (is (= {:bound 2 :remaining 1} (select-keys (drain/census-of reading hs) [:bound :remaining]))
        "the census binds the generic's instances")
    (is (= ["database-connection"] (#'ev/census-holders (assoc reading :home :canvas) holders))
        "a canvas names its holders as written")))

(deftest every-reading-of-a-tree-reads-the-same-code
  ;; the Design stage, a drain's census and the implementation review read one choice of code
  ;; (`ev/tip-src`), so a function's fingerprint — its calls among it — is the same in each
  (let [wt (str (fs/create-temp-dir {:prefix "nido-tip-src"}))]
    (try
      (doseq [f ["src/main/app/store.clj" "src/main/app/cmd/a.clj" "src/test/app/store_test.clj"]]
        (fs/create-dirs (fs/parent (fs/path wt f)))
        (spit (str (fs/path wt f)) "(ns x)"))
      (spit (str (fs/path wt "deps.edn")) (pr-str {:paths ["src/main" "resources"]}))
      (is (= ["src/main"] (ev/tip-src wt))
          "the source roots deps.edn declares that hold Clojure: never the tests beside them")
      (fs/delete-if-exists (fs/path wt "deps.edn"))
      (is (= ["src"] (ev/tip-src wt)) "with no deps.edn, the conventional roots, read from the outermost held")
      (finally (fs/delete-tree wt)))))

(deftest a-tree-s-whole-code-is-read-only-when-every-declared-root-is-there
  (let [wt    (str (fs/create-temp-dir {:prefix "nido-whole-code"}))
        with! (fn [deps] (spit (str (fs/path wt "deps.edn")) (pr-str deps)) (#'ev/whole-code? wt))]
    (try
      (is (false? (#'ev/whole-code? wt)) "no deps.edn: the roots are guessed")
      (doseq [d ["src/main" "resources"]] (fs/create-dirs (fs/path wt d)))
      (is (true? (with! {:paths ["src/main" "resources"]})) "a root holding no Clojure leaves nothing out")
      (is (true? (with! {:paths ["./src/main"]})))
      (doseq [[paths why] {["src/main" "src/js"] "a declared root is missing"
                           ["src/main" :more]    "an alias names roots"
                           ["src/main" "."]      "the root itself is never read"
                           ["src/main" "../lib"] "outside the tree"
                           ["src/main" "/lib"]   "absolute"
                           []                    "none declared"}]
        (is (false? (with! {:paths paths})) why))
      (is (false? (with! {:deps {}})) "no :paths at all")
      (finally (fs/delete-tree wt)))))

(deftest a-claim-due-for-an-argument-not-met-is-the-argument-s-never-the-person-s
  (let [row (fn [& why] {:node "c" :kind :claim :status :due :root-cause true :assumption true
                         :why (vec (for [b why] {:because b}))})]
    (is (= :argument (ev/claim-actor (assoc (row) :why [{:because :argument-not-met :justifications ["j"]}]) false))
        "an assumption a discharge argues for: the judge's argument, not the person's acceptance")
    (is (= :argument (ev/claim-actor (row :argument-not-met :rebutted) false)))
    (is (= :person (ev/claim-actor (row :unaccepted) false)) "nothing argues for it: the person's")
    (is (= :person (ev/claim-actor (row :rebutted) false)))
    (is (= :argument (ev/claim-actor (dissoc (row :argument-not-met) :assumption) false))
        "a guarantee due only for its argument")
    (is (= :judge (ev/claim-actor (dissoc (row :no-valid-evidence :argument-not-met) :assumption) false))
        "a guarantee with no valid evidence is still judged for its truth")))

;; ── the fabric's laws: a reading, never a refusal ───────────────────────────

(def ^:private owned
  {:structure :fukan.fabric.claim/Claim :law "every claim has an owner" :key :owned :vars ["?c"]})

(deftest a-probe-offender-is-taken-out-of-the-laws
  (let [r (ev/without-probes {:laws [(assoc owned :offenders [["nido-probe:a.b:reads"] ["design:x"]])
                                     {:structure :fukan.fabric.role/Role :law "played" :vars ["?r"]
                                      :offenders [["nido-probe:a.b" "guarantee"]]}
                                     {:structure :fukan.fabric.role/Role :law "bounded" :undecided :evaluate
                                      :reason "boom"}]})]
    (is (= [(assoc owned :offenders [["design:x"]])
            {:structure :fukan.fabric.role/Role :law "bounded" :undecided :evaluate :reason "boom"}]
           (:laws r))
        "an offender naming a probe is the probe's; a law left with none is no row; an undecided one stays")))

(deftest the-laws-a-change-breaks-are-told-apart-from-mains
  (let [base  {:laws [(assoc owned :offenders [["a"]])]}
        tip   {:laws [(assoc owned :offenders [["a"] ["b"]])
                      {:structure :fukan.fabric.role/Role :law "played" :offenders [["r"]]}]}
        whole {:laws (conj (:laws tip)
                           {:structure :fukan.fabric.role/Role :law "bounded" :undecided :over-budget :reason "slow"}
                           {:structure :fukan.fabric.claim/Claim :law "owned below" :offenders [["z"]]})}
        split (ev/laws-of-change base tip whole)]
    (is (= [(assoc owned :offenders [["b"]])
            {:structure :fukan.fabric.role/Role :law "played" :offenders [["r"]]}]
           (:own split))
        "an offender the base does not hold is the change's, of a law main breaks too or not")
    (is (= [(assoc owned :offenders [["a"]])] (:main split))
        "main's: what the base shows it held")
    (is (= [{:structure :fukan.fabric.claim/Claim :law "owned below" :offenders [["z"]]}] (:unattributed split))
        "an offender only the whole reading's extra code reaches is told apart from nothing")
    (is (= ["bounded"] (map :law (:undecided split))))
    (testing "with no base nothing is the change's"
      (is (= {:own [] :main (:laws tip) :unattributed [] :undecided [] :attributed? false} (ev/laws-of-change nil tip))))
    (testing "what a review verb prints"
      (let [ls (ev/law-lines split)]
        (is (str/starts-with? (first ls) "fabric laws"))
        (is (some #(= "  this change breaks fukan.fabric.claim/Claim — every claim has an owner [owned]: 1 offending (b)" %) ls))
        (is (some #(str/includes? % "main already breaks 1 law(s), 1 offending") ls))
        (is (some #(str/includes? % "undecided (over-budget)") ls)))
      (is (= [] (ev/law-lines (ev/laws-of-change {:laws []} {:laws []}))) "every law held: nothing"))))

(deftest a-law-is-the-same-law-by-its-key-whatever-its-text
  (let [base {:laws [(assoc owned :law "old wording" :offenders [["a"]])]}
        tip  {:laws [(assoc owned :offenders [["a"]])]}]
    (is (= [] (:own (ev/laws-of-change base tip))) "reworded, the same key: main's offender, not the change's")))

(deftest a-law-main-s-reading-could-not-decide-is-told-apart-from-nothing
  (let [base  {:laws [(assoc owned :undecided :over-budget :reason "slow")]}
        tip   {:laws [(assoc owned :offenders [["a"] ["b"]])]}
        split (ev/laws-of-change base tip)]
    (is (= [] (:own split)) "never the change's: the base never said which offenders were main's")
    (is (= [] (:main split)) "nor main's")
    (is (= [(assoc owned :offenders [["a"] ["b"]])] (:unattributed split)))
    (is (some #(str/includes? % "not told apart — main's reading did not show it either way: fukan.fabric.claim/Claim — every claim has an owner [owned]: 2 offending")
              (ev/law-lines split)))))

(deftest a-base-that-could-not-decide-the-tier-tells-nothing-apart
  (let [base  {:laws [{:structure nil :law "the fabric tier's laws" :undecided :error :reason "boom"}]}
        tip   {:laws [(assoc owned :offenders [["a"]])]}
        split (ev/laws-of-change base tip)]
    (is (= [] (:own split)))
    (is (= [] (:main split)))
    (is (= [(assoc owned :offenders [["a"]])] (:unattributed split)))))

(deftest an-offender-only-the-narrower-tip-shows-is-not-the-change-s
  (let [tip   {:laws [(assoc owned :offenders [["a"]])]}
        split (ev/laws-of-change {:laws []} tip {:laws []})]
    (is (= [] (:own split)) "the whole reading holds the law: the partial one's offender was an artefact")
    (is (= [] (:unattributed split)))))

(deftest a-claim-written-in-its-owners-form-is-read-with-that-owner
  ;; fukan's clauses on elements: a claim inside an element's form is owned by that element, and
  ;; states no :owner of its own
  (let [dir    (fs/create-temp-dir)
        canvas (str (fs/path dir "canvas" "address.clj"))
        design {:format :design :envisioned true :intent {:seq 1} :summary "s" :scope ["shop.address"]
                :argue [{:element "address" :part 1 :premises ["one-reader" "reads-in-order" "top"]
                         :because "b"}]}]
    (try
      (fs/create-dirs (fs/parent canvas))
      (spit canvas (str "(ns canvas.address)\n"
                        "(Module address \"The address.\" {}\n"
                        "  (Operation read! \"Read it.\" {}\n"
                        "    (Claim one-reader \"Exactly one reader.\" {:evidence \"test\"}))\n"
                        "  (Guarantee reads-in-order \"Reads come in order.\" {:source \"judged\"}))\n"
                        "(Claim top \"At top level.\" {:owner address :reads [address]})\n"))
      (with-redefs [nido.design.check/design-of (constantly {:files [canvas]})]
        (is (= [{:id "one-reader" :statement "Exactly one reader." :owner "read!"}
                {:id "reads-in-order" :statement "Reads come in order." :owner "address"}
                {:id "top" :statement "At top level." :owner "address"}]
               (ev/rested-on :brian nil (str dir) design))))
      (finally (fs/delete-tree dir)))))

(deftest a-base-file-that-could-not-be-read-leaves-the-base-undecidable
  ;; a base missing a file would read as a smaller design, and what it lacks as the change's own
  (let [read? (atom false)]
    (with-redefs-fn {#'ev/home                                (constantly :canvas)
                     #'ev/with-standing                       (constantly {})
                     #'nido.design.check/liveness             (fn [& _] (reset! read? true) {:status :read :nodes []})
                     #'nido.platform.jj/materialize-files!
                     (fn [& _] (throw (ex-info "src/a.clj could not be read" {:unreadable "src/a.clj"})))}
      (fn []
        (let [r (ev/read-base! :p "/wt" "9a9a" ["src/a.clj"] [] "base")]
          (is (= :undecidable (:status r)))
          (is (str/includes? (str (:error r)) "src/a.clj could not be read"))
          (is (false? @read?) "nothing is read in its place"))))))
