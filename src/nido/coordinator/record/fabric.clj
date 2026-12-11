(ns nido.coordinator.record.fabric
  "Where the Design stage's FABRIC records live, and the one rule for writing them.

   Per workstream, under its directory's `fabric/`:

   - `ledger.edn` — the fabric LEDGER, in fukan's format (`fukan.fabric.ledger`): evidence,
     rebuttals and acceptances, one EDN map per line, appended and never edited. Every record is
     checked against the format before it is written, and a record whose id is already there is
     not written again.
   - `<plane>.facts.edn` — the FACTS nido puts on a plane (`fukan.fabric.facts`): one EDN vector,
     rewritten whole, since it describes what the workstream's records say now.

   Per project, for a project whose design is not declared in a canvas of its own: `design.edn`,
   the DESIGN nido holds for it — its elements, their claims and the code realizing each, in the
   shape a :design record's `:design` delta writes (`DesignStore`). It starts empty and grows as
   workstreams land: each establishes the part of the design its change needs, and landing folds
   that into the store (`fold-design!`)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [nido.coordinator.record.state :as state]))

;; ── where ────────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :Path]}
  fabric-dir
  [project ws-id]
  (str (fs/path (state/workstream-dir project ws-id) "fabric")))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :Path]}
  ledger-path
  "The workstream's fabric ledger — what fukan's `liveness` reads as `--ledger`."
  [project ws-id]
  (str (fs/path (fabric-dir project ws-id) "ledger.edn")))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :string] :Path]}
  facts-path
  "The facts nido puts on `plane` for the workstream — what `liveness` reads as `--facts`."
  [project ws-id plane]
  (str (fs/path (fabric-dir project ws-id) (str plane ".facts.edn"))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :Path]}
  design-store-path
  "The design nido holds for `project`, when no canvas of its own declares one."
  [project]
  (str (fs/path (state/nido-root) "projects" (name project) "design.edn")))

;; ── the format: fukan's, checked here before a line is written ───────────────

(def ^:private Instant [:fn {:error/message "should be an instant"} inst?])
(def ^:private Id [:string {:min 1}])
(def ^:private TracePair [:tuple Id Id])

(def ^:private EvidenceRecord
  [:map {:closed true}
   [:id Id] [:subject Id] [:aspect [:enum :truth :form]] [:verdict [:enum :holds :fails]]
   [:by Id] [:at Instant] [:trace [:vector {:min 1} TracePair]]])

(def ^:private RebuttalRecord
  [:map {:closed true}
   [:id Id] [:aim Id] [:against [:enum :truth :demand]] [:by Id] [:at Instant] [:text :string]])

(def ^:private AcceptanceRecord
  [:map {:closed true} [:id Id] [:of Id] [:read Id] [:by Id] [:at Instant]])

(def ^:private FabricRecord
  [:multi {:dispatch #(cond (contains? % :subject) :evidence (contains? % :aim) :rebuttal :else :acceptance)}
   [:evidence EvidenceRecord] [:rebuttal RebuttalRecord] [:acceptance AcceptanceRecord]])

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  record-problem
  "Why `r` is not a fabric ledger record, or nil when it is one: fukan's format, and evidence whose
   trace holds its subject."
  [r]
  (cond
    (not (m/validate FabricRecord r)) (pr-str (me/humanize (m/explain FabricRecord r)))
    (and (contains? r :subject) (not-any? #(= (:subject r) (first %)) (:trace r)))
    "evidence whose trace does not hold its subject"))

;; ── reading and writing ──────────────────────────────────────────────────────

(defn- read-lines
  [path]
  (if (fs/exists? path)
    (into [] (comp (remove str/blank?) (map edn/read-string)) (str/split-lines (slurp path)))
    []))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] [:vector :map]]}
  read-records
  "The workstream's fabric ledger, in order."
  [project ws-id]
  (read-lines (ledger-path project ws-id)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId [:sequential :map]] [:vector :map]]}
  write-records!
  "Append `records` to the workstream's fabric ledger, each unless a record with its id is already
   there, and return those written. A record not in fukan's format throws, naming why, before any
   of them is written."
  [project ws-id records]
  (doseq [r records]
    (when-let [why (record-problem r)]
      (throw (ex-info (str "not a fabric ledger record — " why) {:record r}))))
  (locking write-records!
    (let [p    (ledger-path project ws-id)
          have (into #{} (map :id) (read-lines p))
          new  (into [] (comp (remove (comp have :id)) (distinct)) records)]
      (fs/create-dirs (fs/parent p))
      (when (seq new)
        (spit p (str/join (map #(str (pr-str %) "\n") new)) :append true))
      new)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :Path]}
  touch-ledger!
  "Make sure the workstream's fabric ledger exists — empty until its first record — so a reading
   that names it reads an empty ledger rather than refusing a missing file. Its path."
  [project ws-id]
  (let [p (ledger-path project ws-id)]
    (fs/create-dirs (fs/parent p))
    (when-not (fs/exists? p) (spit p ""))
    p))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :string [:vector :map]] :Path]}
  write-facts!
  "Write `nodes` as the workstream's facts on `plane`, whole; the path written."
  [project ws-id plane nodes]
  (let [p (facts-path project ws-id plane)]
    (fs/create-dirs (fs/parent p))
    (spit p (pr-str nodes))
    p))

