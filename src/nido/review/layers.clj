;; src/nido/review/layers.clj
(ns nido.review.layers
  "The session's stack, read from jj.

   A layer is one PR in a `/stack`: a `<session>--<slug>` bookmark on a commit
   in `<base>..@`, owning every commit between the bookmark below it and its own
   tip. An unstacked branch carries one layer (the bare `<session>` bookmark) or
   none at all, and every fn here degrades to both.

   Layers are read off the `<base>..@` log rather than off `jj bookmark list` —
   this repo holds a dozen live workspaces and `bookmark list` spans all of
   them, while only this stack's commits are in this range. The session prefix
   is still required on top of that: a bookmark belonging to a session that
   branched from ours can sit inside our history, and mistaking one for a layer
   tip would move someone else's bookmark onto our fix.

   Note `<base>..@` is a REVSET, not a diff, so it stays correct when base's tip
   has moved on: it is the ancestors of @ that are not ancestors of base. The
   merge-base subtlety that `nido.review.pass` documents applies to diffing,
   not to enumerating. `<base>` here is `jj/base-revset` of it — the bookmark
   with its copy on origin — so a local bookmark behind origin does not count
   what others merged meanwhile as this stack's commits."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.string :as str]
   [nido.review.digest :as digest]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]))

(def ^:private row-template
  "One tab-separated row per commit. Descriptions are deliberately NOT in here:
   they are multi-line, which would need a record separator and a parser. The
   few layer tips that need their brief fetch it by bookmark (`description`).

   Bookmarks go through `.name()` rather than being interpolated bare. A bare
   `local_bookmarks` renders jj's DISPLAY form of each ref, which decorates the
   name with sync markers — `*` when the local bookmark has diverged from a
   tracked remote, `??` when it is conflicted. That marker is not part of the
   name, and a layer read with one on it is unusable as a revision: the moment
   this loop lands a fix on a pushed layer, the layer diverges from its remote
   and every later round would ask jj for `<layer>*`, which does not exist."
  "commit_id ++ \"\\t\" ++ change_id ++ \"\\t\" ++ local_bookmarks.map(|b| b.name()).join(\" \") ++ \"\\t\" ++ if(empty, \"empty\", \"\") ++ \"\\n\"")

