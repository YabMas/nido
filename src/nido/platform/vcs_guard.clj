(ns nido.platform.vcs-guard
  "jj and git, run by nido in its runtime, under configuration that cannot run a program of the
   repository's choosing. A repository's own configuration — git's `.git/config` and hooks, jj's
   `.jj/repo/config.toml` — lives on the code volume, which every Job and session writes; read as it
   is, it could name a program that git or jj runs for nido in a container holding the clutch's
   credentials or its gate: a hook, an fsmonitor, an external diff, a filter, textconv or merge
   driver, a credential helper, an ssh command, an upload-pack, a signing program, a pager or
   editor, jj's git executable or diff formatter.

   `guard` rewrites one call — its argv and the environment it adds — so that every such setting
   is overridden from the command line, which outranks every file git or jj reads: git's system
   configuration ignored (GIT_CONFIG_NOSYSTEM) and the image's own carried back in by value (nido's
   credential helper and its URL rewrites, `system-config`), its global one the image's
   (`nido-global-config`: the ignores of what nido writes into a worktree); every setting git
   documents as running a program (`program-settings`: hooks, config-defined hooks, fsmonitor,
   signing, the ssh command, askpass, alternates' refs command, editors, pagers, tools, every
   transport but https, http and ssh) pinned off, nido's credential helper the only one, and each
   per-name one the repository's configuration names (a driver, a URL's helper, a hook, a tool —
   `program-keys`) overridden by name; the few no override can remove are unreachable from any call
   nido makes (`unreachable-programs`). The list is checked against `git help --config` by the
   tests, so a key a newer git documents fails them until it is read. jj gets the same environment
   — its fetch and push run git — and `--config` overrides of every jj setting that runs a
   program, but the few of `jj-unreachable-programs`; the tests check both against `jj util config-schema`. `nido.platform.launch/call!` applies it to every call whose program is git or jj, in
   the runtime only: on a host the person's own configuration is theirs.

   A repository's configuration can change between that reading and the call. So the call reads
   another: a common directory of nido's own (`own-common!`), whose `config` holds what the one
   reading found of the settings nido knows to be data (`kept-setting?`), and whose other entries are
   links to the repository's. Its git directory and work tree are named to it, so nothing it looks up
   again leads elsewhere. What a call only asks of the repository's own files (`as-it-is`) runs no program.

   The one signing program is nido's own: what a guarded call commits or rewrites is signed over ssh
   through the clutch's signer (`signing-env`), whatever the repository's configuration names as a
   program, a format, a key or a behaviour; a signer that does not answer fails the call, and
   nothing is committed unsigned. What an agent or a person runs in a container of the clutch
   carries the same by environment. This namespace holds where the signer is reached, since every
   container's argv and the gate name it too.

   HIDES which settings run programs, how each is overridden, and how a commit is signed."
  (:require [clojure.string :as str]
            [nido.platform.sealed :as sealed])
  (:import (java.nio.file Files LinkOption Path)
           (java.nio.file.attribute FileAttribute)))

;; ── the signer ───────────────────────────────────────────────────────────────

(def ^{:malli/schema :string} signer-dir
  "Where the clutch's signer volume is mounted, read-only, in every container that commits: the
   agent's socket, the public half of the clutch's signing key, and what a signature is verified
   against (resources/runtime/nido-signer)."
  "/nido/signer")

(def ^{:malli/schema :string} sign-program
  "The image's signing program (resources/runtime/nido-sign): ssh-keygen through the signer's socket
   alone, failing by the signer's name where it does not answer."
  "/usr/local/bin/nido-sign")

(defn ^{:malli/schema [:=> [:cat :string] [:map [:socket :string] [:key :string]]]}
  signer-volumes
  "The names of clutch `clutch`'s two signer volumes: :socket, which every container that commits
   mounts, and :key, the signing key's, which its signer alone does. Pure."
  [clutch]
  {:socket (str "nido-" clutch "-signer") :key (str "nido-" clutch "-signer-key")})

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  signer-mount
  "The run arguments that mount clutch `clutch`'s signer volume in a container that commits:
   read-only, which a socket is reached through all the same, so nothing there is replaced. Pure."
  [clutch]
  ["--mount" (str "type=volume,src=" (:socket (signer-volumes clutch)) ",dst=" signer-dir ",readonly")])

(def ^:private git-signing
  "git's settings that sign every commit it writes through the signer. A tag's and a push's own
   signatures stay off: a lightweight tag would become an annotated one that asks for a message."
  [["commit.gpgSign" "true"]
   ["gpg.format" "ssh"]
   ["user.signingKey" (str signer-dir "/key.pub")]
   ["gpg.ssh.program" sign-program]
   ["gpg.ssh.allowedSignersFile" (str signer-dir "/allowed_signers")]])

