(ns nido.review.envision
  "The Design stage, as ONE re-envisioning on fukan's fabric: affirm what design already covers the
   change's scope, envision how the change's Done-when is met, and converge — the fabric says who
   must act, and only on what serves this change.

   THE DESIGN a workstream reads is the project's own and the workstream's part of it:

   - In a project whose design is declared in a canvas, the canvas IS the design: its elements,
     their claims, and — by correspondence — the code realizing each. The change edits it in its
     worktree, as it edits code.
   - In a project with no canvas, nido holds the design as facts (`record.fabric/read-design`),
     empty at first and established piece by piece: a workstream whose scope reaches code no
     element covers establishes that element, its claims and the code realizing it in its :design
     record's `:design` delta, and landing folds the delta into the store. After that the next
     workstream finds it there. A forked unit's delta lies over the one it was forked from
     (`design-delta`). Both kinds of project run the same stage; one has more to establish.

   THE WORKSTREAM'S OWN PART, read from its records and put on two planes as facts:

   - \"intent\": a goal containing one part per Done-when line, each part owning that line as a
     claim — what the change is for, at the top level.
   - \"workstream\": for each part, the design elements that serve it, as FORMAL realization links
     (so the part's claim reaches each element as an obligation), and for each obligation a
     fulfilment JUSTIFICATION — the design's argument that the element meets the part, resting on
     the design claims it names as premises.

   CONVERGENCE (`route`): a reading's every due item goes to exactly one actor, or waits.

   - the JUDGE: a serving guarantee due at its root for want of valid evidence (its truth) — or
     with a finding open against it and no valid evidence that it fails, which is how an amended
     refutation, or a reviewer's finding, is ruled on; a serving claim never judged well-formed
     (its form); an argument never judged (its validity). Each judgement is traced at what it read
     — the claim, the elements it reads and the code realizing them (`:footprint`) — so an edit to
     any of it, and nothing else, asks again.
   - the DESIGNER (the workstream's own agent): a compound claim to split, a claim the judge found
     fails (while that finding still reads true), a refuted argument to amend, a computed claim
     whose rule fails, an obligation nobody argued, a part
     nothing serves, a public function in scope the design does not account for.
   - the PERSON: an assumption the design rests on, to accept or reject.
   - nobody: what waits on another's premises, and what does not serve this change. Breakage this
     change causes elsewhere is the landing's to find, not this stage's to ask about.

   A design CLEARS when nothing is routed to the judge or the designer, every obligation of the
   workstream is live, and no assumption it rests on is rebutted. An assumption the person has not
   yet accepted does not hold clearance back."
  (:require [clojure.java.io :as io]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.workstream :as ws]
            [nido.design.check :as design]
            [nido.review.launch :as launch]))

;; ── identities ───────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  goal-id
  "The workstream's goal."
  [ws-id]
  (str ws-id ":goal"))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]}
  part-id
  "Done-when part `i` (1-based) of the workstream, as an intent element."
  [ws-id i]
  (str ws-id ":part-" i))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]}
  done-when-id
  "The claim Done-when part `i` makes."
  [ws-id i]
  (str ws-id ":done-when-" i))

(defn ^{:malli/schema [:=> [:cat :string :string :int] :string]}
  link-id
  "The formal link by which design element `el` serves part `i`."
  [ws-id el i]
  (str ws-id ":realizes:" el ":" i))

(defn ^{:malli/schema [:=> [:cat :string :string :int] :string]}
  obligation-id
  "The obligation part `i`'s claim lays on element `el`, as fukan names it: link ⊗ claim."
  [ws-id el i]
  (str (link-id ws-id el i) "⊗" (done-when-id ws-id i)))

(defn ^{:malli/schema [:=> [:cat :string :string :int] :string]}
  fulfils-id
  "The argument that element `el` meets part `i`."
  [ws-id el i]
  (str ws-id ":fulfils:" el ":" i))

(defn ^{:malli/schema [:=> [:cat [:enum :canvas :facts] :string] :string]}
  element-id
  "The identity design node `x` is read by: in a canvas, the canvas identity `x` already is; in a
   design nido holds, `design:<x>` for a bare name."
  [home x]
  (if (or (= :canvas home) (str/includes? x "/") (str/starts-with? x "design:"))
    x
    (str "design:" x)))

