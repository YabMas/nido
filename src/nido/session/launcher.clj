(ns nido.session.launcher
  "Per-session artifacts written into the user-cd-able session home:

     ~/.nido/sessions/<project>/<session>/.mcp.json
     ~/.nido/sessions/<project>/<session>/CLAUDE.md
     ~/.nido/sessions/<project>/<session>/AGENTS.md
     ~/.nido/sessions/<project>/<session>/worktree -> <wt-path>
     ~/.nido/sessions/<project>/<session>/.claude  -> worktree/.claude

   Populated on session:up, removed on session:destroy. What a briefing says of a session's
   services — its REPL's host and port, its app's URL, every export of its project's services —
   is what its container's latest up recorded in its state directory
   (`nido.session.container/read-services`); a session that is down is briefed with none."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [nido.design.check :as design]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.enclosure.container :as container]
   [nido.platform.io :as io]
   [nido.session.agent-guidance :as agent-guidance]
   [nido.session.commit-gate :as commit-gate]
   [nido.session.container :as csession]
   [nido.session.links :as links]
   [nido.session.profiles :as profiles]
   [nido.session.run-link :as run-link]
   [nido.session.state :as state]))

(defn- clutch-env
  "The environment assignments, as a shell prefix, that pin a command to the clutch this session
   belongs to — the one this launcher runs in — whatever NIDO_HOME the agent's own environment
   holds: an agent started from a shell of another clutch would otherwise run nido's verbs, and
   nido's hooks, against that clutch's home."
  []
  (clutch/shell-env (clutch/child-env)))

(defn- nido-task
  "The shell command that runs nido's bb task `task` from wherever a session stands, against the
   session's clutch: its working copy carries the project's bb.edn, or none, so the command names
   nido's own."
  [task]
  (str (clutch-env) "bb --config '" (fs/path (core/nido-source-dir) "bb.edn") "' " task))

(defn- render-nido-commands
  "`text`, a project's briefing, with each `{{nido}}` in it the command that runs a nido bb task
   against the session's clutch (`nido-task`), so the commands a briefing gives run against the
   session's clutch as the launcher's own do."
  [text]
  (str/replace text "{{nido}}" (str/trimr (nido-task ""))))

(defn- read-profile-for-session
  "Return the resolved profile the session `session-name` was brought up with. nil if absent
   (e.g. legacy sessions predating this feature)."
  [project-name session-name]
  (state/read-session-profile project-name session-name))

(defn- jj-source-repo?
  "True if `dir` is a jj-colocated source repo. The source's `.jj/repo`
   is a directory (the actual jj data); a workspace's `.jj/repo` is a
   pointer file. Mirrors nido.session.lifecycle/jj-source-repo? — kept
   private here to avoid a require cycle (lifecycle already pulls in
   launcher)."
  [dir]
  (fs/directory? (str (fs/path dir ".jj" "repo"))))

(defn- jj-workspace?
  "True if `wt-path` is a jj workspace (has any `.jj/` shape inside)."
  [wt-path]
  (fs/exists? (str (fs/path wt-path ".jj"))))

(defn- project-source-dir
  "Look up a project's source directory from the registry. Returns nil
   when the project isn't registered (rare — usually means a hand-edited
   projects.edn) so callers can fall through to a sensible default."
  [project-name]
  (some-> (config/read-projects)
          (get project-name)
          :directory))

(defn- vcs-mode
  "Where do edits land for this session? Resolved from filesystem state:

     :jj-workspace          — worktree has its own .jj/ (jj workspace add).
                              Edits in `worktree` are tracked by jj there.
     :jj-source-git-worktree — source repo is jj-colocated but this session
                              uses a legacy git worktree (no .jj/ inside).
                              jj's working copy is the *source* dir; the
                              worktree is invisible to jj.
     :plain-git             — plain-git source + git worktree. Edits in
                              `worktree` are tracked by git there.

   `source-dir` may be nil when the project's directory cannot be resolved
   from the registry; fall back to :plain-git in that case so the briefing
   stays useful even if the project entry was hand-edited."
  [worktree source-dir]
  (cond
    (jj-workspace? worktree)              :jj-workspace
    (and source-dir
         (jj-source-repo? source-dir))    :jj-source-git-worktree
    :else                                 :plain-git))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  mcp-path [project-name session-name]
  (str (fs/path (state/session-home-dir project-name session-name) ".mcp.json")))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  claude-md-path [project-name session-name]
  (str (fs/path (state/session-home-dir project-name session-name) "CLAUDE.md")))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  agents-md-path [project-name session-name]
  (str (fs/path (state/session-home-dir project-name session-name) "AGENTS.md")))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  worktree-link [project-name session-name]
  (str (fs/path (state/session-home-dir project-name session-name) "worktree")))

(defn- database-exports
  "The project services `services` (a session's services record) exports a database copy of —
   each whose exports name its :host, :port, :db and :user — as {name {:host :port :db :user
   :password}}, in name order. nido knows no service by name: a copy is recognised by what its
   declaration exports."
  [services]
  (let [by-svc (reduce-kv (fn [m k v]
                            (let [[_ svc export] (re-matches #"services\.([^.]+)\.(.+)" (str k))]
                              (cond-> m svc (assoc-in [svc (keyword export)] v))))
                          (sorted-map) (:exports services))]
    (into (sorted-map) (filter (fn [[_ e]] (every? e [:host :port :db :user]))) by-svc)))

(defn- postgres-servers
  "This session's postgres MCP entries, keyed for merging: one for each database copy its project
   services export (`database-exports`), the first named `postgres`, any other `postgres-<name>`,
   each at the session's own copy by its exports. nil when it reaches none."
  [services]
  (not-empty
   (into {}
         (map-indexed
          (fn [i [svc {:keys [host port db user password]}]]
            [(keyword (if (zero? i) "postgres" (str "postgres-" svc)))
             (let [url (str "postgresql://" user (when password (str ":" password)) "@" host ":" port "/" db)]
               (merge {:type "stdio" :env {}}
                      ;; the runtime's image carries the server, pinned (resources/runtime/Dockerfile)
                      (if (container/runtime?)
                        {:command "mcp-server-postgres" :args [url]}
                        {:command "npx" :args ["-y" "@modelcontextprotocol/server-postgres" url]})))]))
         (database-exports services))))

(defn- repo-mcp-servers
  "MCP servers the project repo commits in `<worktree>/.mcp.json`. Read
   best-effort: a missing or malformed file yields no servers rather than
   failing session:up over a file nido doesn't own. `postgres` is dropped —
   the repo's entry points at a database of its own, and this session synthesises its own."
  [worktree]
  (when worktree
    (let [path (str (fs/path worktree ".mcp.json"))]
      (try
        (-> (io/read-json path) :mcpServers (dissoc :postgres))
        (catch Exception e
          (core/log-step (str "warning: unreadable " path " — its MCP servers "
                              "are omitted from this session: " (ex-message e)))
          nil)))))

(defn- registry-mcp-servers
  "MCP servers declared for a project in projects.edn under `:mcp-servers`.
   The home for servers that can't live in the project repo — host-local
   tooling, or anything whose config would pollute an unrelated branch."
  [project-name]
  (some-> (config/read-projects)
          (get project-name)
          :mcp-servers))

(defn- mcp-config
  "Compose the session's MCP config. Three layers, later wins:

     1. servers the project repo commits in `<worktree>/.mcp.json`
     2. servers projects.edn declares for the project (`:mcp-servers`)
     3. postgres, synthesised against this session's own database copy

   Returns nil when no layer contributed a server, so callers can skip the
   write entirely. Claude Code resolves MCP servers per-cwd, and a nido
   session home is a cwd the user never registered anything against — so
   whatever a session should see has to be written here."
  [project-name worktree services]
  (let [servers (merge (repo-mcp-servers worktree)
                       (registry-mcp-servers project-name)
                       (postgres-servers services))]
    (when (seq servers)
      {:mcpServers servers})))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :Path]}
  session-mcp-path
  "Path to a session's rendered MCP config, a launch input passed as
   `--mcp-config`. Keyed by the session. Outside the state dir, which reclaim removes."
  [project-name session-name]
  (str (fs/path (core/nido-home) "session-mcp"
                (str (state/session-key project-name session-name) ".json"))))