(def ^{:malli/schema [:vector [:map [:key :string] [:value :string]]]} program-settings
  "Every git setting that can run a program (or, http.*saveCookies, write a file of the
   repository's choosing), as `git help --config` spells it — `<…>` a name the configuration picks
   — with what every guarded call sets it to: a fixed key once, in this order (an empty
   credential.helper first, so the helpers any file named are dropped and only those carried in
   after it remain); a key with a `<…>` part once for each name of it the repository's configuration
   holds (`program-keys`). `:help` names the `git help --config` entry a pattern stands for where
   git spells it more broadly (credential.<url>.*).

   How the list is kept whole: `nido.platform.vcs-guard-test` reads `git help --config` of the git
   it runs and fails on any key that is neither here, in `unreachable-programs`, nor in the
   reviewed list of keys that run no program (test/nido/platform/git_config_reviewed.txt) — so a
   git that documents a new key fails the test until someone has read what it does."
  [{:key "core.hooksPath" :value "/dev/null"}
   {:key "core.fsmonitor" :value "false"}
   {:key "core.sshCommand" :value "ssh"}
   {:key "core.askPass" :value ""}
   {:key "core.pager" :value "cat"}
   {:key "core.editor" :value "false"}
   {:key "sequence.editor" :value "false"}
   {:key "core.gitProxy" :value ""}
   ;; run with the shell while a fetch negotiates in a repository with alternates
   {:key "core.alternateRefsCommand" :value "true"}
   {:key "core.attributesFile" :value "/dev/null"}
   ;; an empty external diff fails loudly rather than run anything; diff subcommands are told
   ;; --no-ext-diff besides
   {:key "diff.external" :value ""}
   {:key "diff.tool" :value ""}
   {:key "diff.guitool" :value ""}
   {:key "merge.tool" :value ""}
   {:key "merge.guitool" :value ""}
   ;; transports: only https, http and ssh — ext and a local path's (whose remote upload-pack, the
   ;; first of its values, no later one overrides, runs on this machine), git:// (core.gitProxy) and
   ;; every remote helper (remote.<name>.vcs) refused
   {:key "protocol.allow" :value "never"}
   {:key "protocol.https.allow" :value "always"}
   {:key "protocol.http.allow" :value "always"}
   {:key "protocol.ssh.allow" :value "always"}
   {:key "protocol.ext.allow" :value "never"}
   {:key "protocol.file.allow" :value "never"}
   {:key "protocol.git.allow" :value "never"}
   {:key "commit.gpgSign" :value "true"}
   {:key "tag.gpgSign" :value "false"}
   {:key "push.gpgSign" :value "false"}
   {:key "log.showSignature" :value "false"}
   {:key "gpg.program" :value "/bin/false"}
   {:key "gpg.ssh.defaultKeyCommand" :value "false"}
   ;; no automatic gc or maintenance after a fetch or a commit: gc.recentObjectsHook, which adds to
   ;; its values and so cannot be overridden, runs only in a gc
   {:key "gc.auto" :value "0"}
   {:key "maintenance.auto" :value "false"}
   {:key "http.saveCookies" :value "false"}
   {:key "imap.tunnel" :value ""}
   {:key "sendemail.smtpServer" :value ""}
   {:key "sendemail.toCmd" :value ""}
   {:key "sendemail.ccCmd" :value ""}
   {:key "sendemail.headerCmd" :value ""}
   {:key "web.browser" :value ""}
   {:key "help.browser" :value ""}
   {:key "instaweb.browser" :value ""}
   {:key "instaweb.httpd" :value ""}
   {:key "man.viewer" :value ""}
   {:key "credential.helper" :value ""}
   ;; per name the repository's configuration holds
   {:key "filter.<driver>.clean" :value "cat"}
   {:key "filter.<driver>.smudge" :value "cat"}
   {:key "filter.<driver>.process" :value ""}
   {:key "filter.<driver>.required" :value "false"}
   {:key "diff.<driver>.textconv" :value "cat"}
   {:key "diff.<driver>.command" :value ""}
   {:key "merge.<driver>.driver" :value "false"}
   {:key "credential.<url>.helper" :value "" :help "credential.<url>.*"}
   {:key "http.<url>.saveCookies" :value "false" :help "http.<url>.*"}
   ;; config-defined hooks run whatever core.hooksPath says: each one the configuration names is
   ;; disabled, and its command made harmless
   {:key "hook.<friendly-name>.command" :value "true"}
   {:key "hook.<friendly-name>.enabled" :value "false"}
   {:key "hook.<friendly-name>.event" :value "false" :as "hook.<friendly-name>.enabled"}
   {:key "hook.<event>.enabled" :value "false"}
   {:key "pager.<cmd>" :value "false"}
   {:key "difftool.<tool>.cmd" :value "false"}
   {:key "difftool.<tool>.path" :value "/bin/false"}
   {:key "mergetool.<tool>.cmd" :value "false"}
   {:key "mergetool.<tool>.path" :value "/bin/false"}
   {:key "man.<tool>.cmd" :value "false"}
   {:key "man.<tool>.path" :value "/bin/false"}
   {:key "browser.<tool>.cmd" :value "false"}
   {:key "browser.<tool>.path" :value "/bin/false"}
   {:key "guitool.<name>.cmd" :value "false"}
   {:key "gpg.<format>.program" :value "/bin/false"}
   {:key "submodule.<name>.update" :value "none"}
   ;; the compressor `git archive` pipes a format through (undocumented in `git help --config`)
   {:key "tar.<format>.command" :value "cat"}
   {:key "trailer.<key-alias>.cmd" :value "true"}
   {:key "trailer.<key-alias>.command" :value "true"}
   ;; a remote helper (git-remote-<vcs>) — refused besides by protocol.allow
   {:key "remote.<name>.vcs" :value ""}
   {:key "protocol.<name>.allow" :value "never"}])

(def ^{:malli/schema [:map-of :string :string]} unreachable-programs
  "The settings `git help --config` documents that run a program but that no override removes —
   each adds to its values or takes its first — with why no call nido guards reaches it."
  {"remote.<name>.uploadpack" "runs here only over a local path's transport, which protocol.file.allow refuses; over ssh it runs on the remote"
   "remote.<name>.receivepack" "as remote.<name>.uploadpack"
   "gc.recentObjectsHook" "runs only in a gc or a cruft repack: gc.auto=0 and maintenance.auto=false, and nido runs none"
   "uploadpack.packObjectsHook" "git reads it only from protected configuration (system, global, command line), never a repository's"
   "alias.*" "an alias never shadows a git command, and nido runs only git's own commands"
   "alias.*.command" "as alias.*"})