;; ── facts ────────────────────────────────────────────────────────────────────

(defn- parts [intent] (vec (map-indexed (fn [i t] [(inc i) (str t)]) (:done-when intent))))

(defn ^{:malli/schema [:=> [:cat :string :map [:maybe :map] [:enum :canvas :facts]] [:map-of :string [:vector :map]]]}
  workstream-facts
  "The facts the workstream's `intent` and envisioned `design` put on the \"intent\" and
   \"workstream\" planes, read in `home`: the goal and its parts; for each part, the elements that
   serve it (formal links, so the part's claim reaches each as an obligation, and the arguments
   for them) and the elements that establish it (`:establishes`, not formal — what holds a
   generic a drain states, wanted so its instances are, owing no argument)."
  [ws-id intent design home]
  (let [ps  (parts intent)
        eid #(element-id home %)]
    {"intent"
     (vec (concat
           [{:sort :fukan.common.vocab.grouping/Grouping :id (goal-id ws-id) :doc (str (:goal intent))
             :slots {:child (mapv #(part-id ws-id (first %)) ps)}}]
           (for [[i t] ps] {:sort :fukan.common.vocab.grouping/Grouping :id (part-id ws-id i) :doc t})
           (for [[i t] ps]
             {:sort :fukan.fabric.claim/Claim :id (done-when-id ws-id i) :doc t
              :slots {:owner (part-id ws-id i) :reads [(part-id ws-id i)] :kind "guarantee" :source "judged"}})))
     "workstream"
     (vec (concat
           (for [[el is] (sort-by key (:serves design)), i (sort (distinct is))]
             {:sort :fukan.fabric.realizes/Realizes :id (link-id ws-id el i)
              :slots {:lower (eid el) :upper (part-id ws-id i) :formal true}})
           ;; an element the change ESTABLISHES a part by — the holder of the generic a drain
           ;; states — is linked without an obligation: it is wanted, so the instances of its
           ;; generics are, and no argument is owed for it
           (for [[el is] (sort-by key (:establishes design)), i (sort (distinct is))]
             {:sort :fukan.fabric.realizes/Realizes :id (str ws-id ":establishes:" el ":" i)
              :slots {:lower (eid el) :upper (part-id ws-id i)}})
           (for [{:keys [element part]} (:argue design)]
             {:sort :fukan.fabric.realizes/Obligation :id (str "obligation:" (obligation-id ws-id element part))
              :slots {:link (link-id ws-id element part) :claim (done-when-id ws-id part)}})
           (for [{:keys [element part premises because]} (:argue design)]
             {:sort :fukan.fabric.justification/Justification :id (fulfils-id ws-id element part)
              :doc (str because)
              :slots {:owner (eid element) :target (str "obligation:" (obligation-id ws-id element part))
                      :premises (mapv eid premises) :form "fulfilment"}})))}))

(def ^:private standing-id "standing")

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:vector :map]]}
  standing-facts
  "The intent the project's standing design puts in every reading: a goal at the top, that what
   it names keeps holding, and an unobligated link up to it from each holder in `holders` (design
   identities) — so the instances of a generic whose drain exited are wanted wherever their
   elements are read, and a change that breaks one is a regression (D9). Nothing when there are
   none."
  [holders]
  (if (empty? holders)
    []
    (vec (cons {:sort :fukan.common.vocab.grouping/Grouping :id standing-id
                :doc "What the design keeps holding after the change that established it."}
               (for [h (sort (distinct holders))]
                 {:sort :fukan.fabric.realizes/Realizes :id (str standing-id ":" h)
                  :slots {:lower h :upper standing-id}})))))

(defn ^{:malli/schema [:=> [:cat :project/id [:map-of :string [:vector :map]]] [:map-of :string [:vector :map]]]}
  with-standing
  "`planes` with the project's standing intent (`standing-facts`) on the \"intent\" plane."
  [project planes]
  (let [st (standing-facts (rf/read-standing project))]
    (cond-> planes (seq st) (update "intent" (fnil into []) st))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  design-facts
  "The facts a design nido holds puts on the \"design\" plane: the levels — intent above design
   above the code — every element, every claim, every role and generic, and a realization link
   from each element's code. A generic's instances are not among them: fukan's instantiation pass
   makes those from its selection when the design is read. A generic's `:select` names held
   elements and roles by their design identity, `design:<name>`."
  [{:keys [elements claims roles generics]}]
  (let [eid #(element-id :facts %)]
    (vec (concat
          [{:sort :fukan.fabric.level/Level :id "design:level-intent" :doc "What a change is for."
            :slots {:produced-on "intent"}}
           {:sort :fukan.fabric.level/Level :id "design:level-design" :doc "The design nido holds."
            :slots {:above "design:level-intent" :member (mapv eid (sort (keys elements)))}}
           {:sort :fukan.fabric.level/Level :id "design:level-implementation" :doc "The code."
            :slots {:above "design:level-design" :produced-on "code"}}]
          (for [[nm {:keys [doc children]}] (sort-by key elements)]
            (cond-> {:sort :fukan.common.vocab.grouping/Grouping :id (eid nm) :doc doc}
              (seq children) (assoc :slots {:child (mapv eid children)})))
          (for [[nm {:keys [doc owner reads kind source]}] (sort-by key claims)]
            {:sort :fukan.fabric.claim/Claim :id (eid nm) :doc doc
             :slots {:owner (eid owner) :reads (mapv eid reads)
                     :kind (or kind "guarantee") :source (or source "judged")}})
          (for [[nm {:keys [doc plays]}] (sort-by key roles)]
            {:sort :fukan.common.vocab.role/Role :id (eid nm) :doc doc
             :slots {:plays (mapv eid plays)}})
          (for [[nm {:keys [doc owner select kind source]}] (sort-by key generics)]
            {:sort :fukan.fabric.generic/Generic :id (eid nm) :doc doc
             :slots {:owner (eid owner) :select select
                     :kind (or kind "guarantee") :source (or source "judged")}})
          (for [[nm {:keys [code]}] (sort-by key elements) :when code]
            {:sort :fukan.fabric.realizes/Realizes :id (str "design:realization:" nm)
             :slots {:lower code :upper (eid nm)}})))))

;; ── the reading ──────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:enum :canvas :facts]]}
  home
  "Where `project`'s design lives in `worktree`: its own canvas, or the facts nido holds."
  [project worktree]
  (if (design/design-of project worktree) :canvas :facts))