(defn- put-mcp!
  "Make the MCP config at `path` say `doc`, the current `mcp-config`: written when it names a
   server, removed when it names none, so a config from an earlier runtime never outlives it.
   Every MCP artifact a session is launched with is written through here. Returns the path when
   written, else nil."
  [path doc]
  (if doc
    (do (fs/create-dirs (fs/parent path))
        (io/write-json! path doc)
        path)
    (do (fs/delete-if-exists path)
        nil)))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:maybe :Path] [:maybe :map]] [:maybe :Path]]}
  write-session-mcp!
  "Render the session's MCP config over its services record `services` and write it to
   `session-mcp-path` as a launch input — or remove it when no server is configured. Returns the
   path, or nil when no server is configured."
  [project-name session-name worktree services]
  (put-mcp! (session-mcp-path project-name session-name)
            (mcp-config project-name worktree services)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] [:maybe :map]]}
  session-services
  "The services record session `session-name` of `project-name`'s latest up wrote
   (`nido.session.container/read-services`) into the session's own state directory — keyed by the
   session, whatever runtime it is on, as `up` writes it — or nil where it is not up."
  [project-name session-name]
  (when (and project-name session-name)
    (csession/read-services (str (state/instance-state-dir (state/session-key project-name session-name))))))

(defn- render-services
  "The lines a briefing gives of a session's services record: its app's URL, its REPL's host and
   port, and every export of its project's services, each by its template name."
  [{:keys [app repl exports]} app-url]
  (str
   (when-let [u (or app-url (:url app))] (str "- app: " u "\n"))
   (when repl (str "- nrepl: " (:host repl) ":" (:port repl) "\n"))
   (apply str (for [[k v] exports] (str "- " k ": " v "\n")))))

(defn- repl-note
  "How a reader reaches the session's REPL from wherever it stands: by its host on the clutch's
   network, which a Job of the session — a unit's turn — and the session's own shell both reach."
  [{:keys [host port]}]
  (str "### The REPL\n\n"
       "The session's nREPL runs in its container, `" host "`, on port " port ". Every\n"
       "container of the clutch reaches it there — this session's shell and a Job working in its\n"
       "worktree alike: `clj-nrepl-eval --host " host " -p " port " '<form>'`. Reload what you\n"
       "changed and exercise it there rather than starting a JVM of your own.\n\n"))

(defn- render-link-line
  "One bullet for a link: '- <url>' or '- <url> — <title>'."
  [{:keys [url title]}]
  (if (seq title)
    (str "- " url " — " title)
    (str "- " url)))

(defn- render-links-section
  "Render '## Relevant links' grouped by type. Returns nil when no links
   are present so the section is omitted entirely."
  [link-entries]
  (when (seq link-entries)
    (let [groups (links/group-by-type link-entries)]
      (str "## Relevant links\n"
           "\n"
           (->> groups
                (map (fn [[t ls]]
                       (str "**" (links/display-labels t (name t)) "**\n"
                            (str/join "\n" (map render-link-line ls))
                            "\n")))
                (str/join "\n"))
           "\n"))))

(defn- add-link-instructions
  "The briefing section on tracking links. A function, not a value: its commands name the clutch,
   which is resolved when a briefing is rendered, never when this namespace loads."
  []
  (str "## Tracking session links\n"
       "\n"
       "When the user introduces a notion ticket, GitHub PR, slack thread,\n"
       "or any other context-worth URL during this session — or when you\n"
       "yourself create one (open a PR, file an issue, etc.) — persist it\n"
       "immediately so future sessions inherit it. **Do not ask permission**;\n"
       "adding relevant links is mandatory, not a suggestion. Run:\n"
       "\n"
       "    " (nido-task "nido:session:link:add") " :type <kw> :url <url> [:title \"...\"]\n"
       "\n"
       "Types: `:notion-ticket` `:pr` `:gh-issue` `:slack-thread` `:other`.\n"
       "Project + session resolve from the worktree. To remove:\n"
       "`" (nido-task "nido:session:link:remove") " :url <url>`. To inspect:\n"
       "`" (nido-task "nido:session:link:list") "`. Existing entries are listed under\n"
       "\"Relevant links\" above (when any).\n"))

