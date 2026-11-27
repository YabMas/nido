(ns nido.test.claims
  "A review claim is a fact of a workstream's core state, so a test that takes one takes it on a
   workstream the core holds. `held-by-core!` records it in the in-process core of the current
   nido home, once."
  (:require [nido.core.client :as client]))

(defn ^{:malli/schema [:=> [:cat :any :string] :nil]} held-by-core!
  "Record workstream `ws-id` of `project` in the core of the current nido home, unless it is
   already."
  [project ws-id]
  (let [k (client/ws-key project ws-id)]
    (when-not (:identity (:state (client/state k)))
      (client/command! k (str "test-create/" k)
                       {:command :create-workstream
                        :identity {:project (keyword (name project)) :created-at "2026-01-01T00:00:00Z"}}))
    nil))
