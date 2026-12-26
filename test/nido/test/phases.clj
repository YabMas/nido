(ns nido.test.phases
  "A workstream whose design lands in two phases, taken through them as the landing and the gate do
   — for a test of what reads it as landed."
  (:require [nido.coordinator.record.workstream :as ws]))

(def ^:private phases
  [{:claim     "both writers maintain the new column"
    :habitable "nothing reads the new column yet"
    :exit      {:kind :observation :criterion "discrepancy counter flat at zero for 7 days"}
    :undo      {:how :revert :by "stop dual-writing"}}
   {:claim     "the old column is dropped"
    :habitable "one writer, one reader — the end state"
    :exit      {:kind :completion :criterion "nothing follows"}
    :undo      {:how :none :why "the data is gone"}}])

(defn- append! [project ws-id entry]
  (ws/append-entry! project ws-id {:kind (:format entry)} (pr-str entry))
  (count (:entries (ws/read-ws project ws-id))))

(defn two-phased!
  "Give workstream `ws-id` a cleared governing design of two phases. Answers the design's seq."
  [project ws-id]
  (let [i (append! project ws-id {:format :intent :goal "One column holds an address."
                                  :done-when ["the old column is gone"]})
        n (append! project ws-id
                   {:format :design :envisioned true :intent {:seq i} :summary "The address moves to its own column."
                    :scope ["shop.read"] :serves {"address-column" [1]}
                    :argue [{:element "address-column" :part 1 :premises ["maintained"] :because "one reader agrees"}]
                    :holds {"maintained" :on-completion} :phases phases})]
    (ws/append-entry-at! project ws-id n {:kind :design-cleared}
                         (pr-str {:format :design-cleared :design {:seq n}
                                  :fabric {:fukan "pin" :records 0} :claims []}))
    n))

(defn merged!
  "Record the merge of the phase workstream `ws-id` is in, under the design at `design`."
  [project ws-id design]
  (append! project ws-id {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq design}}))

(defn first-landed!
  "Land the first phase of `ws-id`'s plan at `design`: its merge, and the close between phases."
  [project ws-id design]
  (merged! project ws-id design)
  (ws/close! project ws-id :between-phases design))

(defn second-opened!
  "Open the second phase of `ws-id`'s plan at `design` by its gate."
  [project ws-id design]
  ;; what tells one phase's records on the drain from the next's is when they were written
  (Thread/sleep 5)
  (ws/open-phase! project ws-id {:format :phase-gate :design {:seq design} :opens (:claim (second phases))
                                 :evidence "discrepancy counter at zero for 7 days"})
  (Thread/sleep 5))
