(ns nido.review.settled
  "Which subjects of a record a round need not ask its judge to check.

   The record-side counterpart of `nido.review.cache`, with the same bias: a subject re-checked for
   nothing costs one judge's attention, a subject skipped when it should not have been lets a false
   claim stand under a design. So every doubt resolves to checking — no identity, an unreadable
   ledger, a round that read no single tree, a retracted record, a finding at the key, a
   confirmation that cites nothing it read.

   Derived, never stored. What it reads are observations only a judge can make, and each is on the
   judgement already: the ids it says it checked, where it read each, and what it read them against.
   Whether a subject is settled is a fold over those, asked afresh each round.

   A subject is keyed by its id, its content, what the record it sits in says around it, and what it
   was checked against. The id alone is not a subject — an id confirmed and then amended names a
   claim nobody has checked. Nor is the content alone: a claim is judged in the context of its
   record, so the record's own entries for the elements it is about, the other claims about those
   elements, and the intent and baseline the record cites are part of the key — amending any of
   them leaves a claim whose words did not move unchecked under what it now sits beside — except
   the intent, for a baseline's own subjects: a baseline is written independent of the change, so
   the goal moving re-asks the derivations a round runs against it and leaves its code claims where
   they stood. What it was
   checked against depends on what it rests on. A claim or element of a model, in a project that
   declares a design, rests on the declared elements it names: each one's declaration and the code
   its module pairs with, so a change anywhere else leaves it settled. Anything else — a health
   observation, a whole-record field, a subject of a record from before the shared model, every
   subject in a project that declares no design — rests on the whole tree, so any change anywhere
   unsettles it.

   One confirmation is a reading, not a settlement: a round skips a subject only on the second
   consecutive one at the same content and key, by a judge independent of the first's
   (`single-readings`), because a judge is not deterministic at an unchanged record and the same
   judge sampled twice can be wrong twice.

   A confirmation counts from a baseline review or a design decision, on the workstream's own
   ledger, on the parent ledger its :fork entry cites, and on the child ledger a merged design's
   :merges cites — and only where the judgement says what it read to confirm it (`:checked-at`). A
   bare id is the judge's word, and a word settles nothing. A subject stating an :interface is a
   closed list, which the sites it cites cannot show complete: its confirmation counts only where
   :checked-at also names the search that enumerated it (`enumeration-mark`)."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.digest :as digest]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]
   [nido.platform.launch :as launch]))

(def ^:private git-ms
  "The deadline of one git command staging or reading a worktree's tree."
  600000)