(def ^:private shipping-doctrine-instructions
  (str "## Shipping doctrine\n"
       "\n"
       "Throughput here means **change landed per unit of reviewer attention**,\n"
       "at constant-or-rising trust. Agents make code cheap; verified\n"
       "comprehension is the bottleneck.\n"
       "\n"
       "That goal decides what leaves the branch and what waits for a deploy.\n"
       "It does NOT decide how a change is layered. Sized to what a reviewer\n"
       "can hold, every split looks like a gain — a smaller piece is always\n"
       "easier to hold — and the stack fills with layers too small to mean\n"
       "anything. A change is layered the way its code is built: by level of\n"
       "abstraction (see *Vertical*).\n"
       "\n"
       "**One batch = one claim.** Every batch asserts exactly one thing a\n"
       "reviewer can accept or reject, and ships the evidence for that claim\n"
       "(tests, a Verify list). \"Trust me\" spends the very resource this exists\n"
       "to conserve.\n"
       "\n"
       "### The frame both axes cut against\n"
       "\n"
       "Before either cut, say what is already there, then what the change is\n"
       "**for**. A finding is only meaningful relative to an intent: with none\n"
       "stated, \"this is wrong\" and \"this is not what we decided\" are\n"
       "indistinguishable, and every reviewer re-derives a different design from\n"
       "the diff.\n"
       "\n"
       "- **Baseline before you decide.** One `:baseline` record per workstream,\n"
       "  written BEFORE the design and independent of it: the area, what bounds\n"
       "  it, the properties the code already relies on, and where it already\n"
       "  admits extension. Every field must be fillable without knowing the\n"
       "  change — an inference made by someone who already knows the fix is bent\n"
       "  toward the fix. Nothing verifies it before the design: write the design\n"
       "  next. The design round checks, against the code, the survey claims the\n"
       "  design rests on, re-surveys only a claim it refutes, and the landing waits\n"
       "  on premises those rounds confirmed. See `/design` §4.\n"
       "- **Judge the work against it.** A defect that violates a load-bearing\n"
       "  property is an implementation defect; one that honours every one of\n"
       "  them and is still wrong indicts the design. A feature landing on an\n"
       "  existing extension point extends the design; one that does not is\n"
       "  asking the core to move. Same bit, derived not guessed, for a bug and\n"
       "  a feature alike.\n"
       "- **One design record per workstream**, in the ledger — shape, invariants,\n"
       "  what was rejected and why, the strata it touches, and `:baseline`\n"
       "  declaring how the change stands to what was there (`:within`,\n"
       "  `:extends`, `:revisit` — and `:revisit` must name what it breaks).\n"
       "  Claims about structure, never a step list. See `/design`.\n"
       "- **The invariants are the yardstick.** They are what review checks\n"
       "  findings against and what `/spin-out`'s veto is run from. A design that\n"
       "  names none is unfalsifiable. On a PHASED record each also says when it\n"
       "  holds — `:always` at every phase boundary, or `:on-completion` — because\n"
       "  a plan makes intermediate states that are wrong on purpose.\n"
       "- **Declare the relation to the project stance** — conforms, extends, or\n"
       "  challenges. Silently challenging it is how architecture erodes with no\n"
       "  single change looking wrong.\n"
       "- **Cite the right layer.** The stance frames and cannot be violated by a\n"
       "  line; the review lanes and `docs/reference/` are what a diff can break.\n"
       "- **Amend a design that turns out wrong**, superseding and citing the old\n"
       "  record. Never quietly patch around it. A finding that shows the\n"
       "  BASELINE was wrong is a different failure — the design may be sound on\n"
       "  a bad premise, and the remedy is to re-survey, not to supersede.\n"
       "\n"
       "Work is then decomposed along three axes, and every unit lands in one of\n"
       "five destinations:\n"
       "\n"
       "| The unit is | Destination |\n"
       "|---|---|\n"
       "| same story, same claim | **this layer** |\n"
       "| same story, a different claim | **another layer** — vertical, `/stack` |\n"
       "| same story, a claim that needs the previous one **live** first | **another phase** — temporal, `/phase` |\n"
       "| a different story | **spun out** — horizontal, `/spin-out` |\n"
       "| a different story you will not do | **declined** — say so in the brief |\n"
       "\n"
       "Nothing is lost and nothing is smuggled: an observation either lands, is\n"
       "routed with a ref, or is explicitly declined.\n"
       "\n"
       "### The words, and which boundaries survive a landing\n"
       "\n"
       "A layer is a DEVELOPMENT-TIME device. `/land` collapses the reviewed\n"
       "stack into one commit before it merges, so no layer boundary is ever a\n"
       "merge boundary and no layer survives in the history. The levels it\n"
       "read survive, because they are in the code; the cut does not. One rule\n"
       "falls out, and the table below is that rule applied:\n"
       "\n"
       "> **A word that names something which dies at land time may never be the\n"
       "> word for something that survives it.**\n"
       "\n"
       "| word | what it names | survives landing |\n"
       "|---|---|---|\n"
       "| **boundary** | a module or interface boundary in the software — a hidden decision, in Parnas's sense | yes |\n"
       "| **seam** | a change's own deliberate incompleteness, declared in `:seams` with what closes it | yes, until its closure lands |\n"
       "| **stratum** | a level of the code: the modules providing a vocabulary the levels above are written in — declared in `canvas/`, named by a design's `:strata` | yes |\n"
       "| **cut** | how one change is divided into layers — what `/stack` draws from the design's strata | **no** — collapsed at `/land` |\n"
       "| **phase** | a landing boundary: the running system has to live in this state | yes — it is a deploy |\n"
       "| **injection seam** | a place a test may substitute behaviour without editing in place — Feathers's sense | yes |\n"
       "\n"
       "The last row is named because it is the commonest use of the word in\n"
       "this codebase and it is NOT the first: `:seams` on a design record and a\n"
       "redef point in a namespace are different things that happen to share a\n"
       "noun. Both survive a landing, so neither breaks the rule — say which you\n"
       "mean when the sentence does not make it obvious, and never let a third\n"
       "sense in.\n"
       "\n"
       "**Re-cutting buys nothing durable.** The code lands whole whichever way\n"
       "it was cut, so a cut that misreads the levels costs only the reading it\n"
       "was drawn for. A layering observation has to name something that is\n"
       "not packaging: a claim that is untrue, work no reviewer held, a layer\n"
       "that would not stand up at its own tip. \"It would read better cut\n"
       "elsewhere\" is not a finding, and is never worth a round.\n"
       "\n"
       "**So a concern about the cut, alone, never blocks.** Not a design round,\n"
       "not a code review. Say it, carry it, and let the work proceed — the\n"
       "layers are gone before anything lands, and a cut nobody re-litigated is\n"
       "not a defect the merged history can inherit.\n"
       "\n"
       "### Vertical — layers within one story\n"
       "\n"
       "The design names the **strata** a change touches — the levels of the\n"
       "code, in stratified design's sense (Abelson & Sussman): each built\n"
       "from what the level below provides, each providing what the level\n"
       "above is written in. Strata survive the landing; the cut does not, so\n"
       "the design states no cut. `/stack` draws it at stack time: **by default\n"
       "one layer per stratum the change writes in, floor first**, plus the\n"
       "three boundaries below that are not levels. Each layer is a\n"
       "**level of abstraction** read off those strata, never a new claim\n"
       "about the code.\n"
       "\n"
       "- **The level test.** Name what this layer provides — a function, a\n"
       "  type, a schema, a protocol — that the layer above uses by its\n"
       "  interface, without reading its body. Nothing to name, no boundary. A\n"
       "  layer that only forwards what the layer below already accepts, or\n"
       "  renames on the way through, provides nothing: fold it into the layer\n"
       "  it serves.\n"
       "- **The code has the levels; the cut reads them.** A change written at\n"
       "  one level is one layer however large it is. A level is not a pipeline\n"
       "  stage — parse, transform, persist over one representation is one\n"
       "  level. A boundary the code does not have is a design change: build it\n"
       "  in the code, never only in the packaging. Cut against the CODE, never\n"
       "  against the call chain you expect to find.\n"
       "- **The test does not ratchet.** \"Could this be separated?\" is more\n"
       "  true after every split. Split a level in two and one half provides\n"
       "  nothing the other is written in, which fails the test.\n"
       "- **Three boundaries are worth drawing although they are not levels,\n"
       "  and only three.** *Introduce, then remove* — removing what a new\n"
       "  abstraction replaces is its own layer, always on top.\n"
       "  *Refactor before change* — a behaviour-preserving restructure sits\n"
       "  below the change it makes easy. *Mechanical sweep apart* — one\n"
       "  uniform transformation with no special cases stays out of any layer\n"
       "  carrying judgment. Size, review mode and which specialist reads it\n"
       "  split nothing.\n"
       "- **Order by dependency.** It falls out of the test: if code in layer A\n"
       "  depends on layer B, B is in the same layer or lower.\n"
       "- **One bookmark per layer**, named `<session>--<slug>`. Double dash,\n"
       "  content-named, never numbered. Never push the session bookmark.\n"
       "- **Every layer commit carries a `Layer:` trailer** — exactly one of\n"
       "  `mechanical`, `structural`, `behavioral`, the strongest thing the\n"
       "  layer does — plus a review brief (Claims / Verify / Lane / Out of\n"
       "  scope). A level's claim is what it provides.\n"
       "- **One-sentence PR titles, no \"and\".** A title that needs \"and\"\n"
       "  names a layer's parts; name what it provides. If there is no one\n"
       "  thing, it is two layers.\n"
       "- **Don't stack a change with one level.** Ship one plain PR — and a\n"
       "  change under ~200 lines is one PR even when it has two.\n"
       "- **When a layer resists on contact, suspect the cut.** Collapsing one\n"
       "  boundary while executing is a local fix. Collapsing a second is a\n"
       "  finding about the decomposition — amend the design record then, not at\n"
       "  the end.\n"
       "- **How a batch LANDS is project-specific, and this section assumes the\n"
       "  most common answer** — a PR per layer. Some projects land by fast-\n"
       "  forwarding `main` locally and pushing, with no PR at all. **Read\n"
       "  `worktree/CLAUDE.md` before you land anything**; where it and this\n"
       "  section disagree, it wins. The decomposition above holds either way —\n"
       "  a layer is then a commit rather than a PR, and its brief goes in the\n"
       "  commit message, where it matters more rather than less: it is the only\n"
       "  artifact a later reader gets.\n"
       "\n"
       "### Temporal — what lands later, in production\n"
       "\n"
       "- **The boundary test is one question: must the system RUN in this\n"
       "  state?** No — it is a layer, and the merge dissolves the boundary\n"
       "  anyway. Yes — it is a phase, and the boundary is a deploy.\n"
       "- **Independent correctness is not independent deployability.** Green\n"
       "  tests at every layer is a fact about CI; habitable at every phase is a\n"
       "  fact about production. A stack lands in one merge; a phase does not.\n"
       "- **A stack lands in one merge only because someone collapses it.** A\n"
       "  merge queue merges its entries ONE AT A TIME, so a stack enqueued as n\n"
       "  PRs lands in pieces the moment anything fails mid-arc, and every layer\n"
       "  boundary becomes a deploy boundary. `/land` collapses the reviewed\n"
       "  stack into its top PR first; do not merge a stack any other way.\n"
       "- **Every phase must leave a system you would accept as permanent** — you\n"
       "  may be left in it. That bounds both failures at once: no big bang, and\n"
       "  a stall is a smaller win rather than a wound.\n"
       "- **Every phase names an exit criterion observed on the running system**\n"
       "  before the next one starts. No gate, no phase — it is a to-do with an\n"
       "  ordinal. Write it so it can fail.\n"
       "- **Say which phase is the point of no return**, put it as late as the\n"
       "  plan allows, and give it the strongest gate.\n"
       "- **Phase for exposure, never for size.** A large change is a stack; a\n"
       "  risky one is a plan. One phase is a shipment, not a plan; beyond that,\n"
       "  phases that share a cause are one boundary in the wrong place.\n"
       "- **Nothing sweeps for a phase plan mid-flight.** Name the next phase and\n"
       "  its gate in the last layer's `Out of scope:`, and keep the criterion\n"
       "  somewhere you will actually see it. See `/phase`.\n"
       "\n"
       "### Horizontal — what leaves the branch\n"
       "\n"
       "- **Never defer what would leave the branch untrue.** A half-applied\n"
       "  invariant or an invisibly-incomplete migration vetoes the spin-out.\n"
       "  Visibly incomplete (old path still standing) is fine; silently\n"
       "  incomplete is not.\n"
       "- **And every seam names what closes it** — a phase, a spun-out ref, or\n"
       "  `:permanent` with its reason. Visible but unscheduled is how a\n"
       "  temporary state becomes permanent with nobody deciding to let it.\n"
       "- **Did this branch create the problem, or reveal it?** Created → fix it\n"
       "  here. Revealed → candidate to spin out.\n"
       "- **Spend review cost, not lines.** Deleting the path you superseded\n"
       "  grows the diff and shrinks the review; a clever optimisation does the\n"
       "  reverse.\n"
       "- **Keep what is expensive to reload; spin out what is cheap to resume\n"
       "  cold.** You are holding context now that a follow-up has to rebuild.\n"
       "- **If you cannot write the ticket in three sentences with an acceptance\n"
       "  criterion, it is not a task** — it is an unresolved question. Resolve\n"
       "  it here, or spin out the question as a question.\n"
       "- **No spin-out without a ref.** \"Later\" in a PR comment is a wish.\n"
       "  File it, then name it in that layer's `Out of scope:`.\n"
       "- **Spin-outs that share a cause mean the boundary is wrong** — not\n"
       "  spin-outs that share a branch. Several unrelated stories leaving is\n"
       "  decomposition working; two that would both be answered by moving one\n"
       "  boundary is the ticket drawn across it.\n"
       "\n"
       "Each batch leaves the codebase better **along the axis it was already\n"
       "moving on** — not better everywhere (scope creep), not merely no worse\n"
       "(decay).\n"
       "\n"
       "Invoke `/design` first, then `/stack` and `/spin-out`, all **at planning\n"
       "time**. Read only at ship time, any of the three arrives after the work is\n"
       "already a heap — and a design written then is a description, not a\n"
       "decision.\n"))

