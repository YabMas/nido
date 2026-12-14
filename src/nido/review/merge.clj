(ns nido.review.merge
  "Bringing a forked unit's design back into its parent, as an envisioned design.

   The merged design is DERIVED, not authored: it is the parent's current design — its intent, the
   elements serving each part of it and the arguments that they do — with the scope of both, and
   with its `:design` delta the three-way combination, by name, of the delta the child was forked
   from (the BASE), the parent's current delta and the child's (`fabric/combine`). Appended, it
   supersedes the parent's current design and owes its convergence like any design
   (`bb nido:review:design`), which judges what the combination now reads.

   Only envisioned designs combine: a parent or child design written before the Design stage holds
   no delta and no arguments to carry, and is envisioned again first."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

(defn- refuse!
  [message data]
  (throw (ex-info message (assoc data :refused :merge))))

(defn- envisioned!
  "Refuse, naming it, a design that is not envisioned — it holds no delta or arguments to combine."
  [ws-id design what]
  (when-not (:envisioned design)
    (refuse! (str "The " what " at entry " (:seq design) " on " ws-id " was written before the Design"
                  " stage envisioned designs — envision it again (/design), superseding it, first")
             {:ws-id ws-id :seq (:seq design)})))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :MergeProposal]}
  proposal
  "What merging `child-ws` back into its parent would append, and everything standing in its way:
   `{:design :conflicts :parent :child}`.

   :design is the merged design record (`merge!` appends it): the parent's current design with
   both scopes and the combined delta, superseding it and naming the child design under :merges.
   :conflicts is every element or claim both sides changed differently since the fork; a name in
   conflict is left out of :design's delta. :parent and :child name the two designs combined.

   Refuses, throwing with `:refused :merge`: a workstream that was not forked, a fork base older
   than the parent's current generation, a parent or child holding no design, and a parent or
   child design that is not envisioned."
  [project child-ws]
  (let [child   (or (ws/read-ws project child-ws)
                    (refuse! (str "No workstream " child-ws) {:ws-id child-ws}))
        lineage (or (fork/lineage child)
                    (refuse! (str "Workstream " child-ws " was not forked, so it has no parent to merge into")
                             {:ws-id child-ws}))
        parent  (:parent lineage)
        pw      (ws/read-ws project parent)
        _       (let [base (generation/generation-of (:entries pw) (:design-seq lineage))
                      now  (generation/current (:entries pw))]
                  (when (and base (< base now))
                    (refuse! (str "The child " child-ws " was forked from entry " (:design-seq lineage)
                                  ", of generation " base " — it cannot merge into generation " now
                                  " of " parent)
                             {:ws-id child-ws :generation base :current now})))
        pd      (or (standing/governing-design project parent)
                    (refuse! (str "The parent " parent " holds no design") {:ws-id parent}))
        cd      (or (standing/governing-design project child-ws)
                    (refuse! (str "The child " child-ws " holds no design to merge") {:ws-id child-ws}))
        _       (envisioned! parent pd "parent's current design")
        _       (envisioned! child-ws cd "child's design")
        inh     (ws/inherited-delta project pw)
        fd      (ws/entry-at-seq project parent (:design-seq lineage))
        base    (rf/compose inh (when (:envisioned fd) (:design fd)))
        {:keys [delta conflicts]} (rf/combine base (rf/compose inh (:design pd)) (rf/compose base (:design cd)))
        merged  (-> (ws/unstamp pd)
                    (dissoc :design :merges :supersedes)
                    (assoc :scope (vec (distinct (concat (:scope pd) (:scope cd))))
                           :merges {:ws-id child-ws :design {:seq (:seq cd)}}
                           :supersedes {:seq (:seq pd)
                                        :why (str "merges the child unit " child-ws
                                                  " and its design at entry " (:seq cd))})
                    (cond-> (seq delta) (assoc :design delta)))]
    {:design    merged
     :conflicts conflicts
     :parent    {:ws-id parent :design {:seq (:seq pd)}}
     :child     {:ws-id child-ws :design {:seq (:seq cd)}}}))

(def ^:private conflict-heads
  {:element-diverged "an element each side changed differently"
   :claim-diverged   "a claim each side changed differently"
   :role-diverged    "a role each side changed differently"
   :generic-diverged "a generic each side changed differently"})

(defn ^{:malli/schema [:=> [:cat :MergeProposal] :string]}
  conflicts-text
  "The conflicts for a person, one line each, named by element or claim. Empty when none stands."
  [{:keys [conflicts]}]
  (str/join "\n" (for [{:keys [kind names]} conflicts]
                   (str "✗ " (get conflict-heads kind (name kind)) ": " (str/join " · " names)))))

(def ^:private authored-keys
  "The fields of a merged design a person may word: its summary and what it rejected, left open or
   expects to cost, and why it supersedes. The rest is derived."
  #{:summary :rejected :open :effort})

(defn ^{:malli/schema [:=> [:cat :project/id :string [:maybe :map]] :map]}
  merge!
  "Append to the parent the merged design, when no conflict stands. Returns `{:proposal p
   :appended <seq>}`, or `{:proposal p}` having appended nothing.

   `authored`, when given, rewords the merged design's summary, rejected options, open questions,
   effort and its :supersedes :why; any other key is refused, since the rest is derived. The append
   boundary holds the delta to the combination again, whoever appends."
  [project child-ws authored]
  (when-let [extra (seq (remove (conj authored-keys :supersedes) (keys authored)))]
    (refuse! (str "A merged design is derived; only " (str/join ", " (sort (conj authored-keys :supersedes)))
                  " may be worded, not " (str/join ", " extra))
             {:keys (vec extra)}))
  (let [p (proposal project child-ws)]
    (if (seq (:conflicts p))
      {:proposal p}
      (let [record (cond-> (merge (:design p) (select-keys authored authored-keys))
                     (get-in authored [:supersedes :why])
                     (assoc-in [:supersedes :why] (get-in authored [:supersedes :why])))]
        {:proposal p
         :appended (ws/append-entry! project (get-in p [:parent :ws-id]) {:kind :design} (pr-str record))}))))