(defn- parse-row
  [line]
  (let [[commit change bookmarks empty] (str/split line #"\t" -1)]
    {:commit    commit
     :change    change
     :bookmarks (remove str/blank? (str/split (or bookmarks "") #"\s+"))
     :empty?    (= "empty" empty)}))

(defn- layer-bookmark
  "The bookmark naming a layer of THIS session, or nil. `<session>--<slug>` is a
   stack layer; the bare `<session>` is the single implicit layer of an
   unstacked branch. Anything else on the commit belongs to someone else."
  [session names]
  (let [prefix (str session "--")]
    (or (first (filter #(str/starts-with? % prefix) names))
        (first (filter #(= session %) names)))))

(defn- slug-of
  "The layer's slug, or nil for the bare session bookmark (which names the whole
   branch rather than a layer within it)."
  [session bookmark]
  (let [prefix (str session "--")]
    (when (str/starts-with? bookmark prefix)
      (subs bookmark (count prefix)))))

(def unbookmarked-slug
  "The label of the layer `stack` makes of the commits above the top bookmark."
  "unbookmarked")

(defn- branch-rows
  "The commits of `<base>..@`, bottom→top, as `parse-row` reads them — nil when jj could not
   read the range."
  [cwd base]
  (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" (str (jj/base-revset base) "..@")
                                   "--reversed" "--no-graph" "-T" row-template)]
    (when (zero? exit)
      (mapv parse-row (remove str/blank? (str/split-lines out))))))

(defn- layers-of
  "This session's layers among `rows` — see `stack`."
  [session rows]
  (let [layers (into []
                     (keep (fn [{:keys [commit change bookmarks]}]
                             (when-let [bm (layer-bookmark session bookmarks)]
                               {:bookmark bm
                                :slug     (slug-of session bm)
                                :tip      commit
                                :change   change})))
                     rows)
        above  (when-let [top (peek layers)]
                 (->> rows
                      (drop-while #(not= (:tip top) (:commit %)))
                      rest
                      (remove :empty?)
                      last))]
    (cond-> layers
      above (conj {:bookmark nil
                   :slug     unbookmarked-slug
                   :tip      (:commit above)
                   :change   (:change above)}))))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :any]}
  stack
  "This session's layers, ordered bottom→top:
     [{:bookmark :slug :tip <commit-id> :change <change-id>} …]

   Empty when the branch carries no session bookmark at all — which is a normal
   state (work in progress before `/stack` has cut anything), not an error.

   Non-empty commits ABOVE the top bookmark are one more layer on top, with no
   `:bookmark` and the slug `unbookmarked-slug`; its tip is the highest of them.
   They are in `<base>..@`, so a reviewer reads them, and leaving them out of
   the stack put every repair on the top bookmark — beneath code the reviewer
   cited and the fixer could not see. An empty working copy is no commit of
   anyone's and makes no layer. Every jj call on a layer names it by `rev-of`.
   Empty too when jj cannot read the branch."
  [cwd session base]
  (if-let [rows (branch-rows cwd base)] (layers-of session rows) []))

(declare description parse-brief)

(defn ^{:malli/schema [:=> [:cat :Path :any :any] [:vector :map]]}
  commit-briefs
  "Every commit of `<base>..@` with its brief, bottom→top — an empty one too, since a layer's
   tip may be one:
     [{:label <the slug, else bookmark, of the layer of `stack` owning it — nil when none does>
       :commit <commit-id> :brief <its brief, nil for a message carrying none>} …]

   Every commit a review reads, whatever enumerates the layers — a branch with no session
   bookmark is reviewed whole, and its commits are here unowned. Throws when jj cannot read the
   range or a commit's message, where `stack` and `brief` answer as for an empty stack and a
   message carrying nothing."
  [cwd session base]
  (let [rows   (or (branch-rows cwd base)
                   (throw (ex-info (str "jj could not read " base "..@") {:cwd cwd :base base})))
        layers (layers-of session rows)
        tip-at (into {} (map-indexed (fn [i r] [(:commit r) i])) rows)
        owner  (fn [i] (first (filter #(<= i (tip-at (:tip %))) layers)))]
    (into []
          (map-indexed
           (fn [i {:keys [commit]}]
             {:label  (some-> (owner i) ((some-fn :slug :bookmark)))
              :commit commit
              :brief  (parse-brief
                       (or (description cwd commit)
                           (throw (ex-info (str "jj could not read the message of " commit)
                                           {:cwd cwd :commit commit}))))}))
          rows)))

(defn- rev-of
  "The revision a layer is addressed by: its bookmark, which jj carries across
   every rewrite, else its change id, which survives them too. A commit id does
   not — landing a fix below rewrites every tip above it."
  [layer]
  (or (:bookmark layer) (:change layer)))

;; ---- what each layer contributes ----------------------------------------

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  ranges
  "Pair each layer with the revision range it contributes:
     [{… :from <rev> :to <commit-id>} …]   bottom→top

   A layer's range runs from the tip of the layer beneath it to its own tip —
   the same `<lower>..<this-bookmark>` range `/squash` folds, which is why a
   verdict about this range survives the fold.

   The bottom layer's `from` is `base-rev`, which must be the FORK POINT and not
   the tip of base (see `nido.review.pass/merge-base`): diffing from a base
   that has moved on turns everything base gained into spurious deletions."
  [stack base-rev]
  (into []
        (map-indexed (fn [i layer]
                       (assoc layer
                              :from (if (zero? i) base-rev (:tip (nth stack (dec i))))
                              :to   (:tip layer))))
        stack))

(def ^:private index-line
  "git's `index <blob>..<blob> <mode>` header. Each blob id names a whole file
   on one side of the diff, so both move whenever anything at all changes that
   file — a commit BELOW this range included."
  #"(?m)^index [0-9a-f]+\.\.[0-9a-f]+.*\R")

(def ^:private hunk-offsets
  "The line numbers in a `@@ -a,b +c,d @@` header. Only the header itself is
   matched, so any function context git appends after it survives."
  #"(?m)^@@ -\d+(?:,\d+)? \+\d+(?:,\d+)? @@")

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  contribution
  "A git-format diff with the two fields that say where it SITS removed: the
   blob ids and the hunk offsets.

   Neither is part of what a range contributes, and both move under a commit
   below it. Measured on jj 0.45, a one-line edit near the bottom of a file came
   back with new blob ids and `@@ -15` → `@@ -17` once a fix two commits down had
   inserted two lines near the top — every line this range adds or removes
   byte-identical either side. Leave them in and a layer nobody edited takes a
   fresh identity every time anything lands beneath it, so the review cache
   never hits on a stack whose layers share a file.

   Paths, modes and every body line survive. Two ranges therefore collide only
   by making the same edit to the same files in the same surrounding context —
   this is `git patch-id`'s normalisation, which is how git itself recognises a
   patch across a rebase."
  [git-diff]
  (-> (str git-diff)
      (str/replace index-line "")
      (str/replace hunk-offsets "@@")))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :string]}
  patch-hash
  "The identity of what a range CONTRIBUTES, as against where it sits.

   Hashes the range's `contribution`, so it is stable across everything that
   rewrites commits without changing what this range adds: a clean rebase, a
   fold of the range into one commit, and a fix landing on a layer below it.
   nil when jj cannot produce the diff — the caller must then review rather than
   assume anything about it."
  [cwd from to]
  (let [{:keys [exit out]} (jj/jj! cwd "diff" "--git" "--from" from "--to" (or to "@"))]
    (when (zero? exit)
      (digest/sha256-hex (contribution out)))))

(defn ^{:malli/schema [:=> [:cat :Path :any] :string]}
  description
  "A revision's full commit message, or nil."
  [cwd rev]
  (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" rev "--no-graph" "-T" "description")]
    (when (zero? exit) out)))

(def ^:private brief-fields
  {"Layer" :mode "Claims" :claims "Verify" :verify
   "Lane" :lane "Out of scope" :out-of-scope "Deviation" :deviation
   "Stratum" :stratum})

(def ^:private field-re
  #"^(Layer|Claims|Verify|Lane|Out of scope|Deviation|Stratum):\s*(.*)$")
(def ^:private continuation-re #"^\s+\S.*$")

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  parse-brief
  "A layer commit message → its `/stack` §5 review brief:
     {:mode :claims :verify :lane :out-of-scope :stratum :subject :raw}

   Fields the message doesn't carry come back nil. That is the normal case for
   an ordinary commit written before the stack doctrine, and for a fixup commit
   sitting on a layer — neither is an error, so this never throws. A field's
   value continues onto following indented lines, which is how the brief fields
   are written. A REPEATED field is a second entry rather than a replacement —
   `Deviation` is written one line per claim that did not hold."
  [description]
  (when-not (str/blank? description)
    (let [lines  (str/split-lines description)
          parsed (->> lines
                      (reduce
                       (fn [{:keys [current] :as st} line]
                         (if-let [[_ k v] (re-matches field-re line)]
                           (let [field (get brief-fields k)]
                             ;; A repeated field opens a NEW entry rather than
                             ;; replacing the one before it. It used to replace,
                             ;; which is a silent drop — and `Deviation` repeats
                             ;; by construction: one line per claim a run found
                             ;; does not hold, and a layer accumulates them
                             ;; across runs.
                             (-> st (assoc :current field)
                                 (update-in [:out field] (fnil conj []) [v])))
                           (if (and current (re-matches continuation-re line))
                             ;; Onto the entry that is open, not alongside it:
                             ;; an indented line continues the field line above
                             ;; it, and which of several it continues is the
                             ;; whole difference between two deviations and one.
                             (update-in st [:out current]
                                        #(conj (pop %) (conj (peek %) (str/trim line))))
                             (assoc st :current nil))))
                       {:current nil :out {}})
                      :out)
          entries (update-vals parsed
                               (fn [es]
                                 (into []
                                       (comp (map #(str/trim (str/join " " (remove str/blank? %))))
                                             (remove str/blank?))
                                       es)))
          joined  (update-vals entries #(str/join " " %))]
      (cond-> (assoc joined
                     ;; The one field whose entries are read apart as well as
                     ;; together: each is a separate claim that did not hold,
                     ;; and joined into a paragraph they stop being countable.
                     :deviations (:deviation entries [])
                     :subject (first (remove str/blank? lines))
                     :raw     (str/trim description))
        (seq (:mode joined)) (update :mode #(keyword (str/lower-case (str/trim %))))))))

(def ^:private authored-fields
  "The fields a layer's author writes. `Deviation` is not one: the loop stamps it, onto whatever
   commit is the layer's tip when the run ends."
  [:mode :claims :verify :lane :out-of-scope :stratum])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  carries-brief?
  "Does `brief` hold any field its layer's author writes? A message with none still parses, to a
   subject and nothing else."
  [brief]
  (boolean (some (fn [k] (let [v (get brief k)]
                           (if (string? v) (not (str/blank? v)) (some? v))))
                 authored-fields)))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] [:maybe :map]]}
  brief
  "The review brief of the layer contributing `from..to`: the authored fields of the EARLIEST
   commit in the range that carries any, with every `Deviation` the range's commits carry. The
   tip's message, parsed, when no commit carries a brief or jj cannot list the range; nil when
   that has none either.

   Not the tip's alone: `land-fix!` makes each repair the layer's new tip, under a message of its
   own, so read off the tip a layer's Claims, Out of scope and Lane are gone from every prompt
   after its first fix."
  [cwd from to]
  (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" (str from ".." to) "--reversed" "--no-graph"
                                   "-T" "commit_id ++ \"\\n\"")
        briefs   (when (zero? exit)
                   (into [] (keep #(parse-brief (description cwd %)))
                         (remove str/blank? (str/split-lines out))))
        authored (or (first (filter carries-brief? briefs))
                     (parse-brief (description cwd to)))]
    (when authored
      (assoc authored :deviations
             (into [] (distinct) (mapcat :deviations (conj briefs authored)))))))

;; ---- recording a deviation on a layer ------------------------------------

(defn- one-line
  "Text folded onto one line, so a `Deviation:` value stays one field line."
  [t]
  (-> (str t) (str/replace #"\s+" " ") str/trim))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  deviation-line
  "One deviation as its layer's commit message carries it, or nil when the
   finding says nothing a reader could act on.

   Title first and the claim second, because the two do different jobs: the
   title is what did not hold, and `of` is the sentence in `Claims` it qualifies
   — which is the half a reader needs to find, since the claim is still there
   and still says what was intended. Both are kept, per the `deviation`
   disposition: the claim is what we meant, the deviation is what happened."
  [{:keys [title of]}]
  (let [t (one-line title)
        c (one-line of)]
    (when-not (str/blank? t)
      (if (str/blank? c) t (str t " — qualifies the claim: " c)))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] :string]}
  with-deviations
  "`description` with each new deviation line appended as its own `Deviation:`
   field, and the ones it already carries left alone.

   Idempotent on the LINE, not on a finding id — the message is the only record
   there is, and a re-run of the same branch produces the same sentence from the
   same finding. Appended at the end rather than beside `Claims:` so the brief's
   authored fields keep the order `/stack` §5 gives them; `parse-brief` reads a
   field wherever it sits."
  [description lines]
  (let [have (set (:deviations (parse-brief description) []))
        new  (into [] (comp (remove str/blank?) (remove have) (distinct)) lines)]
    (if (empty? new)
      (str description)
      (let [body (str/trimr (str description))
            ;; Into the block that is already there, when there is one. A blank
            ;; line between two `Deviation:` lines parses the same but reads as
            ;; two lists, and a layer that deviates twice across two runs would
            ;; grow one gap per run.
            gap  (if (str/starts-with? (str/trim (last (str/split-lines body)))
                                       "Deviation:")
                   "\n" "\n\n")]
        (str body gap
             (str/join "\n" (map #(str "Deviation: " %) new))
             "\n")))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] :map] [:maybe :string]]}
  claim-layer
  "The layer a deviation is stamped on: the one whose `claims` hold the claim
   its `of` quotes, else its `:owner-layer`. `claims` is `[{:label :claim}]`.

   Not the owner alone, because the warden's owner is where a FIXER works, and
   for a deviation that is often not the layer that made the claim — a broken
   intermediate is owned by the layer above that remedies it, while the claim
   that does not hold is the one beneath. Stamped by owner, the line qualifying
   a claim landed on a layer that never made it."
  [claims {:keys [of owner-layer]}]
  (let [norm #(str/lower-case (one-line %))
        q    (norm of)]
    (or (when-not (str/blank? q)
          (some (fn [{:keys [label claim]}]
                  (when (str/includes? (norm claim) q) label))
                claims))
        owner-layer)))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] [:vector :map]]}
  layer-claims
  "Each layer of `stack` with the `Claims:` its `brief` carries, as `claim-layer` reads them.
   `base-rev` is the fork point the bottom layer's range starts at."
  [cwd stack base-rev]
  (into []
        (keep (fn [{:keys [bookmark slug from to]}]
                (when-let [c (:claims (brief cwd from to))]
                  {:label (or slug bookmark) :claim c})))
        (ranges stack base-rev)))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :any]}
  record-deviations!
  "Write each finding the run settled as a `deviation` onto the layer whose
   claim it qualifies. Returns the labels actually stamped.

   A deviation is the one ruling that ends a finding by agreeing the layer's
   stated claim was too strong, and until now it ended in nido's ledger alone —
   while the false claim shipped, verbatim, in the layer's commit message and
   from there into the PR body `/squash` synthesises from it. So the loop
   recorded that a claim does not hold and then published the claim.

   The commit message is the right destination precisely because it is the one
   the PR is generated FROM: a reader of the PR is the person the claim was
   written for, and they are the last person a note in a run report reaches.

   Best-effort per layer. A stamp that cannot be written costs a reader a line
   they would have liked; a throw here would take the run's whole record with
   it, and the record is what everything downstream reads.

   Each finding goes where its `:owner-layer` says; callers resolve that with
   `claim-layer` first."
  [cwd stack findings]
  (let [by-label (into {} (map (juxt #(or (:slug %) (:bookmark %)) identity)) stack)]
    (into []
          (keep (fn [[label fs]]
                  (when-let [layer (get by-label label)]
                    (let [lines (into [] (keep deviation-line) fs)
                          desc  (description cwd (rev-of layer))]
                      (when (and (seq lines) desc)
                        (let [next-desc (with-deviations desc lines)]
                          (when (not= (str/trim next-desc) (str/trim desc))
                            (try
                              (let [{:keys [exit]} (jj/jj! cwd "describe" "-r"
                                                           (rev-of layer) "-m" next-desc)]
                                (when (zero? exit) label))
                              (catch Throwable _ nil)))))))))
          (group-by :owner-layer findings))))

;; ---- landing a fix on a layer -------------------------------------------

(defn ^{:malli/schema [:=> [:cat :string :map :map [:? [:maybe :string]]] :any]}
  refusal
  "The exception for a jj call on the fix path that exited non-zero: what the
   stage was doing, jj's own words, then `then` — the caller's remedy — if any.

   Every such call throws through here rather than reading its `:out`. `jj!`
   never throws, so a caller that reads only the output hears a refusal as an
   answer: a stale working copy made `jj diff` say that a fixer reporting two
   verified repairs had written nothing, and the round filed them as a decline.

   A STALE refusal gets a sentence of its own, ahead of the caller's, because
   it is the one refusal whose remedy is not to retry the command: every jj
   command in the workspace fails the same way until `jj workspace
   update-stale` has run — the `jj new` a caller's remedy names included.

   Thrown as `:stack-unmovable`, which ends the run on that status, and not as
   `:review-failed`, which says no review happened. Only the reshape and fix
   stages let one reach the engine — the review stage's preflight catches its
   own — so a round that ends on one has been reviewed and ruled on."
  ([what result data] (refusal what result data nil))
  ([what result data then]
   (ex-info (str what " — " (:err result)
                 (when (lifecycle/workspace-stale? result)
                   (str "\nThe working copy is stale: another operation rewrote this"
                        " workspace's commit without updating its files. Run `jj"
                        " workspace update-stale` before anything else."))
                 (when then (str "\n" then)))
            (assoc data :reason :stack-unmovable :exit (:exit result)))))

(defn- step!
  "One jj call on the fix path: its result, or its refusal thrown."
  [cwd layer what & args]
  (let [r (apply jj/jj! cwd args)]
    (if (zero? (:exit r))
      r
      (throw (refusal (str "could not " what) r {:cwd cwd :layer layer})))))

(def ^:private head-row
  "One immutable head per line: its short commit id, then every bookmark on it, remote ones
   included — a remote bookmark is what usually makes a session's commit immutable."
  "commit_id.short(12) ++ \" \" ++ bookmarks.join(\" \") ++ \"\\n\"")

(defn- immutable-why
  "jj's reason the commits `revs` revset names are immutable: the first of them, and the
   immutable heads it is an ancestor of — at most three named, the rest counted."
  [cwd revs]
  (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" revs "--no-graph" "-T" "commit_id.short(12) ++ \"\\n\"")
        commit (when (zero? exit) (first (remove str/blank? (str/split-lines out))))]
    (when commit
      (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" (str "immutable_heads() & " commit "::")
                                        "--no-graph" "-T" head-row)
            heads (when (zero? exit) (mapv str/trim (remove str/blank? (str/split-lines out))))]
        (str "Commit " commit " is immutable"
             (when (seq heads)
               (str ": it is an ancestor of " (str/join ", " (take 3 heads))
                    (when (> (count heads) 3) (str " and " (- (count heads) 3) " more"))
                    ", which jj's immutable_heads() holds")))))))

(defn ^{:malli/schema [:=> [:cat :Path [:sequential :map] :any] [:map-of :string :string]]}
  read-only
  "The layers of `stack` jj will not rewrite, as `{<label> <jj's reason>}`: those with a commit in
   `immutable()`. `<label>` is the slug, else the bookmark.

   No fix can land on such a layer — `position-for-fix!` inserts a commit after its tip, and jj
   refuses to rebase what descends from an immutable commit — so its findings are owed by a
   layer nobody can repair from here. Asked once for the whole branch first, since a branch
   holding no immutable commit is the common case and costs one call.

   Empty when jj cannot answer: a layer then reads as writable, and a refusal on it is thrown as
   `position-for-fix!` throws it."
  [cwd stack base]
  (let [branch (str "(" (jj/base-revset base) "..@) & immutable()")
        {:keys [exit out]} (try (jj/jj! cwd "log" "-r" branch "--no-graph" "-T" "commit_id ++ \"\\n\"")
                                (catch Exception _ {:exit -1}))]
    (if (or (not (zero? exit)) (str/blank? out))
      {}
      (into {}
            (keep (fn [{:keys [from to] :as layer}]
                    (let [revs (str "(" from ".." to ") & immutable()")]
                      (when-let [why (immutable-why cwd revs)]
                        [(or (:slug layer) (:bookmark layer)) why]))))
            (ranges (mapv #(assoc % :tip (or (rev-of %) (:tip %))) stack) (jj/base-revset base))))))

(defn ^{:malli/schema [:=> [:cat :Path :map] :any]}
  position-for-fix!
  "Put the working copy on `layer` so a fixer's edits land there rather than on
   top of the whole stack. Layers above rebase onto the new commit
   automatically. A nil layer (unstacked branch) means the working copy is
   already the only place a fix can go, so this is a no-op.

   `--insert-after` is required, not a stylistic choice: a bare
   `jj new <layer-tip>` creates a SIBLING of the layers above rather than a link
   in the chain, which silently forks the stack — `<base>..@` then stops
   containing the upper layers and `/squash` folds the wrong set.

   Positions by BOOKMARK, not by the tip commit id read when the stack was
   enumerated. Landing a fix on a lower layer rewrites every layer above it, so
   those tips are stale by the time a second fix runs in the same round; the
   bookmark still names the right commit because jj carries it along."
  [cwd layer]
  (when layer
    (step! cwd layer (str "position the working copy on layer " (or (:bookmark layer) (:slug layer)))
           "new" "--insert-after" (or (rev-of layer) (:tip layer)))
    nil))

(defn ^{:malli/schema [:=> [:cat :Path :map :string] :any]}
  land-fix!
  "Turn the working copy into the layer's fix commit and move the layer's
   bookmark onto it. Returns the fix's commit id.

   **The bookmark move is not optional.** jj moves a bookmark when the commit it
   points at is *rewritten*, not when a child is added — so after
   `position-for-fix!` the layer bookmark still points at the old tip. Skip the
   move and the push publishes nothing for that layer: the reviewer sees an
   unchanged PR and the fix rides up into the layer above instead.

   `jj describe` rather than `jj commit`, for the same reason `position-for-fix!`
   uses `--insert-after`: `commit` creates an empty child, and mid-stack that
   child is a SECOND child, which forks the stack.

   Throws at the first step jj refuses. Returning instead hands the stage a
   commit id — or the empty string a refused `log` prints — for a landing that
   did not happen, and a skipped bookmark move is exactly the silent failure
   the paragraph above describes.

   With no layer this degrades to the flat-branch behaviour it replaces. The
   unbookmarked top layer has no bookmark to move: its fix is simply the new
   top of it, which is where `stack` reads its tip from next time.

   The bare `<session>` bookmark moves too when it sat on the layer's old tip
   (`@-`), as it does on a branch whose top layer carries both. Left behind,
   `stack` reads it as a layer of its own holding the unfixed change, and the
   real layer shrinks to the fix alone. `--from @-` makes the move a no-op
   anywhere else, so a bare bookmark elsewhere in the stack is never dragged."
  [cwd layer msg]
  (if layer
    (let [bm      (:bookmark layer)
          session (when-let [slug (and bm (:slug layer))]
                    (subs bm 0 (- (count bm) (count slug) (count "--"))))]
      (step! cwd layer (str "describe the fix commit for " (or bm (:slug layer))) "describe" "-m" msg)
      (when bm
        (step! cwd layer (str "move " bm " onto its fix") "bookmark" "set" bm "-r" "@"))
      (when session
        (step! cwd layer (str "move " session " onto " bm "'s fix")
               "bookmark" "move" (str "exact:" session) "--from" "@-" "--to" "@"))
      (:out (step! cwd layer "read the fix commit's id"
                   "log" "-r" "@" "-T" "commit_id" "--no-graph")))
    (do (step! cwd nil "commit the fix" "commit" "-m" msg)
        (:out (step! cwd nil "read the fix commit's id"
                     "log" "-r" "@-" "-T" "commit_id" "--no-graph")))))

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  restore-top!
  "Return the working copy to a fresh empty commit on top of the stack, so
   whatever runs next sees the whole stack in `<base>..@` again.

   Restoring by bookmark rather than by remembering the previous `@`: jj
   abandons an empty, description-less, bookmark-less commit as soon as the
   working copy moves off it, so the `@` that was there before the insert is
   usually gone by now. Trying to `jj edit` it back fails with `Revision doesn't
   exist` and leaves the working copy stranded mid-stack.

   Also cleans up after a fixer that changed nothing: the empty commit the
   insert created is abandoned by the same rule when we move away from it.

   **Fails loud.** Swallowing jj's exit code here does not degrade the run, it
   corrupts the next one: the working copy stays parked mid-stack, so every
   later `<base>..@` read sees a TRUNCATED stack and silently reviews fewer
   layers than the branch has. A crash is recoverable; a review that quietly
   skipped half the stack while reporting success is not.

   The remedy it names is `jj new <top>`, which is this call — so on a stale
   working copy, where that fails as it just did, `refusal` puts `jj workspace
   update-stale` in front of it."
  [cwd stack]
  (when-let [top (last stack)]
    ;; The unbookmarked top layer is named by the change id of its tip as the
    ;; stack was read, and a fix landed on it since sits ABOVE that change — so
    ;; the top is the newest head of its descendants, the empty working copy
    ;; left out. `jj new` on the change itself would fork the fix off.
    (let [to (or (:bookmark top)
                 (str "latest(heads(" (:change top) ":: ~ (@ & empty())))"))
          r  (jj/jj! cwd "new" to)]
      (when-not (zero? (:exit r))
        (throw (refusal (str "could not return the working copy to the top of the stack ("
                             to ")")
                        r {:cwd cwd :layer top}
                        (str "The working copy is parked mid-stack: move it back with"
                             " `jj new " to "` before reviewing again,"
                             " or the next run will see a truncated stack.")))))))

;; ── Reshaping the stack ─────────────────────────────────────────────────────
;;
;; Two operations, and one rule that makes them safe to attempt: an attempt that
;; does not come out clean leaves the stack exactly as it was. jj supplies both
;; halves — the operation log is an exact undo, and whether a reorder was legal
;; is a question it answers rather than one anybody has to judge.

(defn ^{:malli/schema [:=> [:cat :Path] :string]}
  current-op
  "The id of jj's latest operation — the point a reshape can be rolled back to."
  [cwd]
  (let [{:keys [exit out]} (jj/jj! cwd "op" "log" "--no-graph" "-T" "id.short()"
                                   "--limit" "1")]
    (when (and (zero? exit) (not (str/blank? out)))
      (str/trim (first (str/split-lines out))))))

(defn ^{:malli/schema [:=> [:cat :Path :any] :any]}
  conflicted
  "Change ids in this stack that jj left conflicted, or [].

   The `conflicts()` revset, and NOT `jj resolve --list`. That command inspects
   one revision — the working copy by default — and an illegal reorder puts its
   conflict on a rewritten commit MID-STACK, so it answers `No conflicts found`
   for the legal and the illegal case alike. Measured on jj 0.42 against two
   probe stacks: identical output, identical exit code, opposite truth.

   Scoped to `<base>..@` because the revset is repo-wide, and this repo holds a
   dozen workspaces whose conflicts are not ours to read.

   The working copy is out of the sweep when it contributes nothing of its own.
   A conflict propagates to every descendant and `restore-top!` parks an empty
   `@` on the stack top, so including it leads the answer with a change id that
   is new every round and names no layer — burying the stable ids that identify
   the cut behind noise a reader has to read past. A NON-empty `@` stays in:
   on an unstacked branch the session bookmark sits on the working copy, so `@`
   is itself the top layer and its conflict is the one worth knowing about.
   That is what `~ (@ & empty())` buys over `<base>..@-`, which drops the
   second case too — measured on jj 0.45 against a probe stack whose conflicted
   top layer was `@`.

   Throws when jj will not answer, because [] is an answer: the stack was read
   and holds no markers. The fix stage lands the next repair on the strength of
   it, so a refusal read as [] is a landing onto markers it was told were not
   there. A caller that can proceed without knowing catches, and says so."
  [cwd base]
  (let [r (step! cwd nil "read the stack's conflicts"
                 "log" "-r" (str "conflicts() & (" (jj/base-revset base) "..@) ~ (@ & empty())")
                 "--no-graph" "-T" "change_id.short() ++ \"\\n\"")]
    (vec (remove str/blank? (str/split-lines (:out r))))))

(defn ^{:malli/schema [:=> [:cat :Path :string] :any]}
  restore-op!
  "Put the repo back as it was at `op`. Best-effort: this runs on the failure
   path, and a restore that also fails must not replace the diagnosis."
  [cwd op]
  (when op
    (try (jj/jj! cwd "op" "restore" op) (catch Throwable _ nil))))

(defn- unbookmarked-refusal
  "The refusal a reshape owes when either layer is the unbookmarked top, or nil.
   A reshape moves layers by bookmark, and that layer is a run of commits no
   bookmark bounds — there is no one thing to move."
  [& layers]
  (when (some #(nil? (:bookmark %)) layers)
    {:ok? false
     :reason (str "the commits above the top bookmark are no bookmarked layer, "
                  "so the loop cannot move them — bookmark them as a layer first")}))

(defn ^{:malli/schema [:=> [:cat :Path :any :any] :map]}
  attempt-reshape!
  "Run `f`, and keep what it did only if the stack came out clean.

   Returns {:ok? true} or {:ok? false :reason \"…\"}, never throws for a reshape
   that simply would not apply — an attempt is meant to be cheap enough to make
   on a maybe, and its failure is information rather than an error. What makes
   that true is the rollback: whatever f did is undone by operation id, so a
   refused attempt costs nothing but the seconds it took.

   The conflict check is the point. A reorder jj can replay cleanly is one the
   layers did not actually depend on each other for; a conflict is jj saying the
   dependency is real and the original order was right. That is a mechanical
   answer to a question that would otherwise be a judgement call, which is the
   whole reason this can run without asking anyone."
  [cwd base f]
  (let [op (current-op cwd)
        {:keys [exit err]} (f)]
    (cond
      (not (zero? exit))
      (do (restore-op! cwd op)
          {:ok? false :reason (str "jj refused it: " (first (str/split-lines (str err))))})

      ;; Kept when jj cannot say. The reshape stage still reads an unaskable
      ;; workspace as a clean one; guarding it against a tree that moved is
      ;; FU-98, and the fix stage, where the answer lands a repair, does not.
      (seq (try (conflicted cwd base) (catch clojure.lang.ExceptionInfo _ nil)))
      (do (restore-op! cwd op)
          {:ok? false :reason (str "it conflicts: the layers depend on each other, "
                                   "so the order they are in is the order they need")})

      :else {:ok? true})))

(defn ^{:malli/schema [:=> [:cat :Path :any :map :map] :map]}
  reorder!
  "Move `layer` to sit directly below `other`. Both are layers of this stack.

   The remedy an order-dependence finding names: a layer reaching for something
   a layer above it supplies is in the wrong place, and moving it is the repair
   rather than patching either side."
  [cwd base layer other]
  (or (unbookmarked-refusal layer other)
      (attempt-reshape!
       cwd base
       #(jj/jj! cwd "rebase" "-r" (:bookmark layer) "--insert-before" (:bookmark other)))))

(defn ^{:malli/schema [:=> [:cat :Path :any :map :map] :map]}
  fold!
  "Squash `layer` into `into-layer`, leaving one layer where there were two.

   Always legal where a reorder may not be — folding removes a boundary rather
   than moving one, so there is no dependency for it to violate. It is therefore
   the answer when a reorder is refused and the defect is still real.

   Deletes the absorbed bookmark, which is not tidying. jj leaves both bookmarks
   on the squashed commit, and `layer-bookmark` takes the first match — so a
   fold that left them both would hide one of the two layers from every later
   read of the stack, while whatever that bookmark had published stayed
   published."
  [cwd base layer into-layer]
  (or (unbookmarked-refusal layer into-layer)
      (let [r (attempt-reshape!
               cwd base
               #(jj/jj! cwd "squash" "--from" (:bookmark layer)
                        "--into" (:bookmark into-layer) "--use-destination-message"))]
        (when (:ok? r)
          (jj/jj! cwd "bookmark" "delete" (:bookmark layer)))
        r)))

(defn ^{:malli/schema [:=> [:cat :Path :string] :string]}
  workspace-relative
  "`path` as jj will read it: relative to the workspace root, whatever the
   reviewer wrote.

   A finding's location is an ABSOLUTE path — that is the field codex fills —
   and jj resolves a bare fileset argument against the working directory. The
   two coincide only when the review happened to run from the root, so passing
   the reviewer's path through unchanged would silently address a different
   file, or none."
  [cwd path]
  (let [root (str cwd)
        root (if (str/ends-with? root "/") root (str root "/"))]
    (if (str/starts-with? (str path) root)
      (subs (str path) (count root))
      (str path))))

(defn ^{:malli/schema [:=> [:cat :Path :map :string] :boolean]}
  layer-touches?
  "Does `layer`'s own diff name `path`? Path is workspace-relative.

   The precondition a scoped squash needs and jj will not enforce: `jj squash`
   over a fileset the source does not touch moves nothing, says so on stdout and
   exits 0. Without this the stage would report a move it did not make, which is
   the same silent success the conflict check exists to stop.

   FALSE when the workspace cannot be asked, unlike the drift guards, and for
   the opposite reason: those refuse to run and let the round proceed as it
   would have, while proceeding here means claiming a reshape happened. An
   unaskable workspace makes this refuse, and a refusal is visible."
  [cwd layer path]
  (try
    (let [{:keys [exit out]} (jj/jj! cwd "diff" "--name-only" "-r" (:bookmark layer))]
      (and (zero? exit)
           (boolean (some #(= path (str/trim %)) (str/split-lines (str out))))))
    (catch Throwable _ false)))

(defn ^{:malli/schema [:=> [:cat :Path :any :map :map :string] :map]}
  move!
  "Move `layer`'s changes to ONE file down into `into-layer`. Both layers stay.

   The remedy for a cut whose two ends are not adjacent. A fold there is
   refused, and correctly — it would absorb every unnamed layer in between,
   landing changes no reviewer implicated under a claim that never covered them
   — but a refusal was the ONLY answer the stage had, so a cut the warden had
   already described a move for got none. The case it comes from: layer 9
   rewrote a migration whose checksum layer 1's deploy had already recorded, and
   both the reviewer and the warden named the same repair — put that file's
   change in layer 1. That absorbs nothing.

   Neither bookmark is deleted, which is what separates this from `fold!`. A
   fold leaves one layer where there were two, so the absorbed bookmark must go
   or it would hide a layer from every later read of the stack; here both layers
   survive and only their contents move."
  [cwd base layer into-layer path]
  (or (unbookmarked-refusal layer into-layer)
      (let [rel (workspace-relative cwd path)]
        (if-not (layer-touches? cwd layer rel)
          {:ok? false
           :reason (str "the finding names " rel " but " (:bookmark layer)
                        " does not change it, so there is nothing there to move down")}
          (attempt-reshape!
           cwd base
           #(jj/jj! cwd "squash" "--from" (:bookmark layer)
                    "--into" (:bookmark into-layer) "--use-destination-message" rel))))))

(defn ^{:malli/schema [:=> [:cat :Path :string] [:maybe :string]]}
  resolve-rev
  "The commit id `rev` names right now, or nil when it names nothing.

   Used to pin `@` once per round. `@` is a moving target — it is whatever the
   working copy happens to be — and every stage that re-resolves it is asking a
   different question than the one the round started with.

   nil when the workspace cannot be asked at all. The drift check this feeds is
   a guard, and a guard that cannot run must not become a failure of the thing
   it guards: an unpinnable round proceeds exactly as it did before there was a
   check, which is the behaviour it is an improvement on."
  [cwd rev]
  (try
    (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" rev "-T" "commit_id" "--no-graph")]
      (when (zero? exit)
        (not-empty (str/trim (or out "")))))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path :string] :boolean]}
  descends-from?
  "Is the working copy still at or above `rev`?

   False means somebody moved the tree under a round in flight — a rebase, an
   abandon, another session sharing the workspace. The round's reviews were of
   content that is no longer what `@` means, so its fixes would land somewhere
   nobody reviewed.

   TRUE when the workspace cannot be asked, for the same reason `resolve-rev`
   returns nil: this guard refusing on its own inability would stop rounds that
   are perfectly fine, which is a worse failure than the one it prevents."
  [cwd rev]
  (try
    (let [{:keys [exit out]} (jj/jj! cwd "log" "-r" (str rev "::@") "-T" "commit_id\n"
                                     "--no-graph")]
      (and (zero? exit) (boolean (not-empty (str/trim (or out ""))))))
    (catch Throwable _ true)))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  stale?
  "Does jj refuse this workspace's working copy as stale — its commit rewritten
   by another operation that left the files on disk as they were?

   Asked with a command that snapshots, because the snapshot is what a stale
   copy refuses; a read that skips it answers for the rewritten commit and
   never notices. Separate from `descends-from?`, which reads any refusal as the
   tree having moved and so cannot say that this one needs `jj workspace
   update-stale` before any other jj command will run.

   False when jj cannot be run at all, which is `descends-from?`'s reading of
   an unaskable workspace."
  [cwd]
  (try
    (lifecycle/workspace-stale? (jj/jj! cwd "log" "-r" "@" "--no-graph" "-T" "commit_id"))
    (catch Throwable _ false)))

(def ^:private op-row-template
  "One tab-separated row per operation. First lines only: a description or an
   `args:` attribute can carry a commit message, and a row must stay one line."
  (str "self.id().short() ++ \"\\t\" ++ self.time().end().format(\"%Y-%m-%dT%H:%M:%S%:z\")"
       " ++ \"\\t\" ++ self.description().first_line()"
       " ++ \"\\t\" ++ self.attributes().first_line() ++ \"\\n\""))

(def ^:private moved-by-limit
  "How many operations since the stale copy's last update `staleness` names. The
   one that moved it is among the first few; past that the list is another
   workspace's ordinary work."
  5)

(defn- op-row [line]
  (let [[id at description args] (str/split line #"\t" 4)]
    (cond-> {:op id :at at :description (str description)}
      (str/starts-with? (str args) "args: ") (assoc :args (subs args 6)))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :map]]}
  staleness
  "Why jj refuses this working copy as stale, or nil when it does not:
   `{:since-op <id> :moved-by [{:op :at :description :args} …]}`.

   `:since-op` is the operation jj says the copy was last updated at, and
   `:moved-by` is every operation recorded after it, newest first and at most
   `moved-by-limit` — the one that rewrote this workspace's commit is among them,
   and its `:args` is the command line that did it. Read without snapshotting
   (`--ignore-working-copy`), which is the only way a stale copy lets the op log
   be read. `:moved-by` is absent when the log cannot be read; the refusal is
   still a stale copy."
  [cwd]
  (try
    (let [r (jj/jj! cwd "log" "-r" "@" "--no-graph" "-T" "commit_id")]
      (when (lifecycle/workspace-stale? r)
        (let [since (second (re-find #"not updated since operation ([0-9a-f]+)" (str (:err r))))
              {:keys [exit out]} (jj/jj! cwd "op" "log" "--ignore-working-copy" "--no-graph"
                                         "--limit" (str (inc moved-by-limit))
                                         "-T" op-row-template)
              ops   (when (zero? exit)
                      (->> (str/split-lines (str out))
                           (remove str/blank?)
                           (map op-row)
                           (take-while #(not (and since (str/starts-with? since (:op %)))))
                           (take moved-by-limit)
                           vec))]
          (cond-> {}
            since     (assoc :since-op since)
            (seq ops) (assoc :moved-by ops)))))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path [:maybe :string]] [:maybe :string]]}
  working-copy-patch
  "The files on disk against commit `from`'s tree as a git patch — \"\" when they
   match — read without asking jj to snapshot; nil when it cannot be read.

   Without jj because this is the reading a stale working copy still allows.
   Every jj command that looks at the files snapshots them first, and a stale
   copy refuses the snapshot, so `jj diff` fails at exactly the moment a
   fixer's unrecorded edits most need copying out. jj names the git store
   behind the repo without touching the working copy, and git diffs the disk
   against a throwaway index read from `from`: the repo's own index is never
   opened, a new file enters as intent-to-add so no blob is written to the
   shared store, and `.gitignore` decides what counts as an edit, as it does
   for jj.

   `from` is the commit the edits were made on — a fixer's starting `@` — so
   the patch holds what was written since, whatever has become of `@`."
  [cwd from]
  (when from
    (try
      (let [ask  #(let [{:keys [exit out]} (jj/jj! cwd "--ignore-working-copy" %1 %2)]
                    (when (and (zero? exit) (not (str/blank? out))) out))
            root (ask "workspace" "root")
            git-dir (ask "git" "root")]
        (when (and root git-dir)
          (let [tmp (fs/create-temp-dir {:prefix "nido-fix-index"})]
            (try
              (let [env {"GIT_DIR" git-dir "GIT_WORK_TREE" root
                         "GIT_INDEX_FILE" (str (fs/path tmp "index"))}
                    ;; fsmonitor off: a daemon started from this call would
                    ;; outlive it, watching a worktree it was never asked about.
                    git #(apply process/shell {:dir root :extra-env env :continue true
                                               :out :string :err :string}
                                "git" "-c" "core.fsmonitor=false" %&)]
                (when (and (zero? (:exit (git "read-tree" from)))
                           ;; --ignore-removal, or a deleted file is staged away
                           ;; from the index and drops out of the diff below.
                           (zero? (:exit (git "add" "--intent-to-add" "--ignore-removal"
                                              "--" "." ":(exclude).jj"))))
                  (let [{:keys [exit out]} (git "diff" "--binary")]
                    (when (zero? exit) out))))
              (finally (fs/delete-tree tmp))))))
      (catch Throwable _ nil))))
