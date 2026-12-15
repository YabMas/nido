(ns nido.coordinator.record.fabric
  "Where the Design stage's FABRIC records live, and the one rule for writing them.

   Per workstream, under its directory's `fabric/`:

   - `ledger.edn` — the fabric LEDGER, in fukan's format (`fukan.fabric.ledger`): evidence,
     rebuttals and acceptances, one EDN map per line, appended and never edited. Every record is
     checked against the format before it is written, and a record whose id is already there is
     not written again.
   - `<plane>.facts.edn` — the FACTS nido puts on a plane (`fukan.fabric.facts`): one EDN vector,
     rewritten whole, since it describes what the workstream's records say now.

   Per project, under `<home>/projects/<p>/fabric/`: `ledger/`, the PROJECT's fabric ledger, one
   file per write — a judgement of a claim's truth, traced at the digests it read, holds for every
   reader that sees those digests, whichever workstream or none asked for it; so the implementation
   review writes its judgements and findings there — one file per review run — and every reading
   reads it beside the workstream's own. And `<label>.<plane>.facts.edn`, the facts a reading no workstream owns puts on
   a plane.

   THE PROJECT LEDGER IS NOT COORDINATION STATE. It decides nothing about who does what — the
   core's records do, the :review entry among them. It is a store of facts keyed by digest: each
   record says what someone found at the digests it names, and a reader takes the latest valid one.
   Losing a record costs a judgement asked again; a duplicate judgement (two runs judging the same
   claim at the same digests) is harmless, the later one deciding as it would alone. So it is not
   the core's to write, and its writers — several workstreams' reviews, a landing, a landing with no
   workstream, in different processes at once — are not serialized: each review RUN writes a file
   of its own, rewritten whole to a temporary name and renamed into `ledger/` (atomic on one
   filesystem) as it appends, so no two writers ever share a file and a reader never sees half of
   one. A reader reads the union.
   The one thing two writers could break is an id both use, which fukan refuses across the files
   it reads: a writer's ids carry a token of its own (`write-project-records!` callers mint them
   so).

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

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Path]}
  fabric-dir
  [project ws-id]
  (str (fs/path (state/workstream-dir project ws-id) "fabric")))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Path]}
  ledger-path
  "The workstream's fabric ledger — what fukan's `liveness` reads as `--ledger`."
  [project ws-id]
  (str (fs/path (fabric-dir project ws-id) "ledger.edn")))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string] :Path]}
  facts-path
  "The facts nido puts on `plane` for the workstream — what `liveness` reads as `--facts`."
  [project ws-id plane]
  (str (fs/path (fabric-dir project ws-id) (str plane ".facts.edn"))))

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
  project-fabric-dir
  "Where the project's own fabric records live."
  [project]
  (str (fs/path (state/nido-root) "projects" (name project) "fabric")))

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
  project-ledger-dir
  "The project's fabric ledger — judgements and findings no one workstream owns — one file per
   write."
  [project]
  (str (fs/path (project-fabric-dir project) "ledger")))

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
  standing-path
  "The project's STANDING design: the elements whose generics keep holding after the drain that
   established them exited (D9), so every later reading wants their instances."
  [project]
  (str (fs/path (project-fabric-dir project) "standing.edn")))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :string]]}
  read-standing
  "The holders the project's standing design names, sorted — none until a drain exits."
  [project]
  (let [p (standing-path project)]
    (if (fs/exists? p) (vec (sort (distinct (edn/read-string (slurp p))))) [])))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:vector :string]]}
  stand!
  "Add the holder `element` (its design identity) to the project's standing design, once; the
   holders it then names."
  [project element]
  (locking stand!
    (let [p   (standing-path project)
          out (vec (sort (distinct (conj (read-standing project) element))))]
      (fs/create-dirs (fs/parent p))
      (spit p (pr-str out))
      out)))

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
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

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:vector :map]]}
  read-records
  "The workstream's fabric ledger, in order."
  [project ws-id]
  (read-lines (ledger-path project ws-id)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :string]]}
  project-ledger-files
  "Every file of the project's fabric ledger, in the order written — what a reading names as
   `--ledger` beside a workstream's. Empty when nothing was written."
  [project]
  (let [d (project-ledger-dir project)]
    (if (fs/directory? d)
      (vec (sort (map str (fs/glob d "*.edn"))))
      [])))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :map]]}
  read-project-records
  "The project's fabric ledger, every file of it, in the order written."
  [project]
  (into [] (mapcat read-lines) (project-ledger-files project)))

