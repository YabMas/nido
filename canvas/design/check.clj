(ns canvas.design.check
  "Self-spec: `nido.design.check` — the seam between nido and fukan."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.project :as project :refer []]
            [fukan.common.typing.malli]))

(Kind DesignConfig
  "How a project's design is laid out and how to ask fukan about it: the code root, the spec
   dirs, the command, an optional scope, and the files that were found.

   Detection is by CONVENTION, not registration — a project is modelled iff its spec dirs hold
   `.clj` files. The canvas is checked into the repo, so its presence in a worktree is already
   the truth about whether that branch has a design."
  [:map [:src :string]
        [:spec-dirs [:vector :string]]
        [:cmd [:vector :string]]
        [:select [:maybe :any]]
        [:load-cmd {:optional true} [:vector :string]]
        [:project {:optional true} :string]
        [:files {:optional true} [:vector :string]]])

(Kind FukanRevision
  "Which fukan answered a check: the root the configured command resolves fukan from, and — where
   that root is a jj workspace or the top of a git checkout — the commit its working copy sits on
   and whether the copy holds edits of its own. `:working-copy` is true when the root is the fukan project's registered
   checkout rather than a pinned workspace. A revision that could not be read says why under
   `:unread` and never changes what the check answered.

   Four alternatives, tagged by `:kind` so each admits only its own fields: `:unread`, a `:root`
   neither jj nor git keeps, a jj `:workspace`, and a git `:checkout`, as a git dependency's
   fetched tree is.

   Recorded because the command names fukan only through the consumer's alias: without it a check
   cannot say which fukan it ran against, and a fukan being worked on changes every check
   silently."
  [:multi {:dispatch :kind}
   [:unread    [:map {:closed true} [:kind [:= :unread]] [:unread :string]]]
   [:root      [:map {:closed true} [:kind [:= :root]] [:root :string]]]
   [:workspace [:map {:closed true} [:kind [:= :workspace]] [:root :string] [:commit :string]
                [:edited :boolean] [:working-copy :boolean]]]
   [:checkout  [:map {:closed true} [:kind [:= :checkout]] [:root :string] [:commit :string]
                [:edited :boolean] [:working-copy :boolean]]]])

(Kind CheckResult
  "What the checker found: a status, the violations behind it, and where the declaration they
   violate is written.

   FOUR statuses, and the fourth is the point. `:unmodelled` is not a failure — most projects
   declare no design, and a seam that reported them as broken would be switched off within a
   week, after which it would not be there for the projects that do. `:undecidable` is not a
   pass: nobody could tell, and a consumer reading it as green waves through exactly the branch
   that broke the checker.

   `:files` is carried rather than looked up again. Every reading that prints a violation has to
   say where the declaration is, and each was asking the seam a second time for a config it had
   already resolved to run the check at all."
  [:map [:status [:enum :unmodelled :satisfied :violated :undecidable]]
        [:violations {:optional true} [:vector :any]]
        [:files {:optional true} [:vector :string]]
        [:error {:optional true} :any]
        [:fukan {:optional true} FukanRevision]])

(Kind DesignDocument
  "What the renderer found: the project's declared design, or why there is none to show.

   THREE statuses where the check has four, and the missing one is `:violated` — rendering a
   declaration asks nothing of the code, so there is nothing for it to disobey.

   `:undecidable` is why this is a record rather than a string. It used to be a nil, which the
   project's absence of a design also produced, so a briefing could not tell a project that
   declares nothing from a render that did not finish — and silently omitted its section on
   exactly the projects whose designs are large enough to be worth reading."
  [:map [:status [:enum :unmodelled :described :undecidable]]
        [:document {:optional true} :string]
        [:error {:optional true} :string]])

(Kind Refusal
  "A violation stated for a terminal: how many rows fired, and the body saying what they are and
   where the declaration they break is written.

   The count is ROWS rather than laws, and having one definition of that is most of why this
   exists — two readings counting differently would report one branch as one problem and as
   forty."
  [:map [:count :int] [:body :string]])