(def ^:private content-id
  "What every line of `jj debug tree` carries for the entry it lists: `FileId(\"…\")`,
   `SymlinkId(\"…\")`, one per side of a conflict."
  #"Id\(\"[0-9a-f]+\"\)")

(def ^:private tool-caches
  "Directories an editor or build tool writes into on its own, at any depth: an amend whose agent
   ran clj-kondo or clojure-lsp from a subdirectory writes them into the reviewed tree, and a project
   that ignores only its top-level caches leaves them untracked and listed. Their content is not the
   code a confirmation read, so they are not part of its identity."
  [".clj-kondo/.cache" ".lsp/.cache" ".cpcache"])

(def ^:private tool-cache-line
  "A `jj debug tree` line whose path lies under one of `tool-caches`. The prefix may cross only
   whole segments, so `x.cpcache/` and `.cpcache-old/` are code."
  (re-pattern (str "^(?:[^/\\n]*/)*?(?:"
                   (str/join "|" (map #(java.util.regex.Pattern/quote %) tool-caches))
                   ")/")))

(defn- git!
  "Run git in `dir`, answering {:exit :out :err}. `index` names the index file it stages into."
  [dir index & args]
  (let [{:keys [exit out err]} (apply launch/sh! {:dir dir :timeout-ms git-ms
                                                  :env (cond-> {} index (assoc "GIT_INDEX_FILE" index))}
                                      "git" args)]
    {:exit exit :out (str/trim (str out)) :err (str/trim (str err))}))

(defn- refused
  "Why a command that exited non-zero read nothing: its words, its exit, and what it said on stderr."
  [what {:keys [exit err]}]
  (str what " exited " exit (when-not (str/blank? err) (str ": " err))))

(defn- git-reading
  "The tree git would commit from `cwd` — every tracked and untracked file that is not ignored — as
   `{:identity h}`, or `{:unreadable why}` naming the git step that failed.

   Staged into a copy of the repository's index, so the real one is never touched and git's stat
   cache still spares it re-hashing every file."
  [cwd]
  (let [top (git! cwd nil "rev-parse" "--show-toplevel")]
    (if-not (zero? (long (:exit top)))
      {:unreadable (refused "git rev-parse --show-toplevel" top)}
      (let [tmp (str (fs/create-temp-file {:prefix "nido-identity-" :suffix ".index"}))]
        (try
          (let [idx (:out (git! cwd nil "rev-parse" "--path-format=absolute" "--git-path" "index"))]
            (if (and (not (str/blank? idx)) (fs/exists? idx))
              (fs/copy idx tmp {:replace-existing true})
              (fs/delete-if-exists tmp))
            (let [add (apply git! (:out top) tmp "add" "-A" "--" "."
                             (for [c tool-caches] (str ":(exclude,glob)**/" c "/**")))]
              (if-not (zero? (long (:exit add)))
                {:unreadable (refused "git add -A" add)}
                (let [{:keys [exit out] :as written} (git! (:out top) tmp "write-tree")]
                  (cond
                    (not (zero? (long exit)))            {:unreadable (refused "git write-tree" written)}
                    (re-matches #"[0-9a-f]{40,64}" out) {:identity (digest/sha256-hex (str "git-tree " out))}
                    :else {:unreadable (str "git write-tree answered no tree hash: " out)})))))
          (finally (fs/delete-if-exists tmp)))))))

(def ^:private disk-mark
  "What opens an identity read from a stale jj copy's files (`disk-reading`). Such an identity is a
   git tree hash, never jj's listing hash of the same tree, so the two cannot be compared: an equal
   tree read one way at launch and the other at return would read as moved."
  "disk:")

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  read-from-disk?
  "Whether `identity` was read from a stale jj copy's files rather than listed by jj."
  [identity]
  (boolean (some-> identity (str/starts-with? disk-mark))))

(defn- disk-reading
  "The files on disk in the stale jj workspace at `cwd`, as `{:identity h}` (`disk-mark`), or
   `{:unreadable why}`.

   A stale copy refuses every jj command that looks at its files, yet those files are frozen until
   it is updated, and they are what a judge reads. jj names its workspace root and git store without
   touching the copy, and git stages the files into a throwaway index whose new objects go to a
   throwaway object directory, the store itself read only as an alternate: neither the repository's
   index nor its store is written. `.gitignore`, `.jj` and `tool-caches` are left out, as jj's own
   listing leaves them."
  [cwd]
  (let [ask     #(jj/jj! cwd "--ignore-working-copy" %1 %2)
        root    (ask "workspace" "root")
        git-dir (ask "git" "root")]
    (cond
      (not (zero? (long (:exit root))))    {:unreadable (refused "jj workspace root" root)}
      (not (zero? (long (:exit git-dir)))) {:unreadable (refused "jj git root" git-dir)}
      :else
      (let [root    (str/trim (str (:out root)))
            git-dir (str/trim (str (:out git-dir)))
            tmp     (fs/create-temp-dir {:prefix "nido-disk-identity"})
            objects (str (fs/path tmp "objects"))
            env     {"GIT_DIR" git-dir "GIT_WORK_TREE" root
                     "GIT_INDEX_FILE" (str (fs/path tmp "index"))
                     "GIT_OBJECT_DIRECTORY" objects
                     "GIT_ALTERNATE_OBJECT_DIRECTORIES" (str (fs/path git-dir "objects"))}
            ;; fsmonitor off: a daemon started from this call would outlive it.
            git     (fn [& args]
                      (let [{:keys [exit out err]}
                            (apply launch/sh! {:dir root :env env :timeout-ms git-ms}
                                   "git" "-c" "core.fsmonitor=false" args)]
                        {:exit exit :out (str/trim (str out)) :err (str/trim (str err))}))]
        (try
          (fs/create-dirs objects)
          (let [add (apply git "add" "-A" "--" "." ":(exclude).jj"
                           (for [c tool-caches] (str ":(exclude,glob)**/" c "/**")))]
            (if-not (zero? (long (:exit add)))
              {:unreadable (refused "git add -A" add)}
              (let [{:keys [exit out] :as written} (git "write-tree")]
                (cond
                  (not (zero? (long exit)))            {:unreadable (refused "git write-tree" written)}
                  (re-matches #"[0-9a-f]{40,64}" out) {:identity (str disk-mark (digest/sha256-hex (str "git-tree " out)))}
                  :else {:unreadable (str "git write-tree answered no tree hash: " out)}))))
          (finally (fs/delete-tree tmp)))))))

(def ^:private listing-entry
  "One line of `jj debug tree`: the path, then what it holds. Greedy on the path, because the entry
   is the part with a known opening and a path may itself contain `: `."
  #"^(.*): ((?:Ok|Err)\(.*)$")

(def ^:private held-listings
  "The last few jj listings `tree-reading` hashed, by the identity it gave them, oldest first — so
   `moved-paths` can say what moved between two identities a round read without listing either
   tree again. A hash names one listing, so an entry can never go stale; it can only be evicted,
   and an evicted one is an unknown, never an empty move. Bounded because a large tree's listing
   is megabytes."
  (atom []))

(def ^:private listings-held 4)

(defn- hold-listing! [identity lines]
  (swap! held-listings
         (fn [held]
           (let [held (into [] (remove #(= identity (first %))) held)]
             (conj (if (< (count held) listings-held) held (subvec held 1)) [identity lines])))))

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:identity {:optional true} :string]
                                         [:unreadable {:optional true} :string]
                                         [:stale {:optional true} :string]]]}
  tree-reading
  "The identity of the tree at `cwd` as `{:identity h}`, or `{:unreadable why}` — never both, never
   neither. `why` names the step that failed and, for a command, its exit and stderr, because a
   tree with no identity settles nothing all run, and the reason is the one thing that tells a
   stale workspace (fixable) from a repository nido cannot read (not).

   In a jj repository it is the tree jj lists. Listing it snapshots the working copy first, so an
   uncommitted edit moves the hash; a description edit, or a rebase that leaves the tree as it was,
   does not. The executable bit and symlinks are part of the listing and move it too. In a plain git
   repository — which jj is never asked about again once it has said it is not one — it is the tree
   git would commit from the working copy: tracked and untracked files, ignored ones left out.
   Either way, files under a tool cache (`tool-caches`) are left out, so a linter run that touches
   no code leaves the identity where it was.

   A jj copy jj refuses as stale is identified by its files on disk (`disk-reading`), with jj's
   refusal under `:stale`: its files cannot change until it is updated, so a round reading it has a
   tree to settle against, though jj cannot list it.

   jj is asked first and git only when jj says `cwd` is in no jj repository. A jj workspace nested
   inside a git checkout is a directory git would silently read as the OUTER repository, so a jj
   failure inside one is unreadable, never git's answer about somewhere else.

   `jj debug tree` is not an interface jj promises to keep. A listing line with no
   content id is unreadable rather than a hash, because a format that dropped the ids
   would otherwise hash two different trees to one value — the single failure this
   must not have. Anything else unexpected (an empty tree, a throw) is unreadable too."
  [cwd]
  (try
    (let [{:keys [exit out] :as listed} (jj/jj! cwd "debug" "tree" "-r" "@")]
      (if (zero? (long exit))
        ;; Lines keep their own newlines, so a tree with no cache in it hashes byte-for-byte as
        ;; the whole listing — the identity every ledger already holds for it.
        (let [lines (remove #(re-find tool-cache-line %) (re-seq #"[^\n]*\n|[^\n]+$" out))]
          (cond
            (empty? lines)                        {:unreadable "jj debug tree listed nothing"}
            (not (every? #(re-find content-id %) lines))
            {:unreadable "jj debug tree listed a line with no content id"}
            :else (let [h (digest/sha256-hex (apply str lines))]
                    (hold-listing! h lines)
                    {:identity h})))
        (let [root (jj/jj! cwd "root")]
          (cond
            (and (zero? (long (:exit root))) (lifecycle/workspace-stale? listed))
            (let [d (disk-reading cwd)]
              (if (:identity d)
                (assoc d :stale (refused "jj debug tree -r @" listed))
                {:unreadable (str (refused "jj debug tree -r @" listed)
                                  ", and the files on disk could not be read either: " (:unreadable d))}))

            (zero? (long (:exit root)))
            {:unreadable (refused "jj debug tree -r @" listed)}

            :else
            (let [g (git-reading cwd)]
              (cond-> g
                (:unreadable g) (update :unreadable #(str "not a jj repository ("
                                                          (refused "jj root" root) "), and " %))))))))
    (catch Throwable t {:unreadable (str "reading the tree threw: " (ex-message t))})))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  code-identity
  "A hash of the tree at `cwd`, or nil — `tree-reading`'s identity, for a caller that needs no
   reason when there is none."
  [cwd]
  (:identity (tree-reading cwd)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] [:maybe [:vector :string]]]}
  moved-paths
  "Every path whose entry differs between the trees `before` and `after` identify, added and removed
   included — or nil when either listing is not held (`held-listings`): a git identity, one read
   in another process, or one evicted since. Nil is not the same answer as nothing having moved."
  [before after]
  (let [held  (into {} @held-listings)
        index (fn [id] (when-let [lines (get held id)]
                         (into {} (keep #(when-let [[_ path entry] (re-find listing-entry (str/trimr %))]
                                           [path entry]))
                               lines)))
        a     (index before)
        b     (index after)]
    (when (and a b)
      (vec (sort (filter #(not= (get a %) (get b %)) (into (set (keys a)) (keys b))))))))

(defn- stratum? [row] (= "stratum" (some-> (:sort row) name str/lower-case)))

(defn ^{:malli/schema [:=> [:cat :DeclaredElements :Path] [:maybe [:map-of :string :string]]]}
  subject-identities
  "Each declared element's identity at `worktree`, by id, as `listing` reads it — or nil when the
   listing is not `:listed`, which it never is in a project that declares no design.

   An identity hashes what was declared about the element — every row listed under its id, with its
   sort and declaration digest — and the content of the file its module pairs with. So it moves
   when the element's declaration or its code moves, and not when anything else does. A file that
   cannot be read hashes as unreadable rather than as absent, so a later reading that can read it
   differs.

   A stratum's reading is about the code of the modules providing it, so their files are part of its
   identity: a `sound` read at one tree is not settled at a tree where its modules moved.

   A module or operation listed with no file has no identity. It is code-bearing, so a listing that
   pairs it with nothing either reads a module not yet realized or dropped code it could not read
   — and the two look alike from here, so it is a doubt, and a doubt settles nothing. A stratum one
   of whose providers is such a module has none either. A role, or a kind no module holds, has no
   code of its own and is identified by its declaration alone."
  [listing worktree]
  (when (= :listed (:status listing))
    (let [content      (memoize
                        (fn [file]
                          (try (digest/sha256-hex
                                (slurp (str (if (fs/absolute? file) file (fs/path worktree file)))))
                               (catch Throwable _ "unreadable"))))
          code-bearing #(contains? #{"module" "operation"} (str/lower-case (name (:sort %))))
          by-id        (group-by :id (:elements listing))
          providers    (fn [rows]
                         (for [row rows :when (stratum? row)
                               id  (get-in row [:refs :provided-by])]
                           [id (some :file (get by-id id))]))]
      (into {}
            (keep (fn [[id rows]]
                    (let [provided (providers rows)]
                      (when-not (or (some #(and (code-bearing %) (nil? (:file %))) rows)
                                    (some (comp nil? second) provided))
                        [id (digest/sha256-hex
                             (pr-str [(sort (map (fn [{:keys [sort declaration file]}]
                                                   [(str sort) (str declaration) (when file (content file))])
                                                 rows))
                                      (sort (map (fn [[pid file]] [pid (content file)]) provided))]))]))))
            by-id))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  subjects
  "Every subject of a baseline or design, by id, each as the vector of what carries that id — its
   claims, modules and health observations, or in the shared model its claims and elements.

   A vector because ids are unique per kind and not across kinds: a claim and an element may share
   one, and a judge confirming that id cannot say which it meant. Both are then one subject,
   settled only while neither has changed. :shape and :composition take their field names, as the
   prompt brackets them."
  [record]
  (let [add (fn [m id v] (update m id (fnil conj []) v))]
    (cond-> (reduce (fn [m s] (if-let [id (:id s)] (add m id s) m))
                    {}
                    (concat (:load-bearing record) (:modules record) (:health record)
                            (get-in record [:model :claims]) (get-in record [:model :elements])))
      (some? (:shape record))       (add "shape" (:shape record))
      (some? (:composition record)) (add "composition" (:composition record)))))

(defn ^{:malli/schema [:=> [:cat [:vector :any]] :boolean]}
  nothing-to-check?
  "Whether a subject carries nothing a judge could check: every part of it an element of a model
   stating no more than its id and sort — a bare kind or operation, which says what exists and
   nothing about it. Such a subject is shown for what the claims are about and is never owed a
   ruling; a judge has nothing to confirm it by and nothing to refute."
  [content]
  (every? #(and (map? %) (contains? % :sort) (not (contains? % :about))
                (every? (fn [k] (let [v (get % k)] (or (nil? v) (and (coll? v) (empty? v)))))
                        [:hides :interface :readings :plays]))
          content))

(def ^:private ledger-kinds [:baseline-review :design-decision :baseline :design :retraction])

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] [:maybe :map]]}
  ledger
  "One workstream's judgements and what they judged — `{:ws-id :reviews :decisions :baselines
   :designs :retractions}`, each oldest first and stamped with :seq — or nil when the workstream is
   unreadable or any entry of those kinds fails to parse.

   Only the current generation's span is read (`generation/current-span`): its designs, decisions
   and retractions, and every baseline and baseline review, which belong to no generation. The cut
   comes first, so an earlier generation's entry is never held against the reading — a confirmation
   made of a design a re-cut replaced settles nothing, and one that cannot be parsed unsettles
   nothing either.

   `ws/entries-of` drops what it cannot parse, and here a dropped entry is not harmless: the
   judgement it held may be the one that found against a subject, and the retraction may be the
   one that unseats a confirmation. So the parsed count is held against the span's index rows, and
   a shortfall settles nothing."
  [project ws-id]
  (try
    (when-let [w (ws/read-ws project ws-id)]
      (let [span    (generation/current-span (:entries w))
            in-span (into #{} (map :seq) span)
            indexed (frequencies (map :kind span))
            read    (into {} (map (fn [k] [k (filterv (comp in-span :seq) (ws/entries-of project ws-id k))]))
                          ledger-kinds)]
        (when (every? #(= (get indexed % 0) (count (read %))) ledger-kinds)
          {:ws-id       ws-id
           :reviews     (read :baseline-review)
           :decisions   (read :design-decision)
           :baselines   (read :baseline)
           :designs     (read :design)
           :retractions (read :retraction)})))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId :map] [:maybe [:vector :map]]]}
  ledgers
  "The ledgers a round over `record`, on `ws-id`, may find its subjects settled on: this
   workstream's first, then its parent's when this unit was forked and has not re-cut, then the
   child's when `record` is a design carrying :merges — each read within its own current generation
   (`ledger`). A re-cut workstream does not read its parent at all: its fork base lies in its first
   generation, and what crosses a re-cut is what the :generation entry carries. nil when any ledger
   it reads cannot be read, or this unit's lineage cannot be said — the confirmation or the finding
   that decides might be on the ledger nobody could read."
  [project ws-id record]
  (try
    (when-let [w (ws/read-ws project ws-id)]
      (let [cut? (< 1 (generation/current (:entries w)))
            ls   (mapv #(ledger project %)
                       (distinct (remove nil? [ws-id
                                               (when-not cut? (:parent (fork/lineage w)))
                                               (get-in record [:merges :ws-id])])))]
        (when (every? some? ls) ls)))
    (catch Throwable _ nil)))

(defn- rests-on
  "The declared elements `content` — everything `record` carries under one id — rests on, when all
   of it is borne by the record's model: a claim's subjects, an element itself, and the players of
   any role either names, as `effective`'s model plays it. nil for anything else, which only the
   whole tree can key."
  [record effective content]
  (let [elements (into {} (map (juxt :id identity)) (get-in effective [:model :elements]))
        played   (fn [id] (cons id (:plays (get elements id))))]
    (when (and (contains? record :model)
               (every? #(and (map? %) (or (contains? % :about) (contains? % :sort))) content))
      (set (mapcat #(if (contains? % :about) (mapcat played (:about %)) (played (:id %)))
                   content)))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:set :string]]}
  rested-on
  "Every declared element some subject of `record` rests on, its roles played as `effective` plays
   them — the only identities a judgement over `record` needs to keep. Empty for a record with no
   model."
  [record effective]
  (into #{} (mapcat (fn [[_ content]] (rests-on record effective content))) (subjects record)))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :string]] [:maybe [:set :string]]]}
  grounds
  "Every declared element the subjects `ids` of `record` rest on, roles played as `effective` plays
   them — or nil when any of them rests on the whole tree, or is not a subject of `record`, since
   nothing short of the whole tree's identity then says whether its grounds moved."
  [record effective ids]
  (let [subjects (subjects record)]
    (reduce (fn [acc id]
              (let [on (some->> (get subjects id) (rests-on record effective))]
                (if (seq on) (into acc on) (reduced nil))))
            #{} ids)))

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :string]] [:maybe :map] :Path
                           [:maybe [:vector :string]] [:sequential :string]]
                      [:maybe [:map-of :string :string]]]}
  held-identities
  "The part of `identities` — `subject-identities` of `listing` at `worktree`, read as a judge
   launched — that it still reads now: each element whose declaration and files did not move while
   the tree did. `moved` is what moved between the two trees (`moved-paths`). Nil when that is not
   known, or a moved path lies under one of `decl-dirs`, the project's spec dirs: `listing` is the
   declaration as it was read at launch, so a declaration that moved since can move any element
   without its identity read again here showing it."
  [identities listing worktree moved decl-dirs]
  (when (and (seq identities) moved
             (not-any? (fn [path] (some #(or (= path %) (str/starts-with? path (str % "/"))) decl-dirs))
                       moved))
    (let [now (subject-identities listing worktree)]
      (into {} (filter (fn [[id was]] (= was (get now id)))) identities))))

(defn- about
  "The ids of the elements `content` is about in `record`'s own model: a claim's :about, an
   element's own id, and the players the record gives any of them."
  [record content]
  (let [ids   (set (mapcat #(cond (contains? % :about) (:about %)
                                  (contains? % :sort)  [(:id %)])
                           (filter map? content)))
        plays (mapcat :plays (filter (comp ids :id) (get-in record [:model :elements])))]
    (into ids plays)))

(defn- hub?
  "Whether `claim` is about at least half of `record`'s model elements — a claim every other subject
   of the record sits beside."
  [record claim]
  (let [elements (into #{} (map :id) (get-in record [:model :elements]))]
    (and (seq elements)
         (>= (* 2 (count (filter elements (set (:about claim))))) (count elements)))))

(defn- context
  "What `record` says around its subject `id` that a judgement of it was made beside: the record's
   own entries for the elements in `ids`, and every other claim of its own about one of them. Both
   are the record's words and not the tree's, so no identity of the code moves when an amendment
   rewrites them.

   A hub claim (`hub?`) is left out of every subject's siblings but another hub's. Most subjects
   share an element with a hub, so with it in, one amendment to the hub unsettled nearly the whole
   record and two readings of each subject banked nothing. Leaving it out loses no check: the hub keeps
   every sibling in its own context, so an amendment on either side re-reads the hub beside the
   other, and a contradiction between them is found there — under the hub's id, or the sibling's
   when the finding quotes it (`names?`)."
  [record id ids]
  (let [claims (get-in record [:model :claims])
        hub    (some #(and (= id (:id %)) (hub? record %)) claims)]
    {:elements (into (sorted-map) (keep #(when (ids (:id %)) [(:id %) %]))
                     (get-in record [:model :elements]))
     :siblings (into #{} (filter #(and (not= id (:id %)) (some ids (:about %))
                                       (or hub (not (hub? record %)))))
                     claims)}))

(defn- moved-around
  "The ids whose entry differs between two `context`s of one subject — an element entry or a sibling
   claim added, dropped or reworded — sorted."
  [was now]
  (let [sibs  #(into {} (map (juxt :id identity)) (:siblings %))
        moved (fn [a b] (filter #(not= (get a %) (get b %)) (into (set (keys a)) (keys b))))]
    (vec (sort (distinct (concat (moved (:elements was) (:elements now))
                                 (moved (sibs was) (sibs now))))))))

(defn- cites-as?
  "Whether `judged` cites the intent and the baseline `record` cites, wherever `record` cites one. A
   design resting on a re-surveyed baseline, or on a goal that moved, is judged against a different
   yardstick; a record citing neither asks nothing of the judged one.

   A baseline's intent is not part of it: what a baseline claims about the code is surveyed without
   knowing the change, so its claims read the same under any goal, and only the derivations judged
   against the goal — checks, never subjects — have to be read again when it moves."
  [record judged]
  (every? (fn [k] (or (nil? (get-in record [k :seq]))
                      (= (get-in record [k :seq]) (get-in judged [k :seq]))))
          (if (= :baseline (:format record)) [:baseline] [:intent :baseline])))

(defn- at-key?
  "`judgement` read the subject as `reading` would now: the whole tree was this tree, or every
   element `needed` names had the identity it has now."
  [{:keys [code-identity subject-identities]} needed judgement]
  (boolean
   (or (and code-identity (= code-identity (:code-identity judgement)))
       (and (seq needed) subject-identities
            (every? #(let [now (get subject-identities %)]
                       (and now (= now (get-in judgement [:subject-identities %]))))
                    needed)))))

(defn- checked?
  "Whether `judgement` confirmed `id` and said what it read to do so."
  [judgement id]
  (and (some #{id} (:confirmed judgement))
       (seq (get-in judgement [:checked-at id]))))

(defn- held-owed?
  "Whether `judgement` ruled `id` :owed and said what it read to do so."
  [judgement id]
  (boolean (and (some #{id} (:owed judgement))
                (seq (get-in judgement [:owed-at id])))))

(def enumeration-mark
  "What opens a :checked-at entry naming the search a judge ran to hold an :interface clause, as
   the round writes it there (`nido.review.record/held-to-clauses`) — the rest of the entry is the
   search, never a site."
  "enumerated by: ")

(defn- banked?
  "Whether `judgement`'s confirmation of `id`, whose content is `content`, counts toward settling
   it: it is `checked?`, and where `content` states an :interface, its :checked-at names the
   search that enumerated it. Two readings that each sampled an inventory at its own cited sites
   have settled inventories still missing a member at an unchanged tree."
  [judgement id content]
  (and (checked? judgement id)
       (or (not-any? #(and (map? %) (not (str/blank? (str (:interface %))))) content)
           (some #(str/starts-with? (str %) enumeration-mark) (get-in judgement [:checked-at id])))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] :boolean]}
  independent?
  "Whether a reading by `later` — a judgement's :judged-by, `{:reviewer :instead-of}` — is a second
   sample of what `earlier`'s reading said rather than the same judge asked again: it was asked of
   another reviewer than the one that answered `earlier`. Asked, not answered: when the other one
   could not be run and a stand-in answered, there is no third judge to ask, and refusing the pair
   would leave the subject read again for as long as the quota lasts.

   False when either is unknown — a judgement from before who answered was kept — since a pair of
   readings nobody can tell apart is the one this exists to refuse."
  [earlier later]
  (let [a (:reviewer earlier)
        b (or (:instead-of later) (:reviewer later))]
    (boolean (and a b (not= a b)))))

(defn- judged
  "Every judgement on `ledgers` with the record it judged — nil-record judgements dropped — as
   `{:ws-id :judgement :kind :record :subjects :retracted?}`, :kind :baseline for a review and
   :design for a decision."
  [ledgers]
  (for [{:keys [ws-id reviews decisions baselines designs retractions]} ledgers
        :let [retracted (into #{} (map #(get-in % [:retracts :seq])) retractions)
              records   (into {} (map (juxt :seq identity)) (concat baselines designs))]
        [j kind cited] (concat (map (juxt identity (constantly :baseline) :baseline-seq) reviews)
                               (map (juxt identity (constantly :design) :design-seq) decisions))
        :let [r (get records cited)]
        :when r]
    {:ws-id ws-id :judgement j :kind kind :record r :subjects (subjects r)
     :retracted? (contains? retracted cited)}))

(defn ^{:malli/schema [:=> [:cat :map :string] :boolean]}
  names?
  "Whether `finding` is about the subject `id`: filed under it, or quoting it in a :cites line the
   way the judge prompt renders it — `[id] …`. A finding filed under one id whose counterexample
   quotes a sibling has shown the sibling's text in doubt too, and a subject is settled only while
   nothing at its key has."
  [finding id]
  (boolean
   (or (= id (:claim-id finding))
       (let [bracketed (str "[" id "]")]
         (some #(str/includes? (str %) bracketed) (:cites finding))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :any]]] [:set :string]]}
  owed-unchecked
  "The ids of a design decision's `unchecked` it declared unchecked for a reason, and not because a
   tool failed. Of a design, a claim no reading of the code can settle is about what the change
   will do once built and run — what an :owed ruling says too, and one reviewer says it one way
   while the other says it the other. Such a reading pairs with an independent :owed or another
   one like it, never with a confirmation: one judge holding the claim true of the code and the
   other saying the code cannot show it have not agreed."
  [unchecked]
  (into #{} (keep (fn [{:keys [id reason tool-failure]}]
                    (when (and id (not tool-failure) (not (str/blank? (str reason)))) id)))
        unchecked))

(defn- chronological [ms] (sort-by (fn [{j :judgement}] [(str (:at j)) (or (:seq j) 0)]) ms))

(defn- bearing
  "`m`, one of `judged`, as it bears on subject `id` whose content is `content`: marked :breaks? when
   it found against it, declared it unchecked or ruled it :owed, as it is when it banked a
   confirmation over a record nobody retracted, else nil. A judgement doing both found. An :owed
   ruling that says where it was read, over a record nobody retracted, is marked :owed? too: it
   breaks a settlement and is still a reading another judge's can pair with (`owed-readings`). So
   is a design decision's unchecked reading that `owed-unchecked` names, marked :unchecked? as well."
  [id content {j :judgement :as m}]
  (cond
    (some #(names? % id) (:findings j))  (assoc m :breaks? true)
    (some #(= id (:id %)) (:unchecked j)) (cond-> (assoc m :breaks? true)
                                            (and (= :design (:kind m)) (not (:retracted? m))
                                                 (contains? (owed-unchecked (:unchecked j)) id))
                                            (assoc :owed? true :unchecked? true))
    (some #{id} (:owed j))                (cond-> (assoc m :breaks? true)
                                            (and (not (:retracted? m)) (held-owed? j id))
                                            (assoc :owed? true))
    (and (not (:retracted? m)) (banked? j id content)) m))

(defn- bearings
  "Per subject id of `record`, oldest first, every judgement at its content, context, cited
   yardstick and key (`reading`) that bears on it — a finding naming it (`names?`), a declaration
   that it could not be checked or a ruling it is :owed, over any record (`:breaks? true`), or a
   confirmation over one nobody retracted that counts (`banked?`). Empty when nothing can be keyed.

   An unchecked or owed reading breaks like a finding: it is not a confirmation, so the
   confirmations either side of it are not two consecutive ones. A subject the judge says it cannot
   check does not settle through the rounds that happened to confirm it, and neither does one it
   says is not yet true of this tree — holds, owed, holds is a judge disagreeing with itself, not a
   pair."
  [ledgers record reading effective]
  (if (or (nil? ledgers) (and (nil? (:code-identity reading)) (nil? (:subject-identities reading))))
    {}
    (let [js (judged ledgers)]
      (into {}
            (map (fn [[id content]]
                   (let [needed (rests-on record effective content)
                         ids    (about record content)
                         around (context record id ids)]
                     [id (->> js
                              (filter #(and (= content (get (:subjects %) id))
                                            (= around (context (:record %) id ids))
                                            (cites-as? record (:record %))
                                            (at-key? reading needed (:judgement %))))
                              (keep #(bearing id content %))
                              chronological
                              vec)])))
            (subjects record)))))

(defn ^{:malli/schema [:function
                       [:=> [:cat [:maybe [:vector :map]] :map :map] :map]
                       [:=> [:cat [:maybe [:vector :map]] :map :map :map] :map]]}
  knock-ons
  "The subjects of `record` read again only because what sits around them moved, as `{id {:ws-id
   :seq :moved :judged-by :elements-moved?}}`: the newest judgement bearing on the subject at its
   content, cited yardstick and key at `reading`, in any context, confirmed it — but beside another
   `context` than the record's now. :seq names that confirmation, :judged-by who answered it (absent
   when it kept no one), and :moved the element entries and sibling claims whose words differ
   (`moved-around`), the amendment that reopened it. :elements-moved? is true when one of those is
   an element entry the subject is about, and absent when only sibling claims moved — the subject's
   own words and what it describes then stand exactly as that confirmation read them.

   A refutation of one of these is an amendment's knock-on, not a judge disagreeing with a reading of
   the same words at the same tree; without it the two look alike. `effective` as `settled` takes it."
  ([ledgers record reading] (knock-ons ledgers record reading record))
  ([ledgers record reading effective]
   (if (or (nil? ledgers) (and (nil? (:code-identity reading)) (nil? (:subject-identities reading))))
     {}
     (let [js (judged ledgers)]
       (into {}
             (keep (fn [[id content]]
                     (let [needed (rests-on record effective content)
                           ids    (about record content)
                           around (context record id ids)
                           latest (->> js
                                       (filter #(and (= content (get (:subjects %) id))
                                                     (cites-as? record (:record %))
                                                     (at-key? reading needed (:judgement %))))
                                       (keep #(bearing id content %))
                                       chronological
                                       last)
                           then   (some-> latest :record (context id ids))]
                       (when (and latest (not (:breaks? latest)) (not= then around))
                         [id (cond-> {:ws-id (:ws-id latest) :seq (get-in latest [:judgement :seq])
                                      :moved (moved-around then around)}
                               (get-in latest [:judgement :judged-by])
                               (assoc :judged-by (get-in latest [:judgement :judged-by]))
                               (not= (:elements then) (:elements around))
                               (assoc :elements-moved? true))]))))
             (subjects record))))))

(defn ^{:malli/schema [:function
                       [:=> [:cat [:maybe [:vector :map]] :map :map] :map]
                       [:=> [:cat [:maybe [:vector :map]] :map :map :map] :map]]}
  settled
  "The subjects of `record` whose latest judgement at `reading` — `{:code-identity
   :subject-identities}`, what the judge is about to read — confirmed them, as `{id {:ws-id :seq
   :run-id :within-run :judged-by}}`, naming that judgement and, when it carries them, the run that
   made it, the run that one was nested in, and who answered it (what a reading pairing with it has to be `independent?` of).

   A subject is confirmed here when a baseline review or a design decision, on any of `ledgers`,
   named its id in :confirmed and said where it read it (:checked-at), while judging a record nobody
   retracted that carries that subject identically, around the same context, under the same cited
   intent and baseline, at this subject's key — and no judgement at that same content and key has
   found against it since, whether under its id or by quoting it in a finding filed under another,
   nor declared it unchecked or :owed.
   The newest judgement at the key that bears on the subject decides,
   ordered by :at whichever ledger it is on: a finding stands until a later confirmation answers
   it, so a record amended elsewhere in answer to a finding leaves the subject to be confirmed
   again rather than checked for ever. A holding verdict settles nothing by itself; only an id its
   judge says it checked, and where, does.

   ONE such confirmation is a reading, not yet a settlement: a round skips only what is here and not
   in `single-readings`. It is kept as the fold because a confirmation standing at the key is also
   what a new confirmation pairs with.

   Only `record`'s own subjects are candidates, but a role's players are read from `effective` — for
   a design, its model laid over its baseline's, since a role it keeps is not restated and a claim
   about it still rests on its players. `record` itself when omitted."
  ([ledgers record reading] (settled ledgers record reading record))
  ([ledgers record reading effective]
   (into {}
         (keep (fn [[id bearing]]
                 (let [latest (peek bearing)]
                   (when (and latest (not (:breaks? latest)))
                     [id (cond-> {:ws-id (:ws-id latest) :seq (get-in latest [:judgement :seq])}
                           (get-in latest [:judgement :run-id])
                           (assoc :run-id (get-in latest [:judgement :run-id]))
                           (get-in latest [:judgement :within-run])
                           (assoc :within-run (get-in latest [:judgement :within-run]))
                           (get-in latest [:judgement :judged-by])
                           (assoc :judged-by (get-in latest [:judgement :judged-by])))]))))
         (bearings ledgers record reading effective))))

(defn ^{:malli/schema [:function
                       [:=> [:cat [:maybe [:vector :map]] :map :map] [:set :string]]
                       [:=> [:cat [:maybe [:vector :map]] :map :map :map] [:set :string]]]}
  single-readings
  "The ids `settled` names on ONE reading: the confirmation standing at the key is not itself
   preceded, at that key, by another from an `independent?` judge. A subject settles on the second
   consecutive confirmation of the same content at the same key, so these are still put to the
   judge.

   A judge is not deterministic at a byte-identical record — the same one has held and broken one
   claim a round apart on text neither round touched — so a single confirmation is a sample, and
   two from one judge are that judge's sample twice: a claim one judge confirmed in four rounds was
   refuted in the fifth on a fact present from the first. The two readings need not be in one run;
   a finding, an unchecked reading or an owed one between them ends the pair."
  ([ledgers record reading] (single-readings ledgers record reading record))
  ([ledgers record reading effective]
   (into #{}
         (keep (fn [[id bearing]]
                 (let [n      (count bearing)
                       latest (peek bearing)
                       before (when (> n 1) (nth bearing (- n 2)))]
                   (when (and latest (not (:breaks? latest))
                              (or (nil? before) (:breaks? before)
                                  (not (independent? (get-in before [:judgement :judged-by])
                                                     (get-in latest [:judgement :judged-by])))))
                     id))))
         (bearings ledgers record reading effective))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:vector :map]] :map :map :map] :map]}
  owed-readings
  "The subjects of `record` whose latest judgement at `reading` ruled them :owed and said where it
   read that, or left them unchecked as `owed-unchecked` reads it (:unchecked true), over a record
   nobody retracted, as `{id {:ws-id :seq :run-id :within-run :judged-by :first-reading
   :unchecked}}` — `settled`'s row, keyed as `settled` keys it. Never in `settled`: a claim not
   yet true of the tree is put to every judge. It is only what another judge's reading pairs with,
   whichever run made it. :first-reading is true when the reading before it at the key was not one
   it pairs with — an owed ruling, an unchecked one like it or, for an owed ruling, a confirmation —
   by an `independent?` judge, so it is still owed a second."
  [ledgers record reading effective]
  (into {}
        (keep (fn [[id bearing]]
                (let [{:keys [judgement ws-id owed? unchecked?]} (peek bearing)
                      before (when (next bearing) (peek (pop bearing)))]
                  (when owed?
                    [id (cond-> (merge {:ws-id ws-id :seq (:seq judgement)}
                                       (select-keys judgement [:run-id :within-run :judged-by]))
                          unchecked? (assoc :unchecked true)
                          (not (and before
                                    (or (:owed? before) (and (not (:breaks? before)) (not unchecked?)))
                                    (independent? (get-in before [:judgement :judged-by])
                                                  (:judged-by judgement))))
                          (assoc :first-reading true))]))))
        (bearings ledgers record reading effective)))

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]}
  same-subjects?
  "Whether every declared element `judgement` kept an identity for has that identity at `reading`:
   what its subjects rest on did not move, whatever else in the tree did. False when it kept none.
   It says nothing of a subject resting on the whole tree, nor of the checks, so it is no ground
   to take a judgement whole."
  [reading judgement]
  (let [then (:subject-identities judgement)]
    (boolean (and (seq then)
                  (every? (fn [[id was]] (= was (get-in reading [:subject-identities id]))) then)))))

(defn ^{:malli/schema [:=> [:cat :map] [:set :string]]}
  checked-confirmations
  "The ids `judgement` confirmed and said where it read — the only confirmations that count."
  [judgement]
  (into #{} (filter #(checked? judgement %)) (:confirmed judgement)))

(defn- relation
  "What `record` declares of its relation to its baseline: the relation, and the ids its :breaks
   lists (`report/break-id`, so an entry carrying its reason still names it)."
  [record]
  [(get-in record [:baseline :relation])
   (into #{} (map report/break-id) (get-in record [:baseline :breaks]))])

(defn- relation? [finding] (= :relation-honest (:check finding)))

(def cross-mark
  "What opens the id a shape's or an element's cross-ruled clauses are keyed under, before the
   subject's own id (`nido.review.record/clauses-owed`)."
  "across-")

(defn- known-id
  "`id` as one of `known`: itself, or for a cross-ruled id the subject it is keyed under. nil when
   neither is known."
  [known id]
  (some known (cond-> [id]
                (str/starts-with? id cross-mark) (conj (subs id (count cross-mark))))))

(defn- cited-ids
  "The ids of `known` that `finding`'s :cites name as ids: in brackets, by a clause key (`id#n`,
   cross-ruled or not), or opening the cite, alone or before a colon. An id that is only a word of
   a quoted sentence is not a cite of its subject."
  [known finding]
  (into #{}
        (comp (mapcat #(re-seq #"\[([\w-]+)\]|([\w-]+)#\d+|^([\w-]+)(?=:|$)" (str %)))
              (mapcat rest)
              (remove nil?)
              (keep #(known-id known %)))
        (:cites finding)))

(defn ^{:malli/schema [:=> [:cat [:set :string] :map] [:set :string]]}
  named-ids
  "The ids of `known` that `finding` is about: the subject its :claim-id names, cross-ruled or
   not, and those its :cites name (`cited-ids`)."
  [known finding]
  (cond-> (cited-ids known finding)
    (seq (str (:claim-id finding)))
    (into (keep #(known-id known %)) [(str (:claim-id finding))])))

(defn- answers?
  "Whether `judgement`, over `record`, answers `finding` against `id`. A relation-honest finding is
   about where :breaks puts the baseline ids it cites, which no confirmation of the subject it is
   filed under speaks to: it is answered when it cites an id `judgement` ruled on, and every such
   ruling agrees with whether the judged record's :breaks lists that id. Any other finding is
   answered by a confirmation of the id, or an :owed ruling on it, that says where it read it: both
   are a judge's word that the claim is sound."
  [judgement record finding id]
  (if (relation? finding)
    (let [ruled  (into {}
                       (keep #(let [r (keyword (name (:ruling %)))]
                                (when (#{:breaks :stands} r) [(str (:id %)) r])))
                       (:relation-rulings judgement))
          cited  (cited-ids (set (keys ruled)) finding)
          breaks (second (relation record))]
      (boolean (and (seq cited)
                    (every? #(= (contains? breaks %) (= :breaks (ruled %))) cited))))
    (boolean (or (checked? judgement id) (held-owed? judgement id)))))

(defn- restated?
  "Whether `record` differs from `judged` in any subject or in its relation to its baseline. Read of
   the record whole, not of what a finding cites: a repair is often placed in an element the finding
   never named, and a confirmation after it is the repair confirmed, not judges disagreeing."
  [record judged]
  (not= [(subjects record) (relation record)]
        [(subjects judged) (relation judged)]))

(defn ^{:malli/schema [:function
                       [:=> [:cat [:maybe [:vector :map]] [:enum :baseline :design] :map [:maybe :string]] :map]
                       [:=> [:cat [:maybe [:vector :map]] [:enum :baseline :design] :map [:maybe :string] :map] :map]]}
  prior-findings
  "For each subject of `record`, a `kind` (:baseline or :design) of record, the newest finding
   against its id by a judgement of another run than `run-id` over a record of the same kind, on
   any of `ledgers`, at any content or key, that no later judgement of that kind has answered — as
   `{id {:ws-id :seq :finding :restated? :answered?}}`, :restated? true when the record that
   judgement read differs from `record` anywhere (`restated?`). :answered? is true, and
   otherwise absent, where the words read the same but what they are judged against moved: a design
   cites another intent than the one judged, or a person answered after the finding. Which finding
   a person's answer was about is not read, so any later one counts.

   `answers` is the seqs of the person's answers on each ledger, by its :ws-id; none when omitted. A
   seq means something only on its own ledger, so an answer is read on the finding's, and intents
   are compared only for a finding on the first of `ledgers`, the record's own.

   What a confirmation now would overturn. At any key, because a finding at another tree or text is
   still the last word said against the id, and whether the text moved since is exactly what a
   reversal has to answer; from other runs only, because a run's own findings already reached its
   amender and came back as its disputes. Its own confirmations still answer, from any run.

   Keyed on the kind as well as the id because a baseline and its design share ids — a design's
   `shape` is not its baseline's, and a refutation of one confirmed the other into a false
   :overturns. Answered (`answers?`) because a finding a later judge ruled past is not the last
   word any more; shown, it is a reversal the judge is asked to justify a second time."
  ([ledgers kind record run-id] (prior-findings ledgers kind record run-id {}))
  ([ledgers kind record run-id answers]
   (let [now       (subjects record)
         own       (:ws-id (first ledgers))
         answered? (fn [{:keys [ws-id] j :judgement judged :record}]
                     (or (and (= :design kind) (= own ws-id)
                              (get-in record [:intent :seq])
                              (not= (get-in record [:intent :seq]) (get-in judged [:intent :seq])))
                         (some #(> (long %) (long (or (:seq j) 0))) (get answers ws-id))))]
     (reduce (fn [prior {j :judgement :keys [ws-id retracted?] :as m}]
               (if (not= kind (:kind m))
                 prior
                 (let [answered (when-not retracted?
                                  (keep (fn [[id {f :finding}]]
                                          (when (answers? j (:record m) f id) id))
                                        prior))
                       prior    (apply dissoc prior answered)]
                   (if (and run-id (= (str run-id) (:run-id j)))
                     prior
                     (reduce (fn [p f]
                               (let [id (some-> (:claim-id f) str not-empty)]
                                 (if (contains? now id)
                                   (let [moved (restated? record (:record m))]
                                     (assoc p id (cond-> {:ws-id ws-id :seq (:seq j) :finding f
                                                          :restated? moved}
                                                   (and (not moved) (answered? m))
                                                   (assoc :answered? true))))
                                   p)))
                             prior
                             (:findings j))))))
             {}
             (chronological (judged ledgers))))))