(defn- ns->path
  "The source file `ns-name` lives in under `worktree`'s source roots, relative to it, or nil."
  [worktree ns-name]
  (let [rel (str (-> ns-name (str/replace "-" "_") (str/replace "." "/")))]
    (some (fn [root]
            (some (fn [ext] (let [p (str root "/" rel ext)] (when (fs/exists? (fs/path worktree p)) p)))
                  [".clj" ".cljc" ".cljs"]))
          ["src" "src/main" "src/clj" "dev"])))

(defn ^{:malli/schema [:=> [:cat :string [:enum :canvas :facts] [:maybe :map] [:maybe :map]] [:vector :string]]}
  code-paths
  "The code a reading extracts, relative to `worktree`: in a canvas project the whole source root,
   which its correspondence reads whole; in a project nido holds the design for, the files of the
   change's scope and of every namespace the design names as code, so a large codebase is read
   only where the design and the change reach."
  [worktree home design store]
  (if (= :canvas home)
    (vec (filter #(fs/exists? (fs/path worktree %)) ["src"]))
    (let [nss (into (set (:scope design))
                    (keep (fn [[_ {:keys [code]}]] (when code (first (str/split code #"/")))))
                    (:elements store))]
      (vec (sort (distinct (keep #(ns->path worktree %) nss)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :map]] :map]}
  design-delta
  "The delta the workstream's envisioned `design` lays over the design nido holds: its own
   `:design`, over what it inherited when the workstream was forked (`workstream/inherited-delta`)."
  [project ws-id design]
  (rf/compose (some->> (ws/read-ws project ws-id) (ws/inherited-delta project)) (:design design)))

(defn- canvas-claims
  "The Claim instances the canvas `files` declare, by name, as {:doc :owner}. A file the reader
   cannot read contributes none: its claims read as stated nowhere, and a reader is told to look."
  [files]
  (into {}
        (for [f     files
              form  (try
                      (with-open [r (java.io.PushbackReader. (io/reader (str f)))]
                        (binding [*read-eval* false]
                          (doall (take-while #(not= ::eof %)
                                             (repeatedly #(read {:eof ::eof :read-cond :allow} r))))))
                      (catch Exception _ nil))
              :when (and (seq? form) (= 'Claim (first form)) (symbol? (second form)))
              :let  [[_ nm doc opts] form]
              :when (string? doc)]
          [(str nm) {:doc doc :owner (when (map? opts) (some-> (:owner opts) str))}])))

(defn ^{:malli/schema [:=> [:cat :project/id [:maybe :workstream/id] :string :map] [:vector :map]]}
  rested-on
  "The claims envisioned `design` rests on, each {:id :statement :owner}: the premises its :argue
   names, then the claims its delta gives — its own, over what a fork inherited (`design-delta`) —
   in that order and each once. What each says comes from that delta, else from the design the
   project holds: its canvas in `worktree`, or the facts nido holds (`home`). A claim stated in
   neither carries no :statement. `ws-id` nil reads the record's own delta alone."
  [project ws-id worktree design]
  (let [delta (or (when ws-id (try (design-delta project ws-id design) (catch Exception _ nil)))
                  (:design design))
        given (into {} (remove (comp nil? val)) (:claims delta))
        held  (try
                (if-let [cfg (design/design-of project worktree)]
                  (canvas-claims (:files cfg))
                  (:claims (rf/read-design project)))
                (catch Exception _ nil))]
    (mapv (fn [n]
            (let [{:keys [doc owner]} (or (get given n) (get held n))]
              (cond-> {:id n}
                doc   (assoc :statement (design/claim-text doc))
                owner (assoc :owner (str owner)))))
          (distinct (concat (mapcat :premises (:argue design)) (sort (keys given)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string :map [:maybe :map]] :LivenessReading]}
  read!
  "The fabric's reading of the workstream now, at `worktree`: its facts rewritten from `intent` and
   `design` — and, in a project with no canvas, the design nido holds with the workstream's delta
   over it — then fukan's liveness over the declaration, the code, the facts and the ledger.
   Carries `:home`."
  [project ws-id worktree intent design]
  (let [h       (home project worktree)
        store   (when (= :facts h) (rf/overlay (rf/read-design project) (design-delta project ws-id design)))
        planes  (with-standing project
                               (cond-> (workstream-facts ws-id intent design h)
                                 store (assoc "design" (design-facts store))))
        facts   (into {} (for [[plane nodes] planes] [plane [(rf/write-facts! project ws-id plane nodes)]]))
        ledger  (into [(rf/touch-ledger! project ws-id)] (rf/project-ledger-files project))]
    (assoc (design/liveness project worktree {:ledger ledger :facts facts
                                              :src (code-paths worktree h design store)})
           :home h)))

;; ── affirm: what the design already covers ───────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map [:sequential :string]] [:map-of :string [:vector :string]]]}
  coverage
  "For each namespace of `scope`, the design elements the `reading` says its code realizes — the
   namespace's own, and its functions' — empty where no element covers it yet."
  [reading scope]
  (let [realized (:realized reading)]
    (into (sorted-map)
          (for [n scope]
            [n (vec (sort (distinct (mapcat val (filter (fn [[k _]] (or (= k n) (str/starts-with? k (str n "/"))))
                                                       realized)))))]))))

;; ── routing: who must act ────────────────────────────────────────────────────

(defn- becauses [row] (set (map :because (:why row))))

(defn ^{:malli/schema [:=> [:cat :map :boolean] [:maybe [:enum :judge :refuted :unanswered :compound :person]]]}
  claim-actor
  "Who must act on the claim a reading's `row` describes, by why it is due — the one rule the
   Design stage and the implementation review share — or nil when nobody must: it is not due, or
   it waits on another's premise. `compound?` says a form judgement found it bundles several.

   - nil for an instance of a generic whose element has no code yet (`:realized` false): it is
     due, and waits for its element to be built.
   - `:compound` — split it.
   - `:person` — an assumption nobody accepted, or one a finding stands against.
   - `:refuted` — valid evidence says it fails (`:failed`), or its rule fails: the claim or what
     it reads must change.
   - `:unanswered` — a computed claim no rule answers.
   - `:judge` — a guarantee at its root nothing valid answers for: never judged, its evidence
     moved under it, or a finding open against it with no failing evidence beside it — raised by a
     reviewer, or left by a refutation whose code or text has since moved. The judge's :holds is
     what clears the finding; its :fails is a refutation, and is acted on."
  [row compound?]
  (let [b (becauses row)]
    (cond
      (not= :due (:status row))                 nil
      ;; an instance whose element has no code yet is simply due: no judge has anything to rule on
      ;; until a batch builds it, and a verdict now would be traced at no code at all
      (and (:instance-of row) (false? (:realized row))) nil
      compound?                                 :compound
      (:assumption row)                         (when (some b [:unaccepted :rebutted]) :person)
      (b :unanswered)                           :unanswered
      (or (b :failed) (and (:computed row) (:root-cause row))) :refuted
      (and (:root-cause row) (not (:computed row))
           (not-any? b [:compound :premise-not-met])
           (some b [:no-valid-evidence :rebutted])) :judge
      :else                                     nil)))

(defn ^{:malli/schema [:=> [:cat :map :string :map [:maybe :map]] :map]}
  route
  "Who must act on the workstream, read off `reading` alone: `{:judge-truth :judge-form :judge-just
   :designer :person :waiting :cleared? :obligations}` — each a vector of node ids, `:designer`
   rows `{:id :why}`. `intent` and `design` are the workstream's records, read for the parts no
   element serves yet and for the scope whose unaccounted code the designer answers for."
  [reading ws-id intent design]
  (let [rows      (:nodes reading)
        ws-obs    (into (sorted-map)
                        (for [r rows :when (and (= :obligation (:kind r))
                                                (str/starts-with? (:node r) (str ws-id ":realizes:")))]
                          [(:node r) (:status r)]))
        serving?  (fn [r] (some ws-obs (:serves r)))
        claims    (filter #(and (= :claim (:kind %)) (serving? %)) rows)
        justs     (filter #(and (= :justification (:kind %)) (contains? ws-obs (:target %))) rows)
        argued    (set (map :target justs))
        unformed  (set (map :claim (get-in reading [:flags :unformed])))
        compound  (set (map :claim (get-in reading [:flags :compound])))
        ;; the generics the change states: those held by an element it establishes a part by, and
        ;; those of an instance it serves. A generic's form is judged once, on the generic itself
        est       (set (map #(element-id (or (:home reading) :canvas) %) (keys (:establishes design))))
        stated    (set (concat (keep #(when (est (:holder %)) (:generic %)) (:generics reading))
                               (keep :instance-of claims)))
        g-compound (set (keep #(when (:compound %) (:generic %)) (:generics reading)))
        due?      #(= :due (:status %))
        guar      (remove :assumption claims)
        assum     (filter :assumption claims)
        actor       #(claim-actor % (contains? compound (:node %)))
        judge-truth (for [r guar :when (= :judge (actor r))] (:node r))
        judge-form  (concat (for [r claims :when (and (unformed (:node r)) (not (compound (:node r))))] (:node r))
                            (for [g (sort stated) :when (and (unformed g) (not (g-compound g)))] g))
        ;; an argument never judged, or one a finding stands against with no valid failing evidence
        ;; beside it (fukan marks a refuted one :failed) — an amended refutation, as for claims
        judge-just  (for [j justs :when (or (= :unjudged (:status j))
                                            (and (= :rebutted (:status j)) (not (:failed j))))]
                      (:node j))
        scope       (set (:scope design))
        unserved    (let [served (set (mapcat val (merge-with into (:serves design) (:establishes design))))]
                      (for [i (range 1 (inc (count (:done-when intent)))) :when (not (served i))]
                        {:id (part-id ws-id i) :why :unserved}))
        designer  (concat
                   ;; an instance is compound because its generic is: the generic is what to split
                   (for [r claims :when (compound (:node r))] {:id (or (:instance-of r) (:node r)) :why :compound})
                   (for [g stated :when (g-compound g)] {:id g :why :compound})
                   (for [r guar :let [a (actor r)] :when (#{:refuted :unanswered} a)]
                     {:id (:node r) :why a})
                   (for [j justs :when (and (= :rebutted (:status j)) (:failed j))] {:id (:node j) :why :refuted})
                   (for [[o s] ws-obs :when (and (= :due s) (not (argued o)))] {:id o :why :unargued})
                   unserved
                   (for [f (get-in reading [:flags :unaccounted])
                         :when (scope (first (str/split f #"/")))]
                     {:id f :why :unaccounted})
                   (for [x (get-in reading [:flags :unresolved])] {:id x :why :unresolved}))
        person    (for [r assum :when (= :person (actor r))] (:node r))
        routed    (set (concat judge-truth judge-form judge-just (map :id designer) person))
        waiting   (for [r claims :when (and (due? r) (not (routed (:node r))))] (:node r))
        sorted    #(vec (sort (distinct %)))]
    {:judge-truth (sorted judge-truth)
     :judge-form  (sorted judge-form)
     :judge-just  (sorted judge-just)
     :designer    (vec (sort-by :id (distinct designer)))
     :person      (sorted person)
     :waiting     (sorted waiting)
     :obligations ws-obs
     :serving     (sorted (map :node claims))
     :stated      (sorted (seq stated))
     :cleared?    (boolean (and (empty? judge-truth) (empty? judge-form) (empty? judge-just)
                                (empty? designer) (or (seq ws-obs) (seq est))
                                (every? #(= :live %) (vals ws-obs))
                                (not-any? #((becauses %) :rebutted) assum)))}))

;; ── the judge ────────────────────────────────────────────────────────────────

(def verdict-schema
  "What the judge answers: one verdict per item it was asked about."
  {:type "object" :additionalProperties false :required ["verdicts"]
   :properties {:verdicts {:type "array"
                           :items {:type "object" :additionalProperties false
                                   :required ["id" "aspect" "verdict" "reason"]
                                   :properties {:id      {:type "string"}
                                                :aspect  {:type "string" :enum ["truth" "form"]}
                                                :verdict {:type "string" :enum ["holds" "fails"]}
                                                :reason  {:type "string"}}}}}})

(defn- by-node
  "Every row of `reading` by its node id — a generic, which is no node of its own, by its id too,
   so a judgement asked of it reads its statement."
  [reading]
  (into {} (concat (map (juxt :node identity) (:nodes reading))
                   (for [g (:generics reading)]
                     [(:generic g) {:node (:generic g) :kind :generic :doc (:doc g)}]))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] :string]}
  reads-line
  "What a claim's footprint `fp` holds, for a prompt: its first dozen members and how many more —
   a judge reads the code itself, and a footprint listed whole runs to megabytes over a large
   change."
  [fp]
  (let [n 12]
    (str (str/join ", " (take n fp))
         (when (> (count fp) n) (str ", … and " (- (count fp) n) " more")))))

(defn- open-findings
  "`{claim-id [text …]}`: what stands open against each claim routed for its truth — the rebuttals
   the reading names, with the texts `records` (the workstream's fabric ledger) carry."
  [reading routed records]
  (let [n    (by-node reading)
        text (into {} (keep (fn [r] (when (:aim r) [(:id r) (:text r)]))) records)]
    (into {}
          (for [id (:judge-truth routed)
                :let [ts (vec (keep text (mapcat :by (filter #(= :rebutted (:because %)) (:why (n id))))))]
                :when (seq ts)]
            [id ts]))))

(defn ^{:malli/schema [:=> [:cat :map :map [:? [:map-of :string [:vector :string]]]] :string]}
  judge-prompt
  "What the judge is asked about the items `routed` names, at `reading` — and, for a claim a
   finding stands open against, what the finding says (`open`, `{claim-id [text …]}`)."
  ([reading routed] (judge-prompt reading routed {}))
  ([reading routed open]
  (let [n    (by-node reading)
        doc  #(or (:doc (n %)) "")
        line (fn [id] (str "- `" id "`: " (str/trim (doc id))))]
    (str
     "You judge a software design, one item at a time, against the code in this working copy.\n"
     "Read what each item names — the design declaration and the code — before you answer;\n"
     "never answer from the statement alone. You may not edit anything.\n\n"
     (when (seq (:judge-form routed))
       (str "## FORM — is each claim ONE checkable statement?\n"
            "`holds` when the claim states one thing a reader could check true or false; `fails`\n"
            "when it bundles several (split it) or cannot be checked at all. Answer aspect \"form\".\n\n"
            (str/join "\n" (map line (:judge-form routed))) "\n\n"))
     (when (seq (:judge-truth routed))
       (str "## TRUTH — does each claim hold of the design and code as they are now?\n"
            "`holds` when what it says is true of the code that realizes what it reads; `fails`\n"
            "when the code contradicts it, saying where. Answer aspect \"truth\".\n\n"
            (str/join "\n" (for [id (:judge-truth routed)
                                 :let [fp (:footprint (n id))]]
                             (str (line id)
                                  (when (seq fp) (str "\n    reads: " (reads-line fp)))
                                  (apply str (for [t (get open id)]
                                               (str "\n    raised against it: " (str/trim (str t))))))))
            "\n\n"))
     (when (seq (:judge-just routed))
       (str "## ARGUMENTS — does the design meet each part of what the change is for?\n"
            "Each argument says why a design element meets one Done-when part, resting on the\n"
            "claims it names. `holds` when those claims, if true, are enough for the part to be\n"
            "met by that element; `fails` when they are not, saying what is missing. Answer aspect\n"
            "\"truth\".\n\n"
            (str/join "\n" (for [j (:judge-just routed)
                                 :let [{:keys [target premises]} (n j)
                                       part (second (str/split target #"⊗"))]]
                             (str (line j)
                                  "\n    the part: " (str/trim (doc part))
                                  "\n    resting on: "
                                  (str/join "; " (for [p premises] (str "`" p "` " (str/trim (doc p))))))))
            "\n\n"))
     (when (seq open)
       (str "A claim something was raised against holds only if what was raised is not true of the\n"
            "code as it is now; say which in your reason.\n"))
     "Answer every item listed, once per aspect asked, with the item's id exactly as given.\n"))))

(defn- now [] (java.util.Date.))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :map] :any :string] [:vector :map]]}
  records
  "The fabric records the judge's `verdicts` on `routed` write at `reading`, at instant `at`, by
   `by`: evidence traced at what each judgement read, a rebuttal for each that fails, and — for
   one that holds — failing evidence on every finding still open against it, which is how a
   confirmed claim or argument clears what was raised against it."
  [reading routed verdicts at by]
  (let [n       (by-node reading)
        dg      (:digests reading)
        pair    (fn [x] (when-let [d (get dg x)] [x d]))
        stamp   (str (.getTime ^java.util.Date at))
        rid     (let [k (atom 0)] (fn [p] (str p "-" stamp "-" (swap! k inc))))
        asked   {:truth (set (concat (:judge-truth routed) (:judge-just routed)))
                 :form  (set (:judge-form routed))}
        trace   (fn [id aspect]
                  (let [{:keys [kind footprint target premises]} (n id)]
                    (vec (keep pair (distinct
                                     (cond
                                       (= :form aspect)             [id]
                                       (= :justification kind)      (concat [id] (str/split target #"⊗") premises)
                                       :else                        (cons id footprint)))))))
        open-on (fn [id] (let [r (n id)]
                           (if (= :justification (:kind r))
                             (:rebutted-by r)
                             (mapcat :by (filter #(= :rebutted (:because %)) (:why r))))))]
    (vec
     (for [{:keys [id aspect verdict reason]} verdicts
           :let [aspect (keyword aspect) verdict (keyword verdict)]
           :when (and (contains? (asked aspect) id) (pair id))
           r (concat
              [{:id (rid "ev") :subject id :aspect aspect :verdict verdict :by by :at at :trace (trace id aspect)}]
              (when (and (= :truth aspect) (= :fails verdict))
                [{:id (rid "rb") :aim id :against :truth :by by :at at :text (str reason)}])
              (when (and (= :truth aspect) (= :holds verdict))
                (for [o (open-on id) :let [p (pair o)] :when p]
                  {:id (rid "ev") :subject o :aspect :truth :verdict :fails :by by :at at :trace [p]})))]
       r))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:vector :map]]}
  judge!
  "Ask the judge about `routed` at `reading`, read-only in `(:worktree ctx)`, and return its
   verdicts — empty when it gave none. Its prompt, schema, answer and log are kept under
   `(:dir ctx)`."
  [{:keys [project ws-id worktree dir budget reviewer]} reading routed]
  (fs/create-dirs dir)
  (let [stamp  (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 6))
        schema (str (fs/path dir (str "judge-" stamp "-schema.json")))
        out    (str (fs/path dir (str "judge-" stamp "-out.json")))
        log    (str (fs/path dir (str "judge-" stamp ".log")))
        prompt (judge-prompt reading routed
                             (open-findings reading routed (concat (when ws-id (rf/read-records project ws-id))
                                                                   (rf/read-project-records project))))]
    (spit schema (json/generate-string verdict-schema))
    (spit (str (fs/path dir (str "judge-" stamp "-prompt.txt"))) prompt)
    (let [r (launch/run-reviewer! (cond-> {:cwd worktree :prompt prompt :schema-path schema
                                           :out-path out :log-path log :budget (or budget "30m")}
                                    reviewer (assoc :reviewer reviewer)
                                    launch/*loop-launch* (assoc :loop-launch (assoc launch/*loop-launch* :role :review-judge))))]
      ;; how the launch ended, beside its prompt: a judge that answered nothing says why here
      (spit (str (fs/path dir (str "judge-" stamp "-launch.edn")))
            (pr-str (select-keys r [:exit :timed-out :killed-on :stalled :unavailable :judged-by :lapsed :why :usage]))))
    (if (fs/exists? out)
      (vec (:verdicts (json/parse-string (slurp out) true)))
      [])))

;; ── converge ─────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  converge!
  "Run the Design stage's loop for one workstream until nothing is left for the judge: read, route,
   let the judge answer what is routed to it, write its records, and read again — at most
   `:max-rounds` (4) times. Returns the last routing with `:status` — `:cleared`, `:designer` (the
   workstream's agent owes the `:designer` items), `:person` (only the person's answers are owed),
   `:undecidable` (fukan did not answer) or `:stalled` (the judge answered nothing it was asked) —
   `:rounds` and the last `:reading`.

   `ctx`: `:project :ws-id :worktree :intent :design`, the judge's `:dir`, and `:judge` — a
   function of `[ctx reading routed]` to verdicts, `judge!` unless given."
  [{:keys [project ws-id worktree intent design max-rounds judge] :as ctx}]
  (let [judge (or judge judge!)]
    (loop [round 1]
      (let [reading (read! project ws-id worktree intent design)]
        (if (not= :read (:status reading))
          {:status :undecidable :error (:error reading) :rounds round :reading reading}
          (let [routed (route reading ws-id intent design)
                asked  (concat (:judge-truth routed) (:judge-form routed) (:judge-just routed))]
            (cond
              (:cleared? routed)
              (assoc routed :status :cleared :rounds round :reading reading)

              (or (empty? asked) (>= round (or max-rounds 4)))
              (assoc routed :status (cond (seq (:designer routed)) :designer
                                          (seq (:person routed))   :person
                                          (seq asked)              :stalled
                                          :else                    :designer)
                     :rounds round :reading reading)

              :else
              (let [written (rf/write-records! project ws-id
                                               (records reading routed (judge ctx reading routed) (now) "judge"))]
                (if (empty? written)
                  (assoc routed :status :stalled :rounds round :reading reading)
                  (recur (inc round)))))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map :string] [:vector :map]]}
  accept!
  "The person accepts the assumption `id` at `reading`'s digest — and every finding open against it
   — as residual risk: the acceptances written."
  [project ws-id reading id]
  (let [n   (by-node reading)
        dg  (:digests reading)
        at  (now)
        ids (cons id (mapcat :by (filter #(= :rebutted (:because %)) (:why (n id)))))]
    (rf/write-records! project ws-id
                       (vec (for [[k x] (map-indexed vector ids) :let [d (get dg x)] :when d]
                              {:id (str "ac-" (.getTime at) "-" k) :of x :read d :by "person" :at at})))))
