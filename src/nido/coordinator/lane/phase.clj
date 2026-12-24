(ns nido.coordinator.lane.phase
  "Opening a phased workstream's next phase once its gate has been met.

   The same gesture as a findings round — a settled workstream put back to work —
   and for the same reason it reopens rather than mints: one design record governs
   every landing of one story. A gate is ASSERTED with its evidence, never checked,
   because nido observes no production; what a person looked at is written down so
   a reader can tell a number from a vibe.

   Starts no session. The reopened workstream owes the next phase's implementation,
   which the board shows and a person or the driver picks up."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :map]}
  advance!
  "Assert the current phase's gate with `(:evidence opts)` and open the next phase
   of the design whose plan waits on it (`standing/governing-design` — the one the close names).
   Returns {:opened <claim> :phase n :of m}.

   Throws ex-info, writing nothing, when the workstream is not settled between
   phases, the evidence is blank or that design no longer stands (`:buildable?`), since no
   reader would then report the phase it opened — and, through `record.workstream/open-phase!`,
   which asks again under the append lock, when the close names no phased design or
   the plan has no next phase."
  [project ws-id {:keys [evidence]}]
  (let [w      (or (ws/read-ws project ws-id)
                   (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
        design (standing/governing-design project ws-id)
        p      (phase/progress design (:entries w))
        closed (ws/closure w)]
    (when-not (= :between-phases (:outcome closed))
      (throw (ex-info (str ws-id " is not waiting on a gate — it is "
                           (if-let [o (:outcome closed)] (str "closed " (name o)) "open"))
                      {:ws-id ws-id :closed closed})))
    (when (str/blank? evidence)
      (throw (ex-info "A gate is asserted with its evidence — say what was observed"
                      {:ws-id ws-id})))
    (when (and design (not (:buildable? (standing/of-design project ws-id design))))
      (throw (ex-info (str "the design at entry " (:seq design) " no longer stands")
                      {:ws-id ws-id :design (:seq design)})))
    (let [opens (:claim (:next p))]
      (ws/open-phase! project ws-id {:format   :phase-gate
                                     :design   {:seq (:seq design)}
                                     :phase    (inc (:current p))
                                     :opens    (or opens "")
                                     :evidence evidence})
      {:opened opens :phase (inc (:current p)) :of (:of p)})))
