(ns canvas.review.settled
  "Self-spec: `nido.review.settled` — which subjects of a record a round need not ask its judge
   to check, and what they were checked against."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.fork :as fork]
            [canvas.coordinator.record.generation :as generation]
            [canvas.coordinator.record.state :refer [Path WorkstreamId]]
            [canvas.design.check :refer [DeclaredElements]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module review-settled
  "What a round already knows about a subject, keyed by its CONTENT and what it was judged against
   — the record-side counterpart of `review-cache`, derived rather than stored.

   A subject is settled when a baseline review or a design decision named its id in `:confirmed`,
   with where it was read in `:checked-at`, while judging a record whose subject with that id is
   byte-identical — beside the same entries for the elements it is about, the same other claims
   about them, and the same cited intent and baseline — at this subject's key; when
   no judgement at that same content and key has found against it since that confirmation — under
   its id, or by quoting it in the :cites of a finding filed under another; and
   when the record the confirming judgement judged is not retracted. A finding stands until a later
   confirmation at the same key answers it, so a record amended elsewhere in answer to a finding
   leaves the subject confirmable rather than checked for ever. The id alone is never the key: an id
   confirmed and then amended is a subject nobody has checked.

   The key is what the subject rests on. A claim or element of a model, in a project that declares
   a design, rests on the declared elements it names — each one's declaration and the code its
   module pairs with — so a change elsewhere in the tree leaves it settled. Everything else, and
   every subject in a project that declares no design, rests on the whole tree.

   One confirmation is a reading, not a settlement: a round skips a subject only on its second
   consecutive confirmation at the same content and key. A judge is not deterministic at an
   unchanged record, so the first is a sample; the two need not be in one run, and a finding
   between them ends the pair.

   Confirmations count from the workstream's own ledger, from the parent ledger its :fork entry
   cites, and from the child ledger a merged design's :merges cites.

   Nothing here is stored. What it reads are observations only a judge can make — the ids it
   checked, and the tree and element identities it read — and they are on the judgement. So a
   ledger that cannot be read, or a reading that yields no identity, settles nothing."
  (Operation tree-reading
    "The identity of the tree at `cwd` — in a jj repository the tree jj lists, every path with the
     content id of what it holds; in a plain git repository the tree git would commit from the
     working copy, ignored files left out — or, when neither can be read in full, why not: the step
     that failed with its exit and stderr. Moves when any content, path, symlink or executable bit
     in the tree moves; a description edit, or a rebase that leaves the tree as it was, does not
     move it. Read as a judge launches and again as it returns, and the tree is not frozen between
     the two readings. A jj copy refused as stale is identified by its files on disk, with jj's
     refusal under :stale, and that identity is marked as read from disk: it hashes the same tree
     differently from jj's listing."
    {:signature [:=> [:catn [:cwd Path]] [:map [:identity {:optional true} :string]
                                         [:unreadable {:optional true} :string]
                                         [:stale {:optional true} :string]]]})
  (Operation read-from-disk?
    "Whether an identity was read from a stale jj copy's files rather than listed by jj — the two
     are not comparable, so an equal tree read once each way must not read as moved."
    {:signature [:=> [:catn [:identity [:maybe :string]]] :boolean]})
  (Operation code-identity
    "The tree-reading's identity, or nil when the tree could not be read."
    {:signature [:=> [:catn [:cwd Path]] [:maybe :string]]})
  (Operation moved-paths
    "The paths whose content differs between two identities this process read, or nil when either
     listing is no longer held — an unknown, never an empty move."
    {:signature [:=> [:catn [:before [:maybe :string]] [:after [:maybe :string]]]
                 [:maybe [:vector :string]]]})
  (Operation subject-identities
    "Each declared element's identity at a worktree, by id, from the element listing: its
     declaration digests and the content of the file its module pairs with — for a stratum, of the
     files of the modules providing it. Nil when the listing is not listed — a project that declares
     no design has no element to identify."
    {:signature [:=> [:catn [:listing DeclaredElements] [:worktree Path]]
                 [:maybe [:map-of :string :string]]]})
  (Operation subjects
    "Every subject a baseline or design carries, by id — claims, modules, health observations, or
     in the shared model its claims and elements, and the whole-record fields named by their field
     names. Pure."
    {:signature [:=> [:catn [:record :map]] :map]})
  (Operation names?
    "Whether a finding is about subject `id`: filed under it, or quoting it `[id]` in a cites line.
     The one reading of which subjects a finding names, shared by settling and by a re-survey's
     refutations, so a subject a finding unsettles is one a re-survey re-reads. Pure."
    {:signature [:=> [:catn [:finding :map] [:id :string]] :boolean]})
  (Operation nothing-to-check?
    "Whether a subject carries nothing a judge could check — every part of it an element stating no
     more than its id and sort — and so is never owed a ruling. Pure."
    {:signature [:=> [:catn [:content [:vector :any]]] :boolean]})
  (Operation rested-on
    "Every declared element some subject of a record rests on, a role's players read from the
     effective record — the only element identities a judgement over that record keeps. Pure."
    {:signature [:=> [:catn [:record :map] [:effective :map]] [:set :string]]
     :delegates [subjects]})
  (Operation grounds
    "Every declared element the named subjects of a record rest on, a role's players read from the
     effective record — or nil when any of them rests on the whole tree or is no subject of it.
     Pure."
    {:signature [:=> [:catn [:record :map] [:effective :map] [:ids [:sequential :string]]]
                 [:maybe [:set :string]]]
     :delegates [subjects]})
  (Operation held-identities
    "Of the element identities read as a judge launched, those a worktree still reads as it
     returned, given the paths that moved between — nil when what moved is unknown, or a moved path
     lies under a declaration directory, which can move any element."
    {:signature [:=> [:catn [:identities [:maybe [:map-of :string :string]]] [:listing [:maybe :map]]
                        [:worktree Path] [:moved [:maybe [:vector :string]]]
                        [:decl-dirs [:sequential :string]]]
                 [:maybe [:map-of :string :string]]]
     :delegates [subject-identities]})
  (Operation ledger
    "One workstream's reviews and decisions, the baselines and designs they judged, and its
     retractions, as `settled` reads them, within the current generation's span record-generation
     gives — or nil when any entry of those kinds in the span cannot be read, since the judgement or
     retraction nobody can parse could be the one that unsettles a subject."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] [:maybe :map]]
     :delegates [generation/current-span]})
  (Operation ledgers
    "Every ledger a round over a record may find its subjects settled on — its own workstream's,
     its fork parent's unless the workstream has re-cut, and the child a merged design cites — or
     nil when any of them cannot be read."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:record :map]]
                 [:maybe [:vector :map]]]
     :delegates [ledger fork/lineage generation/current]})
  (Operation settled
    "The subjects of a record settled at a reading — the code identity and the element identities a
     judge is about to read — each with the workstream and seq of the judgement that settled it.
     Pure: the ledgers are handed in, and nil ledgers or a reading with no identity settle nothing.
     Only the record's own subjects are candidates; a role's players are read from the effective
     record when one is given — a design's model laid over its baseline's — and the record's when not.
     Names every subject whose latest judgement at the key confirmed it; those on one reading are
     `single-readings`, and a round still asks them."
    {:signature [:function
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]] :map]
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]
                       [:effective :map]] :map]]
     :delegates [subjects]})
  (Operation single-readings
    "The subjects `settled` names on one reading: the confirmation standing at the key is not
     itself preceded there by another from an independent judge. Still put to the judge; the next
     confirmation by another judge settles them. Pure."
    {:signature [:function
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]]
                  [:set :string]]
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]
                       [:effective :map]] [:set :string]]]
     :delegates [subjects]})
  (Operation owed-readings
    "The subjects whose latest judgement at the key `settled` uses ruled them owed, with where that
     was read, or left a design's claim unchecked as `owed-unchecked` reads it, over a record nobody
     retracted — each marked when it is still a first reading. Never
     settled: always put to the judge, and only what an independent judge's reading, in this run or
     a later one, pairs with. Pure."
    {:signature [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]
                      [:effective :map]] :map]
     :delegates [subjects]})
  (Operation same-subjects?
    "Whether every element identity a judgement kept is the same at a reading, so its first
     readings may still be paired though the tree around them moved. No ground to take the
     judgement whole: its checks read the whole tree. Pure."
    {:signature [:=> [:catn [:reading :map] [:judgement :map]] :boolean]})
  (Operation knock-ons
    "The subjects a round asks again only because an amendment moved what sits around them: the
     newest judgement at their content and key confirmed them beside another context — naming that
     confirmation and the sibling claims and element entries that moved. Pure."
    {:signature [:function
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]] :map]
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:record :map] [:reading :map]
                       [:effective :map]] :map]]
     :delegates [subjects]})
  (Operation independent?
    "Whether a second reading was asked of another reviewer than the one that answered the first —
     a second sample, not one judge asked twice. False when either judge is unknown. Pure."
    {:signature [:=> [:catn [:earlier [:maybe :map]] [:later [:maybe :map]]] :boolean]})
  (Operation named-ids
    "The ids of a known set that a finding is about: the subject its claim id names, a cross-ruled
     id read as the subject it is keyed under, and those its cites name. Pure."
    {:signature [:=> [:catn [:known [:set :string]] [:finding :map]] [:set :string]]})
  (Operation checked-confirmations
    "The ids a judgement confirmed and said where it read — the only confirmations that count.
     Pure."
    {:signature [:=> [:catn [:judgement :map]] [:set :string]]})
  (Operation owed-unchecked
    "The ids a design decision left unchecked for a reason and not because a tool failed — of a
     design, what only the built change can show, which an owed ruling says too, so such a reading
     pairs with an independent owed one or one like it, never with a confirmation. Pure."
    {:signature [:=> [:catn [:unchecked [:maybe [:sequential :any]]]] [:set :string]]})
  (Operation prior-findings
    "For each subject of a record of one kind, baseline or design, the newest finding against its
     id by a judgement of another run over a record of the same kind, at any content or key, that
     no later judgement of that kind has answered — with the judgement that made it, whether what
     it found against, its cited subjects included, was restated since, and, where it was not,
     whether its intent was or a person answered after it — what confirming it now would overturn.
     Pure."
    {:signature [:function
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:kind [:enum :baseline :design]]
                       [:record :map] [:run-id [:maybe :string]]] :map]
                 [:=> [:catn [:ledgers [:maybe [:vector :map]]] [:kind [:enum :baseline :design]]
                       [:record :map] [:run-id [:maybe :string]] [:answers :map]] :map]]
     :delegates [subjects]}))