;; ── the design nido holds ────────────────────────────────────────────────────

(def DesignStore
  "A design as data: elements by name (`:doc`, the namespace or function `:code` realizing it, its
   `:children`), claims by name (`:doc`, the element `:owner`, the elements it `:reads`, `:kind`,
   `:source`). The shape of the project's store and of a :design record's `:design` delta, where a
   name mapped to nil removes it."
  [:map {:closed true}
   [:elements {:optional true}
    [:map-of :string [:maybe [:map {:closed true}
                              [:doc :string]
                              [:code {:optional true} :string]
                              [:children {:optional true} [:vector :string]]]]]]
   [:claims {:optional true}
    [:map-of :string [:maybe [:map {:closed true}
                              [:doc :string]
                              [:owner :string]
                              [:reads [:vector {:min 1} :string]]
                              [:kind {:optional true} [:enum "guarantee" "assumption"]]
                              [:source {:optional true} [:enum "judged" "computed"]]]]]]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :map]}
  overlay
  "The design `base` with `delta` laid over it: each element and claim `delta` names replaces
   `base`'s, and one it maps to nil is removed."
  [base delta]
  (letfn [(m [a b] (reduce (fn [acc [k v]] (if (nil? v) (dissoc acc k) (assoc acc k v))) (or a {}) b))]
    {:elements (m (:elements base) (:elements delta))
     :claims   (m (:claims base) (:claims delta))}))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :map]}
  compose
  "The delta `b` laid over the delta `a`, as one delta: each name `b` gives — removals, mapped to
   nil, included — replaces `a`'s. Laying the result over a design is laying `a`, then `b`."
  [a b]
  (into {} (for [k [:elements :claims]
                 :let [m (merge (get a k) (get b k))]
                 :when (seq m)]
             [k m])))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map] [:maybe :map]] :map]}
  combine
  "The three-way combination of two deltas that each grew from `base`: `{:delta :conflicts}`.

   Per element and claim name, a side that left it as `base` has it (given or not, a removal
   included) takes the other side's; two sides that agree take that; two that changed it
   differently are a conflict — `{:kind :element-diverged|:claim-diverged :names [name]}` — and
   the name is left out of `:delta`."
  [base ours theirs]
  (let [at   (fn [d k n] (if (contains? (get d k) n) [:given (get-in d [k n])] [:absent]))
        sect (fn [k]
               (reduce (fn [acc n]
                         (let [b (at base k n) o (at ours k n) t (at theirs k n)
                               v (cond (= o t) o (= o b) t (= t b) o)]
                           (cond
                             (nil? v)            (update acc :conflicts conj
                                                         {:kind  (if (= k :elements) :element-diverged :claim-diverged)
                                                          :names [n]})
                             (= :given (first v)) (assoc-in acc [:delta k n] (second v))
                             :else               acc)))
                       {:delta {} :conflicts []}
                       (sort (distinct (mapcat #(keys (get % k)) [base ours theirs])))))
        e    (sect :elements)
        c    (sect :claims)]
    {:delta     (compose nil (merge (:delta e) (:delta c)))
     :conflicts (into (:conflicts e) (:conflicts c))}))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :map]}
  read-design
  "The design nido holds for `project` — empty until a workstream lands one."
  [project]
  (let [p (design-store-path project)]
    (if (fs/exists? p) (overlay nil (edn/read-string (slurp p))) {:elements {} :claims {}})))

(defn ^{:malli/schema [:=> [:cat :ProjectName [:maybe :map]] :map]}
  fold-design!
  "Fold a landed workstream's design `delta` into the design nido holds for `project`, and return
   the store as written."
  [project delta]
  (locking fold-design!
    (let [p   (design-store-path project)
          out (overlay (read-design project) delta)]
      (fs/create-dirs (fs/parent p))
      (spit p (pr-str out))
      out)))
