(ns nido.proto.readings.deep
  "Today's per-workstream readings as the bench asks them for an answer to compare with: every design's
   standing and the held board row, read through whatever core the caller is answered by, and which of
   today's functions is asking a read whose request alone does not say."
  (:require [nido.coordinator.reading.ledger :as ledger]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.standing :as st]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.work :as work]
            [nido.proto.readings.group :as group]))

(defn split-key
  "`<project>/<ws-id>` as [project-keyword ws-id]."
  [k]
  (let [i (.indexOf ^String k "/")] [(keyword (subs k 0 i)) (subs k (inc i))]))

(defn designs-in-span
  "The seqs of the designs in workstream record `w`'s current generation's span, oldest first."
  [w]
  (->> (ledger/current-span (:entries w)) (filter #(= :design (:kind %))) (map :seq) sort vec))

(defn standing-of
  "Today's standing of every design in the current span of workstream `ws-id`, as
   [{:design-seq n :standing s}]: `standing/of-design` of each design `ws/entry-at-seq` reads (a
   design that does not read is no row). Read through whatever core the caller is answered by."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (vec (for [n (designs-in-span w)
               :let [d (ws/entry-at-seq project ws-id n)]
               :when d]
           {:design-seq n :standing (st/of-design project ws-id d)}))))

(defn entry-of
  "Today's held board row of workstream `ws-id` (`work/compute-entry`) without its :reads — the
   trace of what it read, which is the hand-built incrementality a relation's own trace replaces.
   Read through whatever core the caller is answered by."
  [project ws-id]
  (some-> (#'work/compute-entry project ws-id) (dissoc :reads)))

(defn entry-without-exceptions
  "`entry-of` with the two reads no relation declares yet answered as the core's relation answers them
   (`group/known-exception`): a queued change told no place in the queue, and no failed start held."
  [project ws-id]
  (with-redefs-fn {#'work/held-start? (constantly false)
                   #'work/in-queue    (fn [_ _ q] q)}
    #(entry-of project ws-id)))

(defn askers
  "Today's functions whose reads their requests alone do not tell apart, each recorded as its own
   (`group/asking-as`): whether a failed start is held, where a queued change stands, whether a
   drain's slice is open, and the
   newest record of one kind, whose request names a seq and never the kind."
  []
  {#'work/held-start? (group/asking-as :held-start @#'work/held-start?)
   #'work/in-queue (group/asking-as :in-queue @#'work/in-queue)
   #'work/open-slice? (group/asking-as :open-slice @#'work/open-slice?)
   #'records/newest-record (let [newest @#'records/newest-record]
                             (fn [k kind] ((group/asking-as [:newest-record kind] newest) k kind)))})
