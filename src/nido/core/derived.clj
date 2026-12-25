(ns nido.core.derived
  "The relations nido keeps of its workstreams, as declarations: what each is grouped and keyed by, what
   it reads, and the function that makes its rows, by name. A reading's functions live above the core,
   which names them here and requires them nowhere.

   HIDES how each reading is cut into relations, so that what a fact cannot move is not computed again.

   By family: `state`, the parts of a workstream's state; `ledger`, its ledger's index and what that
   alone says. A path in any row is as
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

(def ^{:malli/schema :map} relations
  "Every relation of every family."
  (merge state ledger))

(def ^{:malli/schema [:vector :keyword]} entry-readers
  "The relations whose functions read what an entry or a record says, which a parse is kept for. A read
   by any other is counted as undeclared."
  [:ws-closure :loop-progress])
