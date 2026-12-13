(ns nido.proto.readings.group
  "Today's functions run inside one group of a derived relation, reading only what the group's
   declaration hands it.

   A reading too large to restate — standing, `pipeline/of`, the board row — is declared as a
   group function that calls today's code, the one definition of it, rather than as a second
   definition. That code reads its workstream through the core client (`ws/read-ws`,
   `entry/text`, `replica/state`); here the client is answered by a core holding the group's
   workstream alone, built from the group's slices: its identity and what the readings read of
   its state from `:ws-state`'s aspects, its ledger from `:ledger-index`, and each entry's
   content through the host-bound fetch by the digest the index row names. Every request about
   anything else — another stream, a project — is an input the declaration does not name: it is
   recorded in `*undeclared*` and answered as an empty core answers it, as the oracle's shim
   answers it, so the two sides read the same nothing and the result lists what was read. Unlike
   the oracle's, its own stream's `:stamp` is answered as the constant 1: the copy of the state is
   emptied before and after each call, so no stamp is ever compared. An
   outside input read through `replica/observed` is recorded too, and read for real, as the
   oracle reads it (the registry never reaches it: `ws/declared` is answered from `:declared`).

   Where a reading the group needs is itself a declared relation (an R1 cell, the standing rows),
   the function today's code would call to derive it is answered from the cell instead
   (`overrides`), so the composition is the relations', and the oracle is what checks the cells
   say what today's functions say."
  (:require [nido.core.domain :as d]
            [nido.core.local :as local]
            [nido.core.replica :as replica]
            [nido.proto.readings.vocab :as rv]))

(def ^:dynamic *undeclared*
  "An atom of {[relation request] {:ws #{…} :first-at pos :count n}}: every read a group function
   made that its declaration does not name (`generic`), by the relation whose group made it, with
   the workstreams whose groups made it, the log position it was first made at (`*at*`) and how
   often. Bound by the host around stepping; nil records nothing."
  nil)

(def ^:dynamic *at*
  "A function answering the log position the engine is stepping to, for `*undeclared*`."
  (constantly nil))

(def ^:dynamic ^:private *rel* nil)

(def ^:private own-ops #{:state :stamp :entries})

(defn generic
  "Request `what` with the stream it names cut to its kind (the part before its `:`, as in
   `loop:…`), or to \"<another workstream>\" for a `<project>/<ws-id>` key, so one read of every
   loop stream counts as one input."
  [what]
  (cond-> what
    (string? (:ws what))
    (update :ws #(if-let [[_ kind] (re-find #"^([^:/]+):" %)]
                   (str kind ":…")
                   "<another workstream>"))))

(defn- record! [k what]
  (when *undeclared*
    (swap! *undeclared* update [*rel* (generic what)]
           (fn [e] (-> (or e {:first-at (*at*) :ws #{}})
                       (update :count (fnil inc 0))
                       (update :ws conj k))))))

(defn group-answer
  "A core answer for `req` that holds stream `k` alone: its state `state` (served as a reader is
   served it, `d/served`) and the contents of its entries, fetched by the digest `digests` names
   for each seq. Anything else is recorded as undeclared and answered as an empty core answers it."
  [k state digests answer]
  (fn [req]
    (if (and (= k (:ws req)) (own-ops (:op req)))
      (case (:op req)
        :state   {:state (d/served state)}
        :stamp   {:stamp 1}
        :entries {:entries (into {} (for [n (:seqs req)
                                          :let [dg (get digests n)]
                                          :when dg
                                          :let [t (rv/*fetch* dg)]
                                          :when t]
                                      [n t]))})
      (do (record! k (select-keys req [:op :ws :prefix :project]))
          ;; a foreign read: what an empty core answers
          (let [cores @#'local/cores saved @cores]
            (reset! cores {})
            (try (answer req) (finally (reset! cores saved))))))))

(declare run*)

(defn run
  "`(f)` for relation `rel`'s group of stream `k`, with the core client answered by a core holding
   that stream alone, at state `state`, with the entries `digests` (seq → content digest) names,
   and each var of `overrides` ({var f}) answering as its function does. `replica/observed` reads
   are recorded as undeclared and read."
  [rel k state digests overrides f]
  (binding [*rel* rel]
    (run* k state digests overrides f)))

(defn- run* [k state digests overrides f]
  (reset! @#'replica/copies {})
  (let [answer local/answer
        observed replica/observed]
    (with-redefs-fn (merge {#'local/answer (group-answer k state digests answer)
                            #'replica/observed (fn [kk] (record! k {:op :observed :what kk}) (observed kk))}
                           overrides)
      (fn []
        (try (f)
             (finally (reset! @#'replica/copies {})))))))