(def ^:private comment-doctrine-instructions
  "The pointer to nido's comment doctrine, not the doctrine itself.

   A rule that has to be cited against a line wants more room than every
   session's context can afford, and it wants stable anchors a reviewer can name
   — so the doctrine is a document (`nido-add-dirs` already puts the root
   checkout in reach) and this is the summary that decides whether to open it.
   Kept to what changes behaviour without reading further: the test a comment
   has to pass, the one rule an implementer will otherwise never apply (because
   it asks them to stop writing prose and change the code instead), and the
   scope rule — which has to be here rather than in the document, because it is
   the one an implementer needs BEFORE deciding whether to open anything."
  (str "## Comments\n"
       "\n"
       "**A comment earns its line by carrying what the code cannot** — precision\n"
       "the signature omits (units, whether a bound is inclusive, whether nil is\n"
       "legal, what holds if it throws, what the caller must not do) or intuition\n"
       "the code cannot state (what this is for, why this shape, what breaks if\n"
       "someone changes it back). If the comment's words are the identifiers\n"
       "rearranged, delete it.\n"
       "\n"
       "**Write the interface comment first, and believe it when it resists.** A\n"
       "comment that is long, awkward, or has to enumerate the caller's cases is\n"
       "telling you the abstraction is wrong — not that your prose is. Fix the\n"
       "interface; a fluent rewrite seals the design defect under good English and\n"
       "the next reader has no way to recover the signal.\n"
       "\n"
       "**Describe what is, never what happened.** A comment must read correctly\n"
       "to someone who never saw the previous version of the file. The transition\n"
       "story belongs in the commit message, the PR body and the tests.\n"
       "\n"
       "**What you touch, you own — and only what you touch.** When you change\n"
       "code, fix the comments on what you changed in the same edit: wrong,\n"
       "missing the fact you just had to work out, or only restating the code.\n"
       "Then stop at the edge of it. The next function is not yours, and a comment\n"
       "sweep is a different change that buries the claim this one came to make.\n"
       "\n"
       "Full doctrine — levels, references, staleness, when a MISSING comment is\n"
       "the finding — at `/opt/nido/src/docs/reference/comments.md`, after\n"
       "Ousterhout, *A Philosophy of Software Design*, ch. 12–16. It is what\n"
       "`lane-comments` reviews against, and what a comment finding cites. Your\n"
       "project's own rule (brian: `docs/reference/code-conventions.md`) still\n"
       "owns the spelling — banned tokens, canonical ref shapes; the doctrine owns\n"
       "the reason.\n"))

(def ^:private description-doctrine-instructions
  "The pointer to nido's doctrine for commit bodies and PR descriptions.

   Same split as the comment block: the document holds the rules a reviewer
   cites, this holds what changes behaviour without opening it. Three of these
   four are applied while WRITING and cannot be recovered afterwards — the
   reachability test, the ban on narrating the route, and the re-read against
   the final diff. The fourth, the budget, is what makes 'too long' an argument
   about a specific line rather than a matter of taste."
  (str "## Commit messages and PR descriptions\n"
       "\n"
       "**A line earns its place if a reader holding this change cannot get that\n"
       "fact from anything else they can reach.** The diff is attached and the\n"
       "code is in the tree — never restate either. The design record is NOT:\n"
       "the ledger is one laptop's state directory, so the conclusions you drew\n"
       "belong in the body, which is the only copy with the same lifetime as the\n"
       "code. A body is rarely too long because it is padded; it is too long\n"
       "because it re-explains the file it ships.\n"
       "\n"
       "**Lead with the problem, not with what you built.** What the system did,\n"
       "why that was wrong, who it bit — then what you did, then why this way,\n"
       "then the shortcomings you already know about.\n"
       "\n"
       "**The subject's form is the project's, not this doctrine's.** Read its\n"
       "convention before the first commit — the project briefing names where.\n"
       "Absent one: imperative (*If applied, this commit will* ___), about 50\n"
       "characters, never past 72. Either way no \"and\" — needing one means the\n"
       "subject lists parts. A PR title follows it too: a squash merge keeps it.\n"
       "\n"
       "**Describe the change, never your route to it.** The approach you tried\n"
       "first, what a review round told you, how many rounds it took, what you\n"
       "learned about the tooling — all out. An alternative you rejected ON THE\n"
       "MERITS stays, with its reason: that is the boundary of the design, and\n"
       "the thing a reviewer will otherwise re-propose.\n"
       "\n"
       "**About 15 lines of prose, plus about 2 per brief field.** A smell, not\n"
       "a limit — going over means re-read, never truncate. But read the\n"
       "overrun: either it restates something reachable, or the change is too big\n"
       "to describe, and that second one is a finding about the batch, not the\n"
       "prose. Re-read the body against the FINAL diff before landing — reviews\n"
       "move the diff underneath a body written earlier, and on a squash-merge\n"
       "repo that body is what trunk keeps forever.\n"
       "\n"
       "Full doctrine — the reachability table, what the brief fields may\n"
       "hold, the sources — at `/opt/nido/src/docs/reference/descriptions.md`,\n"
       "after Google's eng-practices, the Linux kernel's SubmittingPatches, Beams\n"
       "and Pope. `/stack` §5 owns the skeleton and your project owns the\n"
       "subject's spelling; the doctrine owns what fills the slots. Nothing\n"
       "checks it, so it holds only if you apply it. The spelling IS checked:\n"
       "nido's commit gate runs the project's `commit-msg` hook, which jj never\n"
       "runs, and blocks a `jj git push` or titled `gh pr` it rejects.\n"))