(defn- append-records!
  "Append `records` to the ledger at `p`, each unless a record with its id is already there, and
   return those written. A record not in fukan's format throws, naming why, before any of them is
   written."
  [p records]
  (doseq [r records]
    (when-let [why (record-problem r)]
      (throw (ex-info (str "not a fabric ledger record — " why) {:record r}))))
  (locking append-records!
    (let [have (into #{} (map :id) (read-lines p))
          new  (into [] (comp (remove (comp have :id)) (distinct)) records)]
      (fs/create-dirs (fs/parent p))
      (when (seq new)
        (spit p (str/join (map #(str (pr-str %) "\n") new)) :append true))
      new)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:sequential :map]] [:vector :map]]}
  write-records!
  "Append `records` to the workstream's fabric ledger, each unless a record with its id is already
   there, and return those written. A record not in fukan's format throws, naming why, before any
   of them is written."
  [project ws-id records]
  (append-records! (ledger-path project ws-id) records))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:sequential :map]] [:vector :map]]}
  write-project-records!
  "Append `records` to `writer`'s file of the project's fabric ledger — each unless a record with
   its id is already in the ledger — and return those written. A writer is one review run: its
   file is `<writer>.edn`, which it alone writes, rewritten whole under a temporary name and renamed
   into place as the run appends, so a concurrent reader or writer, in this process or another,
   never sees part of it and never shares it. A record not in fukan's format throws, naming why,
   before anything is written."
  [project writer records]
  (doseq [r records]
    (when-let [why (record-problem r)]
      (throw (ex-info (str "not a fabric ledger record — " why) {:record r}))))
  (locking write-project-records!
    (let [have (into #{} (map :id) (read-project-records project))
          new  (into [] (comp (remove (comp have :id)) (distinct)) records)]
      (when (seq new)
        (let [d   (project-ledger-dir project)
              p   (fs/path d (str writer ".edn"))
              tmp (fs/path d (str "." writer "." (random-uuid) ".tmp"))]
          (fs/create-dirs d)
          (spit (str tmp) (str (when (fs/exists? p) (slurp (str p)))
                               (str/join (map #(str (pr-str %) "\n") new))))
          (fs/move tmp p {:replace-existing true :atomic-move true})))
      new)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Path]}
  touch-ledger!
  "Make sure the workstream's fabric ledger exists — empty until its first record — so a reading
   that names it reads an empty ledger rather than refusing a missing file. Its path."
  [project ws-id]
  (let [p (ledger-path project ws-id)]
    (fs/create-dirs (fs/parent p))
    (when-not (fs/exists? p) (spit p ""))
    p))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:vector :map]] :Path]}
  write-project-facts!
  "Write `nodes` as facts on a plane for a reading no workstream owns — named by `label`, so a
   reading of the base and one of the tip, or of two worktrees, keep apart — whole, under a
   temporary name renamed into place, so a reader never reads half of it; the path written."
  [project label nodes]
  (let [p   (fs/path (project-fabric-dir project) (str label ".facts.edn"))
        tmp (fs/path (project-fabric-dir project) (str "." label "." (random-uuid) ".tmp"))]
    (fs/create-dirs (fs/parent p))
    (spit (str tmp) (pr-str nodes))
    (fs/move tmp p {:replace-existing true :atomic-move true})
    (str p)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string [:vector :map]] :Path]}
  write-facts!
  "Write `nodes` as the workstream's facts on `plane`, whole; the path written."
  [project ws-id plane nodes]
  (let [p (facts-path project ws-id plane)]
    (fs/create-dirs (fs/parent p))
    (spit p (pr-str nodes))
    p))

;; ── the design nido holds ────────────────────────────────────────────────────

(def sections
  "The sections of a design held as data, each a map by name: elements, claims, roles and
   generics."
  [:elements :claims :roles :generics])

