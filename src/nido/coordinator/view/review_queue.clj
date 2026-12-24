(ns nido.coordinator.view.review-queue
  "The review-queue grooming as the dashboard shows it: where the latest grooming
   stands, and each of its plan items with what was decided and what was done.

   Pure over what the records hold — the plan run, its plan, decisions and
   results, and the apply run if one was fired. No reads here; the work plane
   gathers them."
  (:require [nido.coordinator.record.review-queue :as rq]))

(defn- unit-of-work-status
  "Where a run stands, as the core says (`nido.core.domain/unit-of-work-status`)."
  [run]
  (some-> run :status))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  stage
  "Where one grooming stands, as one of:

   `:none`      never run
   `:planning`  the plan run is queued or working
   `:failed`    the plan run ended without a plan
   `:deciding`  a plan is ready and nobody has asked for it to be applied
   `:unfired`   the decisions are frozen and the apply trigger was never queued — its
                fire failed, and Apply fires it again with the same decisions
   `:applying`  the apply trigger was queued and its run has not finished
   `:applied`   the apply run finished

   An apply queued whose run has not been created yet reads `:applying` — the
   envelope is on the queue, and offering Apply again would queue another."
  [{:keys [plan-run plan decisions apply-run]}]
  (let [ps (unit-of-work-status plan-run)]
    (cond
      (nil? plan-run)                                   :none
      (:applying decisions)
      (cond (#{:done :failed :cancelled} (unit-of-work-status apply-run)) :applied
            (or apply-run (get-in decisions [:applying :fired-at])) :applying
            :else                                         :unfired)
      plan                                              :deciding
      (#{:starting :running} ps)                        :planning
      :else                                             :failed)))

(defn- nightly?
  "Whether the nightly source fired this plan run, or decided it: a run from before runs recorded
   what fired them says it only by who froze its decisions."
  [project plan-run decisions]
  (or (rq/nightly-run? project plan-run) (= :nightly (get-in decisions [:applying :by]))))

(defn- decided-by
  "Who decided a frozen grooming: :nightly or :person, nil while nothing is frozen. A plan
   frozen before the decider was kept was frozen from the page, so it reads :person."
  [decisions]
  (when-let [a (:applying decisions)] (or (:by a) :person)))

(defn- bucket
  "Where a Priority option sorts: its leading digit, so `0 – Release Blocker`
   first and `5 - Wont` last, and a ticket with none after all six. A plan
   written before tickets carried a bucket has none on any ticket, and is
   ordered by its ranks instead."
  [priority]
  (or (some->> priority str (re-find #"^\s*(\d)") second parse-long) 9))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  overview
  "One grooming for the dashboard: `:stage` (see `stage`), the plan run's id and
   when it started, the plan's tickets by Priority bucket (see `bucket`) each
   carrying its own items,
   the items with no ticket (schema changes, clearing ranks) under `:general`, the
   flags, and `:counts` of decisions and outcomes.

   Every item carries `:decision` (nil when undecided) and `:result` (nil until
   the apply run reaches it)."
  [{:keys [project plan-run plan decisions results apply-run] :as in}]
  (let [ds       (:decisions decisions {})
        item     (fn [it] (assoc it
                                 :decision (get ds (:n it))
                                 :result   (get results (:n it))))
        items    (mapv item (:items plan))
        by-br    (group-by :br items)
        tickets  (->> (:tickets plan)
                      (sort-by (if (some :priority (:tickets plan))
                                 (comp bucket :priority)            ; stable: plan order within a bucket
                                 #(or (:rank %) Long/MAX_VALUE)))
                      (mapv #(assoc % :items (vec (get by-br (:br %))))))
        outcomes (frequencies (keep (comp :outcome :result) items))]
    {:project    project
     :stage      (stage in)
     :nightly?   (and (some? plan-run) (nightly? project plan-run decisions))
     :decided-by (decided-by decisions)
     :run-id     (:id plan-run)
     :started-at (:fired-at plan-run)
     :apply-run  (:id apply-run)
     :tickets    tickets
     :general    (vec (get by-br nil))
     :flags      (vec (:flags plan))
     :counts     {:items      (count items)
                  :approved   (count (filter #(= :approved (:decision %)) items))
                  :skipped    (count (filter #(= :skipped (:decision %)) items))
                  :undecided  (count (remove :decision items))
                  :applied    (get outcomes :applied 0)
                  :failed     (get outcomes :failed 0)
                  ;; approved, and passed over by the apply run — a page edited since it was read
                  :passed     (get outcomes :skipped 0)}}))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  log-entry
  "One grooming as the log shows it: its plan run's id and start, whether the nightly
   source fired it, who decided it (nil until frozen), its stage, and its counts — the
   same `stage` and `:counts` overview gives, over the same records."
  [in]
  (select-keys (overview in) [:run-id :started-at :nightly? :decided-by :stage :counts]))
