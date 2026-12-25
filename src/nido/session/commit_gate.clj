(ns nido.session.commit-gate
  "Hold a session's agent to its project's own commit-message convention.

   A project that enforces a convention through a git `commit-msg` hook loses
   that enforcement in a session: the worktree is a jj workspace, and jj runs
   none of the source repository's git hooks. This borrows the hook rather than
   re-encoding its rule. Installed as a Claude Code `PreToolUse` hook on Bash, it
   reads the command the agent is about to run and, for a `jj git push`, runs the
   project's `commit-msg` hook over every description in the range that push
   would publish; for `gh pr create`/`gh pr edit` with a title, over the title.
   A rejection blocks the command and hands the agent the hook's own output.

   The title is checked whatever the project's merge strategy. Under a squash
   merge it becomes the commit on trunk; under any other it is the one line of
   the change a reviewer reads first, and a project that holds its commits to a
   convention has never been observed to want its PR titles exempt. Asking the
   forge which strategy applies would put a network call in front of every
   `gh pr` the agent runs, to relax a check whose cost is one reworded title.

   FAILING OPEN IS THE CONTRACT. A command it cannot parse, a directory that is
   not a repository, a project with no executable `commit-msg` hook, a hook that
   hangs, a throw of any kind — each lets the command through. The gate is
   installed in every session of every project, and one that blocked a push it
   could not reason about would be worse than none. What it promises is narrow:
   a description the project's hook rejects does not leave through a command it
   recognises. `publications` names what the gate could not read, for a caller —
   a seat's gate — that must refuse it rather than let it through; `checks`
   drops it."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]))

;; ── reading a shell command ─────────────────────────────────────────────────

(defn- tokenize
  "Split a shell command into words and control operators.

   Enough of sh to find a `jj git push` or `gh pr` and read its arguments:
   single and double quotes, backslash escapes, and `&&`, `||`, `;`, `|`, `&`
   and newlines as separators, with `(` and `)` as the separators :open and :close, since what a
   `cd` between them does ends there. A word holding a command substitution, a
   backtick or a heredoc is returned as `{:text t}` — `t` as written, quotes removed — because its
   value is decided when the shell runs it and the gate cannot know it (`plain`). A redirection — its descriptor, its
   operator and the word it names — is no word of the command, as it is none to the program, and
   is left out."
  [s]
  (let [n (count s)]
    (loop [i 0, cur nil, opaque? false, out []]
      ;; :redirect in `out` holds the place of the word a redirection names, dropped with it.
      (let [flush (fn [out]
                    (cond (nil? cur)                out
                          (= :redirect (peek out))  (pop out)
                          :else                     (conj out (if opaque? {:text cur} cur))))
            sep   (fn [out t] (let [out (flush out)] (conj (if (= :redirect (peek out)) (pop out) out) t)))]
        (if (>= i n)
          (let [out (flush out)] (if (= :redirect (peek out)) (pop out) out))
          (let [c (.charAt ^String s i)
                nxt (when (< (inc i) n) (.charAt ^String s (inc i)))]
            (cond
              (Character/isWhitespace c)
              (if (= c \newline)
                (recur (inc i) nil false (sep out :sep))
                (recur (inc i) nil false (flush out)))

              (or (and (= c \&) (= nxt \&)) (and (= c \|) (= nxt \|)))
              (recur (+ i 2) nil false (sep out :sep))

              ;; `&>f` and `&>>f`: both outputs redirected, not a command put in the background
              (and (= c \&) (= nxt \>))
              (recur (inc i) nil false (flush out))

              (#{\; \| \& \( \)} c)
              (recur (inc i) nil false (sep out ({\( :open \) :close} c :sep)))

              (and (= c \<) (= nxt \<))
              (recur (+ i 2) (str cur) true out)

              ;; `<(…)` and `>(…)` run a command and stand as a word; any other `<` or `>` redirects
              (and (#{\< \>} c) (not= nxt \())
              (let [out (if (and cur (not opaque?) (re-matches #"\d+" cur)) out (flush out))
                    out (if (= :redirect (peek out)) out (conj out :redirect))
                    j   (+ i (cond (#{\> \& \|} nxt) 2 :else 1))]
                (recur j nil false out))

              (= c \')
              (let [end (str/index-of s "'" (inc i))]
                (if end
                  (recur (inc end) (str cur (subs s (inc i) end)) opaque? out)
                  (recur n (str cur (subs s (inc i))) true out)))

              (= c \")
              (let [[j acc op?] (loop [j (inc i), acc (StringBuilder.), op? false]
                                  (if (>= j n)
                                    [j acc true]
                                    (let [d (.charAt ^String s j)]
                                      (cond
                                        (= d \") [(inc j) acc op?]
                                        (and (= d \\) (< (inc j) n))
                                        (recur (+ j 2) (.append acc (.charAt ^String s (inc j))) op?)
                                        (#{\$ \`} d) (recur (inc j) (.append acc d) true)
                                        :else (recur (inc j) (.append acc d) op?)))))]
                (recur j (str cur acc) (or opaque? op?) out))

              (and (= c \\) nxt)
              (recur (+ i 2) (str cur nxt) opaque? out)

              (#{\$ \`} c)
              (recur (inc i) (str cur c) true out)

              :else
              (recur (inc i) (str cur c) opaque? out))))))))

(defn- plain
  "`words` with each the gate cannot read as :opaque: how every reader but `gh-api-pr-merge` takes
   them."
  [words]
  (mapv #(if (map? %) :opaque %) words))

(def ^:private separators #{:sep :open :close})

(defn- scoped-segments
  "The simple commands of a tokenized line, in order, each a vector of words, with :open and
   :close standing between them where a subshell or a substitution begins and ends."
  [tokens]
  (->> (partition-by #(if (separators %) % :word) tokens)
       (mapcat #(cond (= :sep (first %))        nil
                      (separators (first %))    %
                      :else                     [(vec %)]))))

(defn- segments
  "The simple commands of a tokenized line, in order, each a vector of `plain` words."
  [tokens]
  (map plain (remove keyword? (scoped-segments tokens))))

(defn- strip-prefix
  "A simple command without its leading `VAR=value` assignments and `command`."
  [words]
  (let [ws (drop-while #(and (string? %) (re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" %)) words)]
    (vec (if (= "command" (first ws)) (rest ws) ws))))

(def ^:private jj-global-valued
  "jj's global options that take a value, so the word after them is not a
   subcommand."
  #{"-R" "--repository" "--at-op" "--at-operation" "--config" "--config-file" "--color"})

(defn- option-values
  "Values of the options in `names` among `args`, both `--opt v` and `--opt=v`."
  [names args]
  (loop [[a & more] args, out []]
    (cond
      (nil? a) out
      (and (string? a) (names a) (seq more)) (recur (rest more) (conj out (first more)))
      (and (string? a) (some #(str/starts-with? a (str % "=")) names))
      (recur more (conj out (subs a (inc (str/index-of a "=")))))
      :else (recur more out))))

(def ^:private gh-pr-options
  "The options of `gh pr create` and `gh pr edit` the gate knows: those taking a value, and the
   flags taking none. Any other option is one the gate cannot bind."
  {:valued  #{"-t" "--title" "-b" "--body" "-F" "--body-file" "-B" "--base" "-H" "--head"
              "-R" "--repo" "-l" "--label" "-a" "--assignee" "-r" "--reviewer" "-m" "--milestone"
              "-p" "--project" "-T" "--template" "--recover"
              "--add-label" "--remove-label" "--add-reviewer" "--remove-reviewer"
              "--add-assignee" "--remove-assignee" "--add-project" "--remove-project"}
   :flags   #{"-d" "--draft" "-f" "--fill" "--fill-first" "--fill-verbose" "-w" "--web"
              "--dry-run" "--no-maintainer-edit" "--remove-milestone"}
   :dry-run {"--dry-run" true}
   :dashes  :stop})

(def ^:private jj-push-options
  "The options of `jj` around `git push` the gate knows — global and the push's own. `:unsafe` are
   those it binds but will not run a probe with, since they reach past what the push selects (a
   config can name the git a push runs). A `--` leaves the push unbound: nothing a probe appends
   may become an operand."
  {:valued  #{"-R" "--repository" "--at-op" "--at-operation" "--color" "--config" "--config-toml"
              "--config-file" "-b" "--bookmark" "-c" "--change" "-r" "--revisions" "--remote"
              "-N" "--named"}
   :flags   #{"--all" "--tracked" "--deleted" "--allow-new" "--allow-empty-description"
              "--allow-private" "--dry-run" "--ignore-working-copy" "--ignore-immutable"
              "--no-pager" "--quiet" "--debug"}
   :unsafe  #{"--config" "--config-toml" "--config-file"}
   :dry-run {"--dry-run" true}
   :dashes  :unbound})

(def ^:private git-push-options
  "The options of `git` around `push` the gate knows — global and the push's own — as
   jj-push-options are: `:unsafe` ones it binds and runs no probe with, since they run a command or
   a configuration past what the push selects."
  {:valued  #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--repo" "--receive-pack" "--exec"
              "-o" "--push-option" "--recurse-submodules"}
   :flags   #{"-f" "--force" "-u" "--set-upstream" "--tags" "--follow-tags" "--no-follow-tags"
              "--all" "--branches" "--mirror" "-d" "--delete" "--prune" "-v" "--verbose" "-q"
              "--quiet" "--progress" "--no-progress" "--porcelain" "--atomic" "--force-if-includes"
              "--thin" "--no-thin" "--dry-run" "-n" "--no-dry-run" "--verify" "--no-verify"
              "--force-with-lease" "--no-force-with-lease" "--signed" "--no-signed" "-4" "-6"
              "--ipv4" "--ipv6" "-P" "--no-pager"}
   :unsafe  #{"-c" "--receive-pack" "--exec" "-o" "--push-option" "--recurse-submodules" "--verify"
              "--signed"}
   :dry-run {"--dry-run" true "-n" true "--no-dry-run" false}
   :dashes  :unbound})

(defn- bind
  "`args` with every option bound to its value as `spec` names them — `{:opts [[name value] …]
   :operands [w …] :kept [w …] :unbound? b :dry-run? b}`, a flag's value true unless `--flag=v`
   gives one — so no option's value is read as an option. `:unbound?` when a word stands where an
   option might and the gate cannot bind it — an option it does not know, an `:unsafe` one, or a
   word it cannot read, an option's value included, since the shell may split it into options of
   its own — and, per `:dashes`, at a `--` (`:stop` reads the words after it as operands it
   ignores). `:dry-run?` is the effect of the last of the spec's dry-run options, the one the
   program acts on. `:kept` is `args` without any dry-run option: what a probe runs, so no
   argument can undo the dry run the probe adds."
  [{:keys [valued flags unsafe dry-run dashes]} args]
  (let [opt (fn [out n v words]
              (cond-> (update out :opts conj [n v])
                (not (contains? dry-run n)) (update :kept into words)
                (contains? dry-run n)       (assoc :dry-run? (and (get dry-run n) (#{true "true"} v) true))
                (contains? unsafe n)        (assoc :unbound? true)))]
    (loop [[a & more] args, out {:opts [] :operands [] :kept [] :unbound? false :dry-run? false}]
      (cond
        (nil? a)                 out
        (= "--" a)               (cond-> out (= :unbound dashes) (assoc :unbound? true))
        (not (string? a))        (recur more (assoc out :unbound? true))
        (valued a)               (recur (rest more) (cond-> (opt out a (first more) [a (first more)])
                                                      (not (string? (first more))) (assoc :unbound? true)))
        (and (str/starts-with? a "--") (str/includes? a "="))
        (let [[n v] (str/split a #"=" 2)]
          (recur more (cond-> (opt out n v [a])
                        (not (or (valued n) (flags n))) (assoc :unbound? true))))
        (flags a)                (recur more (opt out a true [a]))
        (str/starts-with? a "-") (recur more (-> out (assoc :unbound? true) (update :kept conj a)))
        :else                    (recur more (-> out (update :operands conj a) (update :kept conj a)))))))

(defn- gh-pr-bound
  "A `gh pr <verb>`'s `args` bound as gh-pr-options name them (`bind`)."
  [args]
  (bind gh-pr-options args))

(defn- jj-push
  "`{:repo r :args [word …] :bound b}` when `words` is a `jj git push`, else nil: the push's own
   arguments after `jj`, so the same push can be asked what it would publish, and them bound
   (`bind`). `:repo` is the `-R` value when given. A push whose effective options make it a dry
   run publishes nothing and is nil."
  [words]
  (when (= "jj" (first words))
    (let [args (vec (rest words))
          b    (bind jj-push-options args)]
      (when (and (= ["git" "push"] (take 2 (:operands b))) (not (:dry-run? b)))
        {:repo  (last (keep (fn [[n v]] (when (#{"-R" "--repository"} n) v)) (:opts b)))
         :args  args
         :bound b}))))

(defn- without-repo
  "A bound `jj git push`'s `args` without the `-R` naming its repository: it is asked again from
   that repository, where a relative one would name another."
  [args]
  (loop [[a & more] args, out []]
    (cond
      (nil? a)                                 out
      (#{"-R" "--repository"} a)               (recur (rest more) out)
      (str/starts-with? (str a) "--repository=") (recur more out)
      ((:valued jj-push-options) a)            (recur (rest more) (conj out a (first more)))
      :else                                    (recur more (conj out a)))))

(def ^:private valued-globals
  "Options before or between subcommand words that take a value, so the word after them is not a
   subcommand: jj's and git's globals, and gh's -R/--repo, which every `gh pr` verb inherits."
  (into jj-global-valued #{"-C" "-c" "--git-dir" "--work-tree" "--repo"}))

(defn- command-path
  "The subcommand words of a program's `args` — the words after the program — as its own parser
   finds them: options skipped wherever they stand, a valued global (`valued-globals`) with its
   value. :opaque stands where a word the gate cannot read does, since it may be either. Every
   reader of which subcommand a command runs reads it here."
  [args]
  (loop [[a & more] args, out []]
    (cond
      (nil? a)                 out
      (= :opaque a)            (recur more (conj out :opaque))
      (valued-globals a)       (recur (rest more) out)
      (str/starts-with? a "-") (recur more out)
      :else                    (recur more (conj out a)))))

(defn- without-path
  "`args` with the words of `path` removed, each its first occurrence after the one before: the
   subcommand's own options and operands, wherever its path words stood among them."
  [args path]
  (loop [[a & more :as xs] (seq args), [p & ps :as want] (seq path), out []]
    (cond
      (nil? xs)  out
      (and want (= a p)) (recur more ps out)
      :else      (recur more want (conj out a)))))

(defn- dry-run?
  "Whether `program`'s words after it, `args`, are bound (`bind`) by `options` to a dry run."
  [options args]
  (boolean (and options (:dry-run? (bind options args)))))

(defn- pr-title
  "`{:title t}` when `words` is a `gh pr create`/`gh pr edit` naming a title,
   else nil."
  [words]
  (let [path (take 2 (command-path (rest words)))]
    (when (and (= "gh" (first words)) (= "pr" (first path)) (#{"create" "edit"} (second path)))
      (when-let [t (last (keep (fn [[n v]] (when (#{"-t" "--title"} n) v))
                               (:opts (gh-pr-bound (without-path (rest words) path)))))]
        {:title t}))))

(def ^:private publication-verbs
  "Every way a command publishes that the gate knows of, as the program and the subcommand words
   naming it — with, for a call on the API, a word its target must contain. The one list: what
   `publications` recognises and what the installed hook starts the gate for are both read off
   it, so a verb added here is recognised and reached at once, and none is one and not the other."
  [{:verb :push   :program "jj"  :sub ["git" "push"]   :options jj-push-options}
   {:verb :push   :program "git" :sub ["push"]          :options git-push-options}
   {:verb :create :program "gh"  :sub ["pr" "create"]   :options gh-pr-options}
   {:verb :edit   :program "gh"  :sub ["pr" "edit"]     :options gh-pr-options}
   {:verb :api    :program "gh"  :sub ["api"] :target "pulls"}])

(def ^:private shell-runners
  "Programs that run a command line handed to them as one word. What a word is run as is not
   in its syntax, so this is the one thing the gate is told rather than reads: a string handed to
   one of these is read as a command line of its own; any other string is a value."
  #{"sh" "bash" "zsh" "eval"})

(defn- writes?
  "Whether a `verb` invocation whose words after its subcommand are `args` publishes anything: a
   push and a create always do; an edit only through a title or a word the gate cannot read
   standing as no other option's value; an API call only when it writes — a method other than
   GET, a field, an input, or a word the gate cannot read."
  [verb args]
  (let [free-opaque? (some (fn [[prev w]] (and (= :opaque w)
                                               (not (and (string? prev) (str/starts-with? prev "-")))))
                           (partition 2 1 (cons nil args)))]
    (case verb
      (:push :create) true
      :edit (boolean (or (seq (option-values #{"-t" "--title"} args)) free-opaque?))
      :api  (boolean (or (some #{:opaque} args)
                         (some #(not= "GET" (str/upper-case %)) (option-values #{"-X" "--method"} args))
                         ;; a short option's value may stand joined to it: -XPOST, -Fquery=…
                         (some #(when-let [[_ m] (and (string? %) (re-find #"^-X(.+)$" %))]
                                  (not= "GET" (str/upper-case m)))
                               args)
                         (some #(and (string? %)
                                     (or (#{"-f" "-F" "--field" "--raw-field" "--input"} %)
                                         (re-find #"^--(field|raw-field|input)=|^-[fF]." %)))
                               args))))))

(defn- publication
  "The publication a simple command's words `ws` name, or nil: `{:verb v :direct? b}`, `:direct?`
   when its program is the command's first word — anything else runs it through a wrapper the
   gate does not read, or as a command line handed to a shell. The program is found wherever it
   stands, so no wrapper needs naming; a word the gate cannot read may stand for an option. One
   its verb's options bind to a dry run (`dry-run?`) publishes nothing."
  [ws]
  (or (some (fn [i]
                (let [program (nth ws i)
                      words   (filterv string? (command-path (drop (inc i) ws)))]
                  (some (fn [{:keys [verb sub target] :as row}]
                          (when (and (= program (:program row))
                                     (= sub (take (count sub) words))
                                     (or (nil? target)
                                         ;; after the subcommand, the order `verb-pattern` matches
                                         (some #(and (string? %) (str/includes? % target))
                                               (rest (drop-while #(not= (last sub) %)
                                                                 (drop (inc i) ws)))))
                                     (writes? verb (drop (inc i) ws))
                                     (not (dry-run? (:options row) (drop (inc i) ws))))
                            {:verb verb :direct? (zero? i)}))
                        publication-verbs)))
              (keep-indexed (fn [i w] (when (string? w) i)) ws))
        ;; A command line handed to a shell, wherever the shell stands.
        (some (fn [w]
                (when (string? w)
                  (some #(some-> (publication (strip-prefix %)) (assoc :direct? false))
                        (segments (tokenize w)))))
              (rest (drop-while #(not (shell-runners %)) ws)))))

(defn- unread
  [what]
  {:kind :unread :what what})

(defn ^{:malli/schema [:=> [:cat :string :string] [:vector :map]]}
  publications
  "What a Bash command would publish, in order: `{:kind :push :dir d :args [word …]}` for a
   `jj git push`, `{:kind :title :dir d :title t}` for a titled `gh pr create`/`edit`, and
   `{:kind :unread :what <why>}` for every other command naming a publication (`publication`)
   — one the gate cannot attribute: a push or title decided by a substitution, one run in a
   directory a `cd` left unknown or through a wrapper or a shell, a `gh pr create` naming no
   title, a `git push` or a `gh api` write, which publish around jj. `:dir` is where the command
   runs — `cwd`, moved by any `cd` earlier on the line."
  [command cwd]
  (loop [[ws & more] (map strip-prefix (segments (tokenize command)))
         dir cwd
         out []]
    (if (nil? ws)
      out
      (if (= "cd" (first ws))
        (let [to (second ws)]
          (if (or (nil? to) (= :opaque to) (= "-" to))
            (recur more nil out)
            (recur more (when dir (str (fs/normalize (fs/path dir (str/replace to #"^~(?=/|$)" (System/getProperty "user.home")))))) out)))
        (let [{:keys [verb direct?] :as pub} (publication ws)
              push  (when (= :push verb) (jj-push ws))
              title (when (#{:create :edit} verb) (pr-title ws))]
          (recur more dir
                 (cond
                   (nil? pub) out

                   (nil? dir)
                   (conj out (unread "it runs in a directory a `cd` left unknown"))

                   (not direct?)
                   (conj out (unread "it runs through a wrapper or a shell the gate does not read — run `jj git push` or `gh pr` as the command itself"))

                   (and push (not-any? #{:opaque} (:args push)))
                   (conj out {:kind :push
                              :dir  (if-let [r (:repo push)] (str (fs/normalize (fs/path dir r))) dir)
                              :args (without-repo (:args push))})

                   push
                   (conj out (unread "a push argument is decided when the shell runs it"))

                   (= :push verb)
                   (conj out (unread "it publishes around jj — push with `jj git push`"))

                   (string? (:title title))
                   (conj out {:kind :title :dir dir :title (:title title)})

                   title
                   (conj out (unread "the PR title is decided when the shell runs it"))

                   (= :create verb)
                   (conj out (unread "`gh pr create` names no title for the gate to read — pass `--title`"))

                   :else
                   (conj out (unread "it publishes in a way the gate does not read — publish with `jj git push` and `gh pr` with a literal `--title`")))))))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:vector :map]]}
  checks
  "What a Bash command would publish that the project's hook should judge, in
   order: `{:kind :push :dir d :args [word …]}` for a `jj git push`, and
   `{:kind :title :dir d :title t}` for a titled `gh pr create`/`edit`. `:dir`
   is where the command runs — `cwd`, moved by any `cd` earlier on the line, and by a push's
   `-R`, which its `:args` no longer carry.

   `publications` without what the gate cannot read: a title or a push argument
   decided by a substitution, a `cd` into one, contributes no check for that
   part. That is the failing-open contract, applied before anything runs."
  [command cwd]
  (filterv #(not= :unread (:kind %)) (publications command cwd)))

;; ── the project's hook ──────────────────────────────────────────────────────

(def ^:private timeout-ms
  "How long one subprocess — the project's hook, or jj asked what a push would
   publish — may take before the gate gives up and lets the command through. A
   message hook that needs longer is doing something the gate cannot wait on
   inside a tool call."
  10000)

(defn- run
  "Run `cmd` in `dir`, stderr folded into stdout. `{:exit n :out s}`, or nil
   when it could not be run or did not finish within `timeout-ms`."
  [dir cmd]
  (let [r (launch/call! (mapv str cmd) {:dir dir :err :out :timeout-ms timeout-ms})]
    (when (contains? r :exit)
      {:exit (:exit r) :out (str (:out r))})))

(defn- sh-out
  "stdout of `cmd` run in `dir`, trimmed, or nil when it fails."
  [dir & cmd]
  (let [r (run dir (vec cmd))]
    (when (= 0 (:exit r)) (str/trim (:out r)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  commit-msg-hook
  "The executable `commit-msg` hook of the git repository behind `dir`, or nil.

   Behind a jj workspace that is the repository holding its store (`jj git
   root`); otherwise the git repository `dir` is in. Resolved through
   `--git-path`, so a `core.hooksPath` the repository sets is honoured — a
   relative one from the top of the working tree `dir` is in, where git runs its
   hooks. A hook that is not executable is one git would skip, and so does this."
  [dir]
  (when (fs/directory? dir)
    (let [jj-dir  (sh-out dir "jj" "git" "root")
          git-dir (or jj-dir (sh-out dir "git" "rev-parse" "--absolute-git-dir"))
          set-to  (when git-dir
                    (not-empty (sh-out dir "git" (str "--git-dir=" git-dir) "config" "--type=path" "core.hooksPath")))
          hooks   (cond
                    (nil? git-dir)              nil
                    (nil? set-to)               (sh-out dir "git" (str "--git-dir=" git-dir) "rev-parse" "--git-path" "hooks")
                    (fs/absolute? set-to)       set-to
                    :else                       (some-> (if jj-dir
                                                          (sh-out dir "jj" "root")
                                                          (sh-out dir "git" "rev-parse" "--show-toplevel"))
                                                        (fs/path set-to)))
          ;; git answers the default hooks path from where it was asked, or absolute
          hook    (when hooks (fs/path dir hooks "commit-msg"))]
      (when (and hook (fs/regular-file? hook) (fs/executable? hook))
        (str (fs/canonicalize hook))))))

(defn- run-hook
  "Run `hook` on `message` as git would — the message in a file, its path the
   one argument — from `dir`. `{:rejected? b :output s}`, or nil when the hook
   could not be run to an answer."
  [hook dir message]
  (let [f (fs/create-temp-file {:prefix "nido-commit-msg-"})]
    (try
      (spit (str f) message)
      (when-let [r (run dir [hook (str f)])]
        {:rejected? (not (zero? (:exit r))) :output (str/trim (:out r))})
      (finally (fs/delete-if-exists f)))))

(def ^:private record-sep "\u001e")
(def ^:private field-sep "\u001f")

(defn- probe
  "The output of `program` run in `dir` on `args` as a dry run, or nil when it cannot be run as one
   or does not succeed. The one way the gate runs a command's own arguments: they are bound by
   `options` (`bind`), any dry-run option among them is dropped and `dry-run` — the flags making
   the run a dry one — appended after them, so no argument can undo it; and it is not run at all
   when they cannot all be bound, or one is an option it will not run (`:unsafe`)."
  [dir program options args dry-run]
  (let [{:keys [kept unbound?]} (bind options args)]
    (when-not unbound?
      (when-let [r (run dir (-> [program] (into kept) (into dry-run)))]
        (when (zero? (:exit r)) (:out r))))))

(defn- pushed-heads
  "The commit ids a push would move or add a remote bookmark to, as jj reports
   them for the same arguments as a dry run (`probe`) — so every way a push selects
   bookmarks (named, `-c`, `--all`, `--tracked`, jj's default) is jj's to
   decide, not the gate's. Nil when jj cannot answer; [] when nothing moves."
  [dir args]
  (when-let [out (probe dir "jj" jj-push-options args ["--dry-run"])]
    (vec (distinct (map second (re-seq #"\bto ([0-9a-f]{6,})\]" out))))))

(defn ^{:malli/schema [:=> [:cat :string [:vector :string]] [:maybe [:vector :map]]]}
  push-range
  "`[{:change c :description d}]` for every commit the push would publish that
   carries a description: reachable from a head it would move, and from no
   remote bookmark; [] when the push moves nothing. Nil when jj cannot answer."
  [dir args]
  (when-let [heads (pushed-heads dir args)]
    (if (empty? heads)
      []
      (let [revset (str "::(" (str/join " | " heads) ") ~ ::remote_bookmarks()")
          out    (sh-out dir "jj" "log" "--no-graph" "--ignore-working-copy" "-r" revset
                         "-T" (str "change_id.short() ++ \"" field-sep "\" ++ description ++ \"" record-sep "\""))]
      (when out
        (vec (for [rec (str/split out (re-pattern record-sep))
                   :let [[change desc] (str/split (str/triml rec) (re-pattern field-sep) 2)]
                   :when (and change (not (str/blank? desc)))]
               {:change change :description desc})))))))

;; ── acts another gate judges ──────────────────────────────────────────────

(def ^:private gh-api-valued
  "The options of `gh api` taking a value that decides nothing about what the call writes."
  #{"-q" "--jq" "-H" "--header" "-t" "--template" "--cache" "-p" "--preview" "--hostname"})

(defn- gh-api-call
  "`gh api`'s `args` — words, one the gate cannot read as `{:text t}` — as `{:method m :fields [w …]
   :input? b :operands [w …] :unsure? b}`: `m` upper-cased, :unread where the gate cannot read it,
   nil when none is given. `:unsure?` when a word may be any option: one the gate cannot read whose
   written text does not begin as something else."
  [args]
  (let [text   #(if (map? %) (:text %) %)
        ;; what stands before the first substitution: known whatever the shell makes of the rest
        lead   #(if (map? %) (re-find #"^[^$`]*" (:text %)) %)
        method #(if (map? %) :unread (some-> % str/upper-case))
        after  (fn [w n] (if (map? w) {:text (subs (:text w) n)} (subs w n)))]
    (loop [[a & more] args, out {:fields [] :operands []}]
      (if (nil? a)
        out
        (let [l (lead a)
              joined (re-find #"^(?:-[fFX]=?(?=.)|--(?:field|raw-field|method|input)=)" (text a))]
          (cond
            (#{"-X" "--method"} a)                        (recur (rest more) (assoc out :method (method (first more))))
            (#{"-f" "-F" "--field" "--raw-field"} a)      (recur (rest more) (update out :fields conj (or (first more) "")))
            (= "--input" a)                               (recur (rest more) (assoc out :input? true))
            (gh-api-valued a)                             (recur (rest more) out)
            (and joined (str/starts-with? l joined))
            (let [v (after a (count joined))]
              (recur more (cond (re-find #"^(-X|--method)" joined) (assoc out :method (method v))
                                (= "--input=" joined)              (assoc out :input? true)
                                :else                              (update out :fields conj v))))
            (and (map? a) (or (= "" l) (re-matches #"-[^=]*" l))) (recur more (-> out (assoc :unsure? true) (update :operands conj a)))
            (str/starts-with? l "-")                      (recur more out)
            :else                                         (recur more (update out :operands conj a))))))))

(defn- merging-document?
  "Whether `fields` may send GitHub a GraphQL document that merges a pull request or puts one in a
   merge queue. A document changes nothing without a `mutation`. One the gate can read only in part
   may hold one, unless it opens as a query: an anonymous query is the only operation its document
   may hold, and which of several runs is named by an `operationName`."
  [fields]
  (let [text  #(if (map? %) (:text %) %)
        named (some #(str/starts-with? (text %) "operationName") fields)]
    (boolean
     (or (some (fn [f]
                 (let [t (text f)]
                   (cond
                     (re-find #"^[^=]*=@" t) true
                     (string? f)             false
                     ;; which field it is, is itself decided by the shell
                     (not (re-find #"^[A-Za-z_\[\]]+=" t)) true
                     (not (str/starts-with? t "query=")) false
                     :else (or named (str/includes? t "mutation")
                               (not (re-find #"^query=\s*(\{|query\b)" t))))))
               fields)
         (and (some #(str/includes? (text %) "mutation") fields)
              (some #(re-find #"(?i)merge|enqueue" (text %)) fields))))))

(defn- gh-api-pr-merge
  "`{:verb \"api\"}` when `words` are a `gh api` call that writes and may merge a pull request, else
   nil; with `:unread? true` when it may only because the gate cannot read a word of it. It writes by a method other than GET, a field, an input, or a word that may be any of these
   (`gh-api-call`). It may merge by a `pulls/<n>/merge` path or one the gate cannot read, a GraphQL
   document that merges (`merging-document?`) or is read from a file or stdin, or a word the gate
   cannot tell from an option. Any other write to a pull request opens or edits it, which is not a
   merge."
  [words]
  (when (and (= "gh" (first words)) (= "api" (first (command-path (plain (rest words))))))
    (let [{:keys [method fields input? operands unsure?]} (gh-api-call (without-path (rest words) ["api"]))
          text #(if (map? %) (:text %) %)]
      (when (or unsure?
                (and (or input? (and method (not= "GET" method)) (and (seq fields) (not= "GET" method)))
                     (if (some #(re-find #"(?i)(^|/)graphql/?$" (text %)) operands)
                       (or input? (merging-document? fields))
                       (some #(or (map? %) (re-find #"pulls/[^/\s]+/merge" %)) operands))))
        (cond-> {:verb "api"}
          (or unsure? input? (= :unread method) (some map? (concat fields operands))
              (some #(re-find #"^[^=]*=@" (text %)) fields)) (assoc :unread? true))))))

(defn- nido-task
  "`{:task t :args [word …]}` when `words` run a nido task — `bb … nido:<verb>` or the `nido`
   shell wrapper's `nido <verb>` — else nil."
  [words]
  (let [strs (filterv string? words)]
    (or (when (= "bb" (first strs))
          (when-let [i (first (keep-indexed (fn [i w] (when (str/starts-with? w "nido:") i)) strs))]
            {:task (nth strs i) :args (subvec (vec words) (inc (.indexOf ^java.util.List (vec words) (nth strs i))))}))
        (when (and (= "nido" (first words)) (string? (second words)) (str/includes? (second words) ":"))
          {:task (str "nido:" (second words)) :args (vec (drop 2 words))}))))

(defn- gh-pr
  "`{:verb v}` when `words` are a `gh pr <verb>`, its path read as gh binds it (`command-path`),
   else nil. A `gh` whose subcommand or `pr` verb the gate cannot read may be any, a merge
   included, and is `{:verb :unread}`."
  [words]
  (when (= "gh" (first words))
    (let [[sub verb] (command-path (rest words))]
      (cond
        (= :opaque sub)                         {:verb :unread}
        (and (= "pr" sub) (= :opaque verb))     {:verb :unread}
        (and (= "pr" sub) (string? verb))       {:verb verb}))))

(def ^:private act-readers
  "Every act `acts` reads, as the words naming it and the reader of a simple command's words, as
   `tokenize` gives them — run
   in a directory, nil when a `cd` left it unknown — answering the act or nil. The one list: what
   `acts` reads, what it reads a later word or a shell's command line for, and what the installed
   hook starts the gate for are all read off it, so an act added here is read and reached at once."
  [{:words ["gh" "pr"]
    :read  (fn [words _] (some-> (gh-pr (plain words)) (assoc :kind :gh-pr)))}
   {:words ["gh" "api"]
    :read  (fn [words _] (some-> (gh-api-pr-merge words) (assoc :kind :gh-pr)))}
   {:words ["nido" ":"]
    :read  (fn [words dir] (some-> (nido-task (plain words)) (assoc :kind :nido-task :dir dir)))}])

(def ^:private act-named
  "Whether a word names, as text, an act `act-readers` reads: its words in order."
  (let [res (for [{:keys [words]} act-readers]
              (re-pattern (str/join "[\\s\\S]*"
                                    (map #(if (re-matches #"\w+" %) (str "\\b" % "\\b") (java.util.regex.Pattern/quote %))
                                         words))))]
    (fn [w] (and (string? w) (boolean (some #(re-find % w) res))))))

(defn- quoted-substitutions
  "The command lines a shell command runs in backticks, or in a `$(…)` inside double quotes, which
   `tokenize` reads as part of one word: `x=\"$(cmd)\"` runs `cmd` as surely as `cmd` alone. Text in single quotes
   runs nothing, nor does a heredoc's whose delimiter is quoted."
  [command]
  (let [^String s (str/replace command #"<<-?\s*(['\"])(\w+)\1([^\n]*)\n[\s\S]*?(?:\n\s*\2(?=\n|$)|$)" "$3")
        n (count s)]
    (loop [i 0, quote nil, out []]
      (if (>= i n)
        out
        (let [c (.charAt s i)]
          (cond
            (and (= c \\) (not= quote \')) (recur (+ i 2) quote out)
            (and (= c \') (nil? quote))     (recur (inc i) \' out)
            (and (= c \') (= quote \'))     (recur (inc i) nil out)
            (and (= c \") (not= quote \'))  (recur (inc i) (when (nil? quote) \") out)
            (and (= quote \") (= c \$) (< (inc i) n) (= \( (.charAt s (inc i))))
            ;; the matching `)`, parentheses counted outside the quotes the substitution holds
            (let [end (loop [j (+ i 2), depth 1, q nil]
                        (if (>= j n)
                          n
                          (let [d (.charAt s j)]
                            (cond
                              (and (= d \\) (not= q \')) (recur (+ j 2) depth q)
                              q                          (recur (inc j) depth (when (not= d q) q))
                              (#{\' \"} d)               (recur (inc j) depth d)
                              (= d \()                   (recur (inc j) (inc depth) q)
                              (= d \))                   (if (= 1 depth) j (recur (inc j) (dec depth) q))
                              :else                      (recur (inc j) depth q)))))]
              (recur (inc end) quote (conj out (subs s (min n (+ i 2)) (min n end)))))
            (and (= c \`) (not= quote \'))
            (let [end (or (str/index-of s "`" (inc i)) n)]
              (recur (inc end) quote (conj out (subs s (inc i) end))))
            :else (recur (inc i) quote out)))))))

(defn- text-of
  "A word as written, whether or not the gate can read its value."
  [w]
  (if (map? w) (:text w) w))

(defn- expansion
  "The variable expansion at the `$` at index `i` of `s`, or nil: `{:var n :end j}`, `j` the index
   after it, with `:op` and `:word` for one naming a word to stand in its place — `${n:-w}`,
   `${n:=w}`, `${n:+w}`, and each without its colon. `quote` is the quote it stands in: a single
   quote is a plain character within double ones. A brace nothing closes runs to the end of `s`."
  [^String s i quote]
  (when-let [[all brace n] (re-find #"^\$(\{)?([A-Za-z_][A-Za-z0-9_]*)" (subs s i))]
    (let [size  (count s)
          start (+ i (count all))]
      (if-not brace
        {:var n :end start}
        (let [end (loop [j start, depth 1, q nil]
                    (if (>= j size)
                      size
                      (let [c (.charAt s j)]
                        (cond
                          (= q \')                           (recur (inc j) depth (when (not= c \') q))
                          (= c \\)                           (recur (+ j 2) depth q)
                          q                                  (recur (inc j) depth (when (not= c q) q))
                          (or (= c \") (and (= c \') (not= quote \"))) (recur (inc j) depth c)
                          (str/starts-with? (subs s j (min size (+ j 2))) "${") (recur (+ j 2) (inc depth) q)
                          (= c \})                           (if (= 1 depth) j (recur (inc j) (dec depth) q))
                          :else                              (recur (inc j) depth q)))))
              [_ op word] (re-matches #"(?s):?([-=+])(.*)" (subs s start end))]
          (cond-> {:var n :end (min size (inc end))}
            op (assoc :op op :word word)))))))

(defn- replaced
  "`s`, which stands after `before` and inside `quote`, with each expansion of variable `n` outside
   single quotes replaced by what `put` answers for it, what stands before it and the quote it
   stands in; one `put` answers nil for stays."
  [^String s n quote before put]
  (let [size (count s)]
    (loop [i 0, quote quote, out (StringBuilder.)]
      (if (>= i size)
        (str out)
        (let [c    (.charAt s i)
              use  (when (and (= c \$) (not= quote \')) (expansion s i quote))
              text (when (= n (:var use)) (put use (str before out) quote))]
          (cond
            text (recur (long (:end use)) quote (.append out ^String text))
            (and (= c \\) (not= quote \') (< (inc i) size))
            (recur (+ i 2) quote (.append out (subs s i (+ i 2))))
            :else (recur (inc i)
                         (cond (= c quote)                        nil
                               (and (nil? quote) (#{\' \"} c)) c
                               :else                              quote)
                         (.append out c))))))))

(def ^:private assignment #"(?s)([A-Za-z_][A-Za-z0-9_]*)(\+?)=(.*)")

(def ^:private before-a-command
  "The words of the shell's grammar a simple command may stand after."
  #{"do" "then" "else" "elif" "if" "while" "until" "{" "!" "time" "command" "builtin"})

(def ^:private declarers
  "The builtins whose arguments the shell reads as assignments."
  #{"export" "declare" "typeset" "local" "readonly"})

(defn- in-assignment?
  "Whether what follows `before`, outside quotes, stands in the value of an assignment, where the
   shell parts no words: `B=$A`, but not a program's argument of that form."
  [before]
  (let [[word & prior] (map text-of (take-while (complement keyword?) (rseq (tokenize (str before "x")))))
        [program]      (drop-while #(or (re-matches assignment %) (before-a-command %)) (reverse prior))]
    (boolean (and word (re-matches assignment word)
                  (or (nil? program) (declarers program))))))

(defn- filled
  "`command` with variable `n` filled in as the shell fills in `value`: outside quotes its
   whitespace parts words, inside double quotes or in an assignment it stays within the word, and in
   single quotes nothing is filled in. Every other character of `value` stands for itself.
   `${n:+w}` is filled in with `w`; an expansion that cuts or rewrites the value, with all of it.
   With a nil `value`, only each expansion naming a word is filled in, with that word, as where the
   environment decides whether `n` is set."
  [command n value]
  (let [bare (some-> value (str/replace #"[^\sA-Za-z0-9_./:@%+=,-]" #(str "\\" %)) (str/replace #"\s+" " "))
        held (some-> value (str/replace #"[\\\"$`]" #(str "\\" %)))]
    (letfn [(put [{:keys [op word]} before quote]
              (let [whole? (and (nil? quote) (in-assignment? before))]
                (cond
                  (if value (= "+" op) op)
                  (cond
                    whole? (str \" (replaced (str/replace word #"(?s)(\\.)|[\"']" "$1") n \" before put) \")
                    quote  (replaced (str/replace word #"(?s)(\\.)|\"" "$1") n quote before put)
                    :else  (replaced word n quote before put))

                  (nil? value) nil
                  whole?       (str \" held \")
                  quote        held
                  :else        bare)))]
      (replaced command n nil "" put))))

(def ^:private most-readings
  "How many ways of filling in one command are read at most, those of the command lines it hands to
   a shell among them: each costs a parse, and the gate answers within a bound. A command with more
   is one the gate cannot read (`acts-in`), never one read in part."
  64)

(defn- handed-lines
  "The command lines a simple command's words `ws` hand to a shell, wherever the shell stands."
  [ws]
  (map text-of (rest (drop-while #(not (shell-runners %)) ws))))

(defn- nested-lines
  "The command lines `command` runs from inside a word: substituted in a quoted one, or handed to a
   shell."
  [command]
  (concat (quoted-substitutions command)
          (mapcat handed-lines (remove keyword? (scoped-segments (tokenize command))))))

(defn- variables-in
  "The variables standing in `text`, a word the gate cannot read."
  [text]
  (map second (re-seq #"\$\{?([A-Za-z_][A-Za-z0-9_]*)" text)))

(defn- settings-in
  "What `command`, and every command line nested in it, sets variables to, by an assignment, by
   `${n:=w}` or as a word of a `for` list: `{:var n :append? b :value w}`, `w` a word as `tokenize` gives it."
  [command]
  (let [tokens (tokenize command)]
    (concat
     (for [i     (range (count command))
           :when (str/starts-with? (subs command i (min (count command) (+ i 2))) "${")
           :let  [{:keys [var op word]} (expansion command i nil)]
           :when (= "=" op)
           :let  [v (str/replace word #"(?s)\\(.)|[\"']" "$1")]]
       {:var var :value (if (re-find #"[$`]" v) {:text v} v)})
     (for [t tokens
           :when (not (keyword? t))
           :let [[_ n plus v] (re-matches assignment (text-of t))]
           :when n]
       {:var n :append? (= "+" plus) :value (if (map? t) {:text v} v)})
     (for [ws    (remove keyword? (scoped-segments tokens))
           :let  [[_ n & listed] (drop-while #(not= "for" %) ws)]
           :when (and (string? n) (= "in" (first listed)))
           w     (rest listed)]
       {:var n :value w})
     (mapcat settings-in (nested-lines command)))))

(defn- values-of
  "The literals `settings` (`settings-in`) set variable `n` to, after those of `outer`, a function
   from a variable to what the enclosing commands set it to. One appended by `+=`, or written with
   `n` itself, is also joined to each value before it. Values differing only in their digits are
   read alike by every act reader, so one stands for them all."
  [settings outer n]
  (let [unlike (fn [vs] (->> vs
                             (reduce (fn [[seen out] v]
                                       (let [shape (str/replace v #"\d+" "0")]
                                         (if (seen shape) [seen out] [(conj seen shape) (conj out v)])))
                                     [#{} []])
                             second
                             ;; past what is read of one command, more change nothing
                             (take (inc most-readings))))]
    (reduce (fn [vs {:keys [append? value]}]
              (let [text (text-of value)]
                (cond
                  (string? value)
                  (unlike (concat vs [value] (when append? (map #(str % value) vs))))

                  (and (= #{n} (set (variables-in text))) (not (re-find #"\$\(|`|<<" text)))
                  (unlike (concat vs (for [v vs]
                                       (str (when append? v)
                                            (replaced text n \" "" (constantly v))))))

                  :else vs)))
            (unlike (outer n))
            (filter #(= n (:var %)) settings))))

(defn- gh-reads
  "The variables standing in a word of a `gh` command `command` runs, wherever the program stands,
   in a command line nested in it too."
  [command]
  (concat (for [ws    (remove keyword? (scoped-segments (tokenize command)))
                w     (drop-while #(not= "gh" %) ws)
                :when (map? w)
                n     (variables-in (:text w))]
            n)
          (mapcat gh-reads (nested-lines command))))

(defn- spelled-out
  "`command` with each variable a `gh` command of it reads filled in by what the command itself, or
   one enclosing it (`outer`), sets it to (`values-of`), and by the word an expansion of it names
   (`${n:-w}`), lazily: one reading for each combination of several. One set by a substitution, by
   `read`, or outside the command, and naming no word, stays as it stands."
  [command outer]
  (letfn [(settle [c done]
            (lazy-seq
             (let [settings (settings-in c)
                   values   (memoize #(when-not (done %) (seq (values-of settings outer %))))
                   ;; the command with the words `n`'s expansions name in their place, if they name any
                   worded   (memoize (fn [n] (let [w (filled c n nil)] (when (not= w c) w))))
                   open?    #(or (values %) (worded %))
                   ;; the variables the values of `n` are written with
                   within   (fn [n] (for [{:keys [var value]} settings
                                          :when (and (= n var) (map? value))
                                          v (variables-in (:text value))
                                          :when (not= n v)]
                                      v))
                   wanted   (loop [ns (distinct (gh-reads c)), out []]
                              (if (seq ns)
                                (recur (distinct (remove (set (into out ns)) (mapcat within ns))) (into out ns))
                                (filter open? out)))
                   ;; one written with another is filled in after it
                   n        (or (first (remove #(some open? (within %)) wanted)) (first wanted))]
               (if n
                 (concat (mapcat #(settle % (conj done n)) (distinct (map #(filled c n %) (values n))))
                         ;; `n` itself may still stand elsewhere, so it is not done
                         (when-let [w (worded n)] (settle w done)))
                 [c]))))]
    (settle command #{})))

(declare acts*)

(defn- acts-in
  "What `command` does, read as written and in every way it can be filled in (`spelled-out`), the
   command lines nested in it among them. `outer` answers what the enclosing commands set a variable
   to. `left` counts the readings still allowed: where they run out before the ways do, the rest may
   be any `gh` command, a merge included, and one act says so."
  [command cwd outer left]
  (let [found (acts* command cwd outer left)]
    (loop [ways (remove #{command} (spelled-out command outer)), more []]
      (cond
        (or (empty? ways) (neg? @left))
        ;; the same call read as written and filled in is one act
        (into found (comp (remove (comp (into #{} (map :verb) found) :verb)) (distinct)) more)

        (neg? (vswap! left dec))
        (recur nil (conj more {:kind :gh-pr :verb :unread :unread? true}))

        :else
        (recur (rest ways)
               (into more (filter #(= :gh-pr (:kind %))) (acts* (first ways) cwd outer left)))))))

(defn- acts*
  "`acts-in` of `command` as written, in a directory nil when a `cd` left it unknown — as a command line handed to a shell is
   read, in whatever directory its own line left. A `cd` in a subshell or a substitution moves only
   what runs inside it; `pushd` and `popd` leave the directory unknown. A command line substituted
   inside a quoted word is read too, in `cwd` when the line changes directory nowhere."
  [command cwd outer-values left]
  (let [settings  (delay (settings-in command))
        inherited #(values-of @settings outer-values %)]
    (loop [[ws & more] (map #(if (keyword? %) % (strip-prefix %)) (scoped-segments (tokenize command)))
           dir cwd
           outer ()
           out (into [] (mapcat #(acts-in % (when-not (re-find #"\b(cd|pushd|popd)\b" command) cwd) inherited left))
                     (quoted-substitutions command))]
      (cond
        (nil? ws)      out
        (= :open ws)   (recur more dir (conj outer dir) out)
        (= :close ws)  (recur more (first outer) (rest outer) out)
        (#{"cd" "pushd" "popd"} (first ws))
          (let [to (second ws)]
            (recur more (when (and dir (= "cd" (first ws)) (string? to) (not= "-" to))
                          (str (fs/normalize (fs/path dir (str/replace to #"^~(?=/|$)" (System/getProperty "user.home"))))))
                   outer out))
        :else
          (let [direct (fn [words] (some #((:read %) words dir) act-readers))
                ;; The program wherever it stands: a wrapper (`nice`, `env`, `xargs` …) runs it as
                ;; surely as the shell does.
                act    (some #(when (string? (nth ws %)) (direct (subvec ws %))) (range (count ws)))
                ;; A command line handed to a shell is read as one, since it acts as surely as the
                ;; shell does — always, whatever another of the words reads as.
                inner  (into [] (mapcat #(acts-in % dir inherited left)) (handed-lines ws))
                ;; Anything else naming one of these past the first word runs it through something
                ;; the gate does not read.
                hidden (when-not (or act (seq inner)) (some act-named (rest ws)))]
            (recur more dir outer
                   (cond-> (into (cond-> out act (conj act)) inner)
                     hidden (conj (unread "it runs through a wrapper or a shell the gate does not read")))))))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:vector :map]]}
  acts
  "What a Bash command run in `cwd` would do that a caller judges on its own terms, in order — one
   act per reader of `act-readers`: `{:kind :gh-pr :verb v}` for each `gh pr <verb>`, and
   `{:kind :gh-pr :verb \"api\"}` (`:unread? true` when it may only be one) for each `gh api` write that may merge a pull request
   (`gh-api-pr-merge`); `{:kind :nido-task :task t :args [word …] :dir d}` for each nido task it
   runs, `d` the directory it runs in — nil when a `cd` left it unknown; and
   `{:kind :unread :what <why>}` for each of these it cannot read: a later word naming one, unless
   it is a command line handed to a shell that yields one. Each is found wherever its program
   stands, so a wrapper (`nice`, `env` …) hides none. A `gh` command, an option's value
   included, is read with each variable the command itself sets filled in as the shell would (`spelled-out`),
   and one with more ways to fill it in than the gate reads is `{:kind :gh-pr :verb :unread
   :unread? true}`; what a substitution, a file or
   the environment puts into one is not seen, and is taken as part of the word it stands in."
  [command cwd]
  (acts-in command cwd (constantly nil) (volatile! most-readings)))

(defn- check-rejection
  "The first rejection `check` meets, as `{:subject s :output o :hook h}`, or nil."
  [{:keys [kind dir args title]}]
  (when-let [hook (commit-msg-hook dir)]
    (case kind
      :push  (some (fn [{:keys [change description]}]
                     (let [r (run-hook hook dir description)]
                       (when (:rejected? r)
                         {:hook hook :output (:output r)
                          :subject (str "commit " change " (\"" (first (str/split-lines description)) "\")")})))
                   (push-range dir args))
      :title (let [r (run-hook hook dir title)]
               (when (:rejected? r)
                 {:hook hook :output (:output r) :subject (str "PR title \"" title "\"")})))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  verdict
  "Why the command in a Claude Code `PreToolUse` input must not run, or nil to
   let it. The reason names what was rejected, the hook that rejected it, and
   the hook's own output — it is what the agent reads instead of a push."
  [{:keys [tool_name tool_input cwd]}]
  (try
    (when (and (= "Bash" tool_name) (string? (:command tool_input)) (string? cwd))
      (some (fn [c]
              (when-let [{:keys [subject hook output]} (check-rejection c)]
                (str "Blocked by nido's commit gate: the project's commit-msg hook (" hook
                     ") rejects the " subject ".\n\n" output "\n\n"
                     "Reword it to the project's convention"
                     (when (= :push (:kind c)) " (`jj describe -r <change> -m …`)")
                     " and run the command again.")))
            (checks (:command tool_input) cwd)))
    (catch Throwable _ nil)))

;; ── installing it ───────────────────────────────────────────────────────────

(def ^:private hook-timeout-s
  "The host's bound on the whole gate, in seconds: a few hook runs at
   `timeout-ms` each, plus bb's start."
  60)

(defn- verb-pattern
  "A shell `case` pattern matching any text holding a verb's words in order — so any command
   `publication` could recognise as it, whatever stands between them."
  [{:keys [program sub target]}]
  (str "*" (str/join "*" (map #(str "'" % "'") (concat [program] sub (when target [target])))) "*"))

(def ^:private opaque-marks
  "What `tokenize` reads a word as :opaque for, as it stands in the text once quotes and
   backslashes are removed: a substitution's `$`, a backtick, a heredoc's `<<`."
  ["$" "`" "<<"])

(def ^:private act-patterns
  "The `case` patterns for what `acts` reads, read off `act-readers`: any text holding a reader's
   words in order — or its program followed by its first words and then a word the parse cannot
   read (`opaque-marks`), which may stand for the next of them, as `command-path` reads one. A
   nido task is matched by what `nido-task` needs of the text — `nido` with a `:` somewhere after
   it, as both `nido:<verb>` and the wrapper's `nido <verb>` have whatever separates the words —
   never by its spelling."
  (let [pattern (fn [words] (str "*" (str/join "*" (map #(str "'" % "'") words)) "*"))]
    (distinct
     (for [{:keys [words]} act-readers
           ws (cons words (for [i (range 1 (count words)), m opaque-marks]
                            (conj (subvec words 0 i) m)))]
       (pattern ws)))))

(defn- clutch-env
  "The shell prefix pinning the gate to the clutch the session belongs to, whatever NIDO_HOME the
   agent's environment holds."
  []
  (clutch/shell-env (clutch/child-env)))

(defn- gate-command
  "The shell command the host runs on each Bash call. It reads the host's JSON
   once and starts bb only when the command could name a publication — read off
   `publication-verbs`, as `publications` is — or an act `acts` reads, so nothing
   either recognises goes unchecked. The patterns are matched against the text with every quote
   and backslash removed, because `tokenize` removes them before either reads a word: `ni''do`
   and `g\\h` are the words `nido` and `gh` to the parse, and must be to the prefilter. Every
   other Bash call costs a `tr` and a shell `case`, and no bb start. The gate runs against the
   session's clutch. The host blocks on exit 2 alone, so in a turn the core runs a gate that could
   not run blocks the command; in a person's session it lets it through."
  []
  (str "i=$(cat); case \"$(printf '%s' \"$i\" | tr -d \"\\\\\\\\'\\\"\")\" in "
       (str/join "|" (concat (map verb-pattern publication-verbs) act-patterns)) ") "
       "printf '%s' \"$i\" | " (clutch-env) "bb --config '" (fs/path (core/nido-source-dir) "bb.edn") "' nido:commit:gate; r=$?; "
       "if [ $r != 0 ] && [ $r != 2 ] && [ -n \"$NIDO_CORE_WS$NIDO_CORE_WORK\" ]; then "
       "echo \"Blocked: nido's commit gate could not run (exit $r), so nothing checked this command. "
       "Say so and end the turn.\" >&2; exit 2; fi; exit $r ;; esac"))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  with-gate
  "`settings` — a Claude Code settings map — with the gate added as a
   `PreToolUse` hook on Bash, started on each call that could name a publication or an act `acts`
   reads. Every hook `settings` already declares stays."
  [settings]
  (update-in settings [:hooks :PreToolUse] (fnil conj [])
             {:matcher "Bash"
              :hooks   [{:type "command" :command (gate-command) :timeout hook-timeout-s}]}))

(defn ^{:malli/schema [:=> [:cat] :string]}
  settings-json
  "The gate alone as a settings document, for claude's `--settings` on a launch
   that loads no session's local settings: every run the core starts."
  []
  (json/generate-string (with-gate {})))