(defn- render-edit-location
  "The 'where do edits land' paragraph, conditioned on vcs-mode so the
   briefing tells the truth for legacy git-worktree sessions inside a
   jj-colocated source. `source-dir` is shown only when it differs from
   the worktree (i.e. the legacy mixed case)."
  [vcs-mode source-dir]
  (case vcs-mode
    :jj-workspace
    (str "You are working through the nido orchestrator. You are in the session's\n"
         "worktree; source-code edits land here, NOT in nido's source tree. This\n"
         "worktree is a jj workspace; `jj st` / `jj log` / `jj git push` work in place.\n"
         "\n"
         "**Do not use bare `git` in this worktree.** It is a non-colocated jj\n"
         "workspace nested inside the colocated source repo, so bare `git` silently\n"
         "binds to the *parent source repo* and returns wrong content and history\n"
         "(`git rev-parse --show-toplevel` prints the source dir, not this worktree).\n"
         "jj is the source of truth here:\n"
         "\n"
         "- status / history / diff:   `jj st` / `jj log` / `jj diff`\n"
         "- a file's content at a rev:  `jj file show -r <rev> <path>`   (NOT `git show <rev>:<path>`)\n"
         "- diff a file across revs:    `jj diff --from <a> --to <b> <path>`\n"
         "- changes vs main:            `jj diff -r 'main..@'`\n"
         "- blame:                      `jj file annotate <path>`\n"
         "- push / fetch:               `jj git push` / `jj git fetch`\n"
         "\n"
         "**Bare `gh` cannot resolve the repo here either** — no git repository\n"
         "means `failed to run git: not a git repository`. Derive the slug and\n"
         "pass `-R \"$SLUG\"` to every `gh` call:\n"
         "\n"
         "```bash\n"
         "SLUG=$(jj git remote list | awk '/^origin/{print $2}' \\\n"
         "        | sed -E 's#^git@github\\.com:##; s#^https://github\\.com/##; s#\\.git$##')\n"
         "```\n"
         "\n"
         "`-R` alone is not enough for the PR-*resolving* subcommands\n"
         "(`view`/`edit`/`ready`/`merge`): they need `-R` **and an explicit PR\n"
         "number**, or they exit `argument required when using the --repo flag`.\n"
         "Only `gh pr create` and `gh pr list` work on `-R` alone.\n"
         "\n"
         "Shell variables do not persist between commands — each call is a fresh\n"
         "shell, so re-derive `$SLUG` in every block that uses it.\n")

    :jj-source-git-worktree
    (str "You are working through the nido orchestrator. This session was created\n"
         "as a legacy git worktree, but the project's source repo is jj-colocated\n"
         "and jj's working copy is the *source* directory below — NOT the worktree.\n"
         "\n"
         "- jj working copy (edit here for jj st/absorb/squash to see changes):\n"
         "    " source-dir "\n"
         "\n"
         "Edits made directly in the worktree are invisible to jj. To resync this\n"
         "session as a jj workspace, run `" (nido-task "nido:session:destroy") "` followed by\n"
         "`" (nido-task "nido:session:up") "` once the source has been jj-colocated.\n")

    :plain-git
    (str "You are working through the nido orchestrator. You are in the session's\n"
         "worktree; source-code edits land here, NOT in nido's source tree.\n")))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :string]]}
  read-project-briefing
  "Return the project-specific briefing markdown for <project-name>, or
   nil when no briefing resource exists. Looked up on the classpath at
   project-briefings/<project>.md so projects without dedicated briefings
   (most of them today) get a clean default. The content is embedded
   into the session-home CLAUDE.md/AGENTS.md by render-context as written, but for each
   `{{nido}}`, which becomes the command running a nido bb task against the session's clutch
   (`render-nido-commands`) — write every nido command it gives that way. Keep the
   resource focused on domain rules (routing, REPL discipline, …) that
   nido's generic briefing can't say."
  [project-name]
  (when project-name
    (when-let [resource (jio/resource (str "project-briefings/" project-name ".md"))]
      (slurp resource))))

(def ^:private declaration-char-cap
  "How much declared design a briefing embeds before truncating.

   A budget of the READER, not of the render, which is why it lives here. A model is prose plus
   declarations and is meant to be read; one that crowded out everything else in a briefing
   would be read by nobody. nido's own renders to 265k unscoped and 12k scoped to its bands.

   It used to sit in the seam, where every reader inherited it — including the one that compares
   two renderings, for which a truncated document is not a smaller answer but a wrong one."
  16000)

(defn- capped
  "`doc`, cut at `declaration-char-cap` with a line saying it was cut and how to ask for less.

   Never silently: a design that ends mid-sentence reads as a design that ends there, and the
   reader has no way to know a third of it is missing. The note names SCOPING rather than a
   larger cap, because a whole answer to a narrower question is what a briefing can use and
   most of a wide one is not."
  [doc]
  (if (<= (count doc) declaration-char-cap)
    doc
    (str (subs doc 0 declaration-char-cap)
         "\n\n;; … truncated at " declaration-char-cap " of " (count doc) " characters."
         "\n;; A design this size should be SCOPED rather than cut: the workstream's baseline"
         "\n;; records a `:scope`, and a project may set `:select` on its registry entry —"
         "\n;; either carries a whole answer to a narrower question instead of most of a wide"
         "\n;; one. `" (nido-task "nido:design:check") "` reads the whole declaration either way.\n")))

(def ^:dynamic *render-design?*
  "Whether a briefing written now renders the project's declared design. False only where the
   writer may not wait for the fukan reading it takes: a `:wait false` up, whose background boot
   writes the briefing again, design and all, once its services are up."
  true)

(def ^:dynamic *design-section*
  "The section a briefing written now takes as the project's design, as {:section s} — what
   `design-section` answered — or nil to render it as the briefing is written."
  nil)

(defn- render-design-section
  "The project's declared design, verbatim, and what the reader is to do about it.

   Rendered by FUKAN, not read off disk. Fukan is what knows what a design is — which
   vocabularies the project actually instantiated, which nodes are its own rather than the
   meta-grammar's, how an instance was authored — and it renders the declarations without the
   requires and helper fns that share the file with them. Reading the canvas source worked only
   where a design happens to be one hand-written file, which is a property of one project, not
   of designs.

   As PROSE rather than as the forms that authored it. `{:may-depend [:* Band]}` is exactly what
   was written and exactly what you would write to change it, and it asks a reader whose question
   is `what may this namespace require` to learn a quantifier notation first and infer the rule
   second. Fukan renders the same declarations as sentences, and an agent that has to obey a
   design should not have to read it in the author's register.

   Not a summary either — a summary is a third thing that can disagree with the model. This is
   the model, said differently, and fukan derives it.

   It carries no violation COUNT. A count written here would be true at `session:up` and wrong
   by the agent's first edit, and a stale green is worse than no green at all. The section says
   how to ask instead; the answer is always current.

   SCOPED when the workstream has been baselined. A design outgrows a briefing — nido's own is
   265k characters against a 16k budget, and does not render at all inside the time a session
   start can wait — and the answer is not to cut the end off it. The baseline round decides
   which part governs its area and records the selection; every session after it on that
   workstream is briefed with that part, whole.

   A FAILED render gets a section of its own rather than none, which is the case this
   docstring used to be silent about because the code was. Before its baseline a workstream has
   no scope, so the render is asked for whole — and on a project whose design is large that is
   the render that cannot finish, which made the round whose job is to establish the scope the
   one round briefed with nothing. Nil is now reserved for the project that declares no design,
   which is the only thing a briefing has nothing to say about."
  [project-name worktree design-scope]
  (let [{:keys [status document error]}
        (try (if worktree
               (design/describe project-name worktree design-scope)
               {:status :unmodelled})
             (catch Throwable t
               {:status :undecidable :error (ex-message t)}))]
    (case status
      :unmodelled nil
      :described
      (str "## The design this project declares\n"
           "\n"
           "This is not documentation. It is a model your code is CHECKED against:\n"
           "`" (nido-task "nido:design:check") "` exits non-zero the moment the code\n"
           "stops obeying it, and `" (nido-task "nido:land:check") "` refuses the landing.\n"
           "Read it before you add a namespace or a require — nearly every violation\n"
           "is one import that should have gone the other way, and it is far cheaper\n"
           "to not write than to unpick.\n"
           "\n"
           (capped document)
           "\n"
           "If the code is right and the declaration is wrong, change the\n"
           "DECLARATION — in the same commit, saying why. What you may not do is\n"
           "leave the two disagreeing and let the next person discover it.\n"
           "\n")
      :undecidable
      (str "## The design this project declares — NOT SHOWN\n"
           "\n"
           "This project declares a design, and it could not be rendered here:\n"
           error "\n"
           "\n"
           "You are not on a project without a design. You are on one whose design\n"
           "this briefing could not show you, which is the more dangerous of the\n"
           "two: `" (nido-task "nido:design:check") "` still refuses the landing on a violation of\n"
           "a declaration you have not read. Run it before you add a namespace or a\n"
           "require, and read the declaration directly if you need it.\n"
           "\n"))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:map [:section [:maybe :string]]]]}
  design-section
  "What a briefing of a session at `worktree` says of the design its project declares, rendered now,
   for `*design-section*`: for a writer that must not wait for fukan's admission once it holds a
   lease of its own [no-hold-and-wait]. The section says so where the design could not be rendered,
   the render given up for want of room among the reasons."
  [project-name worktree]
  {:section (render-design-section project-name worktree nil)})

(defn- render-workstream-line
  "Render the 'Workstream:' line when workstream-id is present.
   Appends ' (<br-id>)' when br-id is also available."
  [workstream-id br-id]
  (when workstream-id
    (str "- workstream: " workstream-id
         (when (seq br-id) (str " (" br-id ")"))
         "\n")))

(defn- test-suite-instructions
  "The one line every session is told about running a full test suite: through nido's test verb,
   against the session's clutch (`nido-task`), so it waits its turn for the machine's one test slot
   instead of running beside another suite."
  []
  (let [verb (nido-task "nido:test")]
    (str "## Running a full test suite\n"
         "\n"
         "Run a full test suite through nido's test verb — `" verb "` (this project's declared\n"
         "suite), or `" verb " -- <command>` — so it waits its turn for the machine's one test\n"
         "slot instead of oversubscribing the machine beside another suite.\n"
         "\n")))

