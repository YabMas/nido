(ns nido.ui.view-state
  "Parse a dashboard request into the single view-state value every render
   site derives from. Pure given the request map — no IO."
  (:require
   [clojure.string :as str]
   [nido.coordinator.work :as work]))

(defn- pairs [query-string]
  (when query-string
    (->> (str/split query-string #"&")
         (map #(str/split % #"=" 2))
         (filter #(= 2 (count %))))))

(defn- decode [v] (java.net.URLDecoder/decode v "UTF-8"))

(defn- surface [uri]
  (let [segs (remove str/blank? (str/split (or uri "") #"/"))]
    (case (first segs)
      nil             :needs
      "workstreams"   :workstreams
      "domain"        :domain
      "functionality" :functionality
      "structure"     :structure
      "presentation"  :presentation
      "operations"    :operations
      "development"   :development
      :other)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  known-form
  "`s` where it could be the name of a project or the id of a workstream — letters, digits, dots, dashes
   and underscores, starting with a letter or a digit — else nil. What is no name is read as none
   named: it can name nothing nido holds."
  [s]
  (when (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" (str s)) s))

(defn- selection
  "The workstream the request has open: the one a /workstreams/:project/:ws-id
   deep link names, or `?sel=<project>:<ws-id>` — the pane Needs you opens beside its
   list — so either way of reaching a workstream parses to it. `<project>/<ws-id>`
   reads as the colon does: neither part can hold either separator. The path wins
   when both are present: it is the page, and a `?sel=` beside it names no other. nil where a part
   is of no known form."
  [uri ps]
  (let [named (fn [project ws-id]
                (when (and (known-form project) (known-form ws-id))
                  {:project project :ws-id ws-id}))]
    (or (let [[root project ws-id & more] (remove str/blank? (str/split (or uri "") #"/"))]
          (when (and (= "workstreams" root) (seq project) (seq ws-id) (empty? more))
            (named (decode project) (decode ws-id))))
        (when-let [raw (some (fn [[k v]] (when (= k "sel") v)) ps)]
          (let [[project ws-id] (str/split (decode raw) #"[:/]" 2)]
            (named project ws-id))))))

(def focus-cookie
  "The cookie that remembers the focused project between visits."
  "nido-focus")

(defn- cookie [headers k]
  (some->> (get headers "cookie")
           (re-find (re-pattern (str "(?:^|;\\s*)" k "=([^;]*)")))
           second
           decode
           not-empty))

(defn- focus
  "The project a request is about, as far as the request itself says: an explicit
   `?scope=`, then the project of the selected workstream, then the remembered
   focus. nil when none says — the caller supplies a default, since only it knows
   which projects exist. `?scope=all` is a link from before every view had one
   project, and says nothing."
  [ps selection headers]
  (or (some (fn [[k v]] (when (and (= k "scope") (not= "all" v)) (known-form (decode v)))) ps)
      (:project selection)
      (known-form (cookie headers focus-cookie))))

(defn- rounds
  "`?rounds=1,3` -> #{1 3}: which review rounds the workstream pane has unfolded
   inside the open ledger entry. Non-numeric members are dropped rather than
   failing the parse — the whole param is a reading position, not an argument, and
   a mangled one should cost the reader a fold, not the page."
  [ps]
  (when-let [raw (some (fn [[k v]] (when (= k "rounds") v)) ps)]
    (not-empty (into #{} (keep parse-long) (str/split (decode raw) #",")))))

(defn- stage
  "`?stage=design` -> :design: which arc stage the workstream pane has expanded.

   Validated against the arc rather than passed through, because unlike a fold
   this value names a section that must exist: an unknown keyword would expand
   nothing while every stage row still offered to close it. A bad one reads as
   no stage open, which is the pane's resting state."
  [ps]
  (when-let [raw (some (fn [[k v]] (when (= k "stage") v)) ps)]
    (let [k (keyword (decode raw))]
      (when (some #{k} work/arc-rows) k))))

(def ^:private needs-kinds
  "The kinds a home page can be narrowed to (`nido.ui.components.state/needs-kinds`)."
  #{:ask :landing :system-error :chat})

(defn- kind
  "`?kind=landing` -> :landing: the one needs kind the home page lists, or nil — every kind, one
   section each. An unknown one reads as none rather than a page listing nothing."
  [ps]
  (when-let [raw (some (fn [[k v]] (when (= k "kind") v)) ps)]
    (needs-kinds (keyword (decode raw)))))

(defn- history?
  "`?history=1` -> true: whether the pane's raw ledger index is expanded. Absent
   is the resting state — the arc above it is the reading a driver wants, and the
   entry-by-entry log is what they open when it is not."
  [ps]
  (boolean (some (fn [[k v]] (and (= k "history") (= "1" v))) ps)))

(defn ^{:malli/schema [:=> [:cat :map] :ViewState]}
  parse
  "Request map -> view-state:
     {:surface :needs|:workstreams|:domain|:functionality|:structure|:presentation
               |:operations|:development|:other
      :scope   <project>|nil   — the focused project; see `focus`
      :selection {:project _ :ws-id _}|nil — from ?sel= or a deep-link path
      :entry   <long>|nil
      :ask     <core ask id>|nil — the ask a gate click answers
      :rounds  #{<long>}|nil
      :stage   <arc-stage keyword>|nil
      :history? <boolean>
      :kind    :ask|:landing|:system-error|:chat|nil — the one needs kind Needs you lists}

   No source/facet filtering: the board shows every origin (see
   nido.coordinator.work/board-bands). A legacy ?source= / facet / ?tab= bookmark
   parses cleanly and constrains nothing."
  [{:keys [uri query-string headers]}]
  (let [ps  (pairs query-string)
        sel (selection uri ps)]
    {:surface   (surface uri)
     :scope     (focus ps sel headers)
     :selection sel
     :entry     (some (fn [[k v]] (when (= k "entry") (parse-long v))) ps)
     :ask       (some (fn [[k v]] (when (= k "ask") (not-empty (decode v)))) ps)
     :rounds    (rounds ps)
     :stage     (stage ps)
     :history?  (history? ps)
     :kind      (kind ps)}))