(defn- fixed-key? [k] (not (re-find #"[<*]" (str k))))

(def ^:private git-fixed
  (vec (for [{:keys [key value]} program-settings :when (fixed-key? key)] [key value])))

(def ^:private per-name
  "The per-name patterns of `program-settings`: [section leaf value as-leaf], leaf and section
   lower-cased as git compares them."
  (vec (for [{:keys [key value as]} program-settings :when (not (fixed-key? key))
             :let [[_ sect leaf] (re-matches #"([^.]+)\.<[^>]+>\.([^.]+)" key)
                   [_ _ as-leaf] (some->> as (re-matches #"([^.]+)\.<[^>]+>\.([^.]+)"))]
             :when sect]
         [(str/lower-case sect) (str/lower-case leaf) value (or as-leaf leaf)])))

(def ^:private git-env
  "The environment every guarded git and jj call runs with: no system configuration, no prompt,
   no askpass program, no pager."
  {"GIT_CONFIG_NOSYSTEM" "1"
   "GIT_TERMINAL_PROMPT" "0"
   "GIT_ASKPASS" "/bin/false"
   "SSH_ASKPASS" "/bin/false"
   "GIT_PAGER" "cat"
   "PAGER" "cat"
   "GIT_EXTERNAL_DIFF" nil})

(def ^:private nido-global-config
  "The image's own global git configuration (resources/runtime/Dockerfile): only core.excludesFile,
   naming what nido writes into a worktree, which jj honours only from a configuration file. A
   guarded call reads it in place of the user's — HOME is a container's tmpfs, which nothing but
   that container writes."
  "/etc/nido/gitconfig")

(def ^:private jj-fixed
  "The jj settings every guarded jj call overrides with `--config`: each one jj reads a program
   from (its pager, editors, diff formatter, signing, fsmonitor, the git it runs)."
  [["ui.paginate" "\"never\""]
   ["ui.pager" "\"cat\""]
   ["ui.editor" "\"false\""]
   ["ui.diff-editor" "\":builtin\""]
   ["ui.merge-editor" "\":builtin\""]
   ["ui.diff-formatter" "\":git\""]
   ["ui.show-cryptographic-signatures" "false"]
   ;; signed through the clutch's signer, never by a program of the repository's: whoever the author is,
   ;; since the signature is the committer's, and what a rewrite commits is the clutch's to commit
   ["signing.behavior" "\"force\""]
   ["signing.backend" "\"ssh\""]
   ["signing.key" (str "\"" signer-dir "/key.pub\"")]
   ["signing.backends.ssh.program" (str "\"" sign-program "\"")]
   ["signing.backends.ssh.allowed-signers" (str "\"" signer-dir "/allowed_signers\"")]
   ;; what jj would verify another format's signature with
   ["signing.backends.gpg.program" "\"/bin/false\""]
   ["signing.backends.gpgsm.program" "\"/bin/false\""]
   ["fsmonitor.backend" "\"none\""]
   ["git.executable-path" "\"git\""]])

(def ^{:malli/schema [:map-of :string :string]} jj-unreachable-programs
  "The settings `jj util config-schema` documents that name a program and that no override takes away,
   each with why no call nido makes reaches it."
  {"ui.default-command" "read before any override is, whatever gives it: a call without a subcommand is refused (`jj-subcommand`)"
   "aliases.<x>" "jj runs its own subcommand before an alias of that name, and nido's calls name jj's own"
   "merge-tools.<x>.program" "run only for a tool ui.diff-editor, ui.merge-editor or ui.diff-formatter names, each pinned to jj's own"
   "fix.tools.<x>.command" "run only by `jj fix`, which nido never calls"})

(defn- options-read
  "How argv `argv` reads whose global options are `flags`, those that take a value `valued`, given as the next
   argument or after a `=`, and `joined`, given after a `=` alone: {:sub :args}, the subcommand and what follows it,
   or {:odd option}, the first option before one that is none of these."
  [argv flags valued joined]
  (loop [[a & xs] (rest argv)]
    (let [[_ named] (re-matches #"(?s)(--[^=]+)=.*" (str a))]
      (cond (nil? a) {}
            (valued a) (recur (rest xs))
            (or (flags a) (and named (or (valued named) (joined named)))) (recur xs)
            (str/starts-with? a "-") {:odd a}
            :else {:sub a :args xs}))))

(defn- jj-read [argv]
  (options-read argv #{"--ignore-working-copy" "--no-integrate-operation" "--ignore-immutable" "--debug" "--quiet" "--no-pager"
                       "--version" "-V" "--help" "-h"}
                #{"-R" "--repository" "--at-op" "--at-operation" "--config" "--config-file" "--color"} #{}))

(defn- jj-subcommand
  "The subcommand jj argv `argv` names, or nil."
  [argv]
  (:sub (jj-read argv)))

(defn- unknown-option
  "The option of call `argv` of `prog` that nido does not read as git or jj does, or nil: a global one it does not know,
   whose value it could take for the subcommand, or a jj repository named otherwise than by `-R <path>` or
   `--repository <path>`, wherever it stands: the look would be at another repository than jj's."
  [prog argv]
  (if (= "git" prog)
    (:odd (options-read argv #{"-p" "--paginate" "-P" "--no-pager" "--no-replace-objects" "--no-lazy-fetch" "--no-optional-locks"
                               "--no-advice" "--literal-pathspecs" "--glob-pathspecs" "--noglob-pathspecs" "--icase-pathspecs"
                               "-v" "--version" "-h" "--help" "--exec-path" "--html-path" "--man-path" "--info-path"}
                        #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--config-env"} #{"--exec-path"}))
    (or (:odd (jj-read argv))
        (some #(when (and (not= "-R" %) (re-matches #"(?s)--repository=.*|-[A-Za-z]*R.*" %)) %)
              (take-while #(not= "--" %) (rest argv))))))

(def ^:private diff-subcommands
  "The git subcommands that run diff.external unless told not to."
  #{"diff" "log" "show" "whatchanged" "format-patch"})

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:vector [:tuple :string :string]]]}
  program-keys
  "The overrides of each setting among config names `names` (as `git config --list --name-only`
   reads them) that a per-name pattern of `program-settings` matches — a driver's, a URL's, a
   hook's, a tool's … — each pinned to its harmless value, under the name it was written with (a
   hook's event names it the hook to disable). A protocol's own `allow` is left alone for https,
   http and ssh. Pure."
  [names]
  (vec
   (distinct
    (for [n names
          :let [n (str n) k (str/lower-case n)]
          [sect leaf v as-leaf] per-name
          :when (and (str/starts-with? k (str sect "."))
                     (str/ends-with? k (str "." leaf))
                     (> (count k) (+ (count sect) (count leaf) 2)))
          :let [sub (subs n (inc (count sect)) (- (count n) (count leaf) 1))]
          :when (not (and (= "protocol" sect) (#{"https" "http" "ssh"} (str/lower-case sub))))]
      ;; the name as git reads it back: section and leaf case-free, the subsection as written
      [(str sect "." sub "." as-leaf) v]))))

(defn ^{:malli/schema [:=> [:cat [:sequential [:tuple :string :string]]] [:map-of :string :string]]}
  config-env
  "The GIT_CONFIG_COUNT/KEY/VALUE environment carrying `pairs` as command-line configuration: it
   outranks every file git reads, and git started by another program (jj's fetch and push)
   inherits it. Pure."
  [pairs]
  (into {"GIT_CONFIG_COUNT" (str (count pairs))}
        (mapcat (fn [i [k v]] [[(str "GIT_CONFIG_KEY_" i) k] [(str "GIT_CONFIG_VALUE_" i) v]])
                (range) pairs)))

(def ^{:malli/schema [:map-of :string :string]} signing-env
  "The environment under which jj and git sign what they commit through the clutch's signer, in every
   container that mounts it: jj's configuration file (resources/runtime/jj-signing.toml) and git's
   settings as command-line configuration. By value: none of it is a secret."
  (into {"JJ_CONFIG" "/etc/nido/jj-signing.toml"} (config-env git-signing)))

(defonce ^:private system-config
  ;; The image's own system git configuration (/etc/gitconfig: nido's credential helper and its URL
  ;; rewrites), as [key value] pairs, read once: carried back in as command-line configuration,
  ;; since a guarded call ignores the system file. Empty where there is none.
  (atom nil))

(def ^:private nothing-there
  "How git says there is no repository, directory or system file to read a configuration from, as the
   first thing it says: an answer, since such a repository names no program. Any other failure is
   none — a configuration git cannot parse or may not read."
  #"\A(?:fatal: not a git repository\b|fatal: cannot change to '[^\n]*': No such file or directory\s*\z|fatal: unable to read config file '[^\n]*': No such file or directory\s*\z)")

(defn- config-lines
  "The lines configuration read `argv` prints, run in `dir` with `env` added through `read`; none
   where git answers that there is nothing there to read (`nothing-there`). Throws, `::unread` saying
   why, where the read did not start, was not answered in time or whole, or failed in any other way:
   what the configuration names is then not known, and the call it is read for must not run."
  [read argv dir env]
  (let [{:keys [exit out err timed-out message]} (read argv dir (merge env {"LC_ALL" "C"}))]
    (cond
      (and (= 0 exit) (string? out)) (str/split-lines out)
      (and (int? exit) (re-find nothing-there (str err))) []
      :else
      (let [why (cond timed-out "it ran out of time"
                      (int? exit) (str "exit " exit (when-not (str/blank? err) (str ": " (str/trim err))))
                      :else (or message "it was not answered"))]
        (throw (ex-info why {::unread (str "the configuration the repository holds could not be read, and it may name a program to run ("
                                           (str/join " " argv) ": " why ")")}))))))

(defn- system-pairs
  "The image's own system configuration (`system-config`), kept only once it was answered."
  [read]
  (or @system-config
      (reset! system-config
              (vec (for [l (config-lines read ["git" "config" "--system" "--list"] nil {})
                         :let [[k v] (str/split l #"=" 2)] :when (seq k)]
                     [k (str v)])))))

(def ^:private valued-options
  "git's global options that take the next argument as their value."
  #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--config-env"})

(defn- git-globals
  "The global options of git argv `argv` — every argument before its subcommand — and the index of
   that subcommand in `argv` (nil where it names none): [options index]."
  [argv]
  (loop [i 1 acc []]
    (let [a (get argv i)]
      (cond
        (nil? a) [acc nil]
        (valued-options a) (recur (+ i 2) (conj acc a (get argv (inc i))))
        (str/starts-with? a "-") (recur (inc i) (conj acc a))
        :else [acc i]))))

;; ── a repository nested in the one a call is made on ─────────────────────────

(def ^:private enters-none
  "The git subcommands that start nothing in a nested repository, where no setting tells them to enter one:
   `kept-settings` keeps none that does."
  #{"version" "rev-parse" "config" "init" "clone" "remote" "fetch" "push" "ls-remote" "pack-refs" "count-objects"
    "log" "show" "rev-list" "cat-file" "diff-tree" "merge-base" "merge-tree" "commit-tree" "archive" "ls-tree"
    "branch" "tag" "for-each-ref" "show-ref" "update-ref" "symbolic-ref" "hash-object" "ls-files" "read-tree"
    "write-tree" "update-index" "check-ignore" "sparse-checkout" "reset" "worktree"})

(def ^:private told-to-stay-out
  "Those that ask a nested repository what is changed in it, unless told not to."
  #{"status" "diff" "diff-files" "diff-index"})

(defn- nested-refusal
  "Why git call `argv` may not run in a process that holds secrets, or nil: git would start itself in a
   repository nested in the one it is made on, under that one's own configuration, and no option keeps it
   out. Told by the kind of call alone: whether there is such a repository can change until git looks."
  [argv]
  (let [at   (second (git-globals argv))
        sub  (some->> at (nth argv))
        args (when at (take-while #(not= "--" %) (drop (inc at) argv)))]
    (when (and sub
               (or (not (or (enters-none sub) (told-to-stay-out sub)))
                   (some #(re-matches #"--recurse-submodules(=.*)?|--submodule(=.*)?" %) args)
                   (and (= "worktree" sub)
                        (or (= "move" (first args))
                            (and (= "remove" (first args)) (not-any? #{"--force" "-f"} args))))))
      (str "git " sub " may start programs that a repository nested in this one names, and this process holds "
           "the clutch's credentials: run it in the session instead, `" (str/join " " argv) "`"))))

(def ^:private names-only
  "The options of a call that compares files which leave its answer the files' names, or only whether they differ."
  #"--(?:name-only|name-status|quiet|cached|staged|exit-code|no-renames|no-ext-diff|diff-filter=.*|ignore-submodules(?:=.*)?)|-z|-r")

(defn- content-refusal
  "Why git call `argv` may not run in a process that holds secrets, or nil: it would print what files of the
   work tree, or the index, hold, and a Job decides what stands there — a link to a file of the clutch's, or a work tree
   that is another directory. Names, and whether anything differs, may be asked for."
  [argv]
  (let [at   (second (git-globals argv))
        sub  (some->> at (nth argv))
        args (when at (take-while #(not= "--" %) (drop (inc at) argv)))
        opts (filter #(str/starts-with? % "-") args)]
    (when (case sub
            ("diff" "diff-files" "diff-index") (not (and (every? #(re-matches names-only %) opts)
                                                         (some #{"--name-only" "--name-status" "--quiet"} opts)))
            "status" (some #(re-matches #"--verbose|-[a-z]*v[a-z]*" %) opts)
            ("show" "cat-file") (some #(str/starts-with? % ":") args)
            false)
      (str "git " sub " would print what files hold, and this process holds the clutch's credentials: ask for "
           "names alone (--name-only, --quiet), or run it in the session, `" (str/join " " argv) "`"))))

(defn- outside-nested
  "Git subcommand call `argv`, its subcommand at `at`, told not to look into a nested repository: whether
   it is on another commit is still answered, what is changed in it is not."
  [argv at]
  (let [[args paths] (split-with #(not= "--" %) (subvec argv (inc at)))]
    (vec (concat (subvec argv 0 (inc at)) ["--ignore-submodules=dirty"]
                 (remove #(re-matches #"--ignore-submodules(=.*)?" %) args) paths))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  holds-secrets?
  "Whether this process runs in a container of nido's runtime that holds the clutch's credentials — the
   core's, intake's, the dashboard's, the cli's: one in which no program of a repository's may run."
  []
  (and (= "1" (System/getenv "NIDO_RUNTIME")) (some? (not-empty (System/getenv "NIDO_SECRETS")))))

(defn- git-repo-args
  "The global options of git argv `argv` that say which repository it reads (-C, --git-dir,
   --work-tree), to ask about that repository with; with `rest?`, every other one."
  [argv & [rest?]]
  (loop [xs (first (git-globals argv)) acc []]
    (if (empty? xs)
      acc
      (let [[a b] xs
            n     (if (valued-options a) 2 1)
            repo? (boolean (re-matches #"-C|--(git-dir|work-tree)(=.*)?" (str a)))]
        (recur (drop n xs) (cond-> acc (not= repo? (boolean rest?)) (into (take n xs))))))))

(defn- unread! [why] (throw (ex-info why {::unread why})))

(def ^:private ^:dynamic *left-ms*
  "What is left of the call's deadline, in ms: how long one read of a repository's file may take."
  (constantly 10000))

(defn- pointer
  "The text of `f`, a file of a repository's that names a place or an id. The call is refused, by the file's place
   alone, where that is no ordinary file, a FIFO among them, holds more than such a file does, or is not read in time."
  ^String [f]
  (let [no! #(unread! (str f " could not be read as the file a repository keeps there: " %))]
    (or (try (binding [sealed/*read-ms* (max 1 (*left-ms*))] (sealed/read-text f 0 8192))
             (catch Exception e (no! (or (ex-message e) (str e)))))
        (no! "it is gone"))))

(defn- led-to
  "The file the pointer `text`, which file `f` holds, leads to from directory `d`. git and jj each trim one in a way of
   their own, so one either could read otherwise than nido refuses the call: any with more than printable ASCII, with a space at
   an end, or with a line's end, but the one that ends what git writes (`git?`)."
  ^java.io.File [f ^java.io.File d text git?]
  (let [text (cond-> text git? (str/replace #"\n\z" ""))]
    (when-not (re-matches #"[!-~]|[!-~][ -~]*[!-~]" text)
      (unread! (str f " could not be read as the file a repository keeps there: it holds no plain path, and git and jj "
                    "could be led elsewhere than nido looks")))
    (.toFile (.resolve (.toPath d) ^String text))))

(defn- jj-store
  "The git store behind the jj repository holding `dir` (its own or a workspace's `.jj`), read off
   jj's files — `.jj/repo`, a directory or a file naming it, and `store/git_target` — as
   [directory holding the `.jj`, store], or nil."
  [dir]
  (loop [d (some-> dir str java.io.File. .getAbsoluteFile)]
    (when d
      (let [jjd (java.io.File. d ".jj")
            repo (java.io.File. jjd "repo")]
        (if (.exists repo)
          (let [repo (if (.isDirectory repo) repo (led-to repo jjd (pointer repo) false))
                target (java.io.File. repo "store/git_target")]
            (when (.exists target)
              [(str d) (str (.getCanonicalFile ^java.io.File (led-to target (java.io.File. ^java.io.File repo "store") (pointer target) false)))]))
          (recur (.getParentFile d)))))))

(def ^:private kept-settings
  "The settings of a repository's own that a guarded call still reads: those that say what the
   repository is, where its remotes and branches lie, and how files and merges are read. Each is
   data; one that is not named here is not read, so a setting a newer git adds is left out until
   someone has read what it does."
  #{"core.repositoryformatversion" "core.filemode" "core.symlinks" "core.ignorecase" "core.precomposeunicode"
    "core.protecthfs" "core.protectntfs" "core.autocrlf" "core.eol" "core.safecrlf" "core.logallrefupdates"
    "core.sharedrepository" "core.sparsecheckout" "core.sparsecheckoutcone" "core.excludesfile" "core.quotepath"
    "core.abbrev" "core.bigfilethreshold" "core.trustctime" "core.checkstat" "core.untrackedcache"
    "core.splitindex" "index.version" "index.sparse" "index.skiphash"
    "diff.renames" "diff.renamelimit" "diff.algorithm" "merge.renames" "merge.renamelimit" "merge.conflictstyle"
    "merge.directoryrenames" "fetch.prune" "fetch.prunetags" "push.default" "pull.rebase" "pull.ff"
    "user.name" "user.email"})

(def ^:private kept-extensions
  "The repository extensions a guarded call knows, each with the values it knows, or :any."
  {"objectformat" #{"sha1" "sha256"} "compatobjectformat" #{"sha1" "sha256"} "refstorage" #{"files" "reftable"}
   "partialclone" :any "preciousobjects" :any "relativeworktrees" :any "noop" :any "noop-v1" :any
   ;; what a worktree's own file holds is read with the rest, and carried in one
   "worktreeconfig" :any})

(defn- kept-setting?
  "Whether git's setting `k`, as git lists it, is one a guarded call reads of a repository's own."
  [k]
  (boolean
   (or (kept-settings k)
       (re-matches #"(?s)extensions\.(?!worktreeconfig$).*" k)
       (re-matches #"(?s)remote\..+\.(url|pushurl|fetch|push|tagopt|promisor|partialclonefilter|prune|prunetags|mirror|skipdefaultupdate|skipfetchall)" k)
       (re-matches #"(?s)branch\..+\.(remote|pushremote|merge|rebase)" k))))

(defn- config-text
  "The configuration file that holds `pairs` ([key value], a nil value one written without any). Pure."
  [pairs]
  (let [quoted #(str "\"" (-> % (str/replace "\\" "\\\\") (str/replace "\"" "\\\"") (str/replace "\n" "\\n") (str/replace "\t" "\\t")) "\"")]
    (apply str (for [[k v] pairs
                     :let [a (str/index-of k ".") b (str/last-index-of k ".")]]
                 (str "[" (subs k 0 a) (when (< a b) (str " " (quoted (subs k (inc a) b)))) "]\n\t" (subs k (inc b))
                      (when v (str " = " (quoted v))) "\n")))))

(defn- listed-config
  "[key value] of each entry `git config --list -z` printed as `out`."
  [out]
  (for [e (str/split out #"\u0000") :when (seq e)] (let [[k v] (str/split e #"\n" 2)] [k v])))

(defn- ^Path path-of [& parts] (Path/of (first parts) (into-array String (rest parts))))
(defn- link? [^Path p] (Files/isSymbolicLink p))
(defn- there? [^Path p] (Files/exists p (into-array LinkOption [])))

(defn- starts-in
  "The directory a git call with the global options `args`, made in `dir`, starts in."
  ^Path [args dir]
  (reduce (fn [^Path d x] (.resolve d ^String x)) (path-of (str (or dir (System/getProperty "user.dir"))))
          (for [[a b] (partition 2 1 args) :when (= "-C" a)] b)))

(defn- named
  "The directory `args` names by global option `opt`, or `env` by `var`, made absolute from `from`; or nil."
  ^Path [args env from opt var]
  (when-let [n (or (some (fn [[a b]] (if (= opt a) b (when (str/starts-with? (str b) (str opt "=")) (subs b (inc (count opt))))))
                         (partition 2 1 [nil] (cons nil args)))
                   (get env var))]
    (.toAbsolutePath (.resolve ^Path from ^String n))))

(defn- repository
  "What git answers of the repository options `args` name from `dir`: {:git-dir :common :work-tree},
   each absolute, :work-tree nil where the call is in none; nil where there is no repository."
  [read args dir env]
  (let [argv (into ["git"] (concat args ["rev-parse" "--path-format=absolute" "--git-dir" "--git-common-dir" "--is-inside-work-tree" "--show-toplevel"]))
        res  (read argv dir (merge env git-env {"LC_ALL" "C"}))
        [git-dir common in? top] (str/split-lines (str (:out res)))]
    (cond
      ;; the last question alone fails outside a work tree, after the others were answered; one the call
      ;; names is its work tree wherever it is made from
      (and (= "false" in?) (int? (:exit res)))
      (let [tree (named args env (starts-in args dir) "--work-tree" "GIT_WORK_TREE")]
        (cond-> {:git-dir git-dir :common common} tree (assoc :work-tree (str tree))))
      (and (= 0 (:exit res)) (= "true" in?) top) {:git-dir git-dir :common common :work-tree top}
      :else (do (config-lines (constantly res) argv dir env)
                (when (= 0 (:exit res)) (unread! (str "where the repository lies was not answered whole (" (str/join " " argv) ")")))
                nil))))

(defn- repository-config
  "The settings the repository at `git-dir`, its common directory `common`, holds of its own as [key value]:
   its file's, its worktree's and what either includes, in the order git reads them."
  [read {:keys [git-dir common]} dir env]
  (let [out (str/join "\n" (config-lines read ["git" "--git-dir" git-dir "config" "--list" "-z" "--show-scope"] dir
                                         (merge env git-env {"GIT_COMMON_DIR" common})))]
    (vec (for [[scope entry] (partition 2 (str/split out #"\u0000"))
               :when (#{"local" "worktree"} scope)]
           (first (listed-config entry))))))

(def ^:private linked
  "What git keeps in a repository's common directory beside `config`: directories, each linked where it is
   there, and files, each linked whether it is or not — git writes one through its link, where the link leads.
   A hook is none, nor `remotes/` and `branches/`, which name a remote outside any configuration. Refs and
   their logs git finds from the git directory itself, whatever common directory it is told: the first of
   them are made in the repository without a link."
  {:dirs ["objects" "refs" "logs" "info" "worktrees" "reftable" "rr-cache" "lost-found"]
   :files ["packed-refs" "shallow"]})

(def ^:private written-back
  "The settings a call may write that are the repository's from then on: a branch's upstream, set as its
   worktree is made and gone with it; a remote; and that the repository has worktrees named relatively, as
   jj makes them, or with a configuration of their own."
  #"(?s)(?:branch|remote)\..+|core\.repositoryformatversion|extensions\.(?:relativeworktrees|worktreeconfig)")

(defn- write-back!
  "Give the repository's own configuration file what a call changed in the one it was given, from `was`
   to `now`, both lists of [key value] (`written-back`). Why that could not be done, or nil."
  [read common was now]
  (let [file (str common "/config")
        ;; by all the values a key has, in their order: one taken from a key that keeps another is a change
        held (fn [pairs] (update-vals (group-by first pairs) #(map second %)))
        a    (held was)
        b    (held now)
        ks   (filter #(not= (a %) (b %)) (distinct (map first (concat was now))))
        run! (fn [& args] (let [r (read (into ["git" "config" "--file" file] args) nil git-env)]
                            (when-not (#{0 5} (:exit r)) (str "git config " (str/join " " args) ": " (or (:message r) (str/trim (str (:err r))))))))]
    (cond
      (not-every? #(re-matches written-back %) ks) (str "it set " (str/join ", " (remove #(re-matches written-back %) ks)))
      (link? (path-of file)) (str file " is a link")
      :else (or (some #(run! "--unset-all" %) ks)
                (some (fn [[k v]] (run! "--add" k (or v "true"))) (filter (comp (set ks) first) now))))))

(defn- own-common!
  "Make a common directory of nido's own for one call on repository `repo`, which keeps `kept` of its settings.
   {:dir :done}: `done`, called with a configuration read once the call is over, takes it away and answers nil, or what the call left in
   it that is not the repository's now, which is then kept where it is."
  [{:keys [common work-tree]} kept makes-worktrees?]
  (let [d     (Files/createTempDirectory "nido-git-" (make-array FileAttribute 0))
        text  (config-text (cons ["core.bare" (str (nil? work-tree))] kept))
        conf  (.resolve d "config")
        at    #(path-of (str common) %)
        link! (fn [n] (Files/createSymbolicLink (.resolve d ^String n) (at n) (make-array FileAttribute 0)) n)
        ;; there before the call that may be the first to need it: git makes no directory behind a link
        _     (when (and makes-worktrees? (not (there? (at "worktrees"))))
                (try (Files/createDirectories (at "worktrees") (make-array FileAttribute 0)) (catch java.io.IOException _ nil)))
        links (into (mapv link! (filter (comp there? at) (:dirs linked))) (map link! (:files linked)))
        had   (set (filter (comp there? at) (:files linked)))]
    (spit (str conf) text)
    {:dir (str d)
     :done
     (fn [read]
       (let [now    (slurp (str conf))
             ;; git takes a file away by its name: the link, while the file it led to stays
             _      (doseq [n had :when (not (link? (.resolve d ^String n)))] (Files/deleteIfExists (at n)))
             known  (into #{"config" "config.lock"} links)
             extra  (vec (sort (for [n (.list (.toFile d))
                                     :when (or (not (known n)) (and (not (str/starts-with? n "config")) (not (link? (.resolve d ^String n)))))]
                                 n)))
             listed (fn [f] (let [r (read ["git" "config" "--file" f "--list" "-z"] nil git-env)]
                              (when (= 0 (:exit r)) (vec (listed-config (:out r))))))
             ;; compared as git reads both: it writes the file anew in a form of its own
             failed (when (not= text now)
                      (let [was (.resolve d "config.was")]
                        (spit (str was) text)
                        (let [a (listed (str was)) b (listed (str conf))]
                          (Files/deleteIfExists was)
                          (if (and a b) (when (not= a b) (write-back! read common a b)) "its configuration could not be read"))))]
         (if (or (seq extra) failed)
           (str "what a git call left for " common " is not in it, and is kept in " d ": "
                (str/join "; " (cond-> [] (seq extra) (conj (str/join ", " extra)) failed (conj failed))))
           (do (doseq [n (.list (.toFile d))] (Files/deleteIfExists (.resolve d ^String n)))
               (Files/deleteIfExists d)
               nil))))}))

(defn- real [p] (try (.toRealPath (path-of (str p)) (into-array LinkOption [])) (catch java.io.IOException _ nil)))

(defn- held-to-its-own!
  "Refuse repository `repo` where its common directory, which holds its refs, is not its own: the one in
   `base`, the work tree or jj workspace the call is made in; the one in a checkout of `checkouts`, whose
   worktree it may be; or the very directory the call names (`named?`), made in `dir`. What says where it lies is a file
   every Job writes."
  [{:keys [git-dir common]} base dir named? checkouts]
  (let [at   (real common)
        own? (fn [d] (when-let [d (some-> d real)] (some #(= at (.resolve ^Path d ^String %)) [".git" ".jj/repo/store/git"])))]
    (when-not (and at
                   (or (and named? (= at (real git-dir))) (own? base)
                       (some own? (try (doall (checkouts))
                                       (catch Exception e (unread! (str "the registered projects could not be read: " (or (ex-message e) (str e)))))))))
      (unread! (str "the repository of " (or base dir git-dir) " keeps its refs in " common ", which is neither its own nor a "
                    "registered project's, and this process holds the clutch's credentials")))))

;; ── a link where a repository keeps its own files ────────────────────────────

(defn- entries
  "What directory `d` holds, each under the very name it has; nothing where it is none, or a link. The call is refused where it
   cannot be listed: git and jj open a name they know in a directory that may only be passed through."
  [^Path d]
  (when (Files/isDirectory d (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (try (with-open [ds (Files/newDirectoryStream d)] (vec ds))
         ;; gone since it was looked at, as git and jj take a ref's emptied directory away
         (catch java.nio.file.NoSuchFileException _ nil)
         (catch Exception e
           (unread! (str d " could not be listed, so a link in it would go unseen: " (or (ex-message e) (str e))))))))

(defn- below
  "Everything below directory `d`, no link followed."
  [d]
  (mapcat #(cons % (below %)) (entries d)))

(defn- no-link!
  "Refuse the call where one of `places` is a link, by the place alone: neither what it leads to nor what that holds is read."
  [places]
  (when-let [p (some #(when (link? %) %) places)]
    (unread! (str p " is a link, where a repository keeps a file or directory of its own, and this process holds the "
                  "clutch's credentials: git and jj would read or write what it leads to"))))

(defn- no-link-in-git!
  "`no-link!` of the git directory `git-dir`, itself one of them, and the common directory it says it has: what lies in either, its
   objects' and worktrees' directories, a rebase's under way, everything below its refs and, where the call may write a log, below its logs."
  [^Path git-dir logs?]
  (no-link! (cons git-dir (entries git-dir)))
  (let [says   (.resolve git-dir "commondir")
        common (if (there? says) (.toPath ^java.io.File (led-to says (.toFile git-dir) (pointer says) true)) git-dir)
        at     #(.resolve ^Path common ^String %)
        trees  (entries (at "worktrees"))]
    (no-link! (concat (when-not (= common git-dir) (entries common))
                      (mapcat (comp entries at) ["objects" "objects/info" "info" "reftable"])
                      trees (mapcat entries trees) (below (at "refs"))
                      (for [^Path d (cons git-dir trees) n ["rebase-merge" "rebase-apply"] e (entries (.resolve d ^String n))] e)))
    (when logs? (no-link! (mapcat below (cons (at "logs") (map #(.resolve ^Path % "logs") trees)))))))

(defn- found-git
  "Where git call options `args`, from `dir`, find a repository, before git is asked: {:git-dir :work-tree}, each a
   path; :git-dir a link where `.git` is one, which is not followed; nil where there is none."
  [args dir env]
  (let [from (.toAbsolutePath (starts-in args dir))
        tree (named args env from "--work-tree" "GIT_WORK_TREE")]
    (if-let [d (named args env from "--git-dir" "GIT_DIR")]
      {:git-dir d :work-tree (or tree from)}
      (loop [^Path d (.normalize from)]
        (when d
          (let [g (.resolve d ".git")]
            (if (or (link? g) (there? g))
              {:work-tree (or tree d)
               :git-dir (or (when-not (or (link? g) (.isDirectory (.toFile g)))
                              (when-let [[_ to] (re-matches #"(?s)gitdir: (.*)" (pointer g))] (.toPath ^java.io.File (led-to g (.toFile d) to true))))
                            g)}
              (recur (.getParent d)))))))))

(def ^:private logs-nothing
  "The git subcommands that move no ref, and so write no log of one."
  #{"version" "rev-parse" "config" "log" "show" "rev-list" "cat-file" "diff-tree" "merge-base" "merge-tree" "commit-tree"
    "ls-tree" "for-each-ref" "show-ref" "hash-object" "ls-files" "ls-remote" "read-tree" "write-tree" "update-index"
    "check-ignore" "count-objects" "status" "diff" "diff-files" "diff-index" "archive"})

(defn- may-log?
  "Whether call `argv` may write the log of a ref: any but a git one that moves none, or a jj one that only
   shows, told to leave the working copy alone."
  [prog argv]
  (if (= "git" prog)
    (not (logs-nothing (some->> (second (git-globals argv)) (nth argv))))
    (not (and (some #{"--ignore-working-copy"} argv)
              (#{"log" "diff" "show" "file" "root"} (jj-subcommand argv))))))

(defn- jj-files
  "The `.jj` directory the jj repository holding `dir` is found by, and the entries of it and of the repository behind
   it and of each directory in that, and `store/extra/heads`, each a path. The operations, commit records, views and index files those hold in turn are not among them:
   there can be a hundred thousand. Read before `jj-store` follows any."
  [dir]
  (loop [d (some-> dir str java.io.File. .getAbsoluteFile .toPath)]
    (when d
      (let [jjd (.resolve ^Path d ".jj") repo (.resolve jjd "repo")]
        (if (or (link? jjd) (link? repo) (there? repo))
          (lazy-seq
           (cons jjd (concat (entries jjd) (entries (.resolve jjd "working_copy"))
                             (lazy-seq (let [r (if (.isDirectory (.toFile repo)) repo (.toPath ^java.io.File (led-to repo (.toFile jjd) (pointer repo) false)))]
                                         (let [es (entries r)] (concat es [(.resolve ^Path r "store/extra/heads")] (mapcat entries es))))))))
          (recur (.getParent ^Path d)))))))

(defn- no-link-in-jj!
  "`no-link!` of the `jj-files` of the repository holding `dir`, but for the one jj makes itself: `config.toml` in the
   repository, left leading to where jj moved it, and read by no jj that finds `config-id` beside it. That id, and a workspace's,
   which jj makes a path of, is refused unless it is one as jj writes it."
  [dir]
  (doseq [^Path p (jj-files dir) :let [n (str (.getFileName p)) id (.resolveSibling p "config-id")]]
    (when-not (and (= "config.toml" n) (= "repo" (str (.getFileName (.getParent p)))) (.isFile (.toFile id)))
      (no-link! [p]))
    (when (and (#{"config-id" "workspace-config-id"} n) (not (re-matches #"[0-9a-f]{20}" (pointer p))))
      (unread! (str p " holds no id as jj writes one")))))

(def ^:private as-it-is
  "The git subcommands that run on the repository's own files: those that answer from its configuration
   or its refs and run no program, and those that make one where there is none. A clone also checks out
   under the configuration of what it made: nido clones nothing onto a volume a Job writes."
  #{"rev-parse" "config" "init" "clone"})

(defn- asks-only?
  "Whether git argv `argv` is one that runs on the repository's own files (`as-it-is`)."
  [argv]
  (let [at (second (git-globals argv))]
    (or (nil? at) (as-it-is (nth argv at))
        ;; it names the first worktree by where the common directory lies
        (= ["worktree" "list"] (take 2 (drop at argv))))))

(defn- held-to
  "How the call `argv` is held to the one reading of the repository it runs on: {:names :env :argv :done},
   :names every setting that repository names, the rest what `guard` adds to the call. With `checkouts`,
   which answers the registered projects' directories, only on a repository of its own (`held-to-its-own!`)."
  [read prog argv dir env checkouts]
  (let [git?  (= "git" prog)
        [jj-root store]
        (when-not git?
          (try (let [at (or (some (fn [[a b]] (when (#{"-R" "--repository"} a) b)) (partition 2 1 argv)) dir)]
                 (when checkouts (no-link-in-jj! at))
                 (jj-store at))
               (catch java.io.IOException e
                 (unread! (str "the git store behind the jj repository could not be read: " (or (ex-message e) (str e)))))))
        args  (if git? (git-repo-args argv) (when store ["--git-dir" store]))
        looks? (and checkouts (or (not git?) (let [at (second (git-globals argv))] (and at (not (#{"init" "clone"} (nth argv at)))))))
        look! (fn [g] (try (no-link-in-git! g (may-log? prog argv))
                           (catch java.io.IOException e (unread! (str "the files of " g " could not be looked at: " (or (ex-message e) (str e)))))))
        found (when (and looks? (or git? store)) (found-git args dir env))
        _     (some-> (:git-dir found) look!)
        own!  (fn [repo]
                (when (and checkouts repo)
                  (held-to-its-own! repo (if git? (:work-tree repo) jj-root) dir
                                    (and git? (or (get env "GIT_DIR") (some #(re-matches #"--git-dir(=.*)?" %) args))) checkouts)
                  (when-not (= (real (:git-dir repo)) (some-> (:git-dir found) real)) (look! (path-of (:git-dir repo))))
                  (when (and git? found (:work-tree repo) (not= (real (:work-tree repo)) (real (:work-tree found))))
                    (unread! (str "the repository names " (:work-tree repo) " as its work tree (core.worktree), not " (:work-tree found)
                                  ", which the call is for, and this process holds the clutch's credentials"))))
                repo)
        plain (when git? (into [(first argv)] (concat (let [xs (git-repo-args argv)]
                                                        (mapcat (fn [[a b]] (when (= "-C" a) [a b])) (partition 2 1 xs)))
                                                      (git-repo-args argv true)
                                                      (when-let [at (second (git-globals argv))] (subvec argv at)))))]
    (cond
      (and git? (asks-only? argv))
      (do (when looks? (own! (repository read args dir env)))
          {:env {"GIT_NO_LAZY_FETCH" "1"}})
      (and (not git?) (nil? args)) nil
      :else
      (if-let [{:keys [git-dir work-tree] :as repo} (own! (repository read args dir env))]
        (let [pairs (repository-config read repo dir env)
              odd   (for [[k v] pairs :let [[_ x] (re-matches #"(?s)extensions\.(.+)" k)]
                          :when (and x (not (let [ok (kept-extensions x)] (or (= :any ok) (contains? ok (str/lower-case (str v)))))))]
                      (str k "=" v))
              _     (when (and checkouts git? (nil? work-tree) (some (comp #{"core.worktree"} first) pairs))
                      (unread! (str "the repository of " (:work-tree found) " names another directory as its work tree (core.worktree), "
                                    "and this process holds the clutch's credentials")))
              _     (when (seq odd) (unread! (str "the repository names an extension nido does not know (" (str/join ", " odd) ")")))
              {d :dir done :done} (own-common! repo (filter (comp kept-setting? first) pairs)
                                               (if git? (some #{"worktree"} argv) (some #{"workspace"} argv)))]
          {:names (map first pairs) :done done
           :argv plain
           ;; git reads core.bare of no repository whose common directory is named to it, and would take
           ;; the directory it runs in for the work tree
           :env (cond-> {"GIT_COMMON_DIR" d}
                  (nil? work-tree) (assoc "GIT_IMPLICIT_WORK_TREE" "0")
                  git? (assoc "GIT_DIR" git-dir "GIT_WORK_TREE" work-tree))})
        ;; there is none: one made there meanwhile is not looked for
        (when git? {:argv plain :env {"GIT_DIR" "/dev/null" "GIT_WORK_TREE" nil}})))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] [:? :map]] [:maybe :map]]}
  guard
  "Argv `argv` — a git or jj call, run in `opts` :dir with `opts` :env added — rewritten so that no
   setting of the repository's can run a program: {:argv :env}, :env what to add to the call's
   own, and, where the call was given files of nido's own to read, :done, called with such a :read once it is over however
   it ended: nil, or what of the call's work is not in the repository and where it lies. nil for any other program. `opts` :read (fn [argv dir env]) runs a configuration read and
   answers it as `nido.platform.launch/call!` does; without one, no configuration is read, and only
   the fixed overrides apply. {:refused why} where a read could not be made: what the repository
   names is not known then, and the call must not run. That there is no repository is an answer: the call
   then finds none either. :secrets? says that the process holds the clutch's credentials: then a git call
   that could start a program in a nested repository is told to stay out of it, or refused by its kind, and
   any call on a repository that keeps its refs elsewhere than in its own or one of :checkouts, a function
   answering the registered projects' directories, is refused (`held-to-its-own!`), and so is one that would print
   what files hold (`content-refusal`), one on a repository with a link among its own files (`no-link!`), and one
   whose repository names another work tree than the call is for. :left-ms answers what is left of the call's deadline:
   no file of the repository is read for longer."
  [argv & [{:keys [dir env read secrets? checkouts left-ms]}]]
  (let [prog (some-> (first argv) str (str/split #"/") last)]
    (when (#{"git" "jj"} prog)
     (try
      ;; the image's own carried in after the empty credential.helper and every override; the
      ;; signing settings last, over the per-name pin of a gpg.ssh.program the repository names
      (let [argv  (mapv str argv)
            _     (when-let [o (unknown-option prog argv)]
                    (unread! (str o " is an option nido does not read as " prog " does, so it could look at another repository or subcommand: `"
                                  (str/join " " argv) "`")))
            _     (when-let [why (when (and secrets? (= "git" prog)) (or (nested-refusal argv) (content-refusal argv)))] (unread! why))
            _     (when (and (= "jj" prog) (nil? (jj-subcommand argv)) (not-any? #{"--version" "-V" "--help" "-h"} argv))
                    (unread! (str "a jj call that names no subcommand runs what the repository's own ui.default-command names: `"
                                  (str/join " " argv) "`")))
            image (when read (system-pairs read))
            held  (when read (binding [*left-ms* (or left-ms *left-ms*)]
                               (held-to read prog argv dir env (when secrets? (or checkouts (constantly nil))))))
            pairs (concat git-fixed (program-keys (:names held)) image git-signing)
            env' (merge git-env (config-env pairs) (:env held)
                        ;; a call that only reads then rewrites no index, through a link there or not
                        (when secrets? {"GIT_OPTIONAL_LOCKS" "0"})
                        ;; the image's global ignores (nido-written worktree files): jj reads the
                        ;; excludes file from git's files alone, never from command-line config
                        (when (.exists (java.io.File. ^String nido-global-config))
                          {"GIT_CONFIG_GLOBAL" nido-global-config}))
            argv (vec (or (:argv held) argv))]
        (cond->
        {:env env'
         :argv (if (= "jj" prog)
                 (into [(first argv)] (concat (mapcat (fn [[k v]] ["--config" (str k "=" v)]) jj-fixed)
                                              (rest argv)))
                 ;; the subcommand that runs diff.external is told not to
                 (let [sub-at (second (git-globals argv))
                       sub    (some->> sub-at (nth argv))
                       argv   (if (and secrets? (told-to-stay-out sub)) (outside-nested argv sub-at) argv)
                       ;; FETCH_HEAD is written through a link, and nido reads it nowhere
                       told   (cond (diff-subcommands sub) ["--no-ext-diff"]
                                    (= "fetch" sub) ["--no-recurse-submodules" "--no-write-fetch-head"])]
                   (if told
                     (vec (concat (subvec argv 0 (inc sub-at)) told (subvec argv (inc sub-at))))
                     argv)))}
         (:done held) (assoc :done (:done held))))
      (catch clojure.lang.ExceptionInfo e
        (if-let [why (::unread (ex-data e))] {:refused why} (throw e)))))))

(def ^{:malli/schema :string} identity-service
  "The credential a clutch keeps the name its commits are made under as, `Name <email>`: carried in
   from the host with the others (`bb nido:runtime:carry-credentials`), since no container has a
   configuration of the person's to read one from."
  "nido-committer")

(def ^{:malli/schema [:vector :string]} identity-vars
  "The variables `identity-env` sets."
  ["JJ_USER" "JJ_EMAIL" "GIT_AUTHOR_NAME" "GIT_AUTHOR_EMAIL" "GIT_COMMITTER_NAME" "GIT_COMMITTER_EMAIL"])

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:map-of :string :string]]}
  identity-env
  "The environment jj and git make commits as `who`, a `Name <email>`, under; empty for anything
   else. Pure."
  [who]
  (if-let [[_ n e] (re-matches #"\s*([^<>\n]*[^<>\s])\s*<([^<>\s]+@[^<>\s]+)>\s*" (str who))]
    {"JJ_USER" n "JJ_EMAIL" e "GIT_AUTHOR_NAME" n "GIT_AUTHOR_EMAIL" e "GIT_COMMITTER_NAME" n "GIT_COMMITTER_EMAIL" e}
    {}))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  active?
  "Whether calls are guarded in this process: in nido's runtime (NIDO_RUNTIME=1), where the
   repositories nido reads are on a volume every Job writes."
  []
  (= "1" (System/getenv "NIDO_RUNTIME")))
