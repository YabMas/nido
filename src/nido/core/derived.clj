(ns nido.core.derived
  "The relations nido keeps of its workstreams, as declarations: what each is grouped and keyed by, what
   it reads, and the function that makes its rows, by name. A reading's functions live above the core,
   which names them here and requires them nowhere.

   HIDES how each reading is cut into relations, so that what a fact cannot move is not computed again.

   By family: `state`, the parts of a workstream's state; `ledger`, its ledger's index and what that
   alone says; `standing`, how its designs stand. A path in any row is as
   it is under this home."
  (:require [nido.core.aspects :as aspects]))

(def ^:private entries-bound
  "The most entries of one ledger a reading is handed. Exceeding a bound fails the step, so each is far
   above what any workstream holds."
  8192)

(defn- reading
  "The symbol of function `f` of the relations of `family`."
  [family f]
  (symbol (str "nido.coordinator.reading.relation." (name family)) (name f)))

(defn- live "The read that says a stream is a workstream." [] {:rel :ws-live :bounded 1})
(defn- entries "A read of the entries of one workstream in relation `rel`." [rel] {:rel rel :bounded entries-bound})

(def ^{:malli/schema :map} state
  "What the readings read of a workstream's state, each part a relation, so a fact that moves one part
   reaches the readings of that part alone."
  {:ws-view     {:select {:from :ws-state :where `aspects/view?}}
   :ws-aspect   {:group [:ws] :key [:ws :aspect] :fn `aspects/aspects :reads {:view {:rel :ws-view :bounded 1}}}
   :ws-live     {:select {:from :ws-aspect :where `aspects/live-aspect?}}
   :ws-record   {:select {:from :ws-aspect :where `aspects/record-aspect?}}
   :ws-sessions {:select {:from :ws-aspect :where `aspects/sessions-aspect?}}
   :ws-units    {:select {:from :ws-aspect :where `aspects/units-aspect?}}
   :ws-core     {:select {:from :ws-aspect :where `aspects/core-aspect?}}
   ;; the core's own close, which a discarded stream keeps too
   :core-closed {:select {:from :ws-state :where `aspects/closed-head?}}})

(def ^{:malli/schema :map} ledger
  "The ledger's index, and what one workstream's own facts say of it."
  (let [f #(reading :workstream %)]
    {:ledger-index    {:group [:ws] :key [:ws :seq] :reads {:e {:rel :ledger-entry}}
                       :fold {:init {} :add (f :index-add) :touches (f :index-touches) :extract (f :index-extract)}}
     :closure-entries {:select {:from :ledger-index :where (f :closure-entry?)}}
     :ws-closure      {:group [:ws] :key [:ws] :fn (f :closure)
                       :reads {:live (live) :entries (entries :closure-entries)}}
     :binding         {:group [:ws] :key [:ws] :reads {:b {:rel :recipe-bound}}
                       :fold {:init nil :add (f :binding-add) :extract (f :binding-extract) :order (f :fact-order)}}
     ;; the progress of the review its claim names, which the loop's own stream records
     :loop-progress   {:group [:ws] :key [:ws] :reads {:r {:rel :record}}
                       :fold {:init nil :add (f :progress-add) :extract (f :progress-extract)}}
     :claim-loop      {:group [:ws] :key [:ws] :fn (f :claim-loop) :reads {:core {:rel :ws-core :bounded 1}}}
     :claim-progress  {:join {:left :claim-loop :right :loop-progress :on [[:loop :ws]] :bounded {:left 64}}
                       :key [:ws :loop]}}))

(def ^:private design-key
  "What a design's standing is kept by: the design and the chains its footing names, so a chain's row
   reaches the designs on that chain alone, and a design whose chain is renamed leaves one group for
   another."
  [:ws :design-seq :premise-chain :goal-chain :base-goal-chain])

(def ^:private premises-key "A design and the survey it is written over." [:ws :about :premise])

(def ^{:malli/schema :map} standing
  "How each design of a workstream stands."
  (let [f #(reading :standing %)
        chain (fn [rel on] {:rel rel :by [:ws :chain] :on [:ws on] :broadcast true :bounded 1})]
    {:standing-entries {:select {:from :ledger-index :where (f :standing-entry?)}}
     ;; what each cites: every relation below reads these, and parses only what a standing weighs whole
     :standing-marks   {:group [:ws :seq] :key [:ws :seq] :fn (f :mark)
                        :reads {:e {:rel :standing-entries :bounded 1}}}
     :footing-marks    {:select {:from :standing-marks :where 'nido.coordinator.reading.standing/places?}}
     :baseline-marks   {:select {:from :standing-marks :where (f :baseline?)}}
     :intent-marks     {:select {:from :standing-marks :where (f :intent?)}}
     :baseline-chains  {:group [:ws] :key [:ws :chain] :fn (f :chains) :reads {:marks (entries :baseline-marks)}}
     :goal-chains      {:group [:ws] :key [:ws :chain] :fn (f :chains) :reads {:marks (entries :intent-marks)}}
     :design-footing   {:group [:ws] :key design-key :fn (f :footings)
                        :reads {:live (live) :marks (entries :footing-marks)}}
     :premised-designs {:select {:from :standing-marks :where (f :premised?)}}
     :premises-cold    {:group premises-key :key premises-key :fn (f :never)
                        :reads {:design {:rel :premised-designs :bounded 1}}}
     :design-premises  {:group premises-key :key premises-key :fn (f :premises) :tier :premises-cold
                        :reads {:design {:rel :premised-designs :bounded 1}
                                :survey {:rel :baseline-marks :by [:ws :seq] :on [:ws :premise]
                                         :broadcast true :bounded 1}}}
     :standing-cold    {:group design-key :key design-key :fn (f :never)
                        :reads {:footing {:rel :design-footing :bounded 1}}}
     :standing         {:group design-key :key design-key :fn (f :standing) :tier :standing-cold
                        :reads {:footing   {:rel :design-footing :bounded 1}
                                :about     {:rel :standing-marks :by [:ws :about] :on [:ws :design-seq]
                                            :broadcast true :bounded entries-bound}
                                :premises  {:rel :design-premises :by [:ws :about] :on [:ws :design-seq]
                                            :broadcast true :bounded 1}
                                :premise   (chain :baseline-chains :premise-chain)
                                :goal      (chain :goal-chains :goal-chain)
                                :base-goal (chain :goal-chains :base-goal-chain)}}}))

(def ^{:malli/schema :map} relations
  "Every relation of every family."
  (merge state ledger standing))

(def ^{:malli/schema [:vector :keyword]} entry-readers
  "The relations whose functions read what an entry or a record says, which a parse is kept for. A read
   by any other is counted as undeclared."
  [:ws-closure :loop-progress :standing-marks :design-premises :standing])