(Kind DesignDiff
  "What a branch changes about the declared design: a status, the change as a unified diff over
   two of fukan's own renderings, and a digest of the one this branch has.

   `:unchanged` and `:unmodelled` are kept apart for the reason every status pair in this
   namespace is: a branch that changed nothing about a declared design and a project that has no
   design to change are not the same answer, and only the first is a fact about the branch.

   The digest names WHAT WAS SHOWN. A design reviewed over a working copy was never carried by a
   revision, so nothing else can identify it afterwards; an approval that quotes the digest is
   citable, and one that does not is a claim about a document nobody can produce again."
  [:map [:status [:enum :unmodelled :unchanged :changed :undecidable]]
        [:diff {:optional true} :string]
        [:digest {:optional true} :string]
        [:error {:optional true} :string]])

(Kind LivenessInputs
  "What a fabric reading reads beside the declaration: the ledger files, the facts files by the
   plane each is put on, and the source paths the code is read from — the whole tree when none
   are named, or only the files a change touches."
  [:map [:ledger [:vector :string]]
        [:facts [:map-of :string [:vector :string]]]
        [:src {:optional true} [:vector :string]]])

(Kind ReadingScope
  "What a reading's code is drawn from: the files a change touches (relative to the tree, deleted
   ones included), the namespaces a design's scope names, the namespaces a held design names
   as code, and where the project's namespaces live when the tree's deps.edn does not say."
  [:map [:changed {:optional true} [:vector :string]]
        [:scope {:optional true} [:vector :string]]
        [:held {:optional true} [:vector :string]]
        [:roots {:optional true} [:vector :string]]])

(Kind LivenessReading
  "The fabric's liveness reading: per claim, live, due or moot and why, what it serves and what it
   reads; the justifications; the flags; the counts; the elements each piece of code realizes; and
   the current digest of every node a ledger record can name, so a record written from this reading
   traces what it read — and, for a node whose digest with its docstring differs, that digest too,
   at which a record traced before docstrings left digests is current all the same.
   `:undecidable` when fukan did not answer, never an empty reading. The
   Design stage adds the design's `:home`, and the review stages `:unruled`: the claims whose truth
   stands on a judgement given with a finding open and not traced at the judge's rule, each with
   the findings that were open then. `:laws` are the fabric's laws the model breaks, or could not
   decide — a reading, never a refusal — and a reading beside main's carries `:laws-of-change`,
   the change's apart from main's."
  [:map [:status [:enum :read :undecidable]]
        [:cause {:optional true} [:enum :timeout :unanswered]]
        [:error {:optional true} :string]
        [:nodes {:optional true} [:vector :map]]
        [:units {:optional true} [:vector :map]]
        [:flags {:optional true} :map]
        [:counts {:optional true} :map]
        [:code? {:optional true} :boolean]
        [:digests {:optional true} [:map-of :string :string]]
        [:digests-with-doc {:optional true} [:map-of :string :string]]
        [:realized {:optional true} [:map-of :string [:vector :string]]]
        [:home {:optional true} [:enum :canvas :facts]]
        [:unruled {:optional true} [:map-of :string [:vector :string]]]
        [:laws {:optional true} [:vector :map]]
        [:laws-of-change {:optional true} :map]
        [:fukan {:optional true} :any]])