(def DesignStore
  "A design as data: elements by name (`:doc`, the namespace or function `:code` realizing it, its
   `:children`), claims by name (`:doc`, the element `:owner`, the elements it `:reads`, `:kind`,
   `:source`), roles by name (`:doc`; the elements that `:plays` it, named, and its `:derive`, a
   datalog description binding `?n` over the design and the code that fukan's role pass reads to
   find more — players are both) and generics by name (`:doc`,
   the statement; the element `:owner` holding it; `:kind`, `:source`; `:select`, the datalog
   selection binding `?n` that chooses the elements it is stated of — fukan's instantiation pass
   makes one claim per element it chooses). The shape of the project's store and of a :design
   record's `:design` delta, where a name mapped to nil removes it."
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
                              [:source {:optional true} [:enum "judged" "computed"]]]]]]
   [:roles {:optional true}
    [:map-of :string [:maybe [:and
                              [:map {:closed true}
                               [:doc :string]
                               [:plays {:optional true} [:vector :string]]
                               [:derive {:optional true} [:vector {:min 1} :any]]]
                              [:fn {:error/message "a role names its players (:plays), describes them (:derive), or both"}
                               #(or (contains? % :plays) (contains? % :derive))]]]]]
   [:generics {:optional true}
    [:map-of :string [:maybe [:map {:closed true}
                              [:doc :string]
                              [:owner :string]
                              [:select [:vector :any]]
                              [:kind {:optional true} [:enum "guarantee" "assumption"]]
                              [:source {:optional true} [:enum "judged" "computed"]]]]]]])

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :map]}
  overlay
  "The design `base` with `delta` laid over it: each element, claim, role and generic `delta`
   names replaces `base`'s, and one it maps to nil is removed."
  [base delta]
  (letfn [(m [a b] (reduce (fn [acc [k v]] (if (nil? v) (dissoc acc k) (assoc acc k v))) (or a {}) b))]
    (into {} (for [k sections] [k (m (get base k) (get delta k))]))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :map]}
  compose
  "The delta `b` laid over the delta `a`, as one delta: each name `b` gives — removals, mapped to
   nil, included — replaces `a`'s. Laying the result over a design is laying `a`, then `b`."
  [a b]
  (into {} (for [k sections
                 :let [m (merge (get a k) (get b k))]
                 :when (seq m)]
             [k m])))

(def ^:private diverged
  {:elements :element-diverged :claims :claim-diverged :roles :role-diverged :generics :generic-diverged})

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map] [:maybe :map]] :map]}
  combine
  "The three-way combination of two deltas that each grew from `base`: `{:delta :conflicts}`.

   Per element, claim, role and generic name, a side that left it as `base` has it (given or not,
   a removal included) takes the other side's; two sides that agree take that; two that changed it
   differently are a conflict — `{:kind :element-diverged|:claim-diverged|:role-diverged|
   :generic-diverged :names [name]}` — and the name is left out of `:delta`."
  [base ours theirs]
  (let [at   (fn [d k n] (if (contains? (get d k) n) [:given (get-in d [k n])] [:absent]))
        sect (fn [k]
               (reduce (fn [acc n]
                         (let [b (at base k n) o (at ours k n) t (at theirs k n)
                               v (cond (= o t) o (= o b) t (= t b) o)]
                           (cond
                             (nil? v)            (update acc :conflicts conj
                                                         {:kind  (diverged k) :names [n]})
                             (= :given (first v)) (assoc-in acc [:delta k n] (second v))
                             :else               acc)))
                       {:delta {} :conflicts []}
                       (sort (distinct (mapcat #(keys (get % k)) [base ours theirs])))))
        each (map sect sections)]
    {:delta     (compose nil (apply merge (map :delta each)))
     :conflicts (vec (mapcat :conflicts each))}))

(defn ^{:malli/schema [:=> [:cat :project/id] :map]}
  read-design
  "The design nido holds for `project` — empty until a workstream lands one."
  [project]
  (let [p (design-store-path project)]
    (if (fs/exists? p) (overlay nil (edn/read-string (slurp p))) (overlay nil nil))))

(defn ^{:malli/schema [:=> [:cat :project/id [:maybe :map]] :map]}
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
