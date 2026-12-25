(ns nido.review.own-state-test
  (:require [clojure.test :refer [deftest is testing]]
            [nido.review.own-state :as own]))

(def ^:private accepted-by-nobody
  "A row as fukan's liveness reading prints it, copied from one of nido's own readings."
  {:assumption true, :realized false, :why [{:because :unaccepted}], :name "memavailable-estimates-room",
   :species :assumption, :footprint ["canvas.requirements.admission/Host"],
   :node "canvas.requirements.admission/memavailable-estimates-room",
   :serves ["canvas.requirements.admission/admission-brings-about-heavy-starts⊗canvas.requirements.admission/room-never-destroys-work"
            "canvas.requirements.admission/admission-brings-about-heavy-starts⊗canvas.requirements.admission/starts-only-when-it-fits"],
   :level "intent", :root-cause true, :status :due, :kind :claim,
   :doc "MemAvailable, less what admitted allocations still owe, is a good enough estimate of the\n   memory a start may use."})

(defn- because
  "The `:why` fukan gives for a claim of which the facts given are so — `why` in its
   fukan.fabric.liveness: the last three reasons only where nothing else is named."
  [{:keys [species verdict accepted? finding? compound? argument unanswered? rule-fails?]}]
  (let [world?      (= :assumption species)
        assumption? (contains? #{:assumption :rely} species)
        w (cond-> []
            compound?                             (conj {:because :compound})
            (and world? (= :fails verdict))       (conj {:because :broken})
            (and (not world?) (or rule-fails? (= :fails verdict))) (conj {:because :failed})
            finding?                              (conj {:because :rebutted :by ["rb"]})
            (= :premise argument)                 (conj {:because :premise-not-met :justification "j" :premises ["p"]})
            unanswered?                           (conj {:because :unanswered}))
        unmet (when (and (not world?) (#{:unjudged :refuted} argument)) {:because :argument-not-met :justifications ["j"]})]
    (cond (seq w)                w
          assumption?            [(or (when-not accepted? unmet) {:because :unaccepted})]
          (not= :holds verdict)  (cond-> [{:because :no-valid-evidence}] unmet (conj unmet))
          :else                  [])))

(defn- met?
  "fukan's rule (`fabric-met`), of a claim no argument for which is met — or, with `argued?`, one is."
  [{:keys [species verdict accepted? finding? compound? rule-fails? argued?]}]
  (and (not finding?) (not compound?) (not rule-fails?)
       (case species
         :assumption (and accepted? (not= :fails verdict))
         :rely       (or argued? accepted?)
         (or argued? (= :holds verdict)))))

(defn- acceptance-alone?
  "Whether nobody accepted the assumption and no argument could still meet it."
  [{:keys [species accepted? argument]}]
  (and (contains? #{:assumption :rely} species) (not accepted?)
       (or (= :assumption species) (contains? #{nil :refuted} argument))))

(defn- row [{:keys [species verdict unanswered? rule-fails?] :as facts}]
  (merge (select-keys accepted-by-nobody [:node :name :doc :kind :level :footprint :serves])
         {:species species :realized true :status (if (met? facts) :live :due)}
         (when (contains? #{:assumption :rely} species) {:assumption true})
         (when (or unanswered? rule-fails?) {:computed true})
         (when (= :holds verdict) {:passed true})
         (when (acceptance-alone? facts) {:unaccepted true})
         (when-not (met? facts) {:why (because facts)})))

(def ^:private every-claim
  (for [species [:claim :guarantee :requirement :rely :assumption]
        verdict [nil :holds :fails]
        accepted? (if (#{:rely :assumption} species) [false true] [false])
        finding? [false true]
        compound? [false true]
        argument [nil :unjudged :refuted :premise]
        unanswered? (if (or verdict (= :assumption species)) [false] [false true])
        rule-fails? (if (or verdict unanswered? (= :assumption species)) [false] [false true])]
    {:species species :verdict verdict :accepted? accepted? :finding? finding? :compound? compound?
     :argument argument :unanswered? unanswered? :rule-fails? rule-fails?}))

(deftest a-claim-s-own-state-is-what-is-so-of-it-whatever-reasons-fukan-names
  (testing "every reason fukan gives is among the rows, alone and beside a finding"
    (let [given (into #{} (map #(set (map :because (:why (row %))))) every-claim)]
      (doseq [reason [:compound :broken :failed :premise-not-met :unanswered]]
        (is (contains? given #{reason}))
        (is (contains? given #{reason :rebutted})))
      (doseq [reason [:rebutted :no-valid-evidence :argument-not-met :unaccepted]]
        (is (contains? given #{reason})))
      (is (not-any? #(and (% :rebutted) (some % [:no-valid-evidence :argument-not-met :unaccepted])) given)
          "the three a finding hides")))
  (doseq [{:keys [species verdict finding? compound? unanswered? rule-fails?] :as facts} every-claim
          :let [r     (row facts)
                state (own/own-state r)
                assumption? (contains? #{:rely :assumption} species)
                wrong?      (or compound? unanswered? rule-fails? (= :fails verdict))]]
    (testing (pr-str facts (:why r))
      (is (= (= :holds verdict) (contains? state :verdict-holds)))
      (is (= (and (not (met? facts)) (not assumption?) (not wrong?)) (contains? state :awaits-verdict)))
      (is (= (boolean (and assumption? (or finding? (acceptance-alone? facts))))
             (contains? state :awaits-acceptance))
          "whatever else is wrong with it")
      (is (= (boolean (and (not (met? facts)) assumption? (met? (assoc facts :accepted? true :finding? false))))
             (contains? state :acceptance-lifts))
          "the findings against it are accepted with it")
      (is (= (boolean (and (not (met? facts)) (not= :assumption species) (met? (assoc facts :argued? true))))
             (contains? state :argument-lifts)))
      (is (= (and finding? (= :holds verdict) (not assumption?) (not compound?)) (own/finding-alone? r))))))

(deftest a-row-fukan-printed-reads-as-it-stands
  (is (= #{:awaits-acceptance :acceptance-lifts} (own/own-state accepted-by-nobody)))
  (is (= #{:awaits-acceptance :acceptance-lifts} (own/own-state (assoc accepted-by-nobody :why [{:because :rebutted :by ["rb"]}])))
      "a finding stands against it, and fukan no longer says nobody accepted it")
  (doseq [reason [:compound :broken :a-reason-to-come]]
    (is (= #{:awaits-acceptance}
           (own/own-state (assoc accepted-by-nobody :why [{:because reason} {:because :rebutted :by ["rb"]}]))))
    (is (= #{} (own/own-state (assoc accepted-by-nobody :why [{:because reason}])))
        "the reading does not say whether anyone accepted it"))
  (is (= #{} (own/own-state (-> accepted-by-nobody (assoc :status :live) (dissoc :why)))))
  (is (= #{} (own/own-state nil)) "a claim the reading does not hold"))

(deftest a-verdict-is-no-use-to-a-claim-that-has-nothing-to-judge-or-something-to-change
  (let [due (fn [& {:as m}] (merge {:kind :claim :species :guarantee :status :due :why [{:because :rebutted :by ["rb"]}]} m))]
    (is (= #{:awaits-verdict} (own/own-state (due))))
    (is (= #{:argument-lifts} (own/own-state (due :computed true :why [{:because :unanswered}]))))
    (is (= #{} (own/own-state (due :computed true))))
    (is (= #{} (own/own-state (due :instance-of "g" :realized false))) "its element is not built")
    (is (= #{} (own/own-state (due :why [{:because :a-reason-to-come}]))))
    (is (false? (own/finding-alone? (due :passed true :unruled true))) "judged without the judge's rule")))