(Kind DeclaredElements
  "What the declared design holds, as DATA: each element's canvas identity, name and sort, its
   docstring, the declared elements its slots name, and for one that pairs with code, the namespace
   and source file it pairs with.

   The one reading of the declaration that is neither a document nor a verdict, and still asked of
   FUKAN — nido parses no model to get it. A claim's subjects are resolved against it, a declared
   claim's statement and subjects are read off it, and a claim's code is read through it.
   `:undecidable` when fukan did not answer, never an empty listing — with a `:cause` saying, as
   data, why: `:timeout`, `:load-failure` (a canvas namespace does not load, and the error is that
   namespace's own load error) or `:unanswered`. A caller branches on the cause, never the text."
  [:map [:status [:enum :unmodelled :listed :undecidable]]
        [:cause {:optional true} [:enum :timeout :load-failure :unanswered]]
        [:limit-ms {:optional true} :int]
        [:elements {:optional true} [:vector [:map [:id :string] [:name :string] [:sort :keyword]
                                                   [:declaration :string]
                                                   [:doc {:optional true} :string]
                                                   [:refs {:optional true} [:map-of :keyword [:vector :string]]]
                                                   [:ns {:optional true} :string]
                                                   [:file {:optional true} :string]]]]
        [:error {:optional true} :string]])

(Kind DomainReadings
  "What fukan reads of a project's Lexicon vocabulary from its code, as DATA: the vocabularies and
   their shapes, the domain map, the context map, the footprint, the languages and translators,
   the unread claims, and how much of each vocabulary the code speaks — under `:readings`, as
   fukan printed them, read and never judged by nido.

   `:unmodelled` is a reading too — the code declares no vocabulary, and the keys come back empty
   — while `:undecidable` is not: fukan did not answer, and a `:cause` says why, as data
   (`:timeout`, `:unanswered`). Nothing is reported absent because nothing looked."
  [:map [:status [:enum :read :unmodelled :undecidable]]
        [:readings {:optional true} :map]
        [:cause {:optional true} [:enum :timeout :unanswered]]
        [:error {:optional true} :string]])

(Module design-check
  "Does this worktree's code still stand up the design its project declared?

   Two things it deliberately is NOT. Not a checker — fukan owns what a violation is, and a
   second opinion here would be a second design. And not an opinion about what to DO with one: a
   briefing warns, a landing gate refuses, a review loop hands it to a fixer, which is why a check
   returns a status rather than exiting. What callers depend on is the public vars of
   nido.design.check that its requirers in src/ use.

   Every fukan verb runs as a Job — a :job Enclosure of its own, capped at 8G — wherever it is
   called from; the placement is the Enclosure driver's, and a verb the
   cap kills reads as undecidable.

   Every fukan verb's Job is admitted on a lease of the fukan kind from platform-admission, held
   for its process's life; the wait for that lease is the Job's queue wait, and spends none of its
   budget."
  {:child [DesignConfig FukanRevision CheckResult DesignDocument Refusal DesignDiff DeclaredElements
           LivenessInputs ReadingScope LivenessReading DomainReadings]}
  (Operation design-of
    "A project's design configuration, or nil when it declares none."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string]] [:maybe DesignConfig]]
     :delegates [project/get-project]})
  (Operation spec-dirs
    "Where a project keeps its declaration, whether or not a given tree holds one there —
     `design-of` is what says whether it does."
    {:signature [:=> [:catn [:project-name :project/id]] [:vector :string]]
     :delegates [project/get-project]})
  (Operation fukan-argv
    "The argv that runs one fukan verb through the configured command. Every fukan verb nido starts
     starts through it, the explorer's included, in a :job Enclosure capped at 8G its starter names."
    {:signature [:=> [:catn [:cmd [:sequential :string]] [:worktree :string] [:verb :string]
                            [:flags [:sequential :string]]]
                 [:sequential :string]]})
  (Operation describe
    "The declared design as a document, asked of FUKAN rather than read off disk — fukan is what
     knows which vocabularies were instantiated and which nodes are the project's own.

     `scope` is optional and beats the project's configured default, because the caller with one
     got it from a baseline that read the code and the default was set by someone who had not.

     A render that did not finish answers `:undecidable`, never `:unmodelled`."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string]
                            [:scope [:? [:maybe :any]]]] DesignDocument]
     :delegates [design-of]}
    (Claim a-render-waits-a-minute-for-room
      "describe answers :undecidable, and withdraws the render's Job, where that Job has not been admitted a minute after it was asked for: a session's start, which holds a lease while it renders its briefing, never waits without bound for room only the end of such starts would make."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation fukan-revision
    "Which fukan the configured command resolves in `worktree` — the directory the check runs it
     in — read as a check starts: the root that provides fukan on the command's classpath and the
     revision that root's working copy sits on. Reads and never moves it — the pin is advanced
     only by a person, on purpose."
    {:signature [:=> [:catn [:design DesignConfig] [:worktree :string]] FukanRevision]
     :delegates [project/get-project]}
    (Claim fukan-is-the-root-of-its-cli
      "The root fukan-revision names is the one whose fukan.cli the command's classpath loads,
       whatever namespace the command enters through — a wrapper the worktree holds included; it is
       the root of the command's own main namespace only where no classpath entry provides
       fukan.cli."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation check
    "Run the checker and return what it found — its status, its violations, the files the
     declaration is written in, and which fukan answered. Never an exit code."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string]
                            [:design [:? [:maybe DesignConfig]]]] CheckResult]
     :delegates [design-of fukan-argv fukan-revision]})
  (Operation trace-current?
    "Whether a pair of a record's trace is current in a reading: at the digest it names for the
     node, or at the node's digest with its docstring where that differs — as the fabric reads it."
    {:signature [:=> [:catn [:reading :map]] fn?]})
  (Operation liveness
    "The fabric's liveness reading of the declaration, the code, and a workstream's ledger and
     facts — or why there is none."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string] [:inputs LivenessInputs]]
                 LivenessReading]
     :delegates [design-of fukan-argv fukan-revision]}
    (Claim remembered-by-what-its-files-hold
      "liveness is answered from memory only by a reading of the same command at the same fukan
       commit where each of these held the same bytes: the design's code root, the declaration,
       deps.edn, fukan.edn, the roots fukan.edn adds, each ledger file in order, each facts file on
       its plane, every other path a flag names, and, where the command enters through a namespace
       other than fukan's CLI, the file at that namespace's path from the tree's root — a command
       whose tree holds none there is never answered from memory. The path of a ledger or facts
       file named absolutely is no input, so one written under a new name with the same contents is
       answered from memory too."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation source-dirs
    "The directories of a tree its Clojure namespaces live in: the string entries of the :paths
     its deps.edn declares, else the default design's :src, each without a leading ./ or a
     trailing / and each a directory below the tree's root — never the root, nor one outside it."
    {:signature [:=> [:catn [:tree :string]] [:vector :string]]})
  (Operation reading-src
    "The code a reading extracts, relative to the tree: the source files a change touches that
     still exist, then the files of the scope's and the held design's namespaces, each once, under
     the project's own source roots (given, else its deps.edn :paths). What implementation review's
     base reading extracts, over a tree that holds only the change's files and the spec dirs."
    {:signature [:=> [:catn [:worktree :string] [:scope ReadingScope]] [:vector :string]]})
  (Operation offender-line
    "One offender row as a line, its columns labelled by the law's own variable names — which is
     what makes a four-name row readable instead of leaving the reader to guess which is which."
    {:signature [:=> [:catn [:vars [:maybe [:vector :string]]] [:row [:vector :string]]] :string]})
  (Operation violation-text
    "The findings as text for a human or an agent. Empty when there is nothing to say, so a
     caller can splice it in unconditionally."
    {:signature [:=> [:catn [:result CheckResult]] :string]
     :delegates [offender-line]})
  (Operation unmodelled-line
    "The one sentence every terminal reading says when a project declares no design.

     Said three ways before this existed, and the third arrived with `diff` — which said it
     twice, in the change whose own record had promised not to add a fourth. A sentence three
     readings compose separately is a sentence they can come to disagree about, and the seam is
     the only place that knows what declaring no design MEANS."
    {:signature [:=> [:catn [:project-name :project/id]] :string]})
  (Operation refusal
    "A refusal as both terminal readings state it: the offending-row count, and the body they
     say identically — the offenders, that one of the two sides is wrong, and where the
     declaration is written.

     The body and NOT the exit code. What a violation costs is the caller's decision — a
     briefing warns where a gate refuses — so a seam answering with an exit code would decide
     for both. Each reading keeps its own headline for the same reason: `design:check` answers
     someone who asked, and `land:check` stops someone who did not."
    {:signature [:=> [:catn [:result CheckResult]] Refusal]
     :delegates [violation-text]})
  (Operation diff
    "What this worktree changes about the declared design, against a directory holding the spec
     dirs as they were at some base.

     A DIRECTORY rather than a revision: the seam reads a declaration and never learns how it
     was fetched, so it runs without a repository and is tested without one. The caller holds the
     revision, materializes it with `nido.platform.jj/materialize-spec-dirs!` and hands the
     result down.

     Composed from two renderings and a textual diff. nido gains no opinion about what a design
     IS by doing this: it never parses the model, names no sort, and would diff a vocabulary it
     has never heard of."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string] [:base-dir :string]
                            [:scope [:? [:maybe :any]]]] DesignDiff]
     :delegates [describe]})
  (Operation canvas-statements
    "Every claim canvas forms declare, at any depth, with its owner: the :owner a top-level claim
     writes, or the element whose form a claim is written in — read from the forms' text, no canvas
     namespace loaded."
    {:signature [:=> [:catn [:forms [:sequential :any]]] [:sequential [:tuple :any [:maybe :string]]]]})
  (Operation claim-ids
    "The ids of every claim a tree's canvas declares, by its name — each its namespace and its name —
     read from the files' text."
    {:signature [:=> [:catn [:dir :string] [:spec-dirs [:sequential :string]]] [:map-of :string [:set :string]]]
     :delegates [canvas-statements]})
  (Operation claim-renames
    "The claims a tree declares under another id than a base tree does, by name: moved, old id to
     new — into their owner's form, say."
    {:signature [:=> [:catn [:base-dir :string] [:worktree :string] [:spec-dirs [:sequential :string]]]
                 [:map-of :string :string]]
     :delegates [claim-ids]}
    (Claim rename-needs-one-holder
      "claim-renames pairs an old id with a new one only where exactly one statement holds the
       claim's name in the base tree's canvas and exactly one in the worktree's; a name several
       statements share at either tree infers no move, so retrace never carries one claim's records
       onto another."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation retrace
    "fukan's retrace over ledger files for a tree's canvas: a copy of every record a set of renames
     touches, naming the new ids and the digests now of the nodes relating to what moved — or why
     fukan did not answer. A copy is no new verdict; its id names the record it copies."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string] [:files [:sequential :string]]
                            [:renames [:map-of :string :string]]]
                 :map]
     :delegates [design-of fukan-argv]})
  (Operation claim-text
    "A claim's statement in the form two of them are compared in: whitespace squashed, since where
     a docstring wraps says nothing about what the claim is."
    {:signature [:=> [:catn [:s :any]] :string]})
  (Operation declared-claims
    "The claims a listing declares — nido's Claims and the fabric's statement types — by id, each as
     its statement and the subjects it is about — the
     one reading the landing holds a design's claims to, and the design round compares against
     before a judge reads the record. Empty for a listing that is not `:listed`."
    {:signature [:=> [:catn [:listing DeclaredElements]] [:map-of :string :map]]
     :delegates [claim-text]})
  (Operation readings
    "The heavy readings — check, elements, domain, liveness — this machine ran in the last `days`,
     oldest first, as each was logged when it answered: the project, verb and fukan, whether a
     remembered reading answered it, and for one fukan ran its exit, wall clock, admission wait and
     the phases, queries and held relations its `--stats` reported. The log is the machine's, kept
     for 120 days beside the remembered readings, so one fukan pin can be compared with the next on
     the readings consumers actually ask."
    {:signature [:=> [:catn [:days [:? [:maybe :int]]]] [:vector :map]]})
  (Operation domain
    "The project's Lexicon readings as fukan answers them for the code in a tree — a vocabulary
     declared, none, or why fukan did not answer. A heavy reading like the check: the gate admits it,
     and an identical earlier reading answers it. Reads; never judges."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string]] DomainReadings]
     :delegates [fukan-argv fukan-revision]})
  (Operation elements
    "The declared elements and their code correspondents, as fukan lists them for this worktree.
     A reading, like the rest: an element the declaration holds is listed whether or not its code
     exists, and one that pairs with nothing carries no namespace rather than a guessed one.

     A listing refused because a canvas namespace does not load is traced to the namespace that
     broke, by requiring the `changed` canvas files a caller names, then the one fukan named, on
     their own — fukan's own error names whichever namespace required the broken one first."
    {:signature [:=> [:catn [:project-name :project/id] [:worktree :string]
                            [:changed [:? [:maybe [:vector :string]]]]] DeclaredElements]
     :delegates [design-of]}))