(defn- job-memory-instructions
  "What an agent is told about the memory its job may hold: the cap this host puts a job under
   (`admission/job-cap-bytes`), which everything the job starts shares. nil where the host sets none."
  []
  (when-let [cap (admission/job-cap-bytes)]
    (str "## Memory\n"
         "\n"
         "A job nido starts, and every command it runs, share one memory cap of "
         (quot cap (* 1024 1024 1024)) " GiB. Past it\n"
         "the job is killed and its unfinished work is lost. Run heavy commands — a full check, a\n"
         "design check, an integration run — one at a time, never in parallel.\n"
         "\n")))

(defn- render-context
  [{:keys [project-name session-name worktree source-dir services app-url
           profile links project-briefing
           workstream-id br-id design-scope]}]
  ;; Services are said to be running only once its up recorded them: a session whose profile
  ;; provisions services and has no record yet is still bringing them up.
  (let [record   services
        services (cond (not (profiles/services-provisioned? profile)) :lite
                       record                                         :running
                       :else                                          :starting)]
    (str
     "# Active nido session\n"
     "\n"
     (render-edit-location (vcs-mode worktree source-dir) source-dir)
     "\n"
     "- session: " session-name "\n"
     "- project: " project-name "\n"
     "- worktree: " worktree "\n"
     (if record
       (render-services record app-url)
       (when app-url (str "- app: " app-url "\n")))
     (render-workstream-line workstream-id br-id)
     "\n"
     (case services
       :running
       (str "## Services are already running\n\nThe REPL, app server, and database for this worktree are managed by\nnido and its project's declaration. Don't run project-local scripts that spin up a\nREPL/app/DB — connect to what's already live, by the hosts and ports above. The\npostgres MCP is preconfigured to this session's own database copy.\n\n"
            (when (:repl record) (repl-note (:repl record))))
       :starting
       (str "## Services are starting\n\nThe REPL, app server, and database for this worktree are managed by\nnido and are still booting in the background — a minute or so for a\nlarge app. Don't run project-local scripts that spin up a REPL/app/DB.\n`" (nido-task (str "nido:session:status :project " project-name " " session-name)) "` shows whether they are up and\nlists them once they are; until then there is no nREPL to\nconnect to and no postgres MCP in this session.\n\n")
       :lite
       (str "## Lite session\n\nThis is a lite session with no background services."
            (if (= :symlink (-> profile :worktree :strategy))
              " The worktree is a\nread-only symlink to the project source directory.\n\n"
              " It has a working copy\nof its own, but no REPL, app or database.\n\n")))
     (when-not (str/blank? project-briefing) (str (render-nido-commands project-briefing) "\n"))
     (cond
       *design-section* (:section *design-section*)
       (or *render-design?* (nil? worktree) (nil? (design/design-of project-name worktree)))
       (render-design-section project-name worktree design-scope)
       :else
       (str "## The design this project declares
"
            "
"
            "Not rendered yet: the session's background boot writes this briefing again, with the
"
            "design, once its services are up. `" (nido-task "nido:design:check") "` reads it meanwhile.
"
            "
"))
     shipping-doctrine-instructions
     "\n"
     comment-doctrine-instructions
     "\n"
     description-doctrine-instructions
     "\n"
     "## Lifecycle\n"
     "\n"
     "Manage this session with nido (the session name is shown above):\n"
     "\n"
     "- `" (nido-task "nido:session:status") " :project <project> <name>` — inspect\n"
     "- `" (nido-task "nido:session:down") " :project <project> <name>` then `:up` — restart services in this worktree\n"
     "- `" (nido-task "nido:session:destroy") " :project <project> <name>` — stop and remove the worktree\n"
     "\n"
     (test-suite-instructions)
     (job-memory-instructions)
     (render-links-section links)
     (add-link-instructions))))

(defn- ensure-worktree-symlink!
  "Create or refresh the `worktree` symlink inside the session-home so
   `cd worktree` reaches the code without callers needing to know the
   project's worktrees layout."
  [project-name session-name worktree]
  (let [link (worktree-link project-name session-name)]
    ;; fs/exists? follows symlinks; a dangling link returns false but
    ;; fs/sym-link? still recognises it. Always remove the existing link
    ;; (if any) before recreating so a moved worktree is reflected.
    (when (or (fs/exists? link) (fs/sym-link? link))
      (fs/delete link))
    (fs/create-sym-link link worktree)))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  nido-add-dirs
  "Directories to pass to claude's --add-dir so nido's harness artifacts resolve
   when the agent boots in the worktree. The nido source dir's .claude carries
   them (see nido-native-entries)."
  []
  [(str (core/nido-source-dir))])

(def ^:private merged-subdirs
  "The `.claude` subdirectories composed as REAL directories merging both trees.
   Every other top-level entry stays one symlink to the worktree's own, because
   the project owns it whole.

   `agents/` is merged for the same reason `skills/` is: nido ships harness
   artifacts that have to reach every project it drives, and a project cannot be
   asked to carry a copy of one — copies drift, and the harness then means
   different things in different repos. The consequence is deliberate and worth
   stating plainly, because it surprises a project author: a project's own
   `.claude/agents` is not the complete roster of what its sessions can
   dispatch."
  ["skills" "agents"])

(defn- nido-native-entries
  "Absolute paths of nido's *native* entries directly under `nido/.claude/<sub>`
   — the harness artifacts to inject into every session-home `.claude`.

   Native means real, not a symlink. That test is half the selection rule:
   nido's own tree mirrors a good deal of brian's tooling by symlink, and
   injecting a mirrored entry would relink the project's own artifact to
   whatever nido's tree happens to point at. `keep?` is the other half: it says
   what an artifact of this subdirectory IS — a skill is a directory, an agent
   is a file that defines one — and it is checked alongside `sym-link?` rather
   than instead of it, because `directory?` and `regular-file?` both follow
   links.

   Read at launch from the source this process runs (`core/nido-source-dir`): in
   nido's runtime the release image's, so a session gets the artifacts of the
   release its clutch runs; elsewhere the checkout's working tree."
  [sub keep?]
  (let [dir (fs/path (core/nido-source-dir) ".claude" sub)]
    (if (fs/exists? dir)
      (->> (fs/list-dir dir)
           (filter #(and (keep? %) (not (fs/sym-link? %))))
           (mapv str))
      [])))

(defn- agent-definition?
  "True when the file at `p` DEFINES a subagent, as against being a prose
   document that happens to sit beside one. Claude Code registers an agent from
   YAML frontmatter carrying `name:`; a file without it registers nothing, and
   injecting one puts an entry in every project's composed roster that no
   session can dispatch.

   The distinction is real and not hypothetical: `nido/.claude/agents` holds
   `architect.md`, which is a prompt with no frontmatter at all. It has always
   been inert, and the point of this predicate is that it stays inert on
   purpose rather than by accident.

   Frontmatter is the first thing in a file or it is not frontmatter, so only
   the leading block is read."
  [p]
  (and (fs/regular-file? p)
       (let [head (str/trim (slurp (str p)))]
         (and (str/starts-with? head "---")
              (when-let [end (str/index-of head "\n---" 3)]
                (some? (re-find #"(?m)^name:[ \t]*\S" (subs head 3 end))))))))

(defn- merge-subdir!
  "Compose `<claude>/<sub>` as a real directory: one relative link per entry of
   the worktree's own `<sub>` (so a moved worktree is still followed), then one
   absolute link per nido-native path, nido winning any name clash.

   Removing an existing entry before linking is what makes the clash a rule
   rather than a throw — and an exception here would be swallowed by
   `write-artifacts!` and leave the session with no composed `.claude` at all."
  [claude wt-claude sub native-paths]
  (let [dir    (fs/path claude sub)
        wt-sub (fs/path wt-claude sub)]
    (fs/create-dirs dir)
    (when (fs/exists? wt-sub)
      (doseq [entry (fs/list-dir wt-sub)
              :let  [nm (str (fs/file-name entry))]]
        (fs/create-sym-link (fs/path dir nm)
                            (fs/path ".." ".." "worktree" ".claude" sub nm))))
    (doseq [native native-paths
            :let   [link (fs/path dir (str (fs/file-name native)))]]
      (when (or (fs/exists? link) (fs/sym-link? link))
        (fs/delete link))
      (fs/create-sym-link link native))))

(defn- compose-claude-dir!
  "Compose `<home>/.claude` as a *real* directory so the in-session agent sees
   both the project's own tooling and nido's injected harness artifacts:

   - every top-level entry of the worktree's `.claude` except the
     `merged-subdirs` is re-exposed as a relative symlink through the
     session-home `worktree` link, which is what keeps a moved worktree
     followed;
   - each merged subdir is rebuilt by `merge-subdir!`.

   `natives` maps each merged subdir's name to the nido-native paths to inject
   into it; a name it does not carry gets the project's entries alone.

   Idempotent. SAFETY: if `<home>/.claude` is currently a *symlink* (the old
   single-link form) it is only unlinked — never `delete-tree`d — so we never
   follow it into the worktree and destroy the project's real `.claude`. A real
   dir here holds nothing but symlinks this function made, and `delete-tree`
   does not follow a symlink, so it removes link entries rather than their
   targets."
  [home natives]
  (let [claude    (fs/path home ".claude")
        wt-claude (fs/path home "worktree" ".claude")
        merged?   (set merged-subdirs)]
    (cond
      (fs/sym-link? claude) (fs/delete claude)        ; old single-symlink: unlink only
      (fs/exists? claude)   (fs/delete-tree claude))  ; prior composed dir (our symlinks)
    (fs/create-dirs claude)
    (when (fs/exists? wt-claude)
      (doseq [entry (fs/list-dir wt-claude)
              :let  [nm (str (fs/file-name entry))]
              :when (not (merged? nm))]
        (fs/create-sym-link (fs/path claude nm)
                            (fs/path ".." "worktree" ".claude" nm))))
    (doseq [sub merged-subdirs]
      (merge-subdir! claude wt-claude sub (get natives sub [])))))

(defn- ensure-claude-dir!
  "Compose the session-home `.claude` from the project's entries plus nido's
   native harness skills and agents, so the in-session agent sees nido's
   injected skills (e.g. local-ci) and its native agents alongside the
   project's own skills, agents, and commands."
  [project-name session-name]
  (compose-claude-dir! (state/session-home-dir project-name session-name)
                       {"skills" (nido-native-entries "skills" fs/directory?)
                        "agents" (nido-native-entries "agents" agent-definition?)}))

(def ^:private boundary-hook-timeout-s
  "The host's own bound on the Stop hook, in seconds.

   Above `tasks.nido-boundary/default-wait-ms` on purpose, so a boundary held
   for a person ends on ITS terms rather than by being killed. A killed hook has
   its output discarded, which reaches the same answer — nido asking for
   nothing — far less legibly, and leaves a dead process in the log to explain."
  1860)

(defn- from-home
  "The shell command a hook runs to call nido's `task` from the session `home`, where nido's
   bb.edn is linked, against the session's clutch. A home that is gone makes it exit 0 having done nothing.

   That exit is the point. Claude Code reads a hook's exit 2 as \"block this\", and a failed
   `cd` exits 2 in the `sh` it runs hooks under — so a hook left behind by a session whose home
   was removed would refuse every prompt and tool call of every agent that reads the settings
   file it sits in. A worktree that is a repository's own checkout is read by every linked
   worktree of that repository, so one leftover stops them all."
  [home task]
  (str "cd '" home "' 2>/dev/null || exit 0; " (clutch-env) "bb " task))

(defn- boundary-settings
  "`settings` with nido's Stop hook added: one entry, running nido's boundary
   verb from the session home. Every hook `settings` already declares stays.

   From the HOME rather than the worktree because that is where the bb.edn
   symlink is, and `bb nido:boundary` has to resolve nido's tasks. Which
   workstream it asks about is not decided here at all — the hook is handed the
   session's cwd on stdin and folds from there, which is what keeps this
   function free of any knowledge of a workstream and keeps
   `Session :may-depend Platform, Integration, Design` intact."
  [settings home]
  (update-in settings [:hooks :Stop] (fnil conj [])
             {:hooks [{:type    "command"
                       :command (from-home home "nido:boundary")
                       :timeout boundary-hook-timeout-s}]}))

(def ^:private session-hook-events
  "The Claude Code hooks nido's session hook records. One list, so the settings it is installed
   in and the events it understands cannot drift apart."
  ["SessionStart" "UserPromptSubmit" "Stop" "StopFailure" "PermissionDenied" "Notification"
   "SessionEnd"])

(def ^:private nido-hook-markers
  "What identifies a hook entry as nido's own: the bb task each of nido's hooks runs."
  ["nido:session:hook" "nido:commit:gate" "nido:boundary"])

(defn- without-nido-hooks
  "`settings` with every hook entry nido installed removed, and any hook event left empty
   dropped. Applying the baseline to settings that already carry it must not add it twice — the
   worktree's file is rewritten on every session up, and a home's is composed from a worktree
   that may already carry it."
  [settings]
  (let [nido? (fn [entry]
                (some (fn [h] (some #(str/includes? (str (:command h)) %) nido-hook-markers))
                      (:hooks entry)))
        hooks (into {} (keep (fn [[ev entries]]
                               (let [kept (vec (remove nido? entries))]
                                 (when (seq kept) [ev kept])))
                             (:hooks settings)))]
    (if (seq hooks) (assoc settings :hooks hooks) (dissoc settings :hooks))))

(defn- baseline-settings
  "`settings` carrying nido's launch baseline — every Claude Code session started in a nido
   session home or worktree runs under it, whoever starts it: permission mode auto, Claude
   Code's own worktree isolation off (nido already isolates each session in its own workspace),
   messages from other sessions accepted, nido's session hook on every event it records, and the
   commit gate. Whatever else `settings` declares stays.

   The hook runs from the HOME, where nido's bb.edn is linked, whichever directory the settings
   file sits in."
  [settings home]
  (-> (without-nido-hooks settings)
      (assoc-in [:permissions :defaultMode] "auto")
      (assoc-in [:worktree :bgIsolation] "none")
      (assoc :crossSessionInbound "accept")
      (as-> s (reduce (fn [s ev]
                        (update-in s [:hooks (keyword ev)] (fnil conj [])
                                   {:hooks [{:type    "command"
                                             :command (from-home home (str "nido:session:hook " ev))
                                             :timeout 10}]}))
                      s session-hook-events))
      commit-gate/with-gate))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  ensure-worktree-baseline!
  "Write nido's launch baseline into the worktree's `.claude/settings.local.json`, keeping what
   the file already declares. A session started in the worktree — the cwd nido launches in, and
   where `nido work` runs — reads that file and not the home's.

   The file may be a person's own: a workstream that runs in its own checkout through a linked
   worktree writes into that checkout, which is what the person chose. Nothing commits it
   because the runtime's image ignores `**/.claude/settings.local.json` in its system git config
   (`/etc/nido/gitignore`), which jj honours in a non-colocated workspace too — a repo that
   tracked the file would still show the change."
  [worktree home]
  (let [path     (str (fs/path worktree ".claude" "settings.local.json"))
        existing (try (io/read-json path)
                      (catch Exception e
                        (core/log-step (str "warning: unreadable " path ": " (ex-message e)))
                        nil))]
    (io/write-json! path (baseline-settings (or existing {}) (str home)))))

(defn- ensure-session-hooks!
  "Write nido's launch baseline (`baseline-settings`) and the Stop boundary hook
   into a composed session home's `.claude/settings.local.json`.

   That name is free in the usual case, by measurement rather than by hope.
   `compose-claude-dir!` symlinks every top-level entry of the worktree's
   `.claude`, so any name a project commits is already taken — brian commits
   `.claude/settings.json` and every one of its worktrees carries it.
   `settings.local.json` is gitignored in all three registered repos that have
   one, so a fresh worktree never holds it and nothing composes a link of that
   name.

   A worktree that is not fresh CAN hold one — a checkout's own, or a worktree
   that is itself a symlink to the source checkout — and then the composed name
   is a link into it. Writing to that path writes THROUGH the link: the
   checkout's own settings are replaced, and every agent started in the checkout
   runs this session's hook, still, after the home it names is gone. So a linked
   file is read, the link removed, and a real file written in the home carrying
   the checkout's settings with the hook added. A link to a file that cannot be
   read contributes nothing, and says so.

   A project's own hooks still fire, and that is observed rather than assumed:
   two Stop hooks defined across the two settings files both ran, in parallel,
   and the turn continued because ONE of them asked while the other abstained.
   Which is also why nido installing this can never keep a session going that
   its project wants stopped, or stop one its project wants going — every hook
   answers and any single request is granted."
  [home]
  (let [path     (str (fs/path home ".claude" "settings.local.json"))
        linked?  (fs/sym-link? path)
        checkout (when linked?
                   (try (io/read-json path)
                        (catch Exception e
                          (core/log-step (str "warning: unreadable " path ": "
                                              (ex-message e)))
                          nil)))]
    (when linked? (fs/delete path))
    (io/write-json! path (boundary-settings (baseline-settings (or checkout {}) (str home))
                                            (str home)))))

(defn- ensure-bb-edn-symlink!
  "Create or refresh a `bb.edn` symlink inside the session-home pointing
   at nido's own bb.edn. Lets the agent run nido bb tasks (e.g.
   `bb nido:session:link:add`) directly from the session-home cwd —
   without it, bb walks up looking for bb.edn and finds none. Project +
   session can then auto-resolve from cwd."
  [project-name session-name]
  (let [home    (state/session-home-dir project-name session-name)
        link    (str (fs/path home "bb.edn"))
        target  (str (fs/path (core/nido-source-dir) "bb.edn"))]
    (when (or (fs/exists? link) (fs/sym-link? link))
      (fs/delete link))
    (fs/create-sym-link link target)))

(defn- purge-legacy-artifacts!
  "Delete pre-refactor launcher artifacts at ~/.nido/state/<instance-id>/
   that the previous launcher wrote there. Sessions created before the
   session-home migration leave these on disk with stale port info, so
   anything (or anyone) grepping ~/.nido reads obsolete data. Idempotent."
  [instance-id]
  (when instance-id
    (let [base (state/instance-state-dir instance-id)]
      (doseq [legacy ["session-context.md" "mcp.json"]
              :let [path (str (fs/path base legacy))]
              :when (fs/exists? path)]
        (fs/delete path)
        (core/log-step (str "Removed legacy " path))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :Path]] :any]}
  write-artifacts!
  "Write per-session launcher artifacts into the session home, from `ctx` — what this session
   resolved: its :session {:name :project-dir :project-name :instance-id} and its app's URL
   ([:app :url]) — and the services its container's latest up recorded (`session-services`), none
   before that. `run-dir` is the Run that owns this session, a per-session fact known only to the
   caller that spawned it, and nil for a session a human started."
  [ctx run-dir]
  (let [session-name (get-in ctx [:session :name])
        worktree     (get-in ctx [:session :project-dir])
        project-name (get-in ctx [:session :project-name])
        instance-id  (get-in ctx [:session :instance-id])
        services     (session-services project-name session-name)]
    (when-not session-name
      (throw (ex-info
              "Cannot write session-home artifacts: no :name in ctx :session"
              {:project-name project-name
               :hint (str "This session was started before the session-home "
                          "migration. Run `bb nido:session:down` then `:up` "
                          "to rebuild it.")})))
    (let [profile      (read-profile-for-session project-name session-name)
          home         (state/session-home-dir project-name session-name)
          link-entries (links/read-links (state/session-key project-name session-name))
          ctx-doc      (render-context {:session-name     session-name
                                        :project-name     project-name
                                        :worktree         worktree
                                        :source-dir       (project-source-dir project-name)
                                        :services         services
                                        :app-url          (get-in ctx [:app :url])
                                        :profile          profile
                                        :links            link-entries
                                        :project-briefing (read-project-briefing project-name)})
          mcp-doc      (mcp-config project-name worktree services)]
      (fs/create-dirs home)
      (when-let [path (put-mcp! (mcp-path project-name session-name) mcp-doc)]
        (core/log-step (str "Wrote " path)))
      (when-let [svc-mcp-path (write-session-mcp! project-name session-name worktree services)]
        (core/log-step (str "Wrote " svc-mcp-path)))
      (doseq [path [(claude-md-path project-name session-name)
                    (agents-md-path project-name session-name)]]
        (io/write-text! path ctx-doc)
        (core/log-step (str "Wrote " path)))
      (try
        (agent-guidance/write-codex-override! worktree ctx-doc)
        (catch Exception e
          (core/log-step (str "warning: worktree AGENTS.override.md: "
                              (ex-message e)))))
      (try
        (ensure-worktree-symlink! project-name session-name worktree)
        (catch Exception e
          (core/log-step (str "warning: worktree symlink: " (ex-message e)))))
      (try
        (ensure-claude-dir! project-name session-name)
        (ensure-session-hooks! home)
        (catch Exception e
          (core/log-step (str "warning: .claude symlink: " (ex-message e)))))
      (try
        (ensure-worktree-baseline! worktree home)
        (catch Exception e
          (core/log-step (str "warning: worktree launch baseline: " (ex-message e)))))
      (try
        (ensure-bb-edn-symlink! project-name session-name)
        (catch Exception e
          (core/log-step (str "warning: bb.edn symlink: " (ex-message e)))))
      (try
        (purge-legacy-artifacts! (get-in ctx [:session :instance-id]))
        (catch Exception e
          (core/log-step (str "warning: purge legacy artifacts: " (ex-message e)))))
      (when run-dir
        (try
          (run-link/write! home run-dir)
          (core/log-step (str "Linked " home "/run-link to its Run"))
          (catch Exception e
            (core/log-step (str "warning: run-link: " (ex-message e)))))))))

(defn- registered-worktree
  "The worktree the registry records for `session-name` of `project-name`, or nil."
  [project-name session-name]
  (some (fn [[wt entry]]
          (when (and (= project-name (:project-name entry))
                     (= session-name (:session-name entry)))
            wt))
        (state/read-registry)))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:maybe :session/instance-id]] :string]}
  session-briefing
  "Render the session briefing string from persisted state + links. Reusable as a
   launch input (claude --append-system-prompt). Source of truth for the home
   CLAUDE.md and AGENTS.md. `instance-id` is the session's runtime; its services are what its
   latest up recorded, none while it is down."
  [project-name session-name instance-id]
  (render-context
   {:session-name     session-name
    :project-name     project-name
    :worktree         (registered-worktree project-name session-name)
    :source-dir       (project-source-dir project-name)
    :services         (session-services project-name session-name)
    :profile          (read-profile-for-session project-name session-name)
    :links            (links/read-links (state/session-key project-name session-name))
    :project-briefing (read-project-briefing project-name)}))

(defn ^{:malli/schema [:=> [:cat :project/id :string :session/instance-id] :any]}
  rerender-briefing!
  "Re-render only the session-home briefing files — used after a
   link mutation so the next session start sees the new entries.
   No-op when the session-home dir is missing — links land on disk regardless and the
   next `up` will rebuild the briefing fresh."
  [project-name session-name instance-id]
  (let [home (state/session-home-dir project-name session-name)]
    (when (fs/exists? home)
      (let [briefing (session-briefing project-name session-name instance-id)]
        (doseq [path [(claude-md-path project-name session-name)
                      (agents-md-path project-name session-name)]]
          (io/write-text! path briefing))
        (when-let [wt (registered-worktree project-name session-name)]
          (try
            (agent-guidance/write-codex-override! wt briefing)
            (catch Exception e
              (core/log-step (str "warning: worktree AGENTS.override.md: "
                                  (ex-message e))))))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  release-worktree-baseline!
  "Take the hooks that run from `home` out of the worktree's `.claude/settings.local.json`,
   keeping everything else the file declares, and every other session's hooks. The other half of
   `ensure-worktree-baseline!`: the file outlives the session, and may be a checkout's own that
   every linked worktree reads. No file, or none of this home's hooks in it, writes nothing."
  [worktree home]
  (let [path   (str (fs/path worktree ".claude" "settings.local.json"))
        mine?  (fn [entry]
                 (some #(str/includes? (str (:command %)) (str "cd '" home "'")) (:hooks entry)))
        before (when (fs/exists? path) (io/read-json path))
        hooks  (into {} (keep (fn [[ev entries]]
                                (let [kept (vec (remove mine? entries))]
                                  (when (seq kept) [ev kept])))
                              (:hooks before)))
        after  (if (seq hooks) (assoc before :hooks hooks) (dissoc before :hooks))]
    (when (and before (not= before after))
      (io/write-json! path after)
      (core/log-step (str "Released " path)))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :any]}
  remove-artifacts!
  "Remove the session home, first taking its hooks out of the worktree it points at. Called by a
   destroy (`nido.session.lifecycle/destroy!`) and a clutch's retire. No-op if the session was never written there (e.g. a stale session-name
   lookup)."
  [project-name session-name]
  (when (and project-name session-name)
    (let [home (state/session-home-dir project-name session-name)
          link (worktree-link project-name session-name)]
      (when (fs/sym-link? link)
        (try (release-worktree-baseline! (str (fs/read-link link)) (str home))
             (catch Exception e
               (core/log-step (str "warning: worktree launch baseline: " (ex-message e))))))
      (when (fs/exists? home)
        (fs/delete-tree home)
        (core/log-step (str "Removed " home))))))
