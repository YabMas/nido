(ns nido.coordinator.source.notion-cache
  "What the :notion-view source keeps of each page it polls: a per-page
   {:status :priority :ball-ids :title :br} map under :pages in its snapshot, with
   the Notion Priority select parsed to a rank. Pure; no Notion I/O.")

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :int]}
  parse-priority-rank
  "Leading integer of a Notion Priority select label → int (lower = more
   important), or nil. Handles both ASCII '-' and en-dash '–' separators:
   '0 – Release Blocker' → 0, '1 - Must' → 1. nil/blank/no-leading-digit → nil."
  [s]
  (when-let [m (and s (re-find #"^\s*(\d+)" (str s)))]
    (parse-long (second m))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  page-facts
  "What a pass keeps of one normalised Notion page: {:status :priority :ball-ids :ballholders
   :title :br :edited-time} — :ballholders the Ball Holder people as [{:id :name}], :edited-time
   the edit Notion stamped."
  [p]
  (let [people (:people (:ball-holder p))]
    {:status      (:status p)
     :priority    (parse-priority-rank (:priority p))
     :ball-ids    (set (map :id people))
     :ballholders (mapv #(select-keys % [:id :name]) people)
     :title       (:title p)
     :br          (:id p)
     :edited-time (:edited-time p)}))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  pages-snapshot
  "Build the :pages map {page-id → {:status :priority :ball-ids :title :br}} from a
   vector of normalised Notion pages (client/normalise-page output). :status is the
   promoted Status string (or nil), :priority the parsed Priority rank (or nil),
   :ball-ids the set of Ball Holder people ids (empty when unset), :title the page
   title (or nil), :br the promoted \"ID\" unique_id (e.g. \"BR-4659\", or nil)."
  [pages]
  (into {} (map (fn [p] [(:page-id p) (page-facts p)])) pages))
