(ns nido.review.implementation
  "Implementation review on fukan's fabric: what a change put at stake in the design, judged into
   the fabric, and each item routed to the one actor who must act — the same reading, judge and
   rule the Design stage converges on (`nido.review.envision`).

   THE AGENDA is read off two readings, one of the change's BASE and one of its TIP, each over the
   same files: a claim is AT STAKE when the digest of the claim, or of anything its footprint holds
   (the elements it reads, the code realizing them and the private functions that code calls), is
   not the same in both — the change moved what the claim is about, or the claim itself. With it,
   a public function the tip leaves unaccounted for that the change added or altered, or stopped
   accounting for, in a namespace it touched. Nothing else is asked: a claim the change did not move was settled wherever it
   was settled, and is nobody's here.

   THE ACTORS (`route`, by `envision/claim-actor`):

   - the JUDGE: an at-stake guarantee nothing valid answers for — never judged at these digests,
     or with a finding open against it and no failing evidence beside it — and an at-stake
     ARGUMENT (a justification) in the same state, as the Design stage asks its arguments
     (`ev/argument-open?`): one that argues for an at-stake claim, one the change moved, or one an
     at-stake claim is due for (`:argument-not-met`), such as a rely's discharge. Its verdict is recorded
     as the Design stage records one, traced at the tip's digests, in the project's fabric ledger,
     so a reading of the same tree — the landing's — finds it live and asks nothing again. So is a
     claim the change states itself whose failing evidence never read the code it reads now — taken before its
     code existed — now that its code is read (`blind-refutations`).
   - the FIXER: an at-stake guarantee valid evidence says fails, with what was found. It repairs
     the code in a change of its own, which `jj absorb` folds into the layers that last touched
     each line; or it disputes the claim, which hands it to the workstream's agent.
   - the workstream's AGENT: a public function nothing in the design accounts for (declare it, or
     make it private), a design GAP the lens found (a claim the design is missing), a claim the
     fixer disputes, a computed claim no rule answers, a compound claim, and a claim waiting on a
     premise not met.
   - the PERSON: an at-stake assumption nobody accepted, or one a finding stands against — never
     one an argument targets that is not met: that argument is the judge's, and the assumption
     waits on its verdict, not on an acceptance.

   THE LENS replaces the old reviewers: one read-only agent per run, beside the first round's
   judge, hunting defects in the change. A defect it reports must name the claim it BREAKS — then
   it is a finding against that claim, raised in the fabric for the judge to rule on — or the claim
   the design is MISSING, which is the agent's to add. A defect that can do neither is out of
   review's scope: the design is to cover everything, and what it does not cover is not judged
   here. Those are counted, never routed.

   A change is CLEAR when every at-stake claim is live or failed at the change's base already, no
   assumption it rests on is rebutted or due for an argument not met, and nothing is owed to the
   judge, the fixer or the agent — no at-stake argument among it. An
   assumption the person has not yet accepted is theirs to answer and does not hold the change, as
   in the Design stage."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.agent :as agent]
            [nido.coordinator.record.activity :as activity]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.workstream :as cws]
            [nido.design.check :as design]
            [nido.platform.jj :as jj]
            [nido.platform.project :as project]
            [nido.platform.shared-tmp :as shared-tmp]
            [nido.review.envision :as ev]
            [nido.review.launch :as launch]
            [nido.review.own-state :as own-state]
            [nido.session.commit-gate :as commit-gate]))

;; ── the change ───────────────────────────────────────────────────────────────

(defn- jj-out [dir & args]
  (let [{:keys [exit out err]} (apply jj/jj! dir args)]
    (when-not (zero? (long exit))
      (throw (ex-info (str "jj " (str/join " " args) ": " err) {:dir dir})))
    out))

