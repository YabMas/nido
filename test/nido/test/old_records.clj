(ns nido.test.old-records
  "Ledgers written before the Design stage, before the implementation review moved onto the
   fabric, or while a person could open a generation of the design, built the way they were written.

   The write contract admits only the envisioned :design now, and no :baseline, :baseline-review
   or :design-decision, no :generation, and only the fabric's :review
   (`nido.coordinator.report/event-schemas`), but the readers of every one of
   those kinds still have to read the ledgers that hold them. A test of such a reader builds its
   ledger under `writes-old-records`: inside it, a record of a retired kind or an older :design
   shape is held to the READ contract — what was legitimately writable when it was written —
   and every other append's checks run as they do today."
  (:require [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.report :as report]))

(def ^:private retired-kinds
  "The kinds whose write contract no longer admits what a test of an older ledger writes."
  #{:design :baseline :baseline-review :design-decision :review :generation})

(defn ^{:malli/schema [:=> [:cat [:=> [:cat] :any]] :any]}
  writes-old-records
  "Call `f` with the retired kinds held to their read contract on write. A fixture."
  [f]
  (let [write report/validate-event]
    (with-redefs [report/validate-event (fn [kind r]
                                          (if (retired-kinds kind)
                                            (report/parse-event kind r)
                                            (write kind r)))]
      (f))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :Workstream]}
  open-generation!
  "Append the :generation record `gen` as the verb that once opened one wrote it: whole, its
   tensions and falsified claims carried by value. Only under `writes-old-records`. Answers the
   workstream."
  [project ws-id gen]
  (ws/append-entry! project ws-id {:kind :generation} (pr-str gen))
  (ws/read-ws project ws-id))
