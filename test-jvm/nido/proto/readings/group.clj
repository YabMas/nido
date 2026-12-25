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
   oracle reads it.

   Every entry the group's functions read — its text (`entry/text`) or its parse (`entry/parsed-row`) —
   is read through the one digest-keyed place the engine keeps parsed entries in
   (`nido.proto.readings.vocab/parsed`), by the digest the index row names: today's per-purpose
   caches, keyed by home, stream and seq, are not filled (R3; R2 filled them, ~0.96 GB).

   Where a reading the group needs is itself a declared relation (an R1 cell, the standing rows),
   the function today's code would call to derive it is answered from the cell instead
   (`overrides`), so the composition is the relations', and the oracle is what checks the cells
   say what today's functions say."
  (:require [nido.coordinator.record.entry :as entry]
            [nido.core.domain :as d]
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

(def ^:dynamic *asking*
  "Which of today's functions is asking, for a read whose request alone does not say
   (`asking-as`); nil outside one."
  nil)

(defn asking-as
  "Today's function `f`, every read made inside it recorded as `who`'s — the outermost asker's,
   where one asks inside another."
  [who f]
  (fn [& args] (binding [*asking* (or *asking* who)] (apply f args))))

(defn- held-start-read?
  "Whether core request `req` is one of the reads `work/held-start?` makes: the recovery journal of
   each project, and its stamp with those of its archives; the recovery runs, archived or not
   (`work:`); the release the core recorded as running; and which projects are registered, whose
   records those are."
  [{:keys [op ws prefix project what]}]
  (let [is? (fn [re s] (boolean (and s (re-matches re s))))]
    (case op
      :records   (or (is? #"journal:[^/]+/archive/|work:[^/]+/" prefix) (is? #"journal:[^/]+/recovery" ws))
      :stamp     (or (is? #"journal:[^/]+/archive/|work:[^/]+/|journal:[^/]+/recovery" prefix)
                     (= d/release-stream ws))
      :state     (= d/release-stream ws)
      :summaries (is? #"work:[^/]+" project)
      :observed  (= [:nido.coordinator.work/registered-projects] what)
      false)))

(defn- in-queue-read?
  "Whether core request `req` is one of the reads `work/in-queue` makes: which projects are
   registered, and what the core holds of each one's streams, by a project's name alone."
  [{:keys [op project what]}]
  (case op
    :observed                 (= [:nido.coordinator.work/registered-projects] what)
    (:stamps :project-states) (boolean (and project (re-matches #"[^:/]+" project)))
    false))

(defn- known-exception
  "The read no relation declares yet, by name, when `read`, made by relation or reading `by`, is
   one; else nil. :held-start: the board row asks whether a failed start is held on a nido defect.
   :in-queue: it asks where its queued change stands among every project's. L3's layer 12 derives
   both. Only a read made inside that question, and only one of the requests it makes, is it."
  [by read]
  (when (= :board-row by)
    (cond (and (= :held-start (:asked-by read)) (held-start-read? read)) :held-start
          (and (= :in-queue (:asked-by read)) (in-queue-read? read))     :in-queue)))

(defn named
  "Read `what` — a core request or an outside input — as it is recorded when made by relation or
   reading `by`: what names it, the function asking (:asked-by, `asking-as`) and the known exception
   it is (:exception), where it is one."
  [by what]
  (let [read (cond-> (select-keys what [:op :ws :prefix :project :what])
               *asking* (assoc :asked-by *asking*))
        exception (known-exception by read)]
    (cond-> read exception (assoc :exception exception))))

(defn- record! [k what]
  (when *undeclared*
    (swap! *undeclared* update [*rel* (generic (named *rel* what))]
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
      (do (record! k req)
          ;; a foreign read: what an empty core answers
          (let [cores @#'local/cores saved @cores]
            (reset! cores {})
            (try (answer req) (finally (reset! cores saved))))))))

(defn- entry-overrides
  "`entry/text` and `entry/parsed-row`, which every parse goes through, of stream `k`'s entries
   answered from the digest each names (`digests`, seq → content digest): the text fetched by digest and never kept, the parse kept in
   the one parse cache (`rv/parsed`). Any other stream's entry is read as before."
  [k digests]
  (let [text @#'entry/text
        parsed-row @#'entry/parsed-row
        mine? (fn [w] (= k (str (name (:project w)) "/" (:id w))))
        row-at (fn [w n] (some #(when (= n (:seq %)) %) (:entries w)))]
    {#'entry/text (fn [w n]
                    (if (mine? w)
                      (when (row-at w n) (some-> (get digests n) rv/*fetch*))
                      (text w n)))
     #'entry/parsed-row (fn [w {:keys [seq kind at] :as row}]
                          (if (mine? w)
                            (some-> (rv/parsed kind (get digests seq)) (assoc :seq seq :at at))
                            (parsed-row w row)))}))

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
                           (entry-overrides k digests)
                           overrides)
      (fn []
        (try (f)
             (finally (reset! @#'replica/copies {})))))))
