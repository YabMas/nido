(ns canvas.claims.retire-ledgers
  "The claims the retire-legacy-ledgers design (workstream ws-20261126-53db03) commits nido to:
   workstreams live only in the core, so nothing reads their legacy files. Each Claim's name is
   the claim's id, its docstring the statement, and its :reads the elements it is about — the
   same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.record.workstream :refer [record-workstream delete!]]
            [canvas.coordinator.view.workstreams :refer [ws-source]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.store :refer [core-store]]
            [canvas.review.core :refer [payload]]))

(Claim import-machinery-removed
  "No namespace nido.coordinator.record.legacy-ledger exists, bb.edn defines no nido:core:import-ledgers task, nido.coordinator.record.state defines no workstream-edn-path, and canvas/ declares no element for the import or for that helper."
  {:evidence "round" :owner record-workstream :reads [record-workstream] :kind "guarantee" :source "judged"})

(Claim discard-removes-the-directory
  "delete! discards the workstream in the core, then removes its directory and everything in it."
  {:evidence "test" :owner record-workstream :reads [delete!] :kind "guarantee" :source "judged"})


(Claim no-analysis-position
  "lane-pipeline has no position of its own for a review-loop analysis ledger: the board places an analysis by no position, origin or band of its own."
  {:evidence "round" :owner lane-pipeline :reads [lane-pipeline] :kind "guarantee" :source "judged"})

(Claim no-analysis-position-origin
  "ws-source answers no origin of its own for a review run."
  {:evidence "round" :owner canvas.coordinator.view.workstreams/view-workstreams :reads [ws-source] :kind "guarantee" :source "judged"})

(Claim no-analysis-position-payload
  "An analysis fire's payload names no :adapter."
  {:evidence "round" :owner canvas.review.core/review-analysis :reads [payload] :kind "guarantee" :source "judged"})

(Claim no-legacy-reader
  "core-domain decides no :import-ledger command, and its fold does not read the imported mark the :workstream-created events committed by the retired import keep."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})

(Claim no-legacy-reader-files
  "record-workstream reads, writes and names no legacy ledger file of a workstream (workstream.edn, entries/, entries.meta/)."
  {:evidence "round" :owner record-workstream :reads [record-workstream] :kind "guarantee" :source "judged"})
