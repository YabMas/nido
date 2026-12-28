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
   hangs, a throw of any kind — each lets the command through. One thing does
   not: while git or jj does not say whether the project has a hook, a push or a
   title is refused, saying so, since silence there would pass for having none. The gate is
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
   [nido.platform.launch :as launch]
   [nido.platform.vcs-guard :as vcs-guard]
   [nido.session.commands :as commands]))

;; ── reading a shell command ─────────────────────────────────────────────────

(declare brace-end)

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
                                        (and (= d \$) (< (inc j) n) (= \{ (.charAt ^String s (inc j))))
                                        (let [e (long (min n (brace-end s (+ j 2) \")))] (recur e (.append acc (subs s j e)) true))
                                        (#{\$ \`} d) (recur (inc j) (.append acc d) true)
                                        :else (recur (inc j) (.append acc d) op?)))))]
                (recur j (str cur acc) (or opaque? op?) out))

              (and (= c \\) (= nxt \newline))
              (recur (+ i 2) cur opaque? out)

              (and (= c \\) nxt)
              (recur (+ i 2) (str cur nxt) opaque? out)

              ;; what `${…}` names is part of its word, whatever stands between the braces
              (and (= c \$) (= nxt \{))
              (let [e (long (min n (brace-end s (+ i 2) nil)))] (recur e (str cur (subs s i e)) true out))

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
   :joined? true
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
   :joined? true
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

(defn- short-options
  "What the word `a` of short options run together says, as gh and jj read one: [[name value] …] for
   `-tTitle`, `-t=Title` or `-dtTitle` — flags, then at most one option taking the rest of the word as
   its value, nil where the word ends with its name and the next word is it. nil for a word of any other
   shape, and for one holding an option `spec` does not name."
  [{:keys [valued flags]} a]
  (when (re-matches #"(?s)-[^-].+" a)
    (loop [more (subs a 1), out []]
      (if (= "" more)
        out
        (let [n (str "-" (first more)), v (subs more 1), given (if (re-find #"(?s)^=." v) (subs v 1) v)]
          (cond
            (valued n)                                  (conj out [n (not-empty given)])
            (and (flags n) (not= given v))              (conj out [n given])
            (flags n)                                   (recur v (conj out [n true]))))))))

(defn- bind
  "`args` with every option bound to its value as `spec` names them — `{:opts [[name value] …]
   :operands [w …] :kept [w …] :unbound? b :dry-run? b}`, a flag's value true unless `--flag=v`
   gives one — so no option's value is read as an option; short options run together too
   (`short-options`), where the spec says the program reads them so (`:joined?`). `:unbound?` when a word stands where an
   option might and the gate cannot bind it — an option it does not know, an `:unsafe` one, or a
   word it cannot read, an option's value included, since the shell may split it into options of
   its own — and, per `:dashes`, at a `--` (`:stop` reads the words after it as operands it
   ignores). `:dry-run?` is the effect of the last of the spec's dry-run options, the one the
   program acts on. `:kept` is `args` without any dry-run option: what a probe runs, so no
   argument can undo the dry run the probe adds."
  [{:keys [valued flags unsafe dry-run dashes joined?] :as spec} args]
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
        (str/starts-with? a "-")
        (if-let [opts (when joined? (short-options spec a))]
          (let [next?  (nil? (second (peek opts)))
                words  (if next? [a (first more)] [a])
                opts   (cond-> opts next? (assoc-in [(dec (count opts)) 1] (first more)))]
            (recur (if next? (rest more) more)
                   (cond-> (update (reduce (fn [o [n v]] (opt o n v [])) out opts) :kept into words)
                     (and next? (not (string? (first more)))) (assoc :unbound? true))))
          (recur more (-> out (assoc :unbound? true) (update :kept conj a))))
        :else                    (recur more (-> out (update :operands conj a) (update :kept conj a)))))))

(defn- gh-pr-bound
  "A `gh pr <verb>`'s `args` bound as gh-pr-options name them (`bind`)."
  [args]
  (bind gh-pr-options args))

(defn- gh-pr-title
  "The value of the last title option among a `gh pr <verb>`'s `args`, or nil where none names one."
  [args]
  (last (keep (fn [[n v]] (when (#{"-t" "--title"} n) v)) (:opts (gh-pr-bound args)))))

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
      (re-find #"^(--repository=|-R.)" (str a)) (recur more out)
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

(defn- gh-paths
  "Every way gh may find its subcommand in `args`: as `command-path` does, and with each option that
   function does not know taking the next word as its value, as gh reads one that belongs to a
   command further on — `gh pr --body b merge`."
  [args]
  (distinct
   [(command-path args)
    (command-path (loop [[a & more] args, out []]
                    (cond (nil? a) out
                          (= "--" a) (into out more)
                          (and (string? a) (re-matches #"--[^=]+|-[^=-]" a) (not (valued-globals a)) (not (#{"--help" "--version" "-h"} a)))
                          (recur (rest more) out)
                          (valued-globals a) (recur (rest more) (conj out a (first more)))
                          :else (recur more (conj out a)))))]))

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
      (when-let [t (gh-pr-title (without-path (rest words) path))]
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

(defn- program-name
  "The program the word `w` names where it is one: the last part of its path, or nil where the gate
   cannot read that part."
  [w]
  (let [part (last (str/split (str (if (map? w) (:text w) w)) #"/"))]
    (when-not (and (map? w) (or (nil? part) (re-find #"[$`{]" part)))
      ;; a file system may find `GH` for gh
      (or (some->> part str/lower-case (re-matches #"gh|bb|bash|sh|zsh")) part))))

(defn- shell-runner?
  "Whether the word `w` names one of `shell-runners`."
  [w]
  (contains? shell-runners (program-name w)))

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
      :edit (boolean (or (seq (option-values #{"-t" "--title"} args)) (gh-pr-title args) free-opaque?))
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
              (rest (drop-while #(not (shell-runner? %)) ws)))))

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
   publish — may take before the gate gives up and lets the command through; git
   or jj asked for the hook may take as long, and the command is then refused. A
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

(defn- told
  "What git or jj answers the question `cmd` run in `dir`, trimmed, or nil where its failure is an answer:
   it says what `none` matches, or, where `none` is an exit code, ends with it. Throws, ::unanswered saying
   why, for anything else — refused, out of time, failed for a reason of its own: whether the project has a
   hook is not known then, and that is not that it has none."
  [none dir & cmd]
  (let [{:keys [exit out err timed-out message]} (launch/call! (mapv str cmd) {:dir dir :timeout-ms timeout-ms :env {"LC_ALL" "C"}})]
    (cond
      (= 0 exit) (str/trim (str out))
      (and (int? exit) (if (int? none) (= none exit) (re-find none (str err)))) nil
      :else (let [why (str "`" (str/join " " (take 3 cmd)) "` gave no answer: "
                           (cond timed-out "it ran out of time"
                                 (int? exit) (str "exit " exit " " (str/trim (str err)))
                                 :else (or message "it did not run")))]
              (throw (ex-info why {::unanswered why}))))))

(def ^:private no-repo
  "How jj, then git, says that there is no repository."
  #"There is no jj repo in|not backed by a git repo|\Afatal: not a git repository\b")

(defn- git-dir-of
  "The git directory of the repository behind `dir`: the one holding a jj workspace's store (`jj git
   root`), else the one `dir` is in; nil for neither. With whether it is a jj workspace's."
  [dir]
  (if-let [jj (told no-repo dir "jj" "--ignore-working-copy" "git" "root")]
    [jj true]
    [(told no-repo dir "git" "rev-parse" "--absolute-git-dir") false]))

(defn- set-hooks-path
  "The `core.hooksPath` the configuration behind `git-dir` sets, or nil. Read as configuration, which
   runs nothing, and never from a setting made for one command (git's `command` scope): in nido's
   runtime every git nido runs is given one there that names no hook, so that git itself runs none
   (`nido.platform.vcs-guard`)."
  [dir git-dir]
  ;; git ends with 1 where nothing sets it
  (some->> (told 1 dir "git" (str "--git-dir=" git-dir) "config" "--show-scope" "--type=path"
                   "--get-all" "core.hooksPath")
           str/split-lines
           (keep #(let [[scope v] (str/split % #"\t" 2)] (when-not (= "command" scope) (not-empty v))))
           last))

(defn- hook-at
  "The `commit-msg` hook git would run for the repository behind `dir`: {:hook path}, or {:problem
   why} where one is configured or there and cannot be run, or nil where the project has none. Throws where git or jj gave no
   answer (`told`)."
  [dir]
  (when (fs/directory? dir)
    (let [[git-dir jj?] (git-dir-of dir)
          set-to  (when git-dir (set-hooks-path dir git-dir))
          hooks   (cond
                    (nil? git-dir) nil
                    (nil? set-to)  (some-> (told no-repo dir "git" (str "--git-dir=" git-dir) "rev-parse"
                                                   "--path-format=absolute" "--git-common-dir")
                                           (fs/path "hooks"))
                    ;; git runs its hooks from the top of the working tree
                    :else          (some-> (if jj?
                                             (told no-repo dir "jj" "--ignore-working-copy" "root")
                                             (told no-repo dir "git" "rev-parse" "--show-toplevel"))
                                           (fs/path set-to)))
          hook    (some-> hooks (fs/path "commit-msg"))]
      (cond
        (nil? hook)                                   nil
        (and set-to (not (fs/directory? hooks)))      {:problem (str "the repository's core.hooksPath names " hooks ", which is not there")}
        (not (fs/exists? hook {:nofollow-links true})) nil
        (not (fs/regular-file? hook))                 {:problem (str "its commit-msg hook " hook " is no file that can be read")}
        (not (and (fs/readable? hook) (fs/executable? hook)))
        {:problem (str "its commit-msg hook " hook " cannot be read and run by this user")}
        :else                                         {:hook (str (fs/canonicalize hook))}))))

(defn- find-hook
  "`hook-at`, and {:problem why :unknown true} where it is not known whether there is one."
  [dir]
  (try (hook-at dir)
       (catch clojure.lang.ExceptionInfo e
         (if-let [why (::unanswered (ex-data e))]
           {:problem (str "whether the project has a commit-msg hook is not known, " why) :unknown true}
           (throw e)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  commit-msg-hook
  "The executable `commit-msg` hook of the git repository behind `dir`, or nil.

   Behind a jj workspace that is the repository holding its store (`jj git
   root`); otherwise the git repository `dir` is in. It is where git would look:
   the `core.hooksPath` the repository sets — a relative one from the top of the
   working tree `dir` is in — else the repository's own hooks directory. nil too for
   a hook that is there and not executable: git would skip it in silence, and the
   gate says it could not be run (`judgement`)."
  [dir]
  (:hook (find-hook dir)))

(defn- run-hook
  "Run `hook` on `message` as git would — the message in a file, its path the
   one argument — from `dir`. `{:rejected? b :output s}`, or nil when the hook
   could not be run to an answer — one that could not be started among them, as where its
   interpreter is not there: the bounded call then ends with 127 and says so itself
   (`launch/call!`), which is no word of the hook's."
  [hook dir message]
  (let [f (fs/create-temp-file {:prefix "nido-commit-msg-"})]
    (try
      (spit (str f) message)
      (when-let [r (let [{:keys [exit out] :as r} (run dir [hook (str f)])]
                     (when-not (and (= 127 exit) (str/starts-with? out (str "could not start " hook ": "))) r))]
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
  (let [;; `-i` takes no value, so `-iXPUT` is `-i -XPUT`
        args   (mapcat #(if-let [[_ more] (and (string? %) (re-matches #"(?s)-i+([^i=-].*)" %))] ["-i" (str "-" more)] [%]) args)
        text   #(if (map? %) (:text %) %)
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
  (when (and (= "gh" (first words)) (some #(= "api" (first %)) (gh-paths (plain (rest words)))))
    (let [{:keys [method fields input? operands unsure?]} (gh-api-call (without-path (rest words) ["api"]))
          text #(if (map? %) (:text %) %)]
      (when (or unsure?
                (and (or input? (and method (not= "GET" method)) (and (seq fields) (not= "GET" method)))
                     (if (some #(re-find #"(?i)(^|/)graphql/?$" (text %)) operands)
                       (or input? (merging-document? fields))
                       (some #(or (map? %) (re-find #"(?i)pulls/+[^/\s]+/+merge" %)) operands))))
        (cond-> {:verb "api"}
          (or unsure? input? (= :unread method) (some map? (concat fields operands))
              (some #(re-find #"^[^=]*=@" (text %)) fields)) (assoc :unread? true))))))

(defn- nido-task
  "`{:task t :args [word …]}` when `words` run a nido task — `bb … nido:<verb>`, or the `nido`
   command's `nido <verb>` (nido's runtime images carry it; a host's shell wrapper is the same),
   whatever the verb, with or without its `nido:` — else nil."
  [words]
  (let [strs (filterv string? words)]
    (or (when (= "bb" (first strs))
          (when-let [i (first (keep-indexed (fn [i w] (when (str/starts-with? w "nido:") i)) strs))]
            {:task (nth strs i) :args (subvec (vec words) (inc (.indexOf ^java.util.List (vec words) (nth strs i))))}))
        (when (and (= "nido" (first words)) (string? (second words))
                   (re-matches #"[a-z][a-z0-9:-]*" (second words)))
          {:task (str "nido:" (str/replace-first (second words) #"^nido:" "")) :args (vec (drop 2 words))}))))

(defn- gh-pr
  "`{:verb v}` when `words` are a `gh pr <verb>`, its path read as gh binds it (`command-path`),
   else nil. A `gh` whose subcommand or `pr` verb the gate cannot read may be any, a merge
   included, and is `{:verb :unread}`; so is one giving gh a verb of its own, an alias, which the
   gate does not follow."
  [words]
  (when (= "gh" (first words))
    (let [paths      (gh-paths (rest words))
          [sub verb] (or (first (filter #(= ["pr" "merge"] (take 2 %)) paths)) (first paths))]
      (cond
        (and (= "alias" sub) (#{"set" "import" :opaque} verb)) {:verb :unread}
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
              (re-pattern (str "(?i)" (str/join "[\\s\\S]*"
                                    (map #(if (re-matches #"\w+" %) (str "\\b" % "\\b") (java.util.regex.Pattern/quote %))
                                         words)))))
        ;; the wrapper names a task with no `nido:` before it
        res (conj (vec res) #"\bnido[^\w-]+[a-z]")]
    (fn [w] (and (string? w) (boolean (some #(re-find % w) res))))))

(def ^:private text-only-programs
  "The programs that run nothing they are handed: what they are given, they write out, search for or
   compare. Any other may run it, so a text naming an act is not read past there."
  #{"cat" "tee" "echo" "printf" "grep" "egrep" "fgrep" "rg" "pgrep" "test" "[" "[["})

;; Which command a word is part of, and what a variable in it stands for, is read by a CLOSED list
;; of forms. What the command itself spells out in any other form is not guessed at: it is read as
;; `unread-word`, which may be anything, so an act it could make is refused by the caller. What
;; comes from outside the command — another program's output, the environment, a file — is
;; `outside-word`, and stands as an unknown part of the word it is in.

(def ^:private unread-word
  "What stands for something the command spells out in a form the gate does not read."
  "$__unread")

(def ^:private outside-word
  "What stands for something the command does not spell out: a substitution's output."
  "$__outside")

(def ^:private heredoc-start
  "A heredoc's `<<` and its end word, as the text from the `<<` on begins: the `-`, the quote that
   makes its body plain, and the word."
  #"^<<(-?)\s*(['\"\\]?)([\w.-]+)['\"]?")

(defn- heredoc-end
  "The `[begin end]` of the line ending, by the word `end`, a heredoc whose body begins at `i` of
   `s`, or nil when no line does."
  [^String s i end]
  (let [m (re-matcher (re-pattern (str "(?m)^\\t*" (java.util.regex.Pattern/quote end) "$")) (subs s (min (count s) i)))]
    (when (.find m) [(+ i (.start m)) (+ i (.end m))])))

(defn- closing
  "The index of the `)` closing the parenthesis whose inside begins at `i` of `s`, parentheses
   counted outside quotes, comments, heredocs' bodies and the substitutions inside, each of which
   closes by its own; the length of `s` when nothing closes it."
  [^String s i]
  (let [n (count s)]
    ;; `waiting` holds the end words of the heredocs whose bodies begin at the next line
    (loop [j i, depth 1, q nil, waiting []]
      (if (>= j n)
        n
        (let [d (.charAt s j)]
          (cond
            (and (= d \\) (not= q \')) (recur (+ j 2) depth q waiting)
            (and (not= q \') (.startsWith s "$(" (int j))) (recur (inc (closing s (+ j 2))) depth q waiting)
            q                          (recur (inc j) depth (when (not= d q) q) waiting)
            (#{\' \"} d)               (recur (inc j) depth d waiting)
            (and (= d \#) (or (= j i) (#{\space \tab \newline \; \| \& \(} (.charAt s (dec j)))))
            (recur (or (str/index-of s "\n" j) n) depth q waiting)
            (.startsWith s "<<<" (int j)) (recur (+ j 3) depth q waiting)
            (= d \<)                   (if-let [[all _ _ end] (re-find heredoc-start (subs s j))]
                                         (recur (+ j (count all)) depth q (conj waiting end))
                                         (recur (inc j) depth q waiting))
            ;; one no line ends, as the shift of an arithmetic expression, has no body to pass
            (= d \newline)             (recur (reduce (fn [j end] (or (second (heredoc-end s j end)) j)) (inc j) waiting)
                                              depth q [])
            (= d \()                   (recur (inc j) (inc depth) q waiting)
            (= d \))                   (if (= 1 depth) j (recur (inc j) (dec depth) q waiting))
            :else                      (recur (inc j) depth q waiting)))))))

(defn- brace-end
  "The index after the `}` closing the `${` whose inside begins at `i` of `s`, which stands in
   `quote`: a single quote is a plain character within double ones."
  [^String s i quote]
  (let [n (count s)]
    (loop [j i, depth 1, q nil]
      (if (>= j n)
        n
        (let [c (.charAt s j)]
          (cond
            (= q \')                                     (recur (inc j) depth (when (not= c \') q))
            (= c \\)                                     (recur (+ j 2) depth q)
            (and q (= c q))                              (recur (inc j) depth nil)
            (and (nil? q) (or (= c \") (and (= c \') (not= quote \")))) (recur (inc j) depth c)
            (str/starts-with? (subs s j (min n (+ j 2))) "${") (recur (+ j 2) (inc depth) q)
            (and (nil? q) (= c \}))                      (if (= 1 depth) (inc j) (recur (inc j) (dec depth) q))
            :else                                        (recur (inc j) depth q)))))))

(declare simple-commands words only-text? piped-on?)

(defn- feeds-shell?
  "Whether the command line `line`, which a heredoc stands on, runs a shell that may read the
   heredoc. A file it redirects to is no program it runs, nor is a word handed to a program that runs
   nothing (`only-text?`), unless a substitution in that word may run one."
  [line]
  (boolean
   (some (fn [{:keys [text]}]
           (let [ws (words text)]
             (and (some #(re-find #"(?<![\w.-])(?:sh|bash|zsh|eval)(?!\w|\.\w)" (if (map? %) (:text %) %)) ws)
                  (or (re-find #"\$\(|`" text) (not (only-text? ws false true))))))
         (remove keyword? (simple-commands line)))))

(defn- lifted
  "`command` with what stands inside its words lifted out: `{:text t :inner [line …] :bodies
   [{:text b :fed? b :by l :piped? b} …] :unclosed? b}`. Each substitution is `outside-word` in `t`, its command
   line among `:inner`; an arithmetic one is a number, the command lines of the substitutions in it
   among `:inner` too; a heredoc's body leaves its line for
   `:bodies`, `:fed?` when that line feeds it to a shell, `:by` what stands before it on that line and
   `:piped?` when the command it is handed to is piped on; a comment is dropped; and a `$'…'` is the
   text it writes, `unread-word` where it writes one by code. `:unclosed?` when a quote is left
   open, so that the shell and the gate may part the command differently. With `quote` `:expanded`,
   `command` is text the shell only expands — an arithmetic expression, a heredoc's body — where a
   quote is a plain character."
  [^String s & [quote]]
  (let [n   (count s)
        at  (fn [i] (when (< -1 i n) (.charAt s i)))
        out (StringBuilder.)]
    (loop [i 0, quote quote, waiting [], inner [], bodies []]
      (if (>= i n)
        {:text (str out) :inner inner :bodies bodies :unclosed? (some? quote)}
        (let [c (.charAt s i)
              start? (or (zero? i) (#{\space \tab \newline \; \| \& \( \)} (at (dec i))))]
          (cond
            (= quote \')
            (do (.append out c) (recur (inc i) (when (not= c \') quote) waiting inner bodies))

            (and (= c \\) (= \newline (at (inc i))))
            (recur (+ i 2) quote waiting inner bodies)

            (= c \\)
            (do (.append out (subs s i (min n (+ i 2)))) (recur (+ i 2) quote waiting inner bodies))

            (and (= c \$) (= \( (at (inc i))) (= \( (at (+ i 2)))
                 (= \) (at (inc (closing s (+ i 3))))))
            (let [end (closing s (+ i 3))]
              (.append out "0")
              (recur (+ 2 end) quote waiting (into inner (:inner (lifted (subs s (+ i 3) end) :expanded))) bodies))

            (and (= c \$) (= \( (at (inc i))))
            (let [end (closing s (+ i 2))]
              (.append out ^String (str "${" (subs outside-word 1) "}"))
              (recur (inc end) quote waiting (conj inner (subs s (min n (+ i 2)) (min n end))) bodies))

            (= c \`)
            (let [end (or (str/index-of s "`" (inc i)) n)]
              (.append out ^String (str "${" (subs outside-word 1) "}"))
              (recur (inc end) quote waiting (conj inner (subs s (inc i) end)) bodies))

            (= quote :expanded)
            (do (.append out c) (recur (inc i) quote waiting inner bodies))

            (= quote \")
            (do (.append out c) (recur (inc i) (when (not= c \") quote) waiting inner bodies))

            (and (= c \$) (= \' (at (inc i))))
            (let [end  (loop [j (+ i 2)] (cond (>= j n) n (= \\ (at j)) (recur (+ j 2)) (= \' (at j)) j :else (recur (inc j))))
                  body (subs s (min n (+ i 2)) (min n end))]
              (.append out ^String (if (re-find #"\\[^ntr\\'\"]" body)
                                     (str "${" (subs unread-word 1) "}")
                                     (str \' (-> body
                                                 (str/replace #"\\([ntr])" " ")
                                                 (str/replace #"\\(.)" "$1")
                                                 (str/replace "'" "'\\''"))
                                          \')))
              (recur (inc end) nil waiting inner bodies))

            (#{\' \"} c)
            (do (.append out c) (recur (inc i) c waiting inner bodies))

            (and (= c \#) start?)
            (recur (or (str/index-of s "\n" i) n) nil waiting inner bodies)

            (and (= c \<) (= \< (at (inc i))) (not= \< (at (+ i 2))) (not= \< (at (dec i))))
            (if-let [[all _ q word] (re-find heredoc-start (subs s i))]
              (let [line (subs s (inc (or (str/last-index-of s "\n" i) -1)) i)]
                (recur (+ i (count all)) nil
                       (conj waiting {:end word :plain? (seq q) :by line
                                      :piped? (let [after (first (str/split-lines (subs s i)))]
                                                (and (boolean (re-find #"^[^|;&]*(?:\|(?!\|)|>\()" after))
                                                     (piped-on? (vec (simple-commands (str line after)))
                                                                (dec (count (simple-commands (str line "<<")))))))
                                      :fed? (feeds-shell? (str line (first (str/split-lines (subs s i)))))})
                       inner bodies))
              (do (.append out "<<") (recur (+ i 2) nil waiting inner bodies)))

            (and (= c \newline) (seq waiting))
            (let [[j inner bodies]
                  (reduce (fn [[j inner bodies] {:keys [end plain?] :as waits}]
                            (let [[b e] (or (heredoc-end s j end) [n n])
                                  body  (subs s (min n j) b)]
                              [e (if plain? inner (into inner (:inner (lifted body :expanded))))
                               (conj bodies (assoc (select-keys waits [:fed? :by :piped?]) :text body))]))
                          [(inc i) inner bodies] waiting)]
              (.append out \newline)
              (recur (long j) nil [] inner bodies))

            :else
            (do (.append out c) (recur (inc i) nil waiting inner bodies))))))))

(defn- simple-commands
  "The simple commands of a `lifted` text, in order, as `{:text t :op o}`, `o` the operator before
   it — `:open` and `:close` standing between them where a subshell begins and ends."
  [^String s]
  (let [n (count s)]
    (loop [i 0, from 0, quote nil, op nil, out []]
      (let [cut (fn [out] (let [t (subs s from (min i n))] (cond-> out (not (str/blank? t)) (conj {:text t :op op}))))]
        (if (>= i n)
          (cut out)
          (let [c   (.charAt s i)
                two (subs s i (min n (+ i 2)))
                nxt (when (< (inc i) n) (.charAt s (inc i)))
                pre (when (pos? i) (.charAt s (dec i)))]
            (cond
              (and (= c \\) (not= quote \')) (recur (+ i 2) from quote op out)
              quote                          (recur (inc i) from (when (not= c quote) quote) op out)
              (#{\' \"} c)                   (recur (inc i) from c op out)
              (= "${" two)                   (recur (long (brace-end s (+ i 2) nil)) from quote op out)
              (= "|&" two)                   (recur (+ i 2) (+ i 2) nil "|" (cut out))
              (#{"&&" "||"} two)             (recur (+ i 2) (+ i 2) nil two (cut out))
              (or (= "&>" two) (and (= c \&) (#{\> \<} pre)) (and (= c \|) (= \> pre)))
              (recur (inc i) from nil op out)
              ;; a line's end after an operator does not end what the operator joins
              (and (= c \newline) op (str/blank? (subs s from i))) (recur (inc i) (inc i) nil op out)
              (#{\; \| \& \newline} c)       (recur (inc i) (inc i) nil (if (= c \newline) ";" (str c)) (cut out))
              ;; the words of a list, `n=(…)`, are no command
              (and (= c \() (re-find #"(?<![\w$])[A-Za-z_]\w*\+?=$" (subs s from i)))
              (recur (inc (long (closing s (inc i)))) from nil op out)
              (= c \()                       (recur (inc i) (inc i) nil nil (conj (cut out) :open))
              (= c \))                       (recur (inc i) (inc i) nil ";" (conj (cut out) :close))
              :else                          (recur (inc i) from nil op out))))))))

(defn- words
  "The words of one simple command's text."
  [text]
  (into [] (remove keyword?) (tokenize text)))

(defn- text-of
  "A word as written, whether or not the gate can read its value."
  [w]
  (if (map? w) (:text w) w))

(def ^:private assignment #"(?s)([A-Za-z_][A-Za-z0-9_]*)(\+?)=(.*)")

(defn- expansion
  "The expansion at the `$` at index `i` of `s`, standing in `quote`, or nil where the `$` is a plain
   character: `{:end j :names #{n …} :form f}`. `f` is one of the forms the gate reads — `:plain`,
   `$n`, `${n}`, `${=n}` and `${n:?w}`, the variable's own value; `:all`, `${n[@]}` and `$@`, every
   word of a list; `:length`, `${#n}`, a number; `:word`, one naming with `:op` a `:word` to
   stand in its place, `${n:-w}`, `${n:=w}`, `${n:+w}` and each without its colon; `:cut`, `${n#p}`,
   `${n##p}`, `${n%p}` and `${n%%p}`, a part of the variable's value — or `:other`, any other,
   `:names` then every name standing in it."
  [^String s i quote]
  (let [r (subs s i)]
    (cond
      (str/starts-with? r "${")
      (let [end  (brace-end s (+ i 2) quote)
            body (subs s (min (count s) (+ i 2)) (max (min (count s) (+ i 2)) (dec end)))]
        (if (re-matches #"#[A-Za-z_][A-Za-z0-9_]*(\[[@*]\])?" body)
          {:end end :names #{} :form :length}
        (if-let [[_ n all] (re-matches #"=?([A-Za-z_][A-Za-z0-9_]*|[0-9@*])(\[[@*]\])?" body)]
          {:end end :names #{n} :form (if (or all (= "@" n)) :all :plain)}
         (if-let [[_ n _ op word] (re-matches #"(?s)([A-Za-z_][A-Za-z0-9_]*|[0-9@*])(?:(:?)([-=+?#%])(.*))?" body)]
          (cond
            (or (nil? op) (= "?" op))                        {:end end :names #{n} :form :plain}
            (not (#{"#" "%"} op))                            {:end end :names #{n} :form :word :op op :word word}
            (str/includes? (subs body 0 (inc (count n))) ":") {:end end :names #{n} :form :other}
            :else                                            {:end end :names #{n} :form :cut})
          {:end end :names (set (re-seq #"[A-Za-z_][A-Za-z0-9_]*|(?<![\w:])[0-9@*]" (str/replace body #"^\([^)]*\)" ""))) :form :other}))))

      ;; zsh reads what stands after an unbraced name as part of its expansion too
      :else
      (if-let [[all flags n more] (re-find #"^\$([=~^+]*)([A-Za-z_][A-Za-z0-9_]*|[0-9@*])(\[|:[A-Za-z&])?" r)]
        {:end (+ i (- (count all) (count more))) :names #{n}
         :form (cond (or more (not (#{"" "="} flags))) :other (= "@" n) :all :else :plain)}
        nil))))

(defn- positional? [n] (boolean (re-matches #"[0-9@*]" n)))

(defn- unclosed-name?
  "Whether `names` hold one `known` says the command sets."
  [known names]
  (boolean (some #(or (= % (subs unread-word 1)) (known %)) names)))

(def ^:private most-readings
  "How many ways of filling in one command are read at most, those of the command lines it hands to
   a shell among them: each costs a parse, and the gate answers within a bound. A command with more
   is one the gate cannot read, never one read in part."
  400)

(def ^:private most-filled
  "How many expansions one reading fills in, one inside another's value among them. A value written
   with itself has no end, and is one the gate cannot read."
  40)

(def ^:private declarers
  "The programs whose arguments set variables, for the shell or for the command they run."
  #{"export" "declare" "typeset" "local" "readonly" "integer" "float" "env"})

(def ^:private openers
  "The words that may stand before a simple command and are none of it."
  #{"do" "then" "else" "elif" "if" "while" "until" "{" "!" "time"})

(defn- assigned
  "What the words `ws` of a simple command assign, as `[[name plus value] …]`: the assignments
   before its program, and those among the arguments of one of `declarers`."
  [ws]
  (let [parts (fn [w] (when-let [[_ n plus v] (re-matches assignment (text-of w))]
                               ;; a value is split where it is read, quotes within the word an expansion names or not
                               [n plus (if (map? w) {:text (str/replace v #"\$\{[^}]*\}" #(str/replace % #"[\"']" ""))} v)]))
        [before after] (split-with #(or (parts %) (openers %)) ws)]
    ;; `n=$n` gives nothing new
    (into (into [] (comp (keep parts) (remove (fn [[n _ v]] (and (map? v) (#{(str "$" n) (str "${" n "}")} (:text v)))))) before)
          (when (some declarers after) (keep parts after)))))

(defn- from-program
  "The words `ws` of a simple command from its program on: without the assignments and the words
   that stand before it."
  [ws]
  (vec (drop-while #(or (re-matches assignment (text-of %)) (openers %) (#{"noglob" "nocorrect" "coproc"} %)) ws)))

(defn- a-list
  "The words `ws` as the value of a list: what an array, or a function's arguments, holds."
  [ws]
  {:list (vec ws) :text (str/join " " (map text-of ws))})

(defn- functions
  "The functions the texts `texts` define, as `{name shifted}`: how many arguments each has dropped
   by the time it reads `$@`, or nil where that is not told by plain `shift`s that open its body."
  [texts]
  (into {}
        (for [t texts
              :let [m (re-matcher #"(?:\bfunction\s+([\w.-]+)\s*(?:\(\s*\))?|(?<![\w.$-])([\w.-]+)\s*\(\s*\))\s*(\{)?" t)]
              [name body] (loop [out []]
                            (if (.find m)
                              (recur (conj out [(or (.group m 1) (.group m 2))
                                                (when (.group m 3) (subs t (.end m) (max (.end m) (dec (long (brace-end t (.end m) nil))))))]))
                              out))
              :let [shift?  #(boolean (re-find #"(?<![\w./-])shift(?![\w-])" (or % "")))
                    [lead later] (split-with #(and (map? %) (contains? #{nil ";"} (:op %)) (not (re-find #"\$\{?@" (:text %)))
                                                   (empty? (from-program (if (= ["shift"] (words (:text %))) [] (remove #{"local"} (words (:text %)))))))
                                             (simple-commands (or body "")))]]
          [name (cond
                  (nil? body)                                              nil
                  (some shift? (keep :text (filter map? later)))           nil
                  :else (count (filter #(= ["shift"] (words (:text %))) lead)))])))

(defn- arguments
  "What the functions the `lines` (`all-lines`) define are called with, as `{:values :unread}` of
   `$1` to `$9`, `$@` and `$*`: nothing where they define none, the arguments of each call where every call
   is written out, and otherwise unread. A variable a function gives a value from its own arguments
   is unread in the arguments of a call: it is not told which of the two it is there."
  [lines values]
  (let [positional (map str "123456789@*")
        texts      (map :text lines)
        named      (functions texts)
        commands   (mapcat (fn [t] (let [cs (simple-commands t)] (map vector cs (concat (rest cs) [nil])))) texts)
        within     (fn [v] (map second (re-seq #"\$\{?[=~^#]*([A-Za-z_][A-Za-z0-9_]*|[0-9@*])" (text-of v))))
        own?       (loop [found (set positional)]
                     (let [more (into found (for [[n vs] values :when (some #(and (map? %) (some found (within %))) vs)] n))]
                       (if (= more found) found (recur more))))
        told       (fn [w] (if (and (map? w) (some own? (within w)))
                             {:text (str/replace (:text w) #"\$\{[^}]*\}|\$[=~^]*(?:[A-Za-z_][A-Za-z0-9_]*|[0-9@*])"
                                                 #(if (some own? (within {:text %})) (str "${" (subs unread-word 1) "}") %))}
                             w))
        calls      (for [[c after] commands
                         :when (and (map? c) (not= :open after))
                         :let [ws (from-program (words (:text c)))]
                         :when (contains? named (first ws))]
                     [(named (first ws)) (mapv told (rest ws))])
        held?      (some (fn [v] (some #(contains? named %) (re-seq #"[\w.-]+" (text-of v)))) (mapcat val values))]
    (cond
      (empty? named) {:values {} :unread #{}}
      (or held? (some (comp nil? first) calls)
          (some #(re-find #"(?<![\w./-])(export|typeset|declare)\s+-\w*f" %) texts)
          ;; one handed on as a word: by `trap`, `eval`, to a shell
          (some (fn [[c _]] (and (map? c) (some (fn [w] (some #(contains? named %) (re-seq #"[\w.-]+" (text-of w))))
                                                (rest (drop-while #(not (#{"eval" "trap"} %)) (words (:text c)))))))
                commands))
      {:values {} :unread (set positional)}
      :else {:values (into {} (for [p positional]
                                [p (vec (distinct (mapcat (fn [[shifted args]]
                                                            (if (#{"@" "*"} p)
                                                              [(a-list (drop shifted args))]
                                                              (let [i (dec (parse-long p))]
                                                                (distinct [(nth args i "") (nth args (+ i shifted) "")]))))
                                                          calls)))]))
             :unread #{}})))

(defn- mentions?
  "Whether the value `v` is written with the variable `n`."
  [v n]
  (and (map? v) (boolean (re-find (re-pattern (str "\\$\\{?[=~^]*" (java.util.regex.Pattern/quote n) "(?![A-Za-z0-9_])")) (:text v)))))

(defn- unrolled
  "`settings` with no value written with the variable it is given to: each such one is written with
   a variable of its own that stands for what was there before, the other values and what comes from
   outside. One given in a `loops?` command, which may be given it any number of times, or one of
   more than three, is unread."
  [{:keys [values] :as settings} loops?]
  (reduce-kv
   (fn [settings n vs]
     (let [own (filter #(mentions? % n) vs)]
       (cond
         (empty? own)                        settings
         (or loops? (< 3 (count own)) (some :list own))       (-> settings (update :unread conj n) (update :values dissoc n))
         :else
         (letfn [(before [settings n* vs]
                   (reduce (fn [settings [i v]]
                             (let [n' (str n* "__" i)]
                               (if (mentions? v n)
                                 (-> settings
                                     (update-in [:values n*] (fnil conj [])
                                                {:text (str/replace (:text v) (re-pattern (str "(\\$\\{?[=~^]*)" (java.util.regex.Pattern/quote n) "(?![A-Za-z0-9_])"))
                                                                    (fn [[_ open]] (str open n')))})
                                     (before n' (into (vec (take i vs)) (drop (inc i) vs)))
                                     (update-in [:values n'] (fnil conj []) {:text (str "${" (subs outside-word 1) "}")}))
                                 (update-in settings [:values n*] (fnil conj []) v))))
                           settings (map-indexed vector vs)))]
           (before (update settings :values dissoc n) n vs)))))
   settings values))

(defn- all-lines
  "`command` as `lifted` reads it, and every command line it holds — substituted, handed to a shell
   or a heredoc's — each as `lifted` reads it."
  [command]
  (tree-seq (constantly true)
            (fn [{:keys [text inner bodies]}]
              (map lifted
                   (concat inner (map :text (filter :fed? bodies))
                           (for [{:keys [text]} (remove keyword? (simple-commands text))
                                 w (rest (drop-while #(not (shell-runner? %)) (words text)))]
                             (text-of w)))))
            (lifted command)))

(defn- acyclic
  "`settings` with every variable whose value leads back to itself unread."
  [{:keys [values] :as settings}]
  (let [leads (update-vals values (fn [vs] (into #{} (comp (filter map?) (mapcat #(re-seq #"[A-Za-z_][A-Za-z0-9_]*|(?<=\$|\{)[0-9@*]" (:text %)))) vs)))
        back? (fn [n] (loop [seen #{} [m & more] (seq (leads n))]
                        (cond (nil? m) false (= m n) true (seen m) (recur seen more)
                              :else (recur (conj seen m) (into (vec more) (leads m))))))
        found (filter back? (keys values))]
    (-> settings (update :unread into found) (update :values #(apply dissoc % found)))))

(defn- settings-in
  "What the lines of `command` (`all-lines`) set variables to, as `{:values {n [v …]} :unread #{n …}
   :parts? #{v …}}`. A value `v` is a literal as a string, or `{:text t}` written with expansions of
   its own, or one of a list's words (`a-list`). `:unread` names the variables set in a form the gate
   does not read, `:parts?` what the command sets `IFS` to. The forms read are an assignment, of a
   list too, the words of a `for … in` list, `${n:=w}` and what a function is called with
   (`arguments`). What `read` puts into a variable comes from outside, unless the command writes it
   out for it."
  [command]
  (let [lines  (all-lines command)
        merge* (fn [a b] {:values (merge-with into (:values a) (:values b))
                          :unread (into (:unread a) (:unread b))
                          :parts? (into (:parts? a) (:parts? b))})
        value  (fn [w] (if (map? w) w (str w)))
        of-line
        (fn [{:keys [text bodies]}]
          (let [names  (fn [re] (map second (re-seq re text)))
                written? (or (re-find #"<<<" text) (seq bodies))
                base {:values {}
                      :unread (into #{} (concat (names #"(?<![\w$])([A-Za-z_]\w*)\+=\(")
                                                (names #"(?<![\w$])([A-Za-z_]\w*)\[[^\]]*\]\+?=")
                                                (names #"\bprintf\s+-v\s*['\"]?([A-Za-z_]\w*)")
                                                (names #"\bfor\s+([A-Za-z_]\w*)\s*\(")
                                                (when (re-find #"(?:^|[;&|({\n]\s*|\b(?:then|do)\s+)set\s+[^\s;|&]" text)
                                                  (map str "0123456789@*"))
                                                (when written?
                                                  (mapcat #(re-seq #"(?<![\w-])[A-Za-z_]\w*" (second %))
                                                          (re-seq #"\b(?:read|mapfile|readarray)\b([^;|&<\n]*)" text)))))
                      :parts? #{}}]
            (reduce
             merge* base
             (concat
              (let [m (re-matcher #"(?<![\w$])([A-Za-z_]\w*)=\(" text)]
                (loop [out []]
                  (if (.find m)
                    (recur (conj out {:values {(.group m 1) [(a-list (words (subs text (.end m) (min (count text) (closing text (.end m))))))]}
                                      :unread #{}}))
                    out)))
              (for [i (range (count text))
                    :when (= "${" (subs text i (min (count text) (+ i 2))))
                    :let [{:keys [form op word names]} (expansion text i nil)]
                    :when (and (= :word form) (= "=" op))]
                {:values {(first names) [{:text (str/replace word #"(?s)\\(.)|[\"']" "$1")}]} :unread #{}})
              (for [{:keys [text]} (remove keyword? (simple-commands text))
                    :let [ws   (words text)
                          sets (assigned ws)
                          odd? (and (#{"declare" "typeset" "local" "readonly" "export"} (first ws))
                                    (some #(re-matches #"[-+](?![xrg]+$).+" (text-of %)) (rest ws)))
                          [_ n in & listed] (drop-while #(not (#{"for" "select"} %)) ws)
                          extra? (and (some shell-runner? ws)
                                      (< 1 (count (remove #(str/starts-with? (text-of %) "-")
                                                          (rest (drop-while #(not (shell-runner? %)) ws))))))]]
                {:values (merge-with into
                                     (reduce (fn [m [n plus v]]
                                               (update m n (fnil into [])
                                                       (cond-> [(value v)]
                                                         (= "+" plus) (conj {:text (str "${" n "}" (text-of v)) :joined? true}))))
                                             {} sets)
                                     (when (and (string? n) (= "in" in)) {n (mapv value listed)}))
                 :unread (into (if odd? (into #{} (map first) sets) #{}) (when extra? (map str "0123456789@*")))
                 :parts? (if (every? #(or (= "export" %) (openers %) (re-matches assignment (text-of %))) ws)
                           (into #{} (comp (filter #(= "IFS" (first %))) (map #(nth % 2))) sets)
                           #{})})))))
        found (reduce merge* {:values {} :unread #{} :parts? #{}} (map of-line lines))
        ;; a list's assignment also reads as one of nothing, up to its parenthesis
        found (update found :values update-vals (fn [vs] (if (some :list vs) (filterv #(not= "" %) vs) vs)))
        found (merge* found (arguments lines (:values found)))]
    ;; a value handed to `eval` may set more, and is read as the command line it may be
    (-> (if (some #(re-find #"\beval\b" (:text %)) lines)
          (reduce merge* found (for [v (mapcat val (:values found)) :when (re-find #"=" (text-of v))]
                                 (of-line (lifted (text-of v)))))
          found)
        (unrolled (some #(re-find #"(?<![\w-])(for|while|until|repeat|foreach|function)(?![\w-])|[\w-]+\s*\(\)" (:text %)) lines))
        acyclic)))

(defn- unlike
  "`values` without those read alike by every act reader: literals differing only in their digits."
  [values]
  (second (reduce (fn [[seen out] v]
                    (let [shape (if (map? v) v (str/replace v #"\d+" "0"))]
                      (if (seen shape) [seen out] [(conj seen shape) (conj out v)])))
                  [#{} []] values)))

(defn- written-in
  "`value` as it is written in place of an expansion standing in `quote`, its own expansions kept
   as such: within double quotes, or — `:split` where its whitespace parts words, `:whole` where it
   does not, as zsh has it — outside them."
  [value quote how]
  (let [s    (text-of value)
        esc  (fn [c] (cond
                       (= quote \")                          (if (#{\" \\ \$ \`} c) (str \\ c) (str c))
                       (Character/isWhitespace ^char c)      (if (= :split how) " " "\\ ")
                       (re-matches #"[A-Za-z0-9_./:@%+=,-]" (str c)) (str c)
                       :else                                 (str \\ c)))]
    (loop [i 0, out (StringBuilder.)]
      (if (>= i (count s))
        (str out)
        (let [x (when (and (map? value) (= \$ (.charAt ^String s i))) (expansion s i quote))]
          (if x
            (recur (long (:end x)) (.append out (subs s i (:end x))))
            (recur (inc i) (.append out ^String (esc (.charAt ^String s i))))))))))

(defn- readings
  "Every way the shell may read the simple command `text`, lazily, under `settings`
   (`settings-in`): each expansion of a variable the command sets filled in by what it sets it to,
   the same for each of its places, and by the word it names. One in a form the gate does not read
   is `unread-word`, which outside quotes may part into words of its own. `::endless` stands for a
   reading with more in it than is filled in."
  [text {:keys [values unread parts?]}]
  (let [set?   #(or (contains? values %) (contains? unread %))
        ;; whether every value of `n` is one word, so that any part of one is part of a word
        parted?   (fn [n] (some (fn [ifs] (or (map? ifs)
                                              (some (fn [v] (or (map? v) (some (set ifs) (str v)))) (get values n))))
                                parts?))
        one-word? (fn one-word? [n seen]
                    (and (empty? parts?) (not (contains? unread n)) (< (count seen) 8)
                         (every? (fn [v] (and (not (re-find #"\s" (text-of v)))
                                              (or (string? v)
                                                  (every? #(or (seen %) (one-word? % (conj seen %)))
                                                          (re-seq #"[A-Za-z_][A-Za-z0-9_]*" (:text v))))))
                                 (get values n))))
        ;; as a word of its own after the word it stands in, and after a value that word may take
        wild   (fn [quote] (if quote [unread-word] [unread-word (str unread-word " " unread-word)]))]
    (letfn [(aimed? [s i] ; within the word a redirection names, which is none of the command's
              (re-find #"[<>]&?\|?\s*(?:[^\s<>\"']|\"[^\"]*\"|'[^']*')*\"?[^\s<>\"']*$" (subs s 0 i)))
            (given? [s i quote] ; within the value of an assignment, which `settings-in` reads
              (let [before (subs s 0 i)
                    ws     (words before)]
                (and (seq ws) (or quote (not (re-find #"\s$" before))) (re-matches assignment (text-of (peek ws)))
                     (or (empty? (from-program ws)) (declarers (first (from-program ws)))))))
            (listed [v] (str/join " " (map #(written-in % nil :whole) (:list v))))
            (go [^String s i quote bound filled]
              (lazy-seq
               (loop [i i, quote quote]
                 (if (>= i (count s))
                   [s]
                   (let [c (.charAt s i)
                         x (when (and (= c \$) (not= quote \')) (expansion s i quote))
                         {:keys [end names form op word]} x
                         n    (first names)
                         idle? (and x (or (aimed? s i) (given? s i quote)))
                         put  (fn [t bound] (go (str (subs s 0 i) t (subs s end)) i quote bound (inc filled)))
                         past (fn [t] (let [t* (str (subs s 0 i) t (subs s end))] (go t* (+ i (count t)) quote bound (inc filled))))
                         own  (fn [] (cond
                                       (= (str "$" n) unread-word) (when-not (= (str "$" n) (subs s i end)) (mapcat past (wild quote)))
                                       (contains? unread n)        (mapcat past (wild quote))
                                       (contains? bound n)         (put (get bound n) bound)
                                       (contains? values n)
                                       (concat (when (and (parted? n) (not quote)) (mapcat past (wild quote)))
                                               (mapcat (fn [v] (mapcat #(put % (assoc bound n %))
                                                                       (distinct (cond
                                                                         ;; one shell gives a list's first word, another all of them
                                                                         (:list v) (if quote
                                                                                     [(written-in (first (conj (:list v) "")) quote nil) (written-in v quote nil)]
                                                                                     [(written-in (first (conj (:list v) "")) nil :split) (listed v)])
                                                                         :else (if quote [(written-in v quote nil)]
                                                                                     [(written-in v nil :split) (written-in v nil :whole)])))))
                                                       (unlike (get values n))))))]
                     (cond
                       (and (= c \\) (not= quote \')) (recur (+ i 2) quote)
                       (= c quote)                    (recur (inc i) nil)
                       (and (nil? quote) (#{\' \"} c)) (recur (inc i) c)
                       ;; `{a,b}` and `{1..9}` are several words, or parts of them
                       (and (nil? quote) (= c \{) (re-find #"^\{(?!\s)(?:[^\s{}]|\{[^\s{}]*\})*(?:,|\.\.)[^\s{}]*" (subs s i)))
                       (let [all (re-find #"^\{(?:[^\s{}]|\{[^\s{}]*\})*\}?" (subs s i))
                             rest* (subs s (+ i (count all)))]
                         (mapcat (fn [t] (go (str (subs s 0 i) t rest*) (+ i (count t)) quote bound (inc filled))) (wild quote)))
                       (nil? x)                       (recur (inc i) quote)
                       idle?                          (recur (long end) quote)
                       (> filled most-filled)         [::endless]

                       (= :other form)
                       (if (unclosed-name? set? names) (mapcat past (wild quote)) (recur (long end) quote))

                       (= :length form) (put "0" bound)

                       (= :all form)
                       (let [vs     (get values n)
                             alone? (and (= quote \") (pos? i) (= \" (.charAt s (dec i))) (< end (count s)) (= \" (.charAt s end)))]
                         (cond
                           (not (set? n))                              (recur (long end) quote)
                           (or (contains? unread n) (contains? bound n)
                               (not-every? :list vs) (and quote (not alone?)))
                           (mapcat past (if alone? [unread-word (str unread-word "\" \"" unread-word)] (wild quote)))
                           alone?  (mapcat (fn [v] (go (str (subs s 0 (dec i)) (listed v) (subs s (inc end))) (dec i) nil bound (inc filled))) vs)
                           :else   (mapcat (fn [v] (put (listed v) bound)) vs)))

                       (= :cut form)
                       (cond
                         (not (set? n))        (recur (long end) quote)
                         (or quote (one-word? n #{n}))
                         (concat (past unread-word) (when-not quote (past "")))
                         :else                 (mapcat past (wild quote)))

                       (= :word form)
                       (concat (if (= "+" op) (put "" bound) (or (seq (own)) (past (str "${" n "}"))))
                               (put (if quote (str/replace word #"(?s)(\\.)|\"" "$1") word) bound))

                       :else (let [ways (own)] (if (seq ways) ways (recur (long end) quote)))))))))]
      (go text 0 nil {} 0))))

(def ^:private runs-more
  "The programs whose standing in a variable's value makes the command that reads it one to fill in."
  #"(?i)(?<![\w-])(gh|nido|bb|sh|bash|zsh|eval)(?![\w-])|nido:")

(defn- telling-names
  "The variables whose value, or one it is written with, names a program an act runs, or is unread."
  [{:keys [values unread]}]
  (loop [found unread]
    (let [more (into unread (for [[n vs] values
                               :when (some #(or (re-find runs-more (text-of %))
                                                (and (map? %) (some found (re-seq #"[A-Za-z_]\w*" (:text %))))) vs)]
                           n))]
      (if (= more found) found (recur more)))))

(def ^:private moves #{"cd" "pushd" "popd" "chdir"})

(def ^:private move-word #"(?<![\w./-])(cd|pushd|popd|chdir)(?![\w./-])")

(defn- compound?
  "Whether a simple command opens or stands in a branch, a loop, a group or a function, whose
   commands may not run, or run more than once or later than they are written."
  [{:keys [text]}]
  (contains? #{"if" "while" "until" "for" "case" "select" "function" "repeat" "foreach" "{" "do" "then" "else" "elif"}
             (first (words text))))

(defn- followed
  "How many of `commands` (`simple-commands`) stand where the gate can tell the directory they run
   in: all of them where no `cd` follows the first branch, loop, group or function, else those
   before it; none where the command moves by way of `eval`, `CDPATH`, an alias or a variable."
  [commands text settings]
  (let [moves?  (fn [c] (and (map? c) (re-find move-word (:text c))))
        held?   (some #(some (fn [v] (re-find move-word (text-of v))) %) (vals (:values settings)))
        ;; `name() {` reads as `name`, then an empty subshell
        opening (first (keep-indexed (fn [i [c n m]] (when (or (and (map? c) (compound? c)) (and (map? c) (= [:open :close] [n m]))) i))
                                     (partition 3 1 (concat commands [nil nil]))))]
    (cond
      (and (or held? (some moves? commands)) (re-find #"\b(CDPATH|eval|alias)\b" text)) 0
      held?                                                                             0
      (and opening (some moves? (drop opening commands)))                               opening
      :else                                                                             (count commands))))

(defn- in-directories
  "`commands` (`simple-commands`), each with `:dir`, the directory it runs in where it runs, nil
   where the gate cannot tell. A `cd` is followed through the `&&` it stands in, since what comes
   after it there runs only once it has; past the end of that list only where the `cd` opened it.
   One in a subshell moves only what is inside it; `cd … || exit` leaves nothing to run elsewhere."
  [commands cwd]
  (loop [[c & more] commands, dir cwd, lead? true, after ::same, outer (), out []]
    ;; `after` is the directory once the list the last `cd` stands in has ended
    (cond
      (nil? c)     out
      (= :open c)  (recur more dir true ::same (conj outer [dir after]) (conj out c))
      (= :close c) (let [[dir after] (or (first outer) [nil ::same])] (recur more dir false after (rest outer) (conj out c)))
      :else
      (let [ws     (strip-prefix (words (:text c)))
            ends?  (not (#{"&&" "||"} (:op c)))
            dir    (if (and ends? (not= ::same after)) after dir)
            after  (if ends? ::same after)
            nxt    (:op (first (filter map? more)))
            c      (assoc c :dir dir)]
        (cond
          (= "cd" (first ws))
          (let [to    (second ws)
                there (when (and dir (= 2 (count ws)) (string? to) (not (re-find #"^[-+=]" to))
                                 (not (#{"|" "&"} nxt)) (not (#{"|" "||"} (:op c))))
                        (str (fs/normalize (fs/path dir (str/replace to #"^~(?=/|$)" (System/getProperty "user.home"))))))
                exits? (and (= "||" nxt) (#{"exit" "return"} (first (words (:text (first (filter map? more)))))))]
            (recur more there false (cond (not (or ends? (nil? (:op c)))) nil
                                          (and (= "||" nxt) (not exits?)) nil
                                          :else there)
                   outer (conj out c)))

          (or (some moves (filter string? ws)) (map? (first ws)))
          (recur more (if (map? (first ws)) dir nil) false (if (map? (first ws)) after nil) outer (conj out c))

          :else (recur more dir false after outer (conj out c)))))))

(def ^:private wrappers
  "The programs that only run the command that follows their own options, by name: `:flags` and
   `:valued`, the options that take no value and those that take one, `:operands`, how many words
   of their own stand before the command, and `:number?`, whether `-10` is an option. An option
   that is not listed, as `env -S`, may run what it is given."
  {"!"        {}
   "builtin"  {}
   "command"  {:flags #{"p" "v" "V"}}
   "exec"     {:flags #{"c" "l"} :valued #{"a"}}
   "nohup"    {}
   "setsid"   {:flags #{"c" "f" "w" "ctty" "fork" "wait"}}
   "time"     {:flags #{"p" "l" "h" "v" "a" "portability" "verbose" "append"} :valued #{"o" "f" "output" "format"}}
   "nice"     {:valued #{"n" "adjustment"} :number? true}
   "env"      {:flags #{"" "i" "0" "v" "ignore-environment" "null" "debug"} :valued #{"u" "C" "P" "unset" "chdir"}}
   "timeout"  {:flags #{"v" "f" "p" "foreground" "preserve-status" "verbose"} :valued #{"k" "s" "kill-after" "signal"} :operands 1}
   "stdbuf"   {:valued #{"i" "o" "e" "input" "output" "error"}}
   "caffeinate" {:flags #{"d" "i" "m" "s" "u"} :valued #{"t" "w"}}
   "sudo"     {:flags #{"n" "E" "H" "k" "S" "non-interactive" "set-home"} :valued #{"u" "g" "user" "group"}}
   "xargs"    {:flags #{"0" "r" "t" "x" "o" "null" "no-run-if-empty" "verbose" "exit"}
               :valued #{"I" "L" "n" "P" "s" "E" "d" "a" "J" "R" "max-args" "max-procs" "max-lines" "max-chars" "delimiter" "arg-file"}}})

(defn- option-takes
  "How many words the option `w` of a program of `wrappers` takes, itself included, or nil when it
   is not one of those listed."
  [{:keys [flags valued number?]} w]
  (let [flags (or flags #{}), valued (or valued #{})]
    (cond
      (= "-" w)                              (when (flags "") 1)
      (and number? (re-matches #"-\d+" w))   1
      (str/starts-with? w "--")              (let [[n v] (str/split (subs w 2) #"=" 2)]
                                               (cond (valued n) (if v 1 2)
                                                     (and (flags n) (nil? v)) 1))
      :else (loop [[c & more] (map str (subs w 1))]
              (cond (nil? c)   1
                    (valued c) (if more 1 2)
                    (flags c)  (recur more))))))

(defn- after-wrapper
  "The words `ws` after the options and operands of the program of `wrappers` they follow, or nil
   where the gate cannot tell where those end: an option not listed, or a word of theirs it cannot
   read, which may stand for several."
  [{:keys [operands] :as wrapper} ws]
  (let [skip (fn [n ws] (when (and (<= n (count ws)) (every? string? (take n ws))) (drop n ws)))]
    (loop [ws ws]
      (let [w (first ws)]
        (cond
          (= "--" w) (skip (or operands 0) (rest ws))
          (and (string? w) (str/starts-with? w "-"))
          (when-let [left (some-> (option-takes wrapper w) (skip ws))] (recur left))
          :else (skip (or operands 0) ws))))))

(defn- wrapped-program
  "The name of the program the command words `ws` run, past every one of `wrappers` before it, or
   nil where the gate cannot tell."
  [ws]
  (loop [ws ws]
    (when-let [w (first ws)]
      (let [program (last (str/split (text-of w) #"/"))]
        (if (contains? wrappers program)
          (recur (after-wrapper (wrappers program) (rest ws)))
          (let [left (from-program ws)]
            (if (= (count left) (count ws)) program (recur left))))))))

(defn- only-text?
  "Whether the command words `ws` hand what they hold to a program that runs none of it
   (`text-only-programs`), by whatever wrapper, which hands it on to no other where `piped?`. What a search is told to
   look for it does not write out, but what it is `fed` it may. zsh runs what follows the `]]` of an
   `if [[ … ]] cmd`, so a test with more after it is none."
  [ws piped? fed?]
  (let [program (wrapped-program ws)]
    (boolean (or (#{"for" "select" "case"} (text-of (first ws)))
                 (and (text-only-programs program)
                      (not (and (= "[[" program) (some #{"]]"} (butlast ws))))
                      (or (not piped?)
                          (and (#{"grep" "egrep" "fgrep" "rg" "pgrep" "test" "[" "[["} program)
                               (not fed?))))))))

(defn- piped-on?
  "Whether what the `i`th of the simple commands `parts` writes goes to a program that may run it: a
   pipe follows it, to any but one of `text-only-programs` whose own output goes to none, or the group or the branch it may stand in, or it stands in a `<(…)` or writes to a
   `>(…)`."
  [parts i]
  (let [after (drop (inc i) parts)]
    (boolean (or (and (= "|" (:op (first after)))
                      (let [{:keys [text]} (first after)
                            program (wrapped-program (words text))]
                        (or (not (text-only-programs program))
                            ;; a substitution in its words reads the same pipe
                            (str/includes? text (subs outside-word 1))
                            (re-find #"\$\(|`" text)
                            (piped-on? parts (inc i)))))
                 (and (= :open (first after)) (re-find #">\s*$" (:text (nth parts i) "")))
                 (some (fn [[a b]] (and (= :open b) (re-find #"<\s*$" (:text a "")))) (partition 2 1 (take i parts)))
                 (some (fn [[a b]] (and (= "|" (:op b))
                                        (or (= :close a) (re-find #"^\s*(?:\}|done|fi|esac)" (:text a "")))))
                       (partition 2 1 after))))))

(defn- text-may-run?
  "Whether `command` makes what one of `text-only-programs` is handed something that may run, where
   the simple command it stands in does not show it: a function or an alias takes the name of that
   program or of one of `wrappers`, a function's output goes on to another program, or `exec` sends all output to one."
  [command]
  (let [defined (keys (functions (map :text (all-lines command))))
        named   #(or (text-only-programs %) (contains? wrappers %))]
    (boolean (or (some named defined)
                 (some (fn [[_ given]] (some #(named (second %)) (re-seq #"(?:^|\s)['\"]?([^\s='\"]+)=" given)))
                       (re-seq #"\balias\b([^;|&\n]*)" command))
                 (and (seq defined) (re-find #"(?<!\|)\|(?!\|)|\$\((?!\()|`|[<>]\(" command))
                 (re-find #"\bexec\b[^;\n]*>\s*\(" command)))))

(defn- names-in-order?
  "Whether `text` holds a word of each of `sets`, in order, whatever stands between them. A word is
   letters, digits, `_` and `-`."
  [text sets]
  (let [m (re-matcher #"[\w-]+" text)]
    (loop [[want & more :as left] sets]
      (cond (empty? left) true
            (.find m)     (recur (if (want (.group m)) more left))
            :else         false))))

(def ^:private merge-words
  "The words by which a text names a merge of a pull request, in order: gh, one of its commands that
   may merge one, and `merge` or a mutation of GitHub's that merges one or queues it to be."
  [#{"gh"} #{"pr" "api"} #{"merge" "mergePullRequest" "enqueuePullRequest" "enablePullRequestAutoMerge"}])

(defn- code-act
  "The act of handing `text`, which names an act and is no shell command line, to a program that may
   run it. The gate reads shell and does not read the text; `:merges?` when it names a merge."
  [text]
  (assoc (unread "it is code or data handed to a program, which the gate does not read")
         :text text :merges? (names-in-order? text merge-words)))

(def ^:private unread-act
  "An act the gate cannot tell from a merge: a `gh` command it cannot read."
  {:kind :gh-pr :verb :unread :unread? true})

(defn- here-strings
  "The words the simple command `text` is fed by a `<<<`, which `words` leaves out."
  [^String text]
  (loop [i 0, quote nil, out []]
    (if (>= i (count text))
      out
      (let [c (.charAt text i)]
        (cond
          (and (= c \\) (not= quote \')) (recur (+ i 2) quote out)
          quote                          (recur (inc i) (when (not= c quote) quote) out)
          (#{\' \"} c)                   (recur (inc i) c out)
          (str/starts-with? (subs text i) "<<<") (recur (+ i 3) nil (into out (take 1 (words (subs text (+ i 3))))))
          :else                          (recur (inc i) nil out))))))

(defn- aliases-in
  "The names `command` gives by `alias` to a program that acts, to one the gate cannot read, or to
   another such name: what a command run by one of them does, the gate does not follow."
  [command]
  (let [given (for [{:keys [text]} (all-lines command)
                    {:keys [text]} (remove keyword? (simple-commands text))
                    :let [ws (from-program (strip-prefix (words text)))]
                    :when (= "alias" (first ws))
                    w (rest ws)
                    :let [[_ n v] (re-matches #"(?s)([^=\s]+)=(.*)" (text-of w))]
                    :when n]
                [n v (map? w)])]
    (loop [found #{}]
      (let [more (into #{} (for [[n v unread?] given
                                 :when (or unread? (re-find runs-more v) (some found (re-seq #"[^\s;|&()]+" v)))]
                             n))]
        (if (= more found) found (recur more))))))

(defn- acts-of-one
  "The acts the words `ws` of one simple command, fed the words `fed`, make in `dir`, and the
   command lines they hand to a shell, as `{:acts [a …] :lines [l …] :code [w …]}`, `:code` the words naming an act that are
   none of its arguments, which the program they are handed to may run."
  [ws fed dir]
  (let [ws     (strip-prefix ws)
        shell? (some shell-runner? ws)
        dir    (when-not (some #(re-matches #"-C.*|--chdir.*" (text-of %)) (take-while #(not (#{"bb" "nido"} (program-name %))) ws)) dir)
        ;; The program wherever it stands, by whatever path: a wrapper (`nice`, `env`, `xargs` …)
        ;; runs it as surely as the shell does. A path to `nido` is more often a directory, so it is
        ;; read as the program only where nothing else is one.
        act-at (fn [named] (seq (keep (fn [i] (when-let [n (named (nth ws i))]
                                           (some #(some-> ((:read %) (assoc (subvec ws i) 0 n) dir) (vector i)) act-readers)))
                                 (range (count ws)))))
        found  (or (act-at #(if (= "nido" %) % (#{"gh" "bb"} (program-name %))))
                   (act-at #(#{"nido"} (program-name %))))
        [act at] (first found)
        verb   (when-not act
                 (some (fn [i] (when (and (#{"bb" "nido"} (program-name (nth ws i))) (not-any? (comp #{"bb" "nido"} program-name) (take i ws))
                                          ;; a task's name, `nido:` and what follows it, in part or in whole
                                          (some #(and (map? %) (str/includes? (:text %) unread-word)
                                                      (re-matches #"(?:n|ni|nid|nido|nido:[a-z:-]*)?" (first (str/split (:text %) #"\$" 2)))
                                                      (not (re-find #"[./]" (:text %))))
                                                ;; up to the word that names the task
                                                (loop [[w & more] (drop (inc i) ws), before []]
                                                  (cond
                                                    (nil? w) before
                                                    (and (map? w) (not (re-find #"^(?:-|n|ni|nid|nido|nido:[a-z:-]*)?\$" (:text w)))) before
                                                    (map? w) (recur more (conj before w))
                                                    (#{"-e" "--eval" "-f" "--file" "-m" "--main" "-x" "--exec"} w) before
                                                    (#{"--config" "-cp" "--classpath" "-Sdeps" "--deps-root"} w) (recur (rest more) before)
                                                    (str/starts-with? w "-") (recur more before)
                                                    :else before))))
                                 {:kind :nido-task :task :unread :args [] :dir nil :unread? true}))
                       (range (count ws))))
        lines  (map text-of (concat (rest (drop-while #(not (shell-runner? %)) ws)) (when shell? fed)))]
    {:acts (cond-> (mapv first found) verb (conj verb)) :lines lines
     ;; Anything else naming one of these past the first word may run it through something the gate
     ;; does not read. What a shell is handed is read as `lines`.
     :code (let [upto (cond (not act) (count ws)
                            (= :nido-task (:kind act)) (or (first (keep-indexed (fn [i w] (when (and (<= at i) (= w (:task act))) i)) ws)) at)
                            :else at)]
             (into [] (comp (map text-of) (filter act-named))
                   (concat (rest (take-while #(not (shell-runner? %)) (take upto ws))) (when-not shell? fed))))}))

(defn- acts-of-words
  "`acts-of-one` of the words `ws`, each command a `find -exec` among them runs on its own, one it
   runs by `-execdir` or `-okdir` in a directory the gate cannot tell: that of each file it finds."
  [ws fed dir]
  (let [runs (reduce (fn [out w] (if (#{"-exec" "-execdir" "-ok" "-okdir"} w) (conj out [w]) (conj (pop out) (conj (peek out) w)))) [[]] ws)]
    (apply merge-with into {:acts [] :lines [] :code []}
           (map #(acts-of-one % fed (when-not (#{"-execdir" "-okdir"} (first %)) dir)) runs))))

(defn- unread-part
  "What of the simple command `text` an agent is told the gate cannot read, as it wrote it: the first
   expansion in a form it does not read, else the first of a variable the command sets, else the
   first there is, else the command."
  [text {:keys [values unread]}]
  (let [found  (loop [i 0, quote nil, out []]
                 (if (>= i (count text))
                   out
                   (let [c (.charAt ^String text i)
                         x (when (and (= c \$) (not= quote \')) (expansion text i quote))]
                     (cond
                       (and (= c \\) (not= quote \')) (recur (+ i 2) quote out)
                       (= c quote)                     (recur (inc i) nil out)
                       (and (nil? quote) (#{\' \"} c))  (recur (inc i) c out)
                       x                               (recur (long (:end x)) quote (conj out (assoc x :as (subs text i (:end x)))))
                       :else                           (recur (inc i) quote out)))))
        set?   (fn [x] (some #(or (contains? values %) (contains? unread %)) (:names x)))
        braces (re-find #"(?<!\$)\{(?!\s)[^\s{}'\"]*(?:,|\.\.)[^\s{}'\"]*\}" text)
        part   (or (:as (first (filter #(or (some unread (:names %)) (and (set? %) (#{:other :cut} (:form %)))) found)))
                   (when-not (some set? found) braces)
                   (:as (first (filter set? found)))
                   (:as (first found))
                   (str/trim text))
        shown  (-> part
                   (str/replace (str "${" (subs outside-word 1) "}") "$(…)")
                   (str/replace (str "${" (subs unread-word 1) "}") "$'…'")
                   (str/replace #"\s+" " "))]
    (if (< 80 (count shown)) (str (subs shown 0 79) "…") shown)))

(defn- told-of
  "`act` with, as its `:part`, what the gate cannot read of the simple command `text` it is read off,
   where it is one the gate cannot read and names none yet."
  [act text settings]
  (cond-> act
    (and (not (:part act)) (or (:unread? act) (= :unread (:verb act)) (= :unread (:task act))))
    (assoc :part (unread-part text settings))))

(defn- same-act [{:keys [kind verb task]}] [kind verb task])

(defn- acts-in
  "What the command line `command` does in `cwd`, under the `settings` of the whole command it is
   part of: each simple command as written, then in every way it can be filled in (`readings`), and
   each command line it substitutes or hands to a shell. `left` counts the readings still allowed;
   `written?` when what the line writes is put into another command."
  [command cwd settings telling left written?]
  (let [{:keys [text inner bodies unclosed?]} (lifted command)
        parts   (simple-commands text)
        told    (followed parts text settings)
        inside  (when-not (re-find move-word text) cwd)
        nested  (fn [line dir] (if (neg? @left) [] (acts-in line dir settings telling left written?)))
        ;; words a program only writes out, searches or compares, whatever they name
        silent? (fn [ws piped? fed?] (and (not (:text-may-run? settings)) (only-text? ws (or written? piped?) fed?)))
        ;; a text naming an act, handed to a program that may run it
        code    (fn [ws texts piped? fed?] (when-not (silent? ws piped? fed?) (map code-act texts)))
        read-words (fn [ws fed dir piped?]
                     (if (silent? ws piped? (seq fed)) {:acts [] :lines [] :code []} (acts-of-words ws fed dir)))
        of      (fn [{:keys [text dir piped?]}]
                  (let [ws      (words text)
                        fed     (here-strings text)
                        as-is   (read-words ws fed dir piped?)
                        ;; what a function is called with is read where it is called, in whatever place
                        ;; it stands there, so a function that only runs it adds nothing unread
                        handed-on? (let [[w & more] (from-program ws)] (and (nil? more) w (re-matches #"\$(?:@|\{@(?::\d+)?\})" (text-of w))))
                        fill?   (and (re-find #"[${]" text)
                                     (or (when-let [program (first (from-program ws))]
                                           (or (map? program) (re-find #"\{\S*(?:,|\.\.)" program)))
                                         (some #(re-find runs-more (text-of %)) ws)
                                         (some telling (re-seq #"[A-Za-z_]\w*" text))))
                        read    (fn [t]
                                  (cond
                                    (or (neg? (vswap! left dec)) (= ::endless t))
                                    [(assoc unread-act :part (str (unread-part text settings) ", which may be more than the gate goes through"))]
                                    :else (let [ws (words t), fed (here-strings t)
                                                {:keys [acts lines] texts :code} (read-words ws fed dir piped?)]
                                            (cond-> (-> (vec acts)
                                                        (into (mapcat #(nested % dir)) lines)
                                                        (into (code ws texts piped? (seq fed))))
                                              (when-let [program (when-not handed-on? (first (from-program ws)))]
                                                (let [part (when (map? program) (last (str/split (:text program) #"/")))]
                                                  (and part (str/includes? part unread-word)
                                                       ;; what stands before it may begin an act's program, or a shell
                                                       (some #(str/starts-with? % (first (str/split part #"\$" 2)))
                                                             (into ["gh" "bb" "nido"] shell-runners))
                                                       (not (str/includes? part ".")))))
                                              (conj unread-act)))))
                        ways    (when fill?
                                  (loop [[t & more :as ts] (seq (readings text settings)), out []]
                                    (cond (empty? ts)    out
                                          (neg? @left)   out
                                          (= t text)     (recur more out)
                                          :else          (recur more (into out (read t))))))
                        inner*  (into [] (mapcat #(nested % dir)) (:lines as-is))
                        found   (into (:acts as-is) inner*)]
                    ;; the same act read as written and filled in is one
                    (->> (-> found
                        ;; and one read in some way for certain is not also said to be unread
                        (into (comp (remove (comp (into #{} (map same-act) found) same-act)) (distinct))
                              (remove #(and (:unread? %) (some (fn [w] (= w (dissoc % :unread? :part))) ways)) ways))
                        (into (code ws (:code as-is) piped? (seq fed)))
                        (into (comp (map text-of) (filter (:aliases settings)) (take 1) (map #(assoc unread-act :part %)))
                              (when-not (or (= "alias" (first (from-program ws))) (silent? ws piped? (seq fed))) ws)))
                         (mapv #(told-of % text settings)))))]
    (-> []
        (into (mapcat #(if (neg? @left) [] (acts-in % inside settings telling left true))) inner)
        (into (mapcat of) (remove keyword? (map-indexed (fn [i c]
                                                         (if (map? c)
                                                           (cond-> (assoc c :piped? (piped-on? parts i)) (<= told i) (assoc :dir nil))
                                                           c))
                                                       (in-directories parts cwd))))
        (into (mapcat (fn [{:keys [text fed? by piped?]}]
                        (when (and (not fed?) (act-named text))
                          (let [by (str/trim (or (:text (last (remove keyword? (simple-commands (:text (lifted by)))))) ""))]
                            (code (words by) [text]
                                  (or piped? (some (fn [[i c]] (and (map? c) (str/starts-with? (str/trim (:text c)) by) (piped-on? parts i)))
                                                   (map-indexed vector parts)))
                                  true)))))
              bodies)
        (into (comp (filter :fed?) (mapcat #(nested (:text %) nil))) bodies)
        (cond-> (and unclosed? (act-named text)) (conj (assoc unread-act :part "a quote that is never closed"))))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:vector :map]]}
  acts
  "What a Bash command run in `cwd` would do that a caller judges on its own terms, in order — one
   act per reader of `act-readers`: `{:kind :gh-pr :verb v}` for each `gh pr <verb>`, and
   `{:kind :gh-pr :verb \"api\"}` (`:unread? true` when it may only be one) for each `gh api` write that may merge a pull request
   (`gh-api-pr-merge`); `{:kind :nido-task :task t :args [word …] :dir d}` for each nido task it
   runs, `d` the directory it runs in — nil when the gate cannot tell; and
   `{:kind :unread :what <why> :text t :merges? b}` for a text `t` naming one that is handed to a
   program which may run it, as code in another language or as data, `:merges?` when it names a
   merge: the gate reads shell, and no other text. Each is found wherever its program stands, so a wrapper (`nice`, `env` …)
   hides none; the words of a program that only writes out, searches or compares them name none.

   What the command spells out is read or said to be unread, never guessed: a variable it sets is
   filled in where it is read (`readings`), and one set or expanded in a form the gate does not read
   makes the act it could make `:unread? true` — `{:kind :gh-pr :verb :unread}` for a `gh` command
   that may be any, and for one run by a name `alias` gives it; `{:kind :nido-task :task :unread}`
   for a nido task that may be. One the gate
   cannot read says what of the command it is that it cannot, as its `:part`. What another
   program, a file or the environment puts into a command is not seen, and is taken as part of the
   word it stands in."
  [command cwd]
  (let [settings (assoc (settings-in command) :aliases (aliases-in command) :text-may-run? (text-may-run? command))]
    (into [] (distinct) (acts-in command cwd settings (telling-names settings) (volatile! most-readings) false))))

(defn- program-starts
  "The words `ws` of a simple command from each point the program it runs may be read from: as they
   stand, then past each assignment, word of `openers` and program of `wrappers` before it, so the
   last begins with that program. They end where the gate cannot tell what a wrapper runs, and at a
   `command -v`, which runs nothing."
  [ws]
  (loop [ws (mapv text-of ws), out []]
    (if-let [w (first ws)]
      (let [wrapper (wrappers (last (str/split w #"/")))
            left    (cond
                      (and (= "command" w) (re-matches #"-[pvV]*[vV][pvV]*" (str (second ws)))) nil
                      wrapper                                                    (after-wrapper wrapper (rest ws))
                      (or (re-matches assignment w) (openers w) (= "noglob" w))  (rest ws))]
        (recur left (conj out ws)))
      out)))

(defn- shell-line
  "The command line the words `ws`, a program and its arguments, hand to a shell as one: the line
   after a shell's `-c`, or the words of an `eval`; else nil."
  [[program & args]]
  (when (and program (shell-runner? program))
    (if (= "eval" program)
      (str/join " " args)
      (first (drop-while #(re-find #"^[-+]" %)
                         (rest (drop-while #(not (re-matches #"-[A-Za-z]*c[A-Za-z]*" %)) args)))))))

(defn- lines-run
  "The simple commands of `command`, run in `cwd`, those of its substitutions and of the lines it
   hands to a shell (`shell-line`) included, each `{:starts [[w …] …] :dir d}`: its words as
   `program-starts` reads them, and where it runs, nil where the gate cannot tell. A heredoc's text
   is none."
  [command cwd]
  (let [{:keys [text inner]} (lifted command)]
    (into (into [] (comp (filter map?)
                         (mapcat (fn [{:keys [text dir]}]
                                   (let [starts (program-starts (words text))]
                                     (cons {:starts starts :dir dir}
                                           (some-> (shell-line (last starts)) (lines-run dir)))))))
                (in-directories (simple-commands text) cwd))
          (mapcat #(lines-run % cwd)) inner)))

(defn- runs?
  "Whether a simple command, its words read from each of `starts` (`program-starts`), runs `job`, a
   command written as the words `job`, whatever arguments follow them."
  [starts job]
  (boolean (some #(= job (take (count job) %)) starts)))

(defn ^{:malli/schema [:=> [:cat :map [:=> [:cat :string] [:maybe :string]]] [:maybe :string]]}
  job-refusal
  "Why the command in a Claude Code `PreToolUse` input must not run, or nil: it runs, itself, a
   command its project has nido run as a job with memory of its own (`commands/jobs`), so nothing
   would wait for that memory. `project-of` answers the project of the session a directory is in,
   or nil. It fails open, as `verdict` does, and reads what the command spells out: one a script
   runs is not seen."
  [{:keys [tool_name tool_input cwd]} project-of]
  (try
    (when (and (= "Bash" tool_name) (string? (:command tool_input)) (string? cwd))
      (let [declared   (commands/jobs)
            project-of (memoize project-of)]
        (some (fn [{:keys [starts dir]}]
                (some (fn [[project js]]
                        ;; of two that both match, the longer is the one written
                        (when-let [{:keys [ref memory words]} (last (sort-by (comp count :words) (filter #(runs? starts (:words %)) js)))]
                          (when (= project (project-of (or dir cwd)))
                            (str "Blocked: nido runs `" (str/join " " words) "` as a job here, which first waits until "
                                 "the machine has the " memory " of memory it needs. From the same directory, run\n\n"
                                 "  bb --config " (fs/path (core/nido-source-dir) "bb.edn") " nido:run " (subs (str ref) 1)
                                 " -- <the same arguments>\n\n"
                                 "in the background, and with no `timeout` around it: it may wait its turn first, and the "
                                 "run's own time limits start only after. It prints the run's output and exits with "
                                 "its code. Write it so in any script too."))))
                      declared))
              (lines-run (:command tool_input) cwd))))
    (catch Throwable _ nil)))

(defn- first-said
  "What `f` says of each of `coll` in turn, up to the first rejection (:hook), which is answered;
   or the first of which it is not known whether there is a hook (:unknown); else the first {:unheld …}, or nil."
  [f coll]
  (reduce (fn [held x] (let [r (f x)] (if (or (:hook r) (:unknown r)) (reduced r) (or held r)))) nil coll))

(defn- judge-check
  "What the project's hook says of `check`: {:subject s :output o :hook h} for the first message it
   rejects; {:unheld why} where the project has a hook and it could not judge, with :unknown where git or
   jj did not say whether it has one; else nil."
  [{:keys [kind dir args title]}]
  (let [{:keys [hook problem unknown]} (find-hook dir)]
    (cond
      unknown                         {:unheld problem :unknown true}
      problem                         {:unheld problem}
      (nil? hook)                     nil
      (vcs-guard/holds-secrets?)                {:unheld (str "its commit-msg hook " hook " is run only in a session's or a Job's container, "
                                                    "and this one holds the clutch's credentials")}
      :else
      (let [says (fn [subject message]
                   (let [r (run-hook hook dir message)]
                     (cond (nil? r)       {:unheld (str "its commit-msg hook " hook " gave no answer on the " subject)}
                           (:rejected? r) {:hook hook :output (:output r) :subject subject})))]
        (case kind
          :push  (if-let [commits (push-range dir args)]
                   (first-said (fn [{:keys [change description]}]
                                 (says (str "commit " change " (\"" (first (str/split-lines description)) "\")") description))
                               commits)
                   {:unheld (str "what the push would publish could not be read, so its commit-msg hook " hook " was asked of nothing")})
          :title (says (str "PR title \"" title "\"") title))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:map [:blocked {:optional true} :string] [:unheld {:optional true} :string]]]]}
  judgement
  "What the gate says of the command in a Claude Code `PreToolUse` input: {:blocked reason} where the
   project's hook rejects what it would publish — naming what was rejected, the hook that rejected
   it, and the hook's own output, which the agent reads instead of a push; {:unheld note} where the
   project has a hook and it could not be found, read or run, so the command goes through unjudged
   and the note says so — as it does where the gate itself failed; {:blocked reason} too where git or jj
   did not say whether there is one, which the same command may be told a moment later; nil for
   anything else."
  [{:keys [tool_name tool_input cwd]}]
  (try
    (when (and (= "Bash" tool_name) (string? (:command tool_input)) (string? cwd))
      (let [{:keys [subject hook output kind unheld unknown]}
            (first-said (fn [c] (some-> (judge-check c) (assoc :kind (:kind c)))) (checks (:command tool_input) cwd))]
        (cond
          hook {:blocked (str "Blocked by nido's commit gate: the project's commit-msg hook (" hook
                              ") rejects the " subject ".\n\n" output "\n\n"
                              "Reword it to the project's convention"
                              (when (= :push kind) " (`jj describe -r <change> -m …`)")
                              " and run the command again.")}
          unknown {:blocked (str "Blocked by nido's commit gate: " unheld ".\n\nNothing is known against the command. "
                                 "Run it again; if it is refused again, repair what is named here first.")}
          unheld {:unheld (str "nido's commit gate did not check this against the project's commit convention: "
                                   unheld ".")})))
    (catch Throwable e
      ;; said only where there is a hook to have asked, or no telling whether there is
      (when (try (let [{:keys [hook problem]} (find-hook (str cwd))] (or hook problem)) (catch Throwable _ true))
        {:unheld (str "nido's commit gate did not check this against the project's commit convention: it failed on the command ("
                      (or (ex-message e) (.getName (class e))) ").")}))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  verdict
  "Why the command in a Claude Code `PreToolUse` input must not run, or nil to
   let it (`judgement`)."
  [input]
  (:blocked (judgement input)))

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
   backslashes are removed: a substitution's `$`, a backtick, a heredoc's `<<`, and the brace of
   words written as `{a,b}`."
  ["$" "`" "<<" "{"])

(def ^:private act-patterns
  "The `case` patterns for what `acts` reads, read off `act-readers`: any text holding a reader's
   words in order — or its program followed by its first words and then a word the parse cannot
   read (`opaque-marks`), which may stand for the next of them, as `command-path` reads one. A
   nido task is matched by `nido` alone, since the wrapper's `nido <verb>` holds no other fixed
   text, and by a `bb` whose task the parse may not read. Every word of an act, its program too, may
   be put together from variables the command sets, `$'…'` or braces, and then no fixed text of it
   stands there: any expansion but a substitution, whose inside stands in the text, and any brace
   in the command, starts the gate. The host's own JSON opens a brace only before `command`."
  (let [pattern (fn [words] (str "*" (str/join "*" (map #(str "'" % "'") words)) "*"))]
    (distinct
     (concat
      ["*'$'[A-Za-z0-9_{@*=~^+]*" "*'command'*'{'*"]
      (for [{:keys [words]} act-readers
            ws (if (= "nido" (first words))
                 (cons ["nido"] (for [m opaque-marks] ["bb" m]))
                 (cons words (for [i (range 1 (count words)), m opaque-marks]
                               (conj (subvec words 0 i) m))))]
        (pattern ws))))))

(defn- job-patterns
  "The `case` patterns for what `job-refusal` reads: any text holding, in order, the words of a
   command a project of this clutch has nido run as a job, as declared when the hook is written."
  []
  (distinct (for [[_ js] (commands/jobs), {:keys [words]} js]
              (str "*" (str/join "*" (map #(str "'" (str/replace % #"[BGH]" str/lower-case) "'") words)) "*"))))

(defn- clutch-env
  "The shell prefix pinning the gate to the clutch the session belongs to, whatever NIDO_HOME the
   agent's environment holds."
  []
  (clutch/shell-env (clutch/child-env)))

(defn- gate-command
  "The shell command the host runs on each Bash call. It reads the host's JSON
   once and starts bb only when the command could name a publication — read off
   `publication-verbs`, as `publications` is — or an act `acts` reads, spelled out or put
   together from an expansion, or a command nido runs as a job (`job-patterns`), so nothing
   either recognises goes unchecked. The patterns are matched against the text with every line
   continuation, quote and backslash removed and `GH` and `BB` in lower case, because `tokenize` removes them before either reads a word: `ni''do`
   and `g\\h` are the words `nido` and `gh` to the parse, and must be to the prefilter. Every
   other Bash call costs a `sed` and a shell `case`, and no bb start. The gate runs against the
   session's clutch. The host blocks on exit 2 alone, so in a turn the core runs a gate that could
   not run blocks the command; in a person's session it lets it through."
  []
  ;; in JSON a line continuation is `\\\n`: an escaped backslash, then an escaped newline
  (str "i=$(cat); case \"$(printf '%s' \"$i\" | LC_ALL=C sed -e 's/\\\\\\\\\\\\n//g' -e \"s/['\\\"]//g\" -e 's/\\\\//g' -e 'y/BGH/bgh/')\" in "
       (str/join "|" (concat (map verb-pattern publication-verbs) act-patterns (job-patterns))) ") "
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