(defn- nul-paths
  "The distinct paths in `out`, each written between NULs: what a jj template lists, read exactly
   whatever whitespace a path begins or ends in."
  [out]
  (vec (sort (distinct (remove empty? (str/split out #"\u0000"))))))

(def ^:private entry-paths
  "The jj template of one diff entry's paths, NUL-delimited: where it is and where it came from, so
   a renamed file names both."
  "\"\\0\" ++ self.source().path() ++ \"\\0\" ++ self.target().path() ++ \"\\0\"")

(defn ^{:malli/schema [:=> [:cat :string] [:map [:base :string] [:tip :string] [:files [:vector :string]]]]}
  change
  "The change `worktree` holds, read at one instant: `:base`, the commit it left main at, `:tip`,
   the commit its working copy is once jj has snapshotted it, and `:files`, every path that differs
   between the two, relative to the worktree — deleted ones included, and both ends of a rename."
  [worktree]
  (let [rows (str/split-lines
              (jj-out worktree "log" "--no-graph" "-r" (str "@ | " ev/base-revision)
                      "-T" (str "commit_id ++ if(current_working_copy, \" tip\") ++ if(self.contained_in(\""
                                ev/base-revision "\"), \" base\") ++ \"\\n\"")))
        at   (fn [mark] (some (fn [row] (let [[id & marks] (str/split row #" ")]
                                          (when (some #{mark} marks) id)))
                              rows))
        base (or (at "base") (throw (ex-info "jj names no commit the change left main at" {:dir worktree})))
        tip  (or (at "tip") (throw (ex-info "jj names no working copy" {:dir worktree})))]
    {:base  base
     :tip   tip
     :files (nul-paths (jj-out worktree "diff" "--ignore-working-copy" "--from" base "--to" tip
                               "-T" entry-paths))}))

(defn- touched-paths
  "Every path a commit of the change `chg` touches, with those its two ends differ in: what a replay
   of it can touch. A path one commit changes and a later one puts back is among them, since the
   replay may not put back what main changed there too."
  [worktree {:keys [base tip files]}]
  (into (sorted-set)
        (concat files
                (nul-paths (jj-out worktree "log" "--ignore-working-copy" "--no-graph" "-r" (str base ".." tip)
                                   "-T" (str "self.diff().files().map(|e| "
                                             (str/replace entry-paths "self." "e.") ").join(\"\")"))))))

(defn- same-tree?
  "Whether the commits `a` and `b` hold the very same tree — paths, bytes, modes and link targets —
   as the repository stands at operation `op`, when given."
  ([worktree a b] (same-tree? worktree a b nil))
  ([worktree a b op]
   (or (= a b)
       (str/blank? (apply jj-out worktree "diff" "--ignore-working-copy" "--summary" "--from" a "--to" b
                          (when op ["--at-operation" op]))))))

(defn- same-change?
  "Whether the changes `a` and `b` are one tree on one base, whatever commits hold it. False when
   either is missing."
  [worktree a b]
  (boolean (and a b (= (:base a) (:base b)) (same-tree? worktree (:tip a) (:tip b)))))

(defn ^{:malli/schema [:function [:=> [:cat :string] [:maybe :string]]
                       [:=> [:cat [:sequential :string] :string] [:maybe :string]]]}
  path-ns
  "The namespace a Clojure source file at `path` (relative to its worktree) declares by its place
   under one of `roots` (the worktree's `source-roots`; `default-roots` when not given), or nil
   when it is not one."
  ([path] (path-ns (ev/source-roots nil) path))
  ([roots path]
   (when-let [[_ rel] (some (fn [root]
                              (re-matches (re-pattern (str "\\Q" root "/\\E(.+)\\.clj[cs]?")) path))
                            roots)]
     (-> rel (str/replace "/" ".") (str/replace "_" "-")))))

(defn ^{:malli/schema [:function [:=> [:cat :string] [:maybe :string]]
                       [:=> [:cat [:sequential :string] :string] [:maybe :string]]]}
  file-ns
  "The namespace a Clojure file at `path` (relative to its worktree) declares by its place — under
   one of `roots` (`path-ns`), or, for a file outside every one (a spec dir's, which is on the
   classpath from the worktree itself), from its whole path — or nil when it is no Clojure file."
  ([path] (file-ns (ev/source-roots nil) path))
  ([roots path]
   (or (path-ns roots path)
       (when-let [[_ rel] (re-matches #"(.+)\.clj[cs]?" path)]
         (-> rel (str/replace "/" ".") (str/replace "_" "-"))))))

(defn- code-nss
  "Every namespace the source files under `roots` of `worktree` declare by their place."
  [worktree roots]
  (let [all (ev/source-roots worktree)]
    (into #{} (comp (mapcat #(when (fs/directory? (fs/path worktree %))
                               (fs/glob (fs/path worktree %) "**.{clj,cljc,cljs}")))
                    (keep #(path-ns all (str (fs/relativize worktree %)))))
          roots)))

;; ── the readings ─────────────────────────────────────────────────────────────

(defn- held-code [store]
  (keep (fn [[_ {:keys [code]}]] (some-> code (str/split #"/") first)) (:elements store)))

(defn- claims-by-node [reading]
  (into {} (comp (filter #(= :claim (:kind %))) (map (juxt :node identity))) (:nodes reading)))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  goal-id
  "The change's goal on the intent plane, for the worktree that holds it: that what the change
   touched is kept true."
  [worktree]
  (str "change:" (Integer/toHexString (hash (str worktree))) ":keeps"))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] [:map-of :string [:vector :map]]]}
  change-facts
  "The facts that make the claims `keeps` WANTED for the change at `worktree`: a goal at the top
   — that the change keeps true what it touched — and a link from each of those claims up to it.
   A claim is otherwise wanted only when something wanted owns it, and a design nobody's intent
   currently reaches wants nothing; the change's goal is the intent that wants what it moved. The
   links are not formal: they lay no obligation, they only say what the change needs to hold."
  [worktree keeps]
  (let [g (goal-id worktree)]
    {"intent" [{:sort :fukan.common.vocab.grouping/Grouping :id g
                :doc "The change keeps true every claim whose code or text it moved."}]
     "change" (vec (for [c (sort (distinct keeps))]
                     {:sort :fukan.fabric.realizes/Realizes :id (str g ":" c)
                      :slots {:lower c :upper g}}))}))

(defn- without-goal-offenders
  "`reading` with every fabric-law offender naming the change's own goal (`change-facts`) taken
   out: the review's scaffolding, which nothing in the project wrote, and a law left with none is
   no row."
  [reading worktree]
  (let [g      (goal-id worktree)
        ours?  (fn [row] (some #(and (string? %) (str/starts-with? % g)) row))]
    (cond-> reading
      (:laws reading) (update :laws (fn [rows]
                                      (vec (for [r rows
                                                 :let [os (some->> (:offenders r) (remove ours?) vec)]
                                                 :when (or (:undecided r) (seq os))]
                                             (cond-> r (not (:undecided r)) (assoc :offenders os)))))))))

(defn- write-facts!
  "Write `planes` for a reading labelled `label`, and answer them as `--facts` names them."
  [project label planes]
  (into {} (for [[plane nodes] planes]
             [plane [(rf/write-project-facts! project (str label "." plane) nodes)]])))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :string] [:set :string]] [:map [:claims [:vector :string]] [:unaccounted [:vector :string]]]]}
  agenda
  "What the change put at stake, from its `base` and `tip` readings: `:claims`, every claim the tip
   holds whose own digest or a footprint member's differs between the two — a claim the change only
   moved, written elsewhere and otherwise unchanged (`ev/moved-claims`), read under the id it had at
   the base — and `:unaccounted`, the
   public functions of the namespaces in `changed-nss` the tip leaves unaccounted for that are the
   change's (`ev/unaccounted-of-change` — both readings carry those namespaces' function digests),
   `:moved`, `{tip-id base-id}` of the claims it only moved, `:unresolved`, the names the change's design brought that the tip still answers nothing to
   (`ev/unresolved-of-change`), `:redefined`, every claim the tip holds whose own digest differs from the base's
   (or that the base does not hold): its statement or subjects are the change's — save an instance
   the base does not hold of a generic it holds as the tip does: these readings hold the change's
   files alone, and whether a namespace plays a role there can turn on a file the change added, so
   only the base's whole code says whether main has it (`base-verdicts!`) — and `:arguments`,
   every justification the tip holds whose own digest moved the same way — an argument the change
   wrote or rewrote.

   The tip reads the whole code and the base only the change's files: a member the base does not
   hold, of a code namespace (`code-nss`, the tip's — a function, or the namespace itself) the
   change did not touch, is the same at both ends by construction. Any other member the base does
   not hold is new — a function in a file the change touched, a new canvas element or fact — and
   moved."
  [base tip changed-nss code-nss]
  (let [bd     (:digests base)
        td     (:digests tip)
        bc     (claims-by-node base)
        ;; a claim the change only moved — written elsewhere, unchanged — is the base's under the id
        ;; it had there, so what it reads is compared with what it read
        mv     (ev/moved-claims base tip)
        nss    (set changed-nss)
        ns-of  (fn [id] (first (str/split id #"/")))
        unread? (fn [id] (let [n (ns-of id)] (and (contains? code-nss n) (not (nss n)))))
        moved? (fn [id] (if (contains? bd id)
                          (not= (get bd id) (get td id))
                          (not (unread? id))))
        own?   (fn [id] (let [was (get mv id id)]
                          (if (contains? bd was) (not= (get bd was) (get td id)) (not (unread? id)))))
        ;; an instance of main's own generic, missing from the base's files: main's to answer for
        mains? (fn [{:keys [node instance-of]}]
                 (and instance-of
                      (not (contains? bd (get mv node node)))
                      (contains? bd (get mv instance-of instance-of))
                      (= (get bd (get mv instance-of instance-of)) (get td instance-of))))
        rows   (claims-by-node tip)]
    {:moved       mv
     :claims      (vec (sort (for [[id row] (claims-by-node tip)
                                   :let [was (get mv id id)]
                                   :when (or (own? id)
                                             (some moved? (concat (:footprint row) (:footprint (bc was)))))]
                               id)))
     ;; the claims whose OWN digest moved — the change rewrote what they say or what they are
     ;; about, or brought them: what the base found of them was found of another guarantee
     :redefined   (vec (remove (comp mains? rows) (ev/own-claims base tip)))
     ;; the arguments the change wrote or rewrote: at stake whatever they argue for
     :arguments   (vec (sort (for [r (:nodes tip)
                                   :when (and (= :justification (:kind r)) (moved? (:node r)))]
                               (:node r))))
     :unaccounted (ev/unaccounted-of-change base tip (comp nss ns-of))
     ;; a name the change's design brought for code it was to write: the Design stage let it wait
     ;; on the build, so a build that never answered it owes it here
     :unresolved  (ev/unresolved-of-change base tip)}))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  read-change!
  "The change at `:worktree` for `project`, read on the fabric: `{:base :tip :agenda :change :src
   :home}`.

   Both ends are read over the project's own design — its canvas, or the design nido holds (with,
   at the tip, the workstream's delta over it) — and over the same code: the change's files
   (`nido.design.check/reading-src`), at the base as they were where the change left main — both
   with no ledger, since the agenda reads digests alone, and no ledger moves one. A node's digest counts its outgoing relations, so two
   readings over different code would disagree about code neither changed; over the same files
   they disagree only where the change moved something. The `agenda` (`agenda`) is read off the
   two. The tip is then read again over the WHOLE code (`ev/code-src`), with the change's goal wanting
   what is at stake — and the claims `:raised` and `:must-hold` name besides, so a wanted claim
   missing from it is one the whole tip does not produce, never one whose code went unread (one
   nothing answers to is an unresolved mention to fukan, not a refusal) — over the project's fabric ledger
   and, given `:ws-id`, the workstream's: that reading's statuses are the ones routed, with the
   claims whose truth stands on a judgement not traced at the judge's rule marked
   (`ev/with-unruled`) and the claims due for an argument not met read so (`ev/with-arguments`),
   and every judgement is traced at its digests, over every footprint whole. `:laws` is the fabric
   laws the change breaks that the base did not, read over the change's files as the agenda is;
   main's are only those the base shows, and what only the whole tip's extra code reaches is told
   apart from nothing (`ev/laws-of-change`): shown, never routed.

   `ctx`: `:project :worktree`, optional `:ws-id`, `:design` (the workstream's governing design
   record), `:raised`, `:must-hold`, `:change` when the caller has read it already, and `:bases`, an atom of
   base readings by what they read, so a run whose files did not change reads its base once."
  [{:keys [project ws-id worktree design bases raised must-hold] :as ctx}]
  (let [chg    (or (:change ctx) (change worktree))
        home   (ev/home project worktree)
        held   (when (= :facts home) (rf/read-design project))
        ;; the delta the workstream lays over the held design: its own, over what a fork inherited
        ;; from its parent's unlanded work — never its own alone, or an inherited claim whose code
        ;; the change moves would fall off the agenda and the landing
        tip-st (when held (rf/overlay held (if ws-id (ev/design-delta project ws-id design) (:design design))))
        ;; the code the design names outside the project's own — a test the change is about — is
        ;; read at both ends, or it would answer as never written
        aside  (ev/aside-code worktree tip-st)
        ;; and none of its functions is owed an element, as in the Design stage — not even where
        ;; the change touched its namespace by moving it there from a source root
        without-aside (fn [reading]
                        (cond-> reading
                          (seq aside) (update-in [:flags :unaccounted]
                                                 (fn [fs] (vec (remove #(contains? aside (first (str/split % #"/"))) fs))))))
        src    (into (ev/tip-src worktree) (vals aside))
        roots  (ev/source-roots worktree)
        ;; the change's files the base reads: those the tip holds, and those the change deleted —
        ;; a function it removed is a member the base has and the tip has not, which moved
        bsrc   (vec (distinct (concat (design/reading-src worktree {:changed (:files chg) :scope []
                                                                    :held (distinct (concat (held-code held) (held-code tip-st)))})
                                      ;; what main's design named there the base reads itself
                                      (vals aside)
                                      (filter #(and (path-ns roots %) (not (fs/exists? (fs/path worktree %)))) (:files chg)))))
        label  (subs (goal-id worktree) 7)
        design-of (fn [store] (when store {"design" (ev/design-facts store)}))
        none   (shared-tmp/create-file! "nido-tip-ledger-" ".edn")
        ledger (cond-> (conj (rf/project-ledger-files project) none) ws-id (conj (rf/touch-ledger! project ws-id)))
        changed (vec (distinct (keep #(file-ns roots %) (:files chg))))
        ;; the plain tip and the base carry the digest of every function of the namespaces the
        ;; change touched (`ev/probe-facts`): what tells one it wrote from one it left as it was
        read-tip (fn [ledger src keeps probe]
                   (without-aside
                    (ev/without-probes
                     (design/liveness project worktree
                                      {:ledger ledger :src src
                                       :facts (write-facts! project (str label ".tip")
                                                            (merge (ev/with-standing project home
                                                                                     (merge (design-of tip-st)
                                                                                            (when (seq keeps) (change-facts worktree keeps))))
                                                                   (ev/probe-facts (ev/probed-nss worktree probe))))}))))
        ;; a base read by another fukan than the tip's computes other digests for what neither
        ;; moved: a run the pin moves under reads its base again
        k      [(:base chg) bsrc (some-> (design/design-of project worktree) (design/fukan-revision worktree))]
        base   (or (get (some-> bases deref) k)
                   (let [r (ev/read-base! project worktree (:base chg) bsrc changed (str label ".base"))]
                     (when (and bases (= :read (:status r))) (swap! bases assoc k r))
                     r))
        psrc   (filterv #(fs/exists? (fs/path worktree %)) bsrc)
        plain  (try (read-tip [none] psrc nil changed)
                    (catch Exception e (fs/delete-if-exists none) (throw e)))
        out    {:base base :change chg :src src :home home}]
    (if-let [bad (some #(when (not= :read (:status %)) %) [plain base])]
      (assoc out :tip bad :error (:error bad))
      (let [ag    (agenda base plain changed (code-nss worktree src))
            keeps (concat (:claims ag) raised must-hold)]
        (try
          (let [tip (ev/with-arguments
                     ;; never `plain`: it read no ledger, so nothing it says is judged or open
                     (ev/with-unruled (if (seq keeps) (read-tip ledger src keeps nil) (read-tip ledger psrc nil changed))
                                      (concat (when ws-id (rf/read-records project ws-id))
                                              (rf/read-project-records project))))]
            ;; a tip the fabric could not read routes nothing — every claim at stake would drop out
            ;; and the change read as clear — so it is this reading's error, never a reading
            (if (not= :read (:status tip))
              (assoc out :agenda ag :tip tip :error (or (:error tip) "the tip could not be read"))
              ;; the change's laws are told apart over the code the base read, as the agenda is —
              ;; a reading, never routed
              (assoc out :agenda ag :tip tip
                     :laws (ev/laws-of-change base plain (without-goal-offenders tip worktree)))))
          (finally (fs/delete-if-exists none)))))))

;; ── routing ──────────────────────────────────────────────────────────────────

(defn- open-texts
  "`{claim-id [text …]}` of the findings each claim row names as open against it, from `records`."
  [rows records]
  (let [text (into {} (keep (fn [r] (when (:aim r) [(:id r) (:text r)]))) records)]
    (into {} (for [r rows
                   :let [ts (vec (keep text (mapcat :by (filter #(= :rebutted (:because %)) (:why r)))))]
                   :when (seq ts)]
               [(:node r) ts]))))

(defn- blind-refutations
  "The claims the change states itself (`agenda`'s `:redefined`) that `reading` holds failing only on
   evidence blind to their code: their code is read now (`:realized`), and every valid failing
   truth verdict among `records` left some of it untraced. A claim's code is what its footprint
   reads that the reading says realizes a design element (its `:realized` keys) — or, for an
   instance reading none, its player, where no element is realized by that name: a role described
   over code has the code itself for players. A verdict whose
   trace misses any of it judged the claim before that code existed — at design time, when the
   function it names was not yet written, though helpers beside it were — and says nothing of the
   code built since. Such a claim is the judge's to rule on again, never the fixer's to repair as a
   regression."
  [reading agenda records]
  (let [code     (set (keys (:realized reading)))
        elements (set (mapcat val (:realized reading)))
        player   (fn [r] (when (:instance-of r)
                           (let [p (second (str/split (str (:node r)) #"@" 2))]
                             (when-not (elements p) p))))
        current? (design/trace-current? reading)
        own      (set (:redefined agenda))
        fails    (group-by :subject (filter #(and (:subject %) (= :truth (keyword (:aspect %)))
                                                  (= :fails (keyword (:verdict %))))
                                            records))]
    (set (for [[id r] (claims-by-node reading)
               :let [valid  (filter #(and (seq (:trace %)) (every? current? (:trace %))) (fails id))
                     reads  (or (seq (filter code (:footprint r)))
                                (filter #{(player r)} (:footprint r)))
                     blind? (fn [e] (let [seen (set (map first (:trace e)))]
                                      (if (seq reads)
                                        (some (complement seen) reads)
                                        (not-any? code seen))))]
               :when (and (own id) (:realized r) (some #{:failed} (map :because (:why r)))
                          (seq valid)
                          (every? blind? valid))]
           id))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] :map]}
  route
  "Who must act on the change, read off the tip `reading`: `{:judge [id] :judge-just [id] :fixer
   [{:id :found}] :agent [{:id :why …}] :person [id] :live [id] :left-role [id] :at-stake [id]
   :clear?}`.

   `:judge-just` are the at-stake arguments the judge owes a verdict on (`ev/argument-open?`). An
   argument is at stake when it argues for an at-stake claim (or for an obligation an at-stake claim
   lays), when the change wrote or rewrote it (`agenda`'s `:arguments`), or when an at-stake claim
   is due for it (`:argument-not-met`). One valid evidence refutes is the agent's to amend
   (`:refuted-argument`). A claim due for an argument not met is neither the person's nor waiting:
   its argument is routed, and the change is not clear while it is due.

   `agenda` is what the change put at stake (`agenda`). `run` is what this run learned beside the
   reading: `:raised` (claims the lens found broken — at stake too, whatever moved), `:gaps`
   (claims the lens found missing), `:disputed` (`{claim-id why}` the fixer gave back), `:pre`
   (claims found failing at the change's base too — what main already got wrong, not this change:
   never the fixer's, never owed, and no hold on the change being clear; answered as
   `:pre-existing`), `:must-hold` (claims WANTED of this change — they must hold at its tip, so
   failing at the base too never excuses them: never pre-existing, always on the agenda) and
   `:records` (the fabric records findings are read from).

   `:stuck-on` are the claims judged failing, or with a finding open against them, that a claim at
   stake waits on, at any depth, and that fail on main too or that the change did not put at stake —
   whatever else each waits on itself. `review!` puts each to the judge until it answers, since the
   claim waiting on it can never be clear otherwise.

   A `:raised` or `:must-hold` claim the tip reading does not produce is STALE: its element was
   renamed or removed, or stopped matching. It is routed to the agent as `:stale`, never dropped,
   so the change is not clear while any is — except a `:must-hold` INSTANCE (`<generic>@<player>`)
   whose generic the tip reading still states. That one LEFT ITS ROLE: the change took its player
   out of what the generic is about, which is what fixing a violator does under a description that
   chooses violators. It is answered as `:left-role` and holds nothing up, because nothing the
   slice's agent can do would settle it short of undoing the fix. What can go wrong with it is the
   drain's, and the drain reads it on main once the change lands: a renamed player still matching
   is a new due instance there, and one that held before it left is `:unbound` until its role is
   restated. A claim whose generic is gone too, and one that is no instance (a graduation claim),
   stays stale."
  [reading agenda {:keys [raised gaps disputed pre must-hold records]}]
  (let [rows     (claims-by-node reading)
        compound (set (map :claim (get-in reading [:flags :compound])))
        must     (set must-hold)
        stated   (set (keep #(some-> (if (map? %) (:generic %) %) str) (:generics reading)))
        left?    (fn [id] (let [[g p] (str/split (str id) #"@" 2)]
                            (and (seq p) (contains? stated g))))
        ;; wanted, not in the reading, under a generic the reading still states
        left     (vec (sort (filter left? (remove rows must))))
        ;; asked for by name and not in the reading: nothing here says it holds
        stale    (vec (sort (remove (set left) (remove rows (into must raised)))))
        put      (distinct (filter rows (concat (:claims agenda) raised must)))
        ;; a premise a claim at stake waits on, at any depth, that is due only for want of a
        ;; verdict, is at stake too: what waits on it cannot hold until it is judged, and nothing
        ;; else asks for it — a neighbour's guarantee discharging a rely the change wrote, which
        ;; the change never moved, or that guarantee's own premise. Followed through every unmet
        ;; premise in this reading, so a premise waiting on a deeper one never hides it. A premise
        ;; due only for arguments the judge owes a verdict on wants one just the same: at stake,
        ;; its arguments are routed.
        open-j   (into #{} (comp (filter #(and (= :justification (:kind %)) (ev/argument-open? %))) (map :node))
                       (:nodes reading))
        wants?   (fn [id]
                   (let [r (rows id)]
                     (case (ev/claim-actor r (contains? compound id))
                       :judge    true
                       :argument (every? #(and (= :argument-not-met (:because %)) (seq (:justifications %))
                                               (every? open-j (:justifications %)))
                                         (:why r))
                       false)))
        waited   (loop [todo (vec put) seen (set put) out []]
                   (if-let [id (peek todo)]
                     (let [ps (for [{:keys [because premises]} (:why (rows id))
                                    :when (= :premise-not-met because)
                                    p premises :when (and (rows p) (not (seen p)))]
                                p)]
                       (recur (into (pop todo) ps) (into seen ps)
                              (into out (filter wants? ps))))
                     out))
        ids      (vec (sort (distinct (concat put waited))))
        at       (map rows ids)
        blind    (blind-refutations reading agenda records)
        ;; refuted before its code existed: asked again of the judge, at the code there is now
        actor    #(let [a (ev/claim-actor % (contains? compound (:node %)))]
                    (if (and (= :refuted a) (blind (:node %))) :judge a))
        texts    (open-texts at records)
        of       (fn [a] (filter #(= a (actor %)) at))
        ;; the arguments at stake: for a claim at stake, or the claim an obligation it argues for
        ;; names (link ⊗ claim); written or rewritten by the change; or one an at-stake claim is
        ;; due for
        stake    (set ids)
        argued-by (fn [r] (mapcat :justifications (filter #(= :argument-not-met (:because %)) (:why r))))
        named    (into (set (:arguments agenda)) (mapcat argued-by at))
        claim-of (fn [t] (last (str/split (str t) #"⊗")))
        at-j     (filter #(and (= :justification (:kind %))
                               (or (stake (:target %)) (stake (claim-of (:target %))) (named (:node %))))
                         (:nodes reading))
        judge-j  (vec (sort (distinct (map :node (filter ev/argument-open? at-j)))))
        refuted-j (sort-by :node (filter #(and (= :rebutted (:status %)) (:failed %)) at-j))
        routed-j (into (set judge-j) (map :node refuted-j))
        note     (into {} (keep (fn [r] (when (:aim r) [(:id r) (:text r)]))) records)
        pre      (into #{} (remove must) pre)
        ;; the failing or doubted premises a claim at stake waits on, at any depth, that are main's
        ;; or never put at stake. Read off why each is due, not off `ev/claim-actor`, which names
        ;; nobody for one that also waits on a premise of its own. The claims main fails itself wait
        ;; for nobody here.
        ;; A computed claim is asked about only where a finding is open against it, which a judge's
        ;; refutation leaves too: its rule answering fails reads :failed with no finding, and is no
        ;; judge's to answer.
        doubted? (fn [{:keys [assumption computed instance-of realized why]}]
                   (and (not assumption)
                        (not (and instance-of (false? realized)))
                        (some (comp (if computed #{:rebutted} #{:failed :rebutted}) :because) why)))
        changed  (set put)
        stuck    (loop [todo (vec (remove pre ids)) seen #{} out #{}]
                   (if-let [id (peek todo)]
                     (let [ps (for [{:keys [because premises]} (:why (rows id))
                                    :when (= :premise-not-met because)
                                    p premises :when (and (rows p) (not (seen p)))]
                                p)]
                       (recur (into (pop todo) ps) (into seen ps)
                              (into out (filter #(and (or (pre %) (not (changed %)))
                                                      (doubted? (rows %))))
                                    ps)))
                     (vec (sort out))))
        fixer    (for [r (of :refuted) :when (not (or (contains? disputed (:node r)) (pre (:node r))))]
                   {:id (:node r) :found (get texts (:node r) [])})
        agent    (concat
                  (for [r (of :refuted) :when (and (contains? disputed (:node r)) (not (pre (:node r))))]
                    {:id (:node r) :why :disputed :because (get disputed (:node r))})
                  (for [r (of :compound)] {:id (:node r) :why :compound})
                  (for [r (of :unanswered)] {:id (:node r) :why :unanswered})
                  (for [r at :when (and (= :due (:status r)) (nil? (actor r)))]
                    {:id (:node r) :why :waiting})
                  (for [j refuted-j]
                    {:id (:node j) :why :refuted-argument :found (vec (keep note (:rebutted-by j)))})
                  ;; due for an argument nothing here routes — one the reading does not hold
                  (for [r (of :argument) :when (not-any? routed-j (argued-by r))]
                    {:id (:node r) :why :argument})
                  (for [f (:unaccounted agenda)] {:id f :why :unaccounted})
                  (for [x (:unresolved agenda)] {:id x :why :unresolved})
                  (for [id stale] {:id id :why :stale})
                  (for [g gaps] (assoc g :why :gap)))
        judge    (map :node (of :judge))
        person   (map :node (of :person))]
    {:judge    (vec judge)
     :judge-just judge-j
     :fixer    (vec fixer)
     :agent    (vec agent)
     :person   (vec person)
     ;; a claim live only on a judgement given without the judge's rule is the judge's, not live
     :live     (vec (keep #(when (and (= :live (:status %)) (not (:unruled %))) (:node %)) at))
     :pre-existing (vec (filter pre ids))
     :stuck-on stuck
     :left-role left
     :at-stake ids
     :clear?   (boolean (and (empty? judge) (empty? judge-j) (empty? fixer) (empty? agent)
                             (every? #(or (and (= :live (:status %)) (not (:unruled %)))
                                          (pre (:node %))
                                          (and (:assumption %) (= :person (actor %))
                                               (not-any? (comp #{:rebutted} :because) (:why %))))
                                     at)))}))

;; ── the lens ─────────────────────────────────────────────────────────────────

(def lens-schema
  "What the lens answers: each defect it found, as a broken claim or a missing one."
  {:type "object" :additionalProperties false :required ["defects"]
   :properties
   {:defects
    {:type "array"
     :items {:type "object" :additionalProperties false
             :required ["where" "why" "breaks" "missing"]
             :properties {:where   {:type "string"}
                          :why     {:type "string"}
                          :breaks  {:type ["string" "null"]}
                          :missing {:anyOf [{:type "null"}
                                            {:type "object" :additionalProperties false
                                             :required ["statement" "owner" "reads"]
                                             :properties {:statement {:type "string"}
                                                          :owner     {:type "string"}
                                                          :reads     {:type "array" :items {:type "string"}}}}]}}}}}})

(defn ^{:malli/schema [:=> [:cat :map :map :string] :string]}
  lens-prompt
  "What the lens is asked about the change from `base` to the working copy, given the tip
   `reading` and the change's `agenda`."
  [reading agenda base]
  (let [rows (claims-by-node reading)]
    (str
     "You review a code change for DEFECTS, against the design it must meet. The change is\n"
     "everything between revision " base " and this working copy (`jj diff --from " base "`).\n"
     "Read the diff and the code around it. You may not edit anything.\n\n"
     "The design is a set of claims, each a checkable statement about named design elements and\n"
     "the code realizing them. The design is meant to cover everything the code does, so every\n"
     "defect you report must be one of two kinds:\n\n"
     "- it BREAKS a claim: `breaks` is that claim's id, exactly as listed below or as the design\n"
     "  declares it, and `why` says how the code now contradicts it; `missing` is null.\n"
     "- it shows a claim the design is MISSING: the behaviour is wrong, and no claim says what is\n"
     "  right. `missing` states that claim — one checkable statement, the design element that\n"
     "  answers for it (`owner`), and the elements it reads (`reads`) — and `breaks` is null.\n\n"
     "A defect that is neither — style, naming, taste, something no claim could check — is out of\n"
     "this review's scope: leave it out. Report nothing you have not read in the code. An empty\n"
     "list is a fine answer.\n\n"
     "## Claims the change put at stake\n\n"
     (if (seq (:claims agenda))
       (str/join "\n" (for [id (:claims agenda) :let [r (rows id)]]
                        (str "- `" id "`: " (str/trim (str (:doc r)))
                             (when (seq (:footprint r)) (str "\n    reads: " (ev/reads-line (:footprint r)))))))
       "(none: the change moved no claim's footprint)")
     "\n\n"
     (when (seq (:unaccounted agenda))
       (str "## Public functions the change added that the design does not account for\n\n"
            (str/join "\n" (map #(str "- " %) (:unaccounted agenda))) "\n\n"))
     "`where` is a file and line. Answer in the schema given.\n")))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map] :any :string] :map]}
  lens-findings
  "The lens's `defects` read against the tip `reading`: `{:records :raised :gaps :dropped}` — a
   rebuttal for each that names a claim the reading holds (raised by the reviewer, at `at`, its id
   carrying the run's `token`), each missing claim as a gap, and how many named neither."
  [reading defects at token]
  (let [rows  (claims-by-node reading)
        stamp (.getTime ^java.util.Date at)
        k     (atom 0)
        sorted (group-by (fn [{:keys [breaks missing]}]
                           (cond (and (string? breaks) (rows breaks)) :breaks
                                 (and (map? missing) (not (str/blank? (str (:statement missing))))) :missing
                                 :else :dropped))
                         defects)]
    {:records (vec (for [{:keys [breaks where why]} (:breaks sorted)]
                     {:id (str "impl-" token "-rb-" stamp "-" (swap! k inc)) :aim breaks :against :truth
                      :by "reviewer" :at at :text (str (str/trim (str where)) ": " (str/trim (str why)))}))
     :raised  (vec (distinct (map :breaks (:breaks sorted))))
     :gaps    (vec (for [{:keys [missing where why]} (:missing sorted)]
                     {:id (str "gap: " (str/trim (str (:statement missing))))
                      :statement (str/trim (str (:statement missing)))
                      :owner (str (:owner missing)) :reads (mapv str (:reads missing))
                      :where (str where) :because (str why)}))
     :dropped (count (:dropped sorted))}))

(defn- ask!
  "Run an agent read-only over `prompt` with the answer `schema` in `(:worktree ctx)`, keeping its
   prompt, schema, answer and log under `(:dir ctx)` named `label`; its parsed answer, or nil."
  [{:keys [worktree dir budget reviewer]} label prompt schema]
  (fs/create-dirs dir)
  (let [stamp (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 6))
        f     #(str (fs/path dir (str label "-" stamp %)))]
    (spit (f "-schema.json") (json/generate-string schema))
    (spit (f "-prompt.txt") prompt)
    (let [r (launch/run-reviewer! (cond-> {:cwd worktree :prompt prompt :schema-path (f "-schema.json")
                                           :out-path (f "-out.json") :log-path (f ".log") :budget (or budget "30m")}
                                    reviewer (assoc :reviewer reviewer)
                                    launch/*loop-launch* (assoc :loop-launch (assoc launch/*loop-launch* :role :review-judge))))]
      (spit (f "-launch.edn")
            (pr-str (select-keys r [:exit :timed-out :killed-on :stalled :unavailable :judged-by :lapsed :why :usage]))))
    (when (fs/exists? (f "-out.json"))
      (json/parse-string (slurp (f "-out.json")) true))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:vector :map]]}
  lens!
  "Ask the lens about the change at `reading` and `agenda`: its defects — or nil when it answered
   nothing, which is never the same as finding nothing."
  [ctx reading agenda]
  (some-> (ask! ctx "lens" (lens-prompt reading agenda (get-in ctx [:change :base])) lens-schema)
          :defects vec))

;; ── the fixer ────────────────────────────────────────────────────────────────

(def fix-schema
  "What the fixer answers: the claims it repaired, and those it disputes."
  {:type "object" :additionalProperties false :required ["fixed" "disputed"]
   :properties {:fixed    {:type "array" :items {:type "string"}}
                :disputed {:type "array"
                           :items {:type "object" :additionalProperties false :required ["claim" "why"]
                                   :properties {:claim {:type "string"} :why {:type "string"}}}}}})

(defn- tests-instruction
  "How the fixer is told to run tests in project `project`'s working copy: through the suite the
   project's registry declares under :test-command, and in nido — whose tests, run any other way,
   reach the live nido home — through `bb nido:test` alone, never a `bb -e` runner."
  [project]
  (let [declared (try (project/test-command project) (catch Exception _ nil))]
    (str
     (cond
       (= "nido" (some-> project name))
       (str "Run the tests through `bb nido:test` from this working copy, and no other way: "
            "`bb nido:test :namespaces '[ns …]'` for the test namespaces that cover what you change, "
            "`bb nido:test` for the whole suite. Never run a test through `bb -e` "
            "(`clojure.test/run-tests` or any runner of your own): outside `bb nido:test` a test runs "
            "against the live nido home and writes its fixtures into the person's core.\n")
       (and (vector? declared) (seq declared))
       (str "Run the project's tests with its declared test command, from this working copy: `"
            (str/join " " declared) "`.\n")
       (and (map? declared) (not (:error declared)))
       (str "Run the project's tests with `nido test` from this working copy: it runs the test "
            "command the project declares.\n")
       :else
       "Run the project's tests the way its own instructions name.\n"))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :string] :any] :string]}
  fix-prompt
  "What the fixer is asked to repair: each claim in `items` (`{:id :found}`) at `reading`, in the
   files `allowed` — the change's own — alone, told how project `project` runs its tests."
  [reading items allowed project]
  (let [rows (claims-by-node reading)]
    (str
     "The change in this working copy breaks the design claims below: each held before it, and a\n"
     "judge read the code and found it does not hold now, for the reasons given. Repair the CODE so\n"
     "each holds. Edit ONLY these files, the change's own — an edit to any other file is undone:\n"
     (str/join "\n" (map #(str "  " %) allowed)) "\n"
     "Do not edit the design (canvas/, or any claim's text) to make a claim hold, and change nothing\n"
     "the claims do not need. Do not run jj or git. Run the tests that cover what you change.\n"
     (tests-instruction project) "\n"
     "If you find a claim is wrong rather than the code — it asks for something the change rightly\n"
     "does differently — do not repair it: report it under `disputed` with why, and the workstream\n"
     "will amend its design. Report under `fixed` the claims you repaired.\n\n"
     (str/join "\n\n"
               (for [{:keys [id found statement]} items :let [r (rows id)]]
                 (str "- `" id "`: " (str/trim (str (or statement (:doc r))))
                      (when (seq (:footprint r)) (str "\n    reads: " (ev/reads-line (:footprint r))))
                      (apply str (for [t found] (str "\n    found: " (str/trim (str t))))))))
     "\n")))

(defn- change-id [dir] (jj-out dir "log" "--no-graph" "-r" "@" "-T" "change_id"))

(defn- blank-copy?
  "Whether `dir`'s working-copy commit holds nothing and says nothing — the commit jj abandons the
   moment the working copy moves off it."
  [dir]
  (= "true" (str/trim (jj-out dir "log" "--no-graph" "-r" "@" "-T" "empty && description == \"\""))))

(defn- touched
  "The paths the working-copy commit of `dir` changes."
  [dir]
  (vec (remove str/blank? (map str/trim (str/split-lines (jj-out dir "diff" "--name-only" "-r" "@"))))))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :map]] :map]}
  fix!
  "Have the fixer repair `items` — regressions this change made — at `reading`, in the change's own
   files alone (`(:files (:change ctx))`). What it writes is kept as ONE commit of its own on top
   of the stack, described as the review's repairs and naming the claims it repaired, with a blank
   working copy over it: folding a repair into the layers it belongs to is the author's step, never
   the review's (an absorb across layers that later layers rewrite left them conflicted). An edit
   to any other file is undone, and answered under `:reverted`; a fixer that wrote nothing leaves
   no commit.

   The fixer works in a commit of its own over the working copy, unless the working copy is a blank
   commit (empty, undescribed), which it then works in: moving off a blank commit abandons it, and
   the working copy would have nowhere to come back to. Answers `{:fixed [id] :disputed {id why}
   :files [path] :reverted [path] :commit change-id}`. `(:launch ctx)` stands in for
   `agent/launch!`."
  [{:keys [worktree dir budget fixer-model change] :as ctx} reading items]
  (fs/create-dirs dir)
  (let [launch  (or (:launch ctx) agent/launch!)
        allowed (set (:files change))
        own?    (not (blank-copy? worktree))
        orig    (when own? (change-id worktree))
        _       (when own? (jj-out worktree "new" "-m" ""))
        stamp   (str (System/currentTimeMillis))
        f       #(str (fs/path dir (str "fix-" stamp %)))
        _       (spit (f "-schema.json") (json/generate-string fix-schema))
        res     (try
                  (launch (cond-> {:cwd worktree :first-message (fix-prompt reading items (sort allowed) (:project ctx))
                                   :schema (json/generate-string fix-schema) :out-path (f "-out.json")
                                   :out-file (f ".log") :tools :full
                                   ;; Its shell is open and it loads no local settings: without
                                   ;; these it could land or merge what it repairs.
                                   :hooks (:hooks (commit-gate/with-gate {}))
                                   :budget (str (max 1 (quot (+ (launch/budget-left-ms (launch/budget-ms! (or budget "30m"))) 999) 1000)) "s")
                                   :or-operator? true}
                            fixer-model (assoc :model fixer-model)
                            launch/*loop-launch* (assoc :loop-launch (assoc launch/*loop-launch* :role :review-fixer :attempt :first))))
                  (catch Exception e {:error (ex-message e)}))
        _       (launch/note-refusal! :fixer res)
        wrote   (touched worktree)
        outside (vec (remove allowed wrote))
        _       (when (seq outside) (apply jj-out worktree "restore" outside))
        files   (vec (filter allowed wrote))
        out     (when (fs/exists? (f "-out.json")) (json/parse-string (slurp (f "-out.json")) true))
        commit  (if (seq files)
                  (let [id (change-id worktree)]
                    (jj-out worktree "describe" "-m"
                            (str "Review repairs: what the implementation review found this change broke\n\n"
                                 "Repaired by the review's fixer, to be folded into the layers they belong to.\n"
                                 (str/join "\n" (map #(str "- " %) (or (seq (:fixed out)) (map :id items))))))
                    (jj-out worktree "new" "-m" "")
                    id)
                  (do (when own?
                        ;; nothing written: the fixer's own commit goes, and the working copy is put back
                        (jj-out worktree "edit" orig))
                      nil))]
    (spit (f "-launch.edn") (pr-str (assoc (select-keys res [:exit-code :timed-out? :error :usage])
                                           :reverted outside)))
    {:fixed    (vec (:fixed out))
     :disputed (into {} (for [{:keys [claim why]} (:disputed out)] [claim why]))
     :files    files
     :reverted outside
     :commit   commit}))

;; ── judging ───────────────────────────────────────────────────────────────────

(def ^:private judge-batch
  "How many claims one judge launch is asked about: enough that a batch shares what it reads, few
   enough that it reads the code of each within its budget."
  20)

(def ^:private judge-parallel
  "How many judge launches run at once."
  4)

(defn- judge-all
  "`judge`'s verdicts on the claims `ids` at `reading`, asked in batches of `judge-batch` — the
   claims of one owner together, as far as the batches allow — at most `judge-parallel` at once.
   Asked of their truth, or under `aspect` `:judge-just`, as arguments — the judge the Design stage
   asks its arguments of, asked the same way (`ev/judge-prompt`)."
  ([judge ctx reading ids] (judge-all judge ctx reading ids :judge-truth))
  ([judge ctx reading ids aspect]
  (when (seq ids)
    (let [owner   (into {} (map (juxt :node #(or (first (:footprint %)) (:node %)))) (:nodes reading))
          batches (partition-all judge-batch (sort-by (juxt #(get owner % %) identity) ids))
          sem     (java.util.concurrent.Semaphore. judge-parallel)]
      (->> batches
           (mapv (fn [b] (future (.acquire sem)
                                 (try (judge ctx reading (assoc {:judge-truth [] :judge-form [] :judge-just []}
                                                                aspect (vec b)))
                                      (catch Exception _ [])
                                      (finally (.release sem))))))
           (into [] (mapcat deref)))))))

(defn- now [] (java.util.Date.))

(defn- impl-ids
  "`records` with every id prefixed by `token`, the run's own: the project's ledger is written by
   many runs at once, in different processes, and an id two of them gave would be refused by every
   reading that reads both."
  [token records]
  (mapv #(update % :id (fn [i] (str "impl-" token "-" i))) records))

;; ── at the base: what main already got wrong ──────────────────────────────────

(defn- tied-evidence
  "Of `records` — what `ev/records` made of a judge's verdicts on the claims `asked` in one tree —
   the evidence: each claim's verdict, and the failing evidence on each finding a claim that holds
   was shown. That dismissal is traced at all its claim's verdict read, not at the finding alone:
   the finding may be of another tree's code, where the claim fails, and stays open there."
  [records asked]
  (let [asked? (set asked)]
    (first
     (reduce (fn [[out read] r]
               (if (asked? (:subject r))
                 [(conj out r) (:trace r)]
                 ;; `ev/records` writes a claim's verdict first, then what it dismisses
                 [(conj out (update r :trace #(vec (distinct (concat % read))))) read]))
             [[] []]
             (remove :aim records)))))

(defn- with-base-tree!
  "Call `(f dir)` with the whole tree at revision `rev` of `worktree`'s repo checked out at `dir`, a
   jj workspace of its own made for the call and forgotten after it."
  [project worktree rev f]
  (let [nm  (str "nido-base-" (subs (str (random-uuid)) 0 8))
        dir (str (fs/path (rf/project-fabric-dir project) "base-trees" nm))]
    (fs/create-dirs (fs/parent dir))
    (try
      (jj-out worktree "workspace" "add" "--name" nm "-r" rev dir)
      (f dir)
      (finally
        (try (jj/jj! worktree "workspace" "forget" nm) (catch Exception _ nil))
        (fs/delete-tree dir)))))

(defn- with-change-tree!
  "Call `(f dir)` with the tree of the change `chg` of `worktree`'s repo checked out at `dir`, as the
   working copy of a jj workspace of its own on the change's base, forgotten after the call with the
   commit that held it. The commit is a copy made on the base, never the change's own tip or a child
   of it, so nothing done to `worktree` meanwhile rewrites what `dir` holds."
  [project worktree {:keys [base tip]} f]
  (with-base-tree! project worktree base
    (fn [dir]
      (try
        (jj-out dir "restore" "--from" tip)
        (f dir)
        (finally (try (jj/jj! dir "abandon" "@") (catch Exception _ nil)))))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :string] [:maybe fn?]] :map]}
  base-verdicts!
  "Whether each claim of `tip-ids` — claims found failing at the tip — held where the change left main:
   `{:pre {id reason} :regress #{id} :unknown #{id}}`. Read on the fabric over the whole tree at the
   change's base, with the ledgers: a claim whose latest valid evidence there fails is PRE-EXISTING
   (main already got it wrong; `reason` is what was found at the tip, from `:found`); one live there,
   one the base does not declare at all (the change brought it), or one of `:redefined` — a claim
   the change rewrote, whose failure at the base was another guarantee's — is a REGRESSION — this
   change's to repair. One nothing valid answers for at the base, or whose
   truth there stands on a judgement not traced at the judge's rule (`ev/with-unruled`), is asked of
   `judge` (when given) in the base tree, its verdict recorded as evidence alone, one that holds
   with failing evidence on each finding it was shown (`tied-evidence`) — traced at the base's
   digests, so the next review whose base has them reads it and asks nothing — else left
   `:unknown`. A claim the change only moved (`:moved`) is read, judged and recorded at the base
   under the id it had there, and answered under its id in `tip-ids`. `:recorded` lists the ids of
   the verdicts written, when any was.

   `ctx`: `:project :worktree :change` (its `:base`), optional `:ws-id` `:design` `:found`
   (`{id [text]}`) `:redefined` and `:moved` (the agenda's) `:run` `:token`, and the judge's own keys."
  [{:keys [project ws-id worktree design change found moved] :as ctx} tip-ids judge]
  (if (empty? tip-ids)
    {:pre {} :regress #{} :unknown #{}}
    (with-base-tree! project worktree (:base change)
      (fn [dir]
        (let [ids    (mapv #(get moved % %) tip-ids)
              ;; a base id answered under the id the tip gives it
              tip-id (zipmap ids tip-ids)
              home   (ev/home project dir)
              held   (when (= :facts home) (rf/read-design project))
              none   (shared-tmp/create-file! "nido-base-ledger-" ".edn")
              read!  #(design/liveness project dir
                                       {:ledger (cond-> (conj (rf/project-ledger-files project) none)
                                                  ws-id (conj (rf/touch-ledger! project ws-id)))
                                        :src    (ev/code-src dir held)
                                        :facts  (write-facts! project (str (subs (goal-id worktree) 7) ".at-base")
                                                              (ev/with-standing project home
                                                                                (merge (when held {"design" (ev/design-facts held)})
                                                                                       (change-facts worktree ids))))})
              sort-out (fn [reading]
                         (let [rows (claims-by-node reading)]
                           (group-by (fn [id]
                                       (let [r (rows id) b (set (map :because (:why r)))]
                                         ;; a claim the base does not declare is the change's own:
                                         ;; main cannot have got it wrong, and there is nothing to ask
                                         (cond (nil? r)              :regress
                                               (contains? (set (:redefined ctx)) id) :regress
                                               ;; what stands there was judged without the rule
                                               ;; for what was raised: asked again, as anywhere
                                               (:unruled r)          :unknown
                                               (= :live (:status r)) :regress
                                               (b :failed)           :pre
                                               :else                 :unknown)))
                                     ids)))
              reason #(str/join " · " (get found (tip-id %) []))]
          (try
            (let [reading (ev/with-unruled (read!) (concat (when ws-id (rf/read-records project ws-id))
                                                           (rf/read-project-records project)))]
              (if (not= :read (:status reading))
                {:pre {} :regress #{} :unknown (set tip-ids) :error (:error reading)}
                (let [{:keys [pre regress unknown]} (sort-out reading)
                      asked    (when (and judge (seq unknown))
                                 (judge-all judge (assoc ctx :worktree dir) reading unknown))
                      evidence (impl-ids (str (:token ctx) "-base")
                                         (tied-evidence (ev/records reading {:judge-truth unknown} (or asked []) (now) "judge")
                                                        unknown))
                      _        (when (seq evidence)
                                 (rf/write-project-records! project (:run ctx) evidence))
                      by       (into {} (map (juxt :subject :verdict)) evidence)]
                  (cond-> {:pre     (into {} (for [id (concat pre (filter #(= :fails (by %)) unknown))] [(tip-id id) (reason id)]))
                           :regress (into #{} (map tip-id) (concat regress (filter #(= :holds (by %)) unknown)))
                           :unknown (into #{} (comp (remove by) (map tip-id)) unknown)}
                    (seq evidence) (assoc :recorded (mapv :id evidence))))))
            (finally (fs/delete-if-exists none))))))))

;; ── asked again: what a finding alone holds back ───────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  held-by-findings
  "The claims of `routed` (`route`'s answer at `reading`) that a finding alone holds back, when they
   are all that keeps the change from being clear — else empty. Each passed on the tree read
   (`own-state/finding-alone?`).
   An assumption the person has not accepted keeps nothing from clear, as in `route`; one a finding
   stands against does."
  [reading routed]
  (let [rows  (claims-by-node reading)
        why   (fn [id] (set (map :because (:why (rows id)))))
        ids   (vec (:judge routed))]
    (if (and (seq ids) (every? (comp own-state/finding-alone? rows) ids)
             (every? empty? (map routed [:judge-just :fixer :agent]))
             (not-any? (comp :rebutted why) (:person routed)))
      ids
      [])))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :string]]
                        [:map [:recorded [:vector :string]] [:unanswered [:vector :string]]]]}
  judge-again!
  "Ask the judge whether each claim of `ids` holds at `reading`, showing it the findings that stand
   against each, and write its verdicts to the project's fabric ledger: a claim that holds, with
   failing evidence on each of those findings, good only where the claim reads as it does here
   (`tied-evidence`); one that fails, as evidence alone, since the finding
   that says so stands already. `:recorded` is the ids of the records written, `:unanswered` the
   claims of `ids` none of them judges. `ctx` as `base-verdicts!` takes it; `:judge` stands in for `ev/judge!`."
  [{:keys [project run token judge] :as ctx} reading ids]
  (let [verdicts (judge-all (or judge ev/judge!) ctx reading ids)
        records  (impl-ids token (tied-evidence (ev/records reading {:judge-truth (vec ids)} verdicts (now) "judge") ids))]
    (when (seq records) (rf/write-project-records! project run records))
    {:recorded   (mapv :id records)
     :unanswered (vec (remove (set (map :subject records)) ids))}))

;; ── the review ───────────────────────────────────────────────────────────────

(defn- put-back
  "`routed` with every claim of `rejudge` the fixer's or the agent's as disputed made the judge's
   instead: a claim the fixer disputed, or says holds with nothing written for it, is nobody else's
   until a fresh verdict on it is written. A finding the code no longer bears out is cleared by the
   judge, never left to the agent to answer by amending what is true."
  [routed rejudge]
  (let [back?     (set rejudge)
        disputed? #(and (= :disputed (:why %)) (back? (:id %)))
        ids       (concat (filter back? (map :id (:fixer routed)))
                          (map :id (filter disputed? (:agent routed))))]
    (cond-> routed
      (seq ids) (-> (update :fixer #(vec (remove (comp back? :id) %)))
                    (update :agent #(vec (remove disputed? %)))
                    (update :judge into ids)
                    (assoc :clear? false)))))

(defn- outcome-path [project run] (str (fs/path (rf/project-fabric-dir project) "review" run "outcome.edn")))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :string]}
  pre-existing-path
  "Where review `run` lists the claims it found failing on main too, each with what was found."
  [project run]
  (str (fs/path (rf/project-fabric-dir project) "review" run "pre-existing.edn")))

(defn- write-atomically!
  "Write `s` to `path` so a reader sees the old content or all of the new, never a part of it."
  [path s]
  (let [tmp (fs/create-temp-file {:dir (fs/parent path) :prefix ".outcome-" :suffix ".tmp"})]
    (try (spit (str tmp) s)
         (fs/move tmp path {:replace-existing true :atomic-move true})
         (finally (fs/delete-if-exists tmp)))))

(defn- replay
  "The commits `base`..`tip` replayed onto `onto`, as jj rebases them: `{:tip commit :op id
   :conflict? bool}`, `:tip` the replayed tip, which only operation `:op` knows. Throws when jj
   cannot replay them — it no longer holds them, say.

   The replay is made in an operation jj is told never to integrate, and without looking at the
   working copy, so the operation log, the visible commits, the bookmarks and every workspace stay
   as they were and nothing is left to undo."
  [worktree {:keys [base tip]} onto]
  (let [{:keys [exit err]} (jj/jj! worktree "duplicate" "--ignore-working-copy" "--no-integrate-operation"
                                   "--color" "never" (str base ".." tip) "--onto" onto)
        op (second (re-find #"--no-integrate-operation was requested: ([0-9a-f]+)" (str err)))]
    (cond
      (not (zero? (long exit))) (throw (ex-info (str "jj duplicate: " err) {:dir worktree}))
      (str/includes? (str err) "No revisions to duplicate") {:tip onto :op nil :conflict? false}
      (nil? op) (throw (ex-info (str "jj named no operation for the replay: " err) {:dir worktree}))
      :else
      (let [rows (str/split-lines
                  (jj-out worktree "log" "--at-operation" op "--no-graph"
                          "-r" (str "heads(all() ~ at_operation(" op "-, all()))")
                          "-T" "commit_id ++ \" \" ++ conflict ++ \"\\n\""))
            [id conflict] (str/split (first rows) #" ")]
        (when (or (not= 1 (count rows)) (str/blank? id))
          (throw (ex-info "the replay has no one tip" {:dir worktree :rows rows})))
        {:tip id :op op :conflict? (not= "false" conflict)}))))

(defn- names-its-commits?
  "Whether the outcome `o` says which commits its review read and which paths they touched."
  [o]
  (and (map? o)
       (every? #(re-matches #"[0-9a-f]{40,}" (str %)) [(:base o) (:tip o)])
       (sequential? (:files o))))

(defn- content-key
  "The digest of the files `chg` touches as they are in `worktree`, which holds its tip: each path,
   and what is there — a symlink's target, a file's executable bit, size and bytes, or nothing. An
   outcome written before outcomes named their commits names its change by this digest as `:key`."
  [worktree chg]
  (let [md  (java.security.MessageDigest/getInstance "SHA-256")
        put #(.update md (.getBytes (str %) "UTF-8"))]
    (doseq [p (sort (:files chg))]
      (put (str p "\u0000"))
      (let [f (fs/path worktree p)]
        (cond
          (fs/sym-link? f)                         (put (str "L" (fs/read-link f) "\u0000"))
          (fs/regular-file? f {:nofollow-links true}) (do (put (if (fs/executable? f) "x" "+"))
                                                        (put (str (fs/size f) "\u0000"))
                                                        (.update md (fs/read-all-bytes f)))
          :else                                    (put "-"))))
    (.formatHex (java.util.HexFormat/of) (.digest md))))

(defn- holds-commits?
  "Whether the repository of `worktree` holds the two commits outcome `o` names. True where jj could
   not say: only its answer that one is missing makes them gone."
  [worktree {:keys [base tip]}]
  (try (= (set [base tip])
          (set (str/split-lines (jj-out worktree "log" "--ignore-working-copy" "--no-graph" "--color" "never"
                                        "-r" (str "present(" base ") | present(" tip ")")
                                        "-T" "commit_id ++ \"\\n\""))))
       (catch Exception _ true)))

(defn- standing
  "What the outcome `o` is to the change `chg` at `worktree`: `:stands` when its commits, replayed
   onto the change's base, meet no conflict at the tip and give the change's own tree; `:unknown`
   when that cannot be told and it may be the change's; `{:unanswered why}` when it may be and jj
   failed over commits it still holds, so asking again may tell; nil when it is of another change.

   A replay touches no path its commits do not, so one whose commits leave a path of the change
   alone is another's without asking jj. An outcome that names no commits but the `content-key` of
   its change (`key`, a delay of this change's) is another's when the two differ, since then its
   files are not this change's files as they are; when they agree it may be this change's, unknown."
  [worktree chg key o]
  (cond
    (and (not (names-its-commits? o)) (map? o) (string? (:key o)) (not= (:key o) @key)) nil
    (not (names-its-commits? o))                   :unknown
    (not-every? (set (:files o)) (:files chg))     nil
    :else (try (let [{:keys [tip op conflict?]} (replay worktree o (:base chg))]
                 (when (and (not conflict?) (same-tree? worktree tip (:tip chg) op)) :stands))
               (catch Exception e
                 (if (holds-commits? worktree o)
                   {:unanswered (str/trim (or (ex-message e) (str (class e))))}
                   :unknown)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  unsearched
  "Why review outcome `o`, as `outcome-of` answers it, shows no defect search of the change as it is,
   or nil when it shows one."
  [o]
  (cond
    (nil? o)                     "no review has seen the change as it is"
    (:unanswered o)              (str "whether the newest review saw the change as it is could not be told: jj"
                                      " failed over the commits it read (" (:unanswered o) ")")
    (= :unreadable (:status o))  (str "the newest review outcome cannot be read ("
                                      (str/join ", " (:unreadable o)) ") — review the change again")
    (not= :answered (:lens o))   "its review's lens answered nothing: no defect search was made"))

(defn ^{:malli/schema [:=> [:cat :project/id :string :map] [:maybe :map]]}
  outcome-of
  "The review outcome that stands for the change `chg` (`change`), read in `worktree`, whose
   repository holds the commits: `{:base :tip :files :status :gaps :raised :lens :at :run}`, the
   newest whose reviewed commits, replayed onto the commit the change left main at, give the
   change's own tree without a conflict — so main moving under the change keeps its review and any
   edit to the change loses it. nil when no review has seen the change.

   An outcome that may be a newer review of this very change is never skipped for an older one:
   where one no older than the newest that stands cannot be read, does not say which commits its
   review read (save one whose `:key` shows its files were not this change's — written before
   outcomes named their commits), or names commits jj cannot replay while touching every path the change does, the
   answer is `{:status :unreadable :unreadable [path …]}`, naming the newest such — no lens, no
   verdict — which the landing refuses. A review run since writes a newer outcome and settles it.
   Where all that stood in the way is that jj failed over commits it still holds, it carries
   `:unanswered`, what jj said: nothing was found out, and asking again may tell."
  [project worktree chg]
  (let [d   (fs/path (rf/project-fabric-dir project) "review")
        key (delay (content-key worktree chg))]
    (when (fs/directory? d)
      (->> (for [p (fs/glob d "*/outcome.edn")]
             (let [o (try (edn/read-string (slurp (str p))) (catch Exception _ nil))]
               {:path (str p) :o o
                :at   (if (int? (:at (when (map? o) o))) (:at o) (.toMillis (fs/last-modified-time p)))}))
           (sort-by :at >)
           (partition-by :at)
           (some (fn [as-old]
                   (let [read       (mapv #(assoc % :is (standing worktree chg key (:o %))) as-old)
                         unanswered (filter (comp :unanswered :is) read)
                         unknown    (filter #(= :unknown (:is %)) read)]
                     (if-let [in-the-way (seq (concat unknown unanswered))]
                       (cond-> {:status :unreadable :unreadable (vec (sort (map :path in-the-way)))
                                :lens nil :gaps [] :raised []}
                         (empty? unknown) (assoc :unanswered (:unanswered (:is (first unanswered)))))
                       (:o (first (filter #(= :stands (:is %)) read)))))))))))

(defn- outage
  "What a run whose launches the core refused says: the refusal, how many, and that nothing was
   judged or found."
  [refused]
  (str (count refused) " launch(es) were never run — " (:why (first refused))
       " — so nothing was judged and nothing is reported broken; review again once the core serves"))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  rejudge!
  "Judge once the claims the copy of a change on a newer main leaves unjudged, and answer what
   stands after it: `{:refuted [id] :unanswered [id] :ran? bool}` — the claims the judge found do
   not hold, the ones it gave no verdict on, and whether it could be run: false where its launches
   were refused or gave no verdict at all, so a judge that was never there refutes nothing. `:error`
   says why nothing could be asked.

   It asks only what the two readings the landing check makes of the copy route to the judge — the
   change's own (`route`) and, for a design envisioned on the fabric, that design's
   (`envision/route`) — and nothing that stands judged. It looks for no defect, repairs nothing and
   writes no file of the change: the verdicts go to the fabric's ledgers alone, where the next
   reading of the check finds them.

   `ctx`: `:project`, `:worktree` (the copy), optional `:ws-id` and `:design`, the judge's `:dir` and
   `:budget`; `:judge` stands in for `ev/judge!`."
  [{:keys [project ws-id worktree design] :as ctx}]
  (binding [launch/*refused* (atom [])]
    (let [judge   (or (:judge ctx) ev/judge!)
          token   (subs (str (random-uuid)) 0 8)
          run     (str "rejudge-" (System/currentTimeMillis) "-" token)
          chg     (change worktree)
          outcome (outcome-of project worktree chg)
          raised  (vec (:raised outcome))
          {:keys [tip agenda error]} (read-change! (assoc ctx :raised raised :change chg))
          routed  (when-not error (route tip agenda {:raised raised}))
          mine    {:judge-truth (vec (:judge routed)) :judge-form [] :judge-just (vec (:judge-just routed))}
          said    (when-not error
                    (vec (concat (judge-all judge ctx tip (:judge-truth mine))
                                 (judge-all judge ctx tip (:judge-just mine) :judge-just))))
          wrote   (when (seq said)
                    (rf/write-project-records! project run (impl-ids token (ev/records tip mine said (now) "judge"))))
          ;; read once the change's own verdicts are written: a claim both readings ask about is
          ;; then judged already for the second
          intent  (when (and ws-id (:envisioned design))
                    (some->> (get-in design [:intent :seq]) (cws/entry-at-seq project ws-id)))
          reading (when (and (nil? error) intent) (ev/read! project ws-id worktree intent design))
          unread  (when (and reading (not= :read (:status reading))) (str (:error reading)))
          theirs  (when (and reading (nil? unread))
                    (select-keys (ev/route reading ws-id intent design) [:judge-truth :judge-form :judge-just]))
          asked?  (some seq (vals theirs))
          said2   (when asked? (vec (judge ctx reading theirs)))
          wrote2  (when (seq said2) (rf/write-records! project ws-id (ev/records reading theirs said2 (now) "judge")))
          written (concat wrote wrote2)
          asked   (distinct (concat (mapcat val mine) (mapcat val theirs)))
          heard   (set (map :subject written))]
      (cond-> {:refuted    (vec (distinct (for [r written :when (and (= :fails (:verdict r)) (some #{(:subject r)} asked))]
                                            (:subject r))))
               :unanswered (vec (remove heard asked))
               :ran?       (boolean (and (empty? @launch/*refused*)
                                         (or (empty? asked) (seq written))))}
        (or error unread)        (assoc :error (or error unread) :ran? false)
        (seq @launch/*refused*)  (assoc :error (outage @launch/*refused*))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  review!
  "Review the change at `(:worktree ctx)` on the fabric until it is clear or nothing more can be
   done here — read, route, let the judge answer what is routed to it (and, in the first round, the
   lens look for defects beside it), tell a claim the change broke from one main already got wrong
   (`base-verdicts!`), have the fixer repair what the change broke, and read again — at most
   `:max-rounds` (4) times, within `:wall-clock-ms`. Returns the last routing with `:status`:

     :clean       nothing at stake was due on the first reading, and the lens found nothing
     :converged   every at-stake claim is live now, or failed at the base already
     :agent       the workstream's agent owes the `:agent` items
     :person      only the person's answers are owed
     :stalled     the judge, the lens or the fixer answered nothing they were asked
     :timed-out   the wall clock ran out before the change was clear
     :undecidable a reading could not be had, or the core never ran a launch the round made (its
                 `:error` names the refusal; nothing is routed)

   with `:rounds`, `:agenda`, `:change`, `:dropped` (the lens's out-of-scope defects), `:judged`
   (how many verdicts were recorded), `:pre-existing` (claims failing at the base too, `{id
   reason}`, never owed — written beside the run as `pre-existing.edn`), `:laws` (the last reading's
   fabric laws, the change's apart from main's — `read-change!`; shown, never routed) and `:fukan`.
   The outcome — its status, the gaps it owes and whether the lens answered — is kept with the two
   commits of the change as the last reading took them, and the landing asks which outcome stands
   for the change it holds (`outcome-of`).

   `ctx`: `:project :worktree`, optional `:ws-id` and `:design`, `:run` (the run's name, its file in
   the project's fabric ledger), the agents' `:dir`, `:budget`, `:reviewer`, `:fixer-model`,
   `:max-rounds`, `:wall-clock-ms`, `:must-hold` (claims wanted of the change, which must hold at
   its tip whatever the base says, and is stale where the tip reading does not produce it —
   `route`); `:rulings` (`{claim-id text}`, what a drain's coordinator ruled on a claim of its slice,
   shown to the judge as a statement to weigh, `ev/judge-prompt`); `:judge` `:lens` `:fix` `:base` stand in for `ev/judge!`,
   `lens!`, `fix!` and `base-verdicts!` — the lens is called with `:worktree` a private checkout of
   the round's change, never the live worktree; `:progress` is called with `{:round :phase :findings}` as
   the run moves."
  [{:keys [project max-rounds progress wall-clock-ms] :as ctx}]
  (let [token    (subs (str (random-uuid)) 0 8)
        ctx      (assoc ctx :bases (atom {}) :token token
                        :run (or (:run ctx) (str "review-" (System/currentTimeMillis) "-" token)))
        deadline (+ (System/currentTimeMillis) (or wall-clock-ms (* 2 60 60 1000)))
        judge    (or (:judge ctx) ev/judge!)
        lens     (or (:lens ctx) lens!)
        fix      (or (:fix ctx) fix!)
        based    (or (:base ctx) base-verdicts!)
        tell     (fn [m] (when progress (progress m)))
        cap      (or max-rounds 4)
        records  #(concat (when (:ws-id ctx) (rf/read-records project (:ws-id ctx)))
                          (rf/read-project-records project))
        keep!    (fn [r chg found-gaps]
                   (when chg
                     (let [p (outcome-path project (:run ctx))]
                       (fs/create-dirs (fs/parent p))
                       (write-atomically! p (pr-str
                                         {:base (:base chg) :tip (:tip chg)
                                          :files (vec (touched-paths (:worktree ctx) chg))
                                          :run (:run ctx) :status (:status r)
                                          ;; a lens that read an earlier state of the change searched
                                          ;; a change that is no longer this one
                                          :lens (when (same-change? (:worktree ctx) chg (:lens-change r)) (:lens r))
                                          ;; every gap the run's lens found, routed or not: a
                                          ;; round whose reading failed routes nothing, and the
                                          ;; gaps it found earlier still stand against the change
                                          :gaps (vec (distinct (concat (filter #(= :gap (:why %)) (:agent r))
                                                                       (map #(assoc % :why :gap) found-gaps))))
                                          ;; the claims the lens found broken: at stake too, so the
                                          ;; landing routes them as the review did
                                          :raised (vec (:raised r))
                                          :at (System/currentTimeMillis)}))
                       (when (seq (:pre-existing r))
                         (spit (pre-existing-path project (:run ctx))
                               (pr-str {:base (:base chg)
                                        :claims (vec (for [[id why] (sort (:pre-existing r))]
                                                       {:claim id :reason why}))})))))
                   r)]
    (binding [launch/*deadline-ms* deadline
              launch/*refused*     (atom [])]
      (loop [round 1 run {:raised [] :gaps [] :disputed {} :pre {} :regress #{} :dropped 0 :judged 0
                          :lens nil :lens-change nil}]
        (tell {:round round :phase :reading})
        (let [{:keys [tip change agenda error laws]} (read-change! (-> ctx (dissoc :change) (assoc :raised (:raised run))))
              done (fn [r status & [rn]]
                     (let [rn (or rn run)]
                       (keep! (assoc r :status status :rounds round :change change :fukan (:fukan tip) :laws laws
                                     :project project :run (:run ctx)
                                     :dropped (:dropped rn) :judged (:judged rn) :raised (:raised rn)
                                     :pre-existing (:pre rn) :lens (:lens rn) :lens-change (:lens-change rn))
                              change (:gaps rn))))
              owed (fn [routed] (cond (seq (:agent routed))  :agent
                                      (seq (:person routed)) :person
                                      :else                  :stalled))
              ;; claims the base never classified, still failing at the tip, when the review can do
              ;; no more: the review ends :stalled naming them, never as owed by anyone
              unclassified (fn [ids routed bv]
                             (let [ids (vec (sort (filter (set (map :id (:fixer routed))) ids)))]
                               (when (seq ids)
                                 (str "the base could not say whether " (count ids)
                                      " claim(s) held before the change, so none was repaired: "
                                      (str/join ", " ids)
                                      (when-let [e (:error bv)] (str " — " e))))))
              res  (cond
            error
            (done {:error error :agenda nil} :undecidable)

            (> (System/currentTimeMillis) deadline)
            (let [routed (put-back (route tip agenda (assoc run :pre (keys (:pre run)) :must-hold (:must-hold ctx) :records (records)))
                                   (:rejudge run))
                  unknown (unclassified (:unknown run) routed nil)]
              (if unknown
                (done (assoc routed :agenda agenda :clear? false
                             :fixer (vec (remove (comp (set (:unknown run)) :id) (:fixer routed)))
                             :error (str unknown " — and the review's wall clock ran out"))
                      :stalled)
                (done (assoc routed :agenda agenda :error "the review's wall clock ran out")
                      :timed-out)))

            :else
            (binding [launch/*loop-launch* (some-> launch/*loop-launch* (assoc :stage :review :round round))]
              (let [ctx     (assoc ctx :change change)
                    routed0 (route tip agenda (assoc run :pre (keys (:pre run)) :must-hold (:must-hold ctx) :records (records)))
                    ;; a claim found failing is the change's only if it held at the base: asked once
                    ;; per claim a run, and over the base's evidence, so the backlog is judged once
                    fresh   (remove #(or (contains? (:pre run) %) (contains? (:regress run) %)
                                         (contains? (set (:must-hold ctx)) %))
                                    (map :id (:fixer routed0)))
                    _       (when (seq fresh) (tell {:round round :phase :base :findings (count fresh)}))
                    bv      (when (seq fresh)
                              (based (assoc ctx :found (into {} (map (juxt :id :found)) (:fixer routed0))
                                            :redefined (:redefined agenda) :moved (:moved agenda))
                                     (vec fresh) judge))
                    run     (-> run (update :pre merge (:pre bv)) (update :regress into (:regress bv))
                                (assoc :unknown (vec (:unknown bv))))
                    ;; a claim the base could not classify — its reading failed, or its judge did not
                    ;; answer — is nobody's to repair: the fixer would be told it held before the change
                    ;; on no evidence. It is asked of the base again next round.
                    unanswered (vec (sort (:unknown bv)))
                    routedr (assoc (route tip agenda (assoc run :pre (keys (:pre run)) :must-hold (:must-hold ctx) :records (records))) :agenda agenda)
                    routedr (cond-> routedr
                              (seq unanswered) (-> (update :fixer (fn [xs] (vec (remove (comp (set unanswered) :id) xs))))
                                                   (assoc :clear? false)))
                    ;; a claim main fails, or one not at stake, that a claim of the change waits on is
                    ;; asked of the judge until it answers, once a run: what was found of it may no
                    ;; longer be true, or never have been, and nobody else would ask
                    stuck   (vec (remove (into (set unanswered) (:asked-premises run)) (:stuck-on routedr)))
                    routedr (cond-> routedr
                              (seq stuck) (-> (update :judge #(vec (distinct (into (vec %) stuck))))
                                              (assoc :clear? false)))
                    routed  (put-back routedr (:rejudge run))
                    ;; spent only where the claim did go back: one whose code the repair moved is the
                    ;; judge's anyway, and keeps its turn for when nothing is left to repair
                    run     (update run :rejudged (fnil into #{})
                                    (filter (set (map :id (:fixer routedr))) (:rejudge run)))
                    found   (+ (count (:judge routed)) (count (:judge-just routed)) (count (:fixer routed))
                               (count (:agent routed)))
                    ;; the lens looks at the change as it is, whatever is at stake — a defect in code no
                    ;; claim reads is the gap it is there to find: at the first reading, and again
                    ;; whenever the fixer has moved the change since it last looked
                    seen?   (same-change? (:worktree ctx) change (:lens-change run))
                    lensed  (when (and (not seen?) (<= round cap))
                              ;; in a copy of this round's tree nobody else edits: the worktree may
                              ;; move, and move back, while the lens reads
                              (future (try (with-change-tree! project (:worktree ctx) change
                                             #(lens (assoc ctx :worktree %) tip agenda))
                                           (catch Exception _ nil))))]
                (cond
                  (and (> round 1) (:clear? routed) seen?)
                  (done routed :converged run)

                  (> round cap)
                  (if-let [unknown (unclassified unanswered routed0 bv)]
                    (done (assoc routed :error unknown) :stalled run)
                    (done routed (owed routed) run))

                  :else
                  (let [_        (tell {:round round :phase :judge :findings found})
                        ;; the at-stake arguments are judged beside the claims, and their verdicts
                        ;; recorded as the Design stage records an argument's: traced at the
                        ;; argument, what it argues for and its premises
                        verdicts (concat (judge-all judge (assoc ctx :disputes (select-keys (:disputed run) (:judge routed)))
                                                    tip (:judge routed))
                                         (judge-all judge ctx tip (:judge-just routed) :judge-just))
                        written  (rf/write-project-records!
                                  project (:run ctx) (impl-ids token (ev/records tip {:judge-truth (:judge routed)
                                                                                      :judge-just  (:judge-just routed)}
                                                                                 (vec verdicts) (now) "judge")))
                        answer   (when lensed @lensed)
                        lf       (when lensed (lens-findings tip (or answer []) (now) token))
                        _        (when (seq (:records lf)) (rf/write-project-records! project (:run ctx) (:records lf)))
                        _        (tell {:round round :phase :fix :findings found})
                        fixed    (when (and (empty? @launch/*refused*) (seq (:fixer routed))
                                        (pos? (launch/budget-left-ms 1)))
                                   (fix ctx tip (:fixer routed)))
                        ;; every claim the fixer was handed and did not dispute goes back to the judge
                        ;; for a fresh verdict, once: failing evidence still valid after the fixer is
                        ;; done is evidence its repair did not reach — it says the claim holds, or
                        ;; wrote only elsewhere. Read off what it was handed, never off its prose.
                        unmoved  (when fixed
                                   (vec (remove (into (set (:rejudged run)) (keys (:disputed fixed)))
                                                (map :id (:fixer routed)))))
                        ;; disputed now: asked of the judge again next round, with the fixer's why —
                        ;; also where the claim went back before as holding, when there was no why to
                        ;; show. Once a run: a disputed claim is never the fixer's again
                        disputes (vec (remove (set (keys (:disputed run))) (keys (:disputed fixed))))
                        ;; a disputed claim put back to the judge stays put back until a verdict on it
                        ;; is written: a judge that answered others but not it has not refuted it again
                        answered (set (map :subject written))
                        unheard  (vec (remove answered (filter (set (keys (:disputed run))) (:judge routed))))
                        held     (into #{} (comp (filter #(and (= :truth (keyword (:aspect %)))
                                                               (= :holds (keyword (:verdict %)))))
                                                 (map :subject))
                                       written)
                        run'     (-> run
                                     ;; every claim the judge answered this run, whatever sent it
                                     ;; there: a premise it has just refuted is not asked again
                                     (update :asked-premises (fnil into #{}) (filter answered (:judge routed)))
                                     ;; one that holds after all is no failure of main's to report
                                     (update :pre #(apply dissoc % (filter held stuck)))
                                     (update :raised #(vec (distinct (concat % (:raised lf)))))
                                     (update :gaps into (:gaps lf))
                                     (update :dropped + (:dropped lf 0))
                                     (update :judged + (count written))
                                     (update :disputed merge (:disputed fixed))
                                     (assoc :rejudge (vec (distinct (concat unmoved disputes unheard))))
                                     (cond-> lensed (assoc :lens (if (some? answer) :answered :silent)
                                                           :lens-change change)))
                        moved?   (or (seq written) (seq (:records lf)) (seq (:files fixed)) (seq (:disputed fixed))
                                     (seq unmoved))
                        silent   (cond (seq unanswered)
                                       (unclassified unanswered routed0 bv)
                                       (and (seq (concat (:judge routed) (:judge-just routed))) (empty? written))
                                       (str "the judge answered none of the "
                                            (+ (count (:judge routed)) (count (:judge-just routed)))
                                            " claims and arguments it was asked — its launches are kept under " (:dir ctx))
                                       (and lensed (nil? answer))
                                       (str "the lens answered nothing — no defect search was made; its launch is kept under "
                                            (:dir ctx)))]
                    (cond
                      ;; a launch the core never ran answered nothing: what the round would route
                      ;; is stale evidence nobody looked at again, never a finding
                      (seq @launch/*refused*)
                      (done {:error (outage @launch/*refused*) :agenda nil} :undecidable run')

                      (and (:clear? routed) (empty? (:gaps lf)) (not moved?) (not silent))
                      (done routed (if (= 1 round) :clean :converged) run')

                      ;; a premise the judge said nothing of is asked again while rounds are left,
                      ;; though nothing moved
                      (and (or moved? (and (< round cap) (some (complement answered) stuck)))
                           (not (and lensed (nil? answer))))
                      {::next run'}

                      :else
                      (let [routed (cond-> (update routed :agent into (map #(assoc % :why :gap) (:gaps lf)))
                                     silent (assoc :error silent))]
                        (done routed (if silent :stalled (owed routed)) run'))))))))]
          (if-let [n (::next res)] (recur (inc round) n) res))))))

;; ── loops a review left behind ───────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  end-dead-loops!
  "End, :abandoned, every loop stream the core holds unended whose run no unexpired review claim
   names, answering the run ids ended. A live review holds its workstream's claim from before its
   stream opens until after it ends, renewing the lease while it runs, so a stream unended under no
   claim was left by a process that is gone — killed, or dead with its host — and would read as a
   review still running for ever. Nothing is ended while the core cannot say which claims hold:
   [] then. A stream that could not be ended is printed with why, and the next sweep tries it
   again."
  []
  ;; The streams before the claims: a review that takes its claim and opens its stream between the
  ;; two reads is then seen under its claim, where read the other way round its stream would be
  ;; seen without it, and ended while it runs.
  (let [loops (try (records/all-loops)
                   (catch Exception e
                     (println "nido intake: ended no dead loop — the core could not list the loops:" (str e))
                     nil))
        live  (when loops
                (try (activity/live-run-ids)
                     (catch Exception e
                       (println "nido intake: ended no dead loop — the core could not say which claims hold:" (str e))
                       nil)))]
    (if (nil? live)
      []
      (into []
            (keep (fn [[k sm]]
                    (let [id (get-in sm [:loop :id])]
                      (when (and (not (:closed? sm)) (not (live id)))
                        (try (records/end-loop! k :abandoned (str (java.time.Instant/now)))
                             id
                             (catch Exception e
                               (println "nido intake: could not end dead loop" k "—" (str e))
                               nil))))))
            loops))))
