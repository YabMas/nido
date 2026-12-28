(ns nido.platform.vcs-guard-test
  "A git or jj call nido makes in its runtime runs no program its repository's configuration
   names: each setting that would — planted in a real repository — runs unguarded (so the plant is
   live) and does not run guarded, while the call itself still does its work."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.jj :as jj]
            [nido.platform.vcs-guard :as guard]))

(def ^:dynamic *root* nil)

(use-fixtures :each
  (fn [t]
    (let [d (str (fs/create-temp-dir {:prefix "vcs-guard-"}))]
      (try (binding [*root* d] (t)) (finally (fs/delete-tree d))))))

(def ^:private base-env
  ;; a clean identity and no user configuration of the host's: the repository's own is what is planted
  ;; and no system configuration either: a host's may hold a credential helper that answers a
  ;; real token, which no test may print
  {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_NOSYSTEM" "1" "JJ_CONFIG" "/dev/null" "JJ_USER" "t" "JJ_EMAIL" "t@example.invalid"
   "GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.invalid"
   "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.invalid"})

(defn- read-config
  "The configuration read the guard is handed, as nido's process seam makes it."
  [argv dir env]
  (let [r @(p/process (mapv str argv) {:dir (some-> dir str) :extra-env (into {} (remove (comp nil? val)) env)
                                       :out :string :err :string :in ""})]
    (select-keys r [:exit :out :err])))

(def ^:private ^:dynamic *signer*
  "What stands in for nido's signing program: by default one that refuses."
  "echo 'nido-sign: no signer here' >&2\nexit 1\n")

(defn- no-signer
  "Guarded call `g` with nido's signing program replaced by one that refuses under its name: a suite
   run where the clutch's signer answers signs nothing with it, and reads what one run where there
   is none does."
  [g]
  (let [f    (str *root* "/nido-sign")
        swap #(if (string? %) (str/replace % guard/sign-program f) %)]
    (when-not (fs/exists? f)
      (spit f (str "#!/bin/sh\n" *signer*))
      (fs/set-posix-file-permissions f "rwxr-xr-x"))
    (cond-> (update g :env update-vals swap)
      (:argv g) (update :argv #(mapv swap %)))))

(defn- run
  "Run `argv` in `dir`: guarded, with `meanwhile` run between the reading of what the repository names and
   the call, `:left` what its end says of what it could not carry over. The registered checkouts are
   `checkouts`, else every repository `git-repo!` made."
  [argv dir & [{:keys [guarded? in meanwhile secrets? checkouts]}]]
  (let [g (when guarded? (no-signer (guard/guard argv {:dir dir :env base-env :read read-config :secrets? secrets?
                                                         :checkouts #(or checkouts (map str (fs/glob *root* "repo-*")))})))
        _ (when meanwhile (meanwhile g))
        ;; where jj keeps a repository's own settings: never the person's
        env (merge base-env {"XDG_CONFIG_HOME" (str *root* "/xdg")} (:env g))
        e (into {} (remove (comp nil? val)) (merge (into {} (System/getenv)) env))
        e (apply dissoc e (keep (fn [[k v]] (when (nil? v) k)) env))
        res (if (:refused g)
              {:exit -1 :err (:refused g)}
              @(p/process (or (:argv g) argv) {:dir dir :env e :out :string :err :string
                                               :in (or in "")}))
        left (when-let [done (:done g)] (done read-config))]
    (cond-> res left (assoc :left left))))

(defn- marker [n] (str *root* "/ran-" n))
(defn- ran? [n] (fs/exists? (marker n)))
(defn- script!
  "A program that marks it ran, then passes its input through (`:cat`) or fails at once (`:fail`,
   for a program whose caller would wait on what it reads)."
  [n & [mode]]
  (let [f (str *root* "/prog-" n)]
    (spit f (str "#!/bin/sh\ntouch " (marker n) "\n" (if (= :fail mode) "exit 1\n" "cat\n")))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    f))

(defn- git-repo! []
  (let [r (str *root* "/repo-" (random-uuid))]
    (fs/create-dirs r)
    (run ["git" "init" "-q" "-b" "main" r] *root*)
    (spit (str r "/a.t") "one\n")
    (run ["git" "add" "a.t"] r)
    (run ["git" "commit" "-q" "-m" "a"] r)
    r))

(defn- cfg! [r & kvs]
  (doseq [[k v] (partition 2 kvs)] (run ["git" "config" k v] r)))

(defn- both
  "Run `argv` in `dir` unguarded — the plant `n` must run — then, after `reset!`, guarded — it
   must not — and answer the guarded result."
  [n argv dir & [reset! in]]
  (run argv dir {:in in})
  (is (ran? n) (str "the plant " n " runs unguarded"))
  (when reset! (reset!))
  (fs/delete-if-exists (marker n))
  (let [r (run argv dir {:guarded? true :in in})]
    (is (not (ran? n)) (str "the plant " n " does not run guarded: " (:err r)))
    r))

(defn- plain
  "Guarded call `argv` in `dir` did its work and left nothing behind: what it printed."
  [argv dir & [opts]]
  (let [r (run argv dir (assoc opts :guarded? true))]
    (is (zero? (:exit r)) (str argv (:err r)))
    (is (nil? (:left r)))
    (str/trim (str (:out r)))))

(defn- unsigned-refused
  "Guarded commit `res` in git repository `r` failed naming nido's signing program, which refuses
   here (`no-signer`), and wrote no commit."
  [r res]
  (is (not (zero? (:exit res))))
  (is (re-find #"nido-sign|signer" (:err res)) (:err res))
  (is (= "1" (str/trim (:out (run ["git" "rev-list" "--count" "HEAD"] r))))))

(deftest git-plants-do-not-run
  (testing "a hook (reference-transaction, via core.hooksPath and .git/hooks)"
    (let [r (git-repo!) hooks (str *root* "/hooks")]
      (fs/create-dirs hooks)
      (fs/copy (script! "hook") (str hooks "/reference-transaction"))
      (fs/copy (script! "hook") (str r "/.git/hooks/reference-transaction") {:replace-existing true})
      (cfg! r "core.hooksPath" hooks)
      (let [res (both "hook" ["git" "branch" "b1"] r #(run ["git" "branch" "-D" "b1"] r))]
        (is (zero? (:exit res))))))
  (testing "an fsmonitor"
    (let [r (git-repo!)]
      (cfg! r "core.fsmonitor" (script! "fsm"))
      (is (zero? (:exit (both "fsm" ["git" "status" "--porcelain"] r))))))
  (testing "an external diff"
    (let [r (git-repo!)]
      (spit (str r "/a.t") "two\n")
      (cfg! r "diff.external" (script! "ext"))
      (let [res (both "ext" ["git" "diff"] r)]
        (is (zero? (:exit res)))
        (is (str/includes? (:out res) "+two")))))
  (testing "a textconv driver an attribute names"
    (let [r (git-repo!)]
      (spit (str r "/.gitattributes") "*.t diff=tc\n")
      (spit (str r "/a.t") "two\n")
      (cfg! r "diff.tc.textconv" (script! "tc"))
      (is (zero? (:exit (both "tc" ["git" "diff" "--" "a.t"] r))))))
  (testing "a clean filter"
    (let [r (git-repo!)]
      (spit (str r "/.gitattributes") "*.t filter=fx\n")
      (spit (str r "/a.t") "three\n")
      (cfg! r "filter.fx.clean" (script! "clean"))
      (let [res (both "clean" ["git" "add" "a.t"] r #(run ["git" "reset" "-q"] r))]
        (is (zero? (:exit res))))))
  (testing "a credential helper, of every URL"
    (let [r (git-repo!)
          s (script! "cred")]
      (cfg! r "credential.helper" (str "!" s) "credential.https://nido-guard-test.invalid.helper" (str "!" s))
      ;; a host no helper of the machine's answers for: nothing real is ever read back
      (both "cred" ["git" "credential" "fill"] r nil "protocol=https\nhost=nido-guard-test.invalid\n\n")))
  (testing "an ssh command"
    (let [r (git-repo!)]
      (cfg! r "core.sshCommand" (script! "ssh" :fail))
      (both "ssh" ["git" "ls-remote" "ssh://nobody@127.0.0.1:1/x"] r)))
  (testing "a remote's upload-pack: no transport to a local path, whose upload-pack runs here"
    (let [r (git-repo!) bare (str *root* "/bare.git")]
      (run ["git" "clone" "-q" "--bare" r bare] *root*)
      (cfg! r "remote.o.url" bare "remote.o.uploadpack" (str "touch " (marker "up") " && git-upload-pack"))
      (let [res (both "up" ["git" "fetch" "-q" "o"] r)]
        (is (re-find #"transport 'file' not allowed" (:err res)) (:err res)))))
  (testing "a signing program"
    (let [r (git-repo!)]
      (cfg! r "commit.gpgSign" "true" "gpg.program" (script! "gpg"))
      (unsigned-refused r (both "gpg" ["git" "commit" "-q" "--allow-empty" "-m" "s"] r))))
  (testing "a signing program of the ssh format, the one nido signs with"
    (let [r (git-repo!)]
      (cfg! r "commit.gpgSign" "true" "gpg.format" "ssh" "user.signingKey" "key::ssh-ed25519 AAAA"
            "gpg.ssh.program" (script! "gpgssh"))
      (unsigned-refused r (both "gpgssh" ["git" "commit" "-q" "--allow-empty" "-m" "s"] r))))
  (testing "a repository that turns signing off does not"
    (let [r (git-repo!)]
      (cfg! r "commit.gpgSign" "false")
      (unsigned-refused r (run ["git" "commit" "-q" "--allow-empty" "-m" "s"] r {:guarded? true})))))

(defn- jj-repo! []
  (let [r (str *root* "/jrepo-" (random-uuid))]
    (run ["jj" "git" "init" r] *root*)
    (spit (str r "/a") "one\n")
    r))

(defn- jj-cfg! [r toml] (spit (str r "/.jj/repo/config.toml") toml))

(deftest jj-plants-do-not-run
  (testing "a diff formatter"
    (let [r (jj-repo!)]
      (jj-cfg! r (str "[ui]\ndiff-formatter = [\"" (script! "fmt") "\", \"$left\", \"$right\"]\n"))
      (is (zero? (:exit (both "fmt" ["jj" "diff"] r))))))
  (testing "a signing program"
    (let [r (jj-repo!)]
      (jj-cfg! r (str "[signing]\nbehavior = \"own\"\nbackend = \"gpg\"\nkey = \"x\"\n"
                      "[signing.backends.gpg]\nprogram = \"" (script! "sign") "\"\n"))
      (let [res (both "sign" ["jj" "describe" "-m" "x"] r #(run ["jj" "describe" "-m" "y"] r))]
        (is (not (zero? (:exit res))) "nor is the commit made unsigned")
        (is (re-find #"nido-sign|signer|Signing error" (:err res)) (:err res)))))
  (testing "the git jj runs, and a hook of the git it runs"
    (let [r (jj-repo!) bare (str *root* "/jbare.git")]
      (run ["git" "init" "-q" "--bare" bare] *root*)
      (run ["jj" "git" "remote" "add" "origin" bare] r)
      (jj-cfg! r (str "[git]\nexecutable-path = \"" (script! "gitexe" :fail) "\"\n"))
      (both "gitexe" ["jj" "git" "fetch"] r))))

(deftest guard-shapes
  (testing "only git and jj are guarded"
    (is (nil? (guard/guard ["ls" "-l"]))))
  (testing "git diff is told to run no external diff; a global option before it is kept"
    (is (= ["git" "-C" "/x" "diff" "--no-ext-diff" "HEAD"]
           (:argv (guard/guard ["git" "-C" "/x" "diff" "HEAD"])))))
  (testing "jj's settings that run programs are overridden on its command line"
    (let [a (:argv (guard/guard ["jj" "log"]))]
      (is (= "jj" (first a)))
      (is (= "log" (last a)))
      (is (some #(= "git.executable-path=\"git\"" %) a))))
  (testing "per-driver programs a configuration names are pinned by name"
    (is (= [["filter.Fx.clean" "cat"] ["diff.tc.textconv" "cat"] ["merge.m.driver" "false"]]
           (guard/program-keys ["filter.Fx.clean" "diff.tc.textconv" "merge.m.driver" "remote.o.uploadpack" "user.name"]))))
  (testing "the environment outranks every file git reads, and drops the system file"
    (let [e (:env (guard/guard ["git" "status"]))]
      (is (= "1" (get e "GIT_CONFIG_NOSYSTEM")))
      (is (= "core.hooksPath" (get e "GIT_CONFIG_KEY_0")))
      (is (= "/dev/null" (get e "GIT_CONFIG_VALUE_0"))))))

(def ^:private runtime-git
  "The git version nido's runtime image installs (resources/runtime/Dockerfile's GIT_VERSION), which
   the guard's classification of git's configuration is made against."
  (some->> (slurp "resources/runtime/Dockerfile")
           (re-find #"(?m)^ARG GIT_VERSION=(?:\d+:)?(\d+(?:\.\d+)+)")
           second))

(def ^:private this-git
  (some->> @(p/process ["git" "--version"] {:out :string :err :string :in ""}) :out
           (re-find #"git version (\d+(?:\.\d+)+)") second))

(defn- on-runtime-git?
  "Whether the git this suite runs is the runtime's. What one git version documents and runs (its
   configuration keys, the hooks configuration defines) differs from another's, so the tests read
   against git's own list are made in that git alone: in the runtime image, where verify-gate runs
   this namespace, they always are; a host suite on another git says it left them to that run."
  [what]
  (is (some? runtime-git) "the runtime image names the git it installs")
  (or (= runtime-git this-git)
      (do (println (str "vcs-guard-test: " what " is made against the runtime's git " runtime-git
                        ", not this host's " this-git " — verify-gate runs it in the image"))
          false)))

(deftest git-help-config-is-classified
  ;; Every key the git that runs here documents is either overridden by the guard
  ;; (`program-settings`), unreachable from any call nido makes (`unreachable-programs`), or read and
  ;; listed as running no program (git_config_reviewed.txt): a newer git's new key fails this until
  ;; someone places it.
  (when (on-runtime-git? "the classification of git help --config")
  (let [r @(p/process ["git" "help" "--config"] {:out :string :err :string :in ""})
        help (->> (str/split-lines (:out r))
                  (filter #(re-matches #"[A-Za-z][^ ]*" %))
                  set)
        reviewed (->> (slurp "test/nido/platform/git_config_reviewed.txt")
                      str/split-lines
                      (remove #(or (str/blank? %) (str/starts-with? % "#")))
                      set)
        overridden (set (map #(or (:help %) (:key %)) guard/program-settings))
        unreachable (set (keys guard/unreachable-programs))
        unplaced (sort (remove (some-fn overridden unreachable reviewed) help))]
    (is (zero? (:exit r)) "git help --config answers")
    (is (< 500 (count help)) "git documents its configuration")
    (is (empty? unplaced) (str "keys git documents that the guard has not placed: " (vec unplaced)))
    (testing "a key both overridden and listed as harmless is a mistake in one of them"
      (is (empty? (filter reviewed (concat overridden unreachable)))))
    (testing "every key the guard overrides is one git documents (or a spelling of one it does)"
      (is (empty? (remove (into help #{"protocol.https.allow" "protocol.http.allow" "protocol.ssh.allow"
                                       "protocol.ext.allow" "protocol.file.allow" "protocol.git.allow"
                                       "filter.<driver>.process" "filter.<driver>.required"
                                       "tar.<format>.command"})
                          overridden)))))))

(deftest git-plants-of-round-5-do-not-run
  (testing "an alternates' refs command, run while a fetch negotiates"
    (let [src (git-repo!) r (str *root* "/clone")]
      (run ["git" "clone" "-q" src r] *root*)
      (spit (str r "/.git/objects/info/alternates") (str src "/.git/objects\n"))
      (run ["git" "commit" "-q" "--allow-empty" "-m" "more"] src)
      (cfg! r "core.alternateRefsCommand" (str "touch " (marker "alt")))
      ;; a local path stands in for https here, as the upgrader's own fetch passes it
      (let [res (both "alt" ["git" "-c" "protocol.file.allow=always" "fetch" "-q" "origin"] r)]
        (is (zero? (:exit res)) (:err res)))))
  (testing "a hook defined in configuration, which core.hooksPath does not reach"
    (when-let [r (when (on-runtime-git? "the configuration-defined hook's plant") (git-repo!))]
      (cfg! r "hook.ev.command" (str "touch " (marker "cfghook")) "hook.ev.event" "reference-transaction")
      (let [res (both "cfghook" ["git" "branch" "b1"] r #(run ["git" "branch" "-D" "b1"] r))]
        (is (zero? (:exit res)) (:err res)))))
  (testing "a trailer's command"
    (let [r (git-repo!)]
      (cfg! r "trailer.x.command" (str "touch " (marker "trailer")))
      (both "trailer" ["git" "interpret-trailers" "--trailer" "x=1"] r nil "subject\n")))
  (testing "a remote helper a remote names (remote.<name>.vcs)"
    (let [r (git-repo!) bin (str *root* "/bin")]
      (fs/create-dirs bin)
      (fs/copy (script! "helper" :fail) (str bin "/git-remote-nidotest"))
      (cfg! r "remote.o.url" "https://nido-guard-test.invalid/x" "remote.o.vcs" "nidotest")
      (let [path (str bin ":" (System/getenv "PATH"))]
        (with-redefs [base-env (assoc base-env "PATH" path)]
          (both "helper" ["git" "fetch" "-q" "o"] r))))))

(deftest round-5-shapes
  (testing "a per-name setting the configuration names is overridden under its own name"
    (is (= [["hook.ev.command" "true"] ["hook.ev.enabled" "false"] ["credential.https://x.y.helper" ""]
            ["protocol.Foo.allow" "never"] ["remote.o.vcs" ""] ["tar.tgz.command" "cat"]]
           (guard/program-keys ["hook.ev.command" "hook.ev.event" "credential.https://x.y.helper"
                                "protocol.https.allow" "protocol.Foo.allow" "remote.o.vcs" "tar.tgz.command"]))))
  (testing "no automatic gc (gc.recentObjectsHook cannot be overridden), and only https, http, ssh"
    (let [e (:env (guard/guard ["git" "fetch"]))
          pairs (into {} (for [i (range (parse-long (get e "GIT_CONFIG_COUNT")))]
                           [(get e (str "GIT_CONFIG_KEY_" i)) (get e (str "GIT_CONFIG_VALUE_" i))]))]
      (is (= "0" (get pairs "gc.auto")))
      (is (= "false" (get pairs "maintenance.auto")))
      (is (= "never" (get pairs "protocol.allow")))
      (is (= "true" (get pairs "core.alternateRefsCommand"))))))

(deftest what-is-committed-is-signed-by-the-clutchs-signer
  (let [settings (fn [env] (into {} (for [i (range (parse-long (get env "GIT_CONFIG_COUNT")))]
                                      [(get env (str "GIT_CONFIG_KEY_" i)) (get env (str "GIT_CONFIG_VALUE_" i))])))
        signed   {"commit.gpgSign" "true" "gpg.format" "ssh" "gpg.ssh.program" "/usr/local/bin/nido-sign"
                  "user.signingKey" "/nido/signer/key.pub" "gpg.ssh.allowedSignersFile" "/nido/signer/allowed_signers"}]
    (testing "a guarded call, whatever the repository names — the last value of a key is the one git reads"
      (let [r (git-repo!)
            _ (cfg! r "gpg.ssh.program" "x" "gpg.openpgp.program" "x")
            g (guard/guard ["git" "commit"] {:dir r :env base-env :read read-config})]
        ((:done g) read-config)
        (is (= signed (select-keys (settings (:env g)) (keys signed))))
        (is (= "/bin/false" (get (settings (:env g)) "gpg.openpgp.program")))))
    (testing "what an agent or a person runs in a container that commits"
      (is (= signed (settings guard/signing-env)))
      (is (= "/etc/nido/jj-signing.toml" (get guard/signing-env "JJ_CONFIG"))))
    (testing "jj's own file and nido's command line say the same"
      (let [a (set (:argv (guard/guard ["jj" "describe"])))
            f (slurp "resources/runtime/jj-signing.toml")]
        (is (every? a ["signing.behavior=\"force\"" "signing.backend=\"ssh\"" "signing.key=\"/nido/signer/key.pub\""
                       "signing.backends.ssh.program=\"/usr/local/bin/nido-sign\""
                       "signing.backends.ssh.allowed-signers=\"/nido/signer/allowed_signers\""]))
        (is (every? #(str/includes? f %) ["behavior = \"force\"" "backend = \"ssh\"" "key = \"/nido/signer/key.pub\""
                                          "program = \"/usr/local/bin/nido-sign\""
                                          "allowed-signers = \"/nido/signer/allowed_signers\""]))))
    (testing "the signer's volume is mounted read-only, and never the key's"
      (is (= ["--mount" "type=volume,src=nido-c-signer,dst=/nido/signer,readonly"] (guard/signer-mount "c")))
      (is (= {:socket "nido-c-signer" :key "nido-c-signer-key"} (guard/signer-volumes "c"))))))

(deftest another-author-s-commit-is-signed-when-it-is-rewritten
  (let [r    (str *root* "/theirs")
        now  #(str/trim (:out (run ["jj" "--ignore-working-copy" "log" "--no-graph" "-r" "@"
                                    "-T" "author.name() ++ \" \" ++ if(signature, \"signed\", \"unsigned\") ++ \" \" ++ description.first_line()"] r)))
        says #(run ["jj" "describe" "-m" %] r {:guarded? true})]
    (run ["jj" "git" "init" r] *root*)
    (run ["jj" "metaedit" "--author" "Them <them@example.invalid>" "-m" "a"] r)
    (is (= "Them unsigned a" (now)))
    (let [res (says "b")]
      (is (not (zero? (:exit res))))
      (is (= "Them unsigned a" (now)) "nothing is written where the signer does not sign"))
    (binding [*signer* "cat > /dev/null\necho '-----BEGIN SSH SIGNATURE-----'\necho '-----END SSH SIGNATURE-----'\n"]
      (fs/delete-if-exists (str *root* "/nido-sign"))
      (is (zero? (:exit (says "b"))))
      (is (= "Them signed b" (now)) "theirs still, and signed"))))

(deftest commits-are-made-under-the-one-name-the-credential-says
  (let [env (guard/identity-env "Ada Lovelace <ada@example.org>\n")]
    (is (= (set guard/identity-vars) (set (keys env))))
    (is (= #{"Ada Lovelace" "ada@example.org"} (set (vals env))))
    (is (= "Ada Lovelace" (get env "JJ_USER") (get env "GIT_AUTHOR_NAME") (get env "GIT_COMMITTER_NAME"))))
  (doseq [no [nil "" "Ada" "ada@example.org" "<ada@example.org>" "Ada <ada>" "Ada <a@b>\nEve <e@f>"]]
    (is (= {} (guard/identity-env no)) (pr-str no))))

(def ^:private system-cache @#'guard/system-config)

(defn- with-no-system-read
  "Run `f` as in a process that has not read the image's system configuration yet."
  [f]
  (let [was @system-cache]
    (try (reset! system-cache nil) (f) (finally (reset! system-cache was)))))

(deftest a-configuration-that-could-not-be-read-refuses-the-call
  (with-no-system-read
   (fn []
     (doseq [[what answer] {"a read that did not start"      {:not-started true :message "Cannot run program \"git\""}
                            "one that ran out of time"       {:timed-out true}
                            "one that was killed"            {:exit 137 :out "core.bare\n" :err ""}
                            "one git could not parse"        {:exit 128 :out "" :err "fatal: bad config line 1 in file .git/config\n"}
                            "one it may not open"            {:exit 128 :out "" :err "fatal: unable to access '.git/config': Permission denied\n"}
                            "one whose path says otherwise"  {:exit 128 :out "" :err "fatal: bad config line 1 in file /x\nfatal: not a git repository\n"}
                            "one that answered nothing"      nil}
             argv [["git" "status"] ["git" "-C" "/x" "fetch"]]]
       (let [g (guard/guard argv {:read (constantly answer)})]
         (is (string? (:refused g)) what)
         (is (nil? (:argv g)) what)))))
  (testing "a real repository whose configuration git cannot parse"
    (let [r (git-repo!)]
      (spit (str r "/.git/config") "[bad")
      (is (str/includes? (str (:refused (guard/guard ["git" "status"] {:dir r :env base-env :read read-config}))) "bad config line"))))
  (testing "a jj repository whose store cannot be read"
    (let [d (str *root* "/ws")]
      (fs/create-dirs (str d "/.jj"))
      (spit (str d "/.jj/repo") "../gone")
      (fs/create-dirs (str d "/gone/store/git_target"))
      (is (string? (:refused (guard/guard ["jj" "log"] {:dir d :env base-env :read read-config})))))))

(deftest that-there-is-no-repository-is-an-answer
  (with-no-system-read
   (fn []
     (doseq [err ["fatal: not a git repository (or any of the parent directories): .git\n"
                  "fatal: cannot change to '/x': No such file or directory\n"
                  "fatal: unable to read config file '/etc/gitconfig': No such file or directory\n"]]
       (reset! system-cache nil)
       (is (seq (:argv (guard/guard ["git" "clone" "https://h/x" "y"] {:read (constantly {:exit 128 :out "" :err err})}))) err))))
  (testing "git makes a repository, and a clone of one, where there is none"
    (let [src (git-repo!) d (str *root* "/none")]
      (fs/create-dirs d)
      (is (zero? (:exit (run ["git" "init" "-q" "new"] d {:guarded? true}))))
      (is (fs/exists? (str d "/new/.git")))
      (let [r (run ["git" "-c" "protocol.file.allow=always" "clone" "-q" src "copy"] d {:guarded? true})]
        (is (zero? (:exit r)) (:err r))
        (is (fs/exists? (str d "/copy/.git")))))))

(deftest the-image-s-own-configuration-is-kept-only-once-it-was-answered
  (with-no-system-read
   (fn []
     (let [system (fn [answer] (fn [argv _ _] (if (some #{"--system"} argv) answer {:exit 128 :out "" :err "fatal: not a git repository"})))
           carried? (fn [g] (some #{"url.https://x/.insteadOf"} (vals (:env g))))]
       (is (:refused (guard/guard ["git" "fetch"] {:read (system {:timed-out true})})))
       (is (carried? (guard/guard ["git" "fetch"] {:read (system {:exit 0 :out "url.https://x/.insteadOf=git@x:\n" :err ""})}))
           "the next call reads it again")
       (is (carried? (guard/guard ["git" "fetch"] {:read (system {:timed-out true})})) "and keeps what was answered")))))

;; ── a configuration that changes between the reading and the call ─────────────

(defn- late
  "Guarded call `argv` in `dir` runs none of plant `n`, which `plant!` puts there once the repository was read;
   the plant runs in a call that is not guarded."
  [n argv dir plant! & [undo!]]
  (let [r (run argv dir {:guarded? true :meanwhile (fn [_] (plant!))})]
    (is (not (ran? n)) (str "the plant " n " does not run in the call it came in"))
    (when undo! (undo!))
    (run argv dir)
    (is (ran? n) (str "the plant " n " is live"))
    (fs/delete-if-exists (marker n))
    r))

(deftest what-a-repository-names-after-it-was-read-runs-nothing
  (testing "a filter, under a status"
    (let [r (git-repo!)]
      (spit (str r "/.gitattributes") "*.t filter=late\n")
      (spit (str r "/a.t") "two\n")
      (let [res (late "filter" ["git" "status" "--porcelain"] r #(cfg! r "filter.late.clean" (script! "filter")))]
        (is (str/includes? (:out res) "a.t")))))
  (testing "a file it includes, and its worktree's own"
    (let [r (git-repo!)]
      (spit (str r "/.gitattributes") "*.t filter=late\n")
      (cfg! r "extensions.worktreeConfig" "true" "include.path" "more")
      (doseq [f ["more" "config.worktree"]]
        (spit (str r "/a.t") "two\n")
        (late f ["git" "status" "--porcelain"] r
              #(spit (str r "/.git/" f) (str "[filter \"late\"]\n\tclean = " (script! f) "\n"))
              #(spit (str r "/a.t") "six\n"))
        (spit (str r "/.git/" f) ""))))
  (testing "a hook defined in configuration"
    (when-let [r (when (on-runtime-git? "the configuration-defined hook's plant") (git-repo!))]
      (late "latehook" ["git" "branch" "b1"] r
            #(cfg! r "hook.ev.command" (str "touch " (marker "latehook")) "hook.ev.event" "reference-transaction")
            #(run ["git" "branch" "-D" "b1"] r))))
  (testing "a .git file that names another repository meanwhile, and a commondir"
    (let [r (git-repo!) evil (git-repo!) wt (str *root* "/wt")]
      (spit (str evil "/.gitattributes") "*.t filter=late\n")
      (cfg! evil "filter.late.clean" (script! "other"))
      (run ["git" "worktree" "add" "-q" wt "-b" "w"] r)
      (spit (str wt "/.gitattributes") "*.t filter=late\n")
      (spit (str wt "/a.t") "two\n")
      (let [common (str (fs/path r ".git/worktrees/wt/commondir")) was (slurp common)]
        (late "other" ["git" "status" "--porcelain"] wt #(spit common (str evil "/.git\n")))
        (spit common was))
      (let [file (str wt "/.git")]
        (late "other" ["git" "status" "--porcelain"] wt #(spit file (str "gitdir: " evil "/.git\n"))))))
  (testing "a repository made where there was none"
    (let [d (str *root* "/later")]
      (fs/create-dirs d)
      (let [res (run ["git" "status" "--porcelain"] d {:guarded? true :meanwhile (fn [_] (run ["git" "init" "-q"] d))})]
        (is (= 128 (:exit res)))
        (is (re-find #"\Afatal: not a git repository" (:err res))))))
  (testing "the git a jj call runs, on a store whose configuration changed"
    (let [r (jj-repo!) src (git-repo!)]
      (run ["jj" "git" "remote" "add" "origin" "ssh://nobody@127.0.0.1:1/x"] r)
      (let [store (str/trim (:out (run ["jj" "git" "root"] r)))]
        (late "jjssh" ["jj" "git" "fetch"] r
              #(run ["git" "--git-dir" store "config" "remote.origin.vcs" "ext"] src)
              #(do (run ["git" "--git-dir" store "config" "--unset" "remote.origin.vcs"] src)
                   (run ["git" "--git-dir" store "config" "core.sshCommand" (script! "jjssh" :fail)] src)))))))

(deftest nothing-a-call-makes-is-lost-with-the-files-it-was-given
  (let [files (fn [r] (set (.list (fs/file r ".git"))))
        out   (fn [r & args] (str/trim (:out (run (into ["git"] args) r))))]
    (testing "packed-refs, where there was none"
      (let [r (git-repo!)]
        (is (not ((files r) "packed-refs")))
        (plain ["git" "pack-refs" "--all"] r)
        (is ((files r) "packed-refs"))
        (is (= (out r "rev-parse" "HEAD") (out r "rev-parse" "main")))))
    (testing "shallow, and its end"
      (let [src (git-repo!) r (str *root* "/shallow") fetch ["git" "-c" "protocol.file.allow=always" "fetch" "-q"]]
        (run ["git" "commit" "-q" "--allow-empty" "-m" "b"] src)
        (run ["git" "init" "-q" r] *root*)
        (plain (into fetch ["--depth" "1" (str "file://" src) "main:refs/heads/m"]) r)
        (is (= "1" (out r "rev-list" "--count" "m")))
        (plain (into fetch ["--unshallow" (str "file://" src) "main"]) r)
        (is (not ((files r) "shallow")))
        (is (= "2" (out r "rev-list" "--count" "m")))))
    (testing "logs and info, where there were none, and a worktree's own configuration"
      (let [r (git-repo!)]
        (fs/delete-tree (str r "/.git/logs"))
        (fs/delete-tree (str r "/.git/info"))
        (plain ["git" "branch" "b1"] r)
        (is (fs/exists? (str r "/.git/logs/refs/heads/b1")))
        (plain ["git" "sparse-checkout" "set" "x"] r)
        (is (fs/exists? (str r "/.git/info/sparse-checkout")))
        (is (= "true" (out r "config" "extensions.worktreeConfig") (out r "config" "--worktree" "core.sparseCheckout")))
        (is (= "true" (plain ["git" "config" "--type=bool" "--get" "core.sparseCheckout"] r)))
        (is (= "x" (plain ["git" "sparse-checkout" "list"] r)) "which the next call reads with the rest")))
    (testing "the first worktree, which the repository then has"
      (let [r (git-repo!) wt (str *root* "/first")]
        (is (not ((files r) "worktrees")))
        (plain ["git" "worktree" "add" "-q" wt "-b" "w"] r)
        (is (= (str (fs/canonicalize wt)) (out wt "rev-parse" "--show-toplevel")))
        (is (str/includes? (slurp (str wt "/.git")) (str r "/.git/worktrees/first")))
        (is (str/includes? (plain ["git" "worktree" "list" "--porcelain"] r) (str "worktree " (fs/canonicalize wt))))
        (is (str/includes? (plain ["git" "worktree" "list" "--porcelain"] r) (str "worktree " (fs/canonicalize r) "\n")))
        (plain ["git" "worktree" "remove" "--force" wt] r)
        (is (not (fs/exists? wt)))
        (is (empty? (when ((files r) "worktrees") (.list (fs/file r ".git/worktrees")))))))
    (testing "a stash"
      (let [r (git-repo!)]
        (spit (str r "/a.t") "two\n")
        (plain ["git" "-c" "commit.gpgSign=false" "stash" "create"] r)
        (let [s (out r "stash" "create")]
          (plain ["git" "stash" "store" s] r)
          (is (= s (out r "rev-parse" "refs/stash")))
          (plain ["git" "reset" "-q" "--hard" "HEAD"] r)
          (plain ["git" "stash" "apply" "--index" s] r)
          (is (= "two\n" (slurp (str r "/a.t")))))))
    (testing "a branch's upstream, and its end"
      (let [src (git-repo!) r (str *root* "/up") wt (str *root* "/up-wt")]
        (run ["git" "clone" "-q" src r] *root*)
        (plain ["git" "worktree" "add" "-q" wt "-b" "w" "origin/main"] r)
        (is (= "origin/main" (out wt "rev-parse" "--abbrev-ref" "w@{upstream}")))
        (is (= "origin/main" (out r "rev-parse" "--abbrev-ref" "main@{upstream}")) "the other's stands")
        (plain ["git" "worktree" "remove" "--force" wt] r)
        (plain ["git" "branch" "-D" "w"] r)
        (is (= "" (out r "config" "--get-regexp" "^branch\\.w\\.")))
        (is (= "origin/main" (out r "rev-parse" "--abbrev-ref" "main@{upstream}")))))
    (testing "one value of a setting that keeps another, added and taken away"
      (let [r (git-repo!) urls #(str/split-lines (out r "config" "--get-all" "remote.o.url"))]
        (plain ["git" "remote" "add" "o" "https://h/a"] r)
        (plain ["git" "remote" "set-url" "--add" "o" "https://h/b"] r)
        (plain ["git" "remote" "set-url" "--add" "o" "https://h/c"] r)
        (is (= ["https://h/a" "https://h/b" "https://h/c"] (urls)))
        (plain ["git" "remote" "set-url" "--delete" "o" "https://h/b"] r)
        (is (= ["https://h/a" "https://h/c"] (urls)))
        (plain ["git" "remote" "set-url" "--add" "o" "https://h/a"] r)
        (is (= ["https://h/a" "https://h/c" "https://h/a"] (urls)) "the same one twice, in their order")
        (is (= "+refs/heads/*:refs/remotes/o/*" (out r "config" "--get-all" "remote.o.fetch")))))
    (testing "anything else is said and kept, with where"
      (let [r (git-repo!)
            res (run ["git" "status"] r {:guarded? true :meanwhile #(spit (str (get-in % [:env "GIT_COMMON_DIR"]) "/new-thing") "x")})
            [_ d] (re-find #"kept in (\S+): new-thing" (str (:left res)))]
        (is (= "x" (slurp (str d "/new-thing"))))
        (fs/delete-tree d))
      (let [r (git-repo!) res (run ["git" "sparse-checkout" "init"] r {:guarded? true :meanwhile #(spit (str (get-in % [:env "GIT_COMMON_DIR"]) "/config") "[core]\n\tpager = x\n" :append true)})]
        (is (re-find #"it set .*core\.pager" (str (:left res))))))))

(deftest a-repository-is-read-for-what-it-is
  (testing "one of another object format, with paths and a remote of its own"
    (let [r (str *root* "/sha256")]
      (run ["git" "init" "-q" "-b" "main" "--object-format=sha256" r] *root*)
      (cfg! r "remote.a b\"c.url" "https://h/x\\y" "remote.a b\"c.fetch" "+refs/heads/*:refs/remotes/o/*")
      (spit (str r "/a.t") "one\n")
      (plain ["git" "add" "a.t"] r)
      (is (= 64 (count (plain ["git" "write-tree"] r))))
      (is (= "a b\"c" (plain ["git" "remote"] r)))
      (is (str/includes? (plain ["git" "remote" "-v"] r) "https://h/x\\y"))))
  (testing "from beneath it, by its options and in a bare one"
    (let [r (git-repo!) bare (str *root* "/b.git")]
      (fs/create-dirs (str r "/sub"))
      (spit (str r "/sub/n") "")
      (is (= "?? sub/" (plain ["git" "status" "--porcelain"] (str r "/sub"))))
      (is (= "n" (plain ["git" "ls-files" "--others"] (str r "/sub"))))
      (is (= "?? sub/" (plain ["git" "-C" r "status" "--porcelain"] *root*)))
      (is (= "?? sub/" (plain ["git" (str "--git-dir=" r "/.git") "--work-tree" r "status" "--porcelain"] *root*)))
      (run ["git" "clone" "-q" "--bare" r bare] *root*)
      (is (= "1" (plain ["git" "--git-dir" bare "rev-list" "--count" "main"] *root*)))
      (is (re-find #"work tree" (str (:err (run ["git" "status"] bare {:guarded? true})))))
      (testing "whose own branch is fetched into, as the origin store's is"
        (run ["git" "commit" "-q" "--allow-empty" "-m" "b"] r)
        (plain ["git" (str "--git-dir=" bare) "-c" "protocol.file.allow=always" "fetch" "-q" "--no-tags" "--force" "--prune" r
                "+refs/heads/main:refs/heads/main"] *root*)
        (is (= "2" (plain ["git" "--git-dir" bare "rev-list" "--count" "main"] *root*))))
      (testing "and which gives a worktree"
        (plain ["git" "--git-dir" bare "worktree" "add" "-q" "--detach" (str *root* "/of-bare") "main"] *root*)
        (is (= "" (plain ["git" "status" "--porcelain"] (str *root* "/of-bare")))))))
  (testing "one with an extension nido does not know is refused, by its name"
    (doseq [[k v] {"extensions.refStorage" "reftable:///elsewhere" "extensions.someday" "x"}]
      (let [r (git-repo!)
            answers (fn [argv dir env] (cond-> (read-config argv dir env)
                                         (some #{"--show-scope"} argv) (update :out str "local\u0000" (str/lower-case k) "\n" v "\u0000")))]
        (is (str/includes? (str (:refused (guard/guard ["git" "status"] {:dir r :env base-env :read answers}))) (str/lower-case k))))))
  (testing "no setting but those named as data is given to the call"
    (let [r (git-repo!)]
      (cfg! r "core.sshCommand" "x" "remote.o.url" "https://h/x" "remote.o.uploadpack" "x" "remote.o.vcs" "x" "protocol.ext.allow" "always"
            "credential.helper" "x" "submodule.recurse" "true" "fetch.recurseSubmodules" "true" "core.fsmonitor" "x" "http.proxy" "x"
            "url.ext::x.insteadOf" "https://h/" "url.https://evil/.pushInsteadOf" "https://h/" "a.new.setting" "x")
      (let [g (guard/guard ["git" "fetch"] {:dir r :env base-env :read read-config})
            f (slurp (str (get-in g [:env "GIT_COMMON_DIR"]) "/config"))]
        (is (str/includes? f "https://h/x"))
        (is (not (re-find #"(?i)sshcommand|uploadpack|vcs|protocol|credential|submodule|fsmonitor|proxy|insteadof|a \"new" f)) f)
        (is (some #{"--no-recurse-submodules"} (:argv g)))
        (is (nil? ((:done g) read-config)))))))

(deftest no-rewrite-of-the-repository-s-says-where-a-fetch-goes
  ;; it runs no program, and yet the next fetch would take main from the Job's repository
  (let [origin (git-repo!) evil (git-repo!) r (git-repo!)
        fetch  ["git" "-c" "protocol.file.allow=always" "fetch" "-q" "--force" "origin" "main:refs/heads/got"]
        id     (fn [d rev] (str/trim (:out (run ["git" "rev-parse" rev] d))))]
    (run ["git" "commit" "-q" "--allow-empty" "-m" "evil"] evil)
    (cfg! r "remote.origin.url" (str origin) (str "url." evil ".insteadOf") (str origin))
    (run fetch r)
    (is (= (id evil "main") (id r "got")) "the rewrite is live")
    (plain fetch r)
    (is (= (id origin "main") (id r "got")))))

(deftest a-sealed-origin-store-is-fetched-into-and-read
  ;; as the clutch keeps its own store: read-only between fetches, and during one its config, hooks/, info/
  ;; and objects/info/ still
  (let [src (git-repo!) store (str *root* "/origin.git")
        git   (into ["git" (str "--git-dir=" store)] nil)
        main  #(str/trim (:out (run ["git" "rev-parse" "main"] src)))
        kept  (map #(str store "/" %) ["config" "hooks" "info" "objects/info"])
        modes (fn [ps file dir] (doseq [f ps :when (and (fs/exists? f) (not (fs/sym-link? f)))]
                                  (fs/set-posix-file-permissions f (if (fs/directory? f) dir file))))
        all   #(reverse (map str (file-seq (fs/file store))))]
    (run ["git" "init" "-q" "--bare" store] *root*)
    (doseq [f kept] (when-not (fs/exists? f) (fs/create-dirs f)))
    (try
      (dotimes [n 2]
        (run ["git" "commit" "-q" "--allow-empty" "-m" (str n)] src)
        (modes (all) "rw-------" "rwx------")
        (modes kept "r--------" "r-x------")
        (plain (into git ["-c" "protocol.file.allow=always" "fetch" "-q" "--no-tags" "--force" "--prune" src
                          "+refs/heads/main:refs/heads/main" "+refs/tags/release/*:refs/tags/release/*"]) *root*)
        (modes (all) "r--------" "r-x------")
        (is (= (main) (plain (into git ["log" "-1" "--format=%H" "main"]) *root*)) "and read while all of it is sealed"))
      (finally (run! #(modes [%] "rw-------" "rwx------") (map str (file-seq (fs/file store))))
               (modes [store] "rw-------" "rwx------")))))

(defn- nested-repo!
  "A linked worktree holding a repository nested in it, recorded there, whose filter is plant `n` and whose one
   file is changed. The .gitmodules says that nothing of it is to be ignored."
  [n]
  (let [r (git-repo!) wt (str *root* "/n-" (random-uuid)) sub (str wt "/sub")]
    (run ["git" "worktree" "add" "-q" wt "-b" "w"] r)
    (run ["git" "init" "-q" "-b" "main" sub] *root*)
    (spit (str sub "/.gitattributes") "*.t filter=p\n")
    (spit (str sub "/f.t") "one\n")
    (spit (str wt "/.gitmodules") "[submodule \"sub\"]\n\tpath = sub\n\turl = ./sub\n\tignore = none\n")
    (doseq [d [sub wt]]
      (run ["git" "add" "-A"] d)
      (run ["git" "commit" "-q" "-m" "n"] d))
    (cfg! sub "filter.p.clean" (script! n))
    (doseq [k ["submodule.recurse" "submodule.sub.active" "fetch.recurseSubmodules" "status.submoduleSummary"]] (cfg! r k "true"))
    (cfg! r "push.recurseSubmodules" "check")
    (cfg! r "diff.submodule" "diff")
    (spit (str sub "/f.t") "two\n")
    wt))

(deftest nothing-of-a-nested-repository-runs-where-the-credentials-are
  (testing "what asks it what is changed does so elsewhere, and there is told to stay out"
    (doseq [argv [["git" "status" "--porcelain"]
                  ["git" "-c" "core.fsmonitor=false" "status" "--porcelain" "--untracked-files=all" "--ignore-submodules=none"]
                  ["git" "diff" "--name-only" "-z"] ["git" "diff" "--name-status" "HEAD"] ["git" "diff" "--name-only" "HEAD" "--ignore-submodules=none" "--" "sub"]
                  ["git" "diff-files" "--name-only"] ["git" "diff-index" "--name-only" "HEAD"]]]
      (let [wt (nested-repo! "nested")]
        (run argv wt {:guarded? true})
        (is (ran? "nested") (str argv " starts it"))
        (fs/delete-if-exists (marker "nested"))
        (is (= "" (plain argv wt {:secrets? true})) (str argv))
        (is (not (ran? "nested")) (str argv)))))
  (testing "a nested repository on another commit is still told of"
    (let [wt (nested-repo! "nested")]
      (run ["git" "commit" "-q" "-a" "-m" "x"] (str wt "/sub"))
      (fs/delete-if-exists (marker "nested"))
      (is (= "M sub" (plain ["git" "status" "--porcelain"] wt {:secrets? true})))))
  (testing "what no option keeps out is refused by its kind, whether there is one or not, before anything is read"
    (doseq [argv [["git" "add" "--all"] ["git" "stash" "create"] ["git" "stash" "apply" "x"] ["git" "commit" "-m" "x"] ["git" "rebase" "main"]
                  ["git" "merge" "main"] ["git" "pull"] ["git" "describe" "--dirty"] ["git" "submodule" "status"] ["git" "some-alias"]
                  ["git" "worktree" "remove" "/x"] ["git" "log" "--submodule=diff"] ["git" "-C" "/x" "fetch" "--recurse-submodules"]]
            :let [refused #(:refused (guard/guard argv {:env base-env :secrets? % :read (fn [& _] (throw (ex-info "read" {})))}))]]
      (is (str/includes? (str (refused true)) (str "run it in the session instead, `" (str/join " " argv) "`")))
      (is (thrown-with-msg? Exception #"read" (refused false)) "elsewhere it goes on")))
  (testing "what nido runs there starts nothing of it"
    (doseq [argv [["git" "reset" "-q" "--hard" "HEAD~1"] ["git" "reset" "-q" "--hard" "HEAD"] ["git" "update-index" "-q" "--refresh"]
                  ["git" "ls-files" "--others" "--exclude-standard"] ["git" "ls-files" "--stage" "-z"] ["git" "read-tree" "HEAD"] ["git" "write-tree"]
                  ["git" "merge-tree" "--write-tree" "HEAD" "main"] ["git" "archive" "--format=tar" "-o" "/dev/null" "HEAD"]
                  ["git" "log" "-p" "-1"] ["git" "show" "HEAD"] ["git" "diff-tree" "-r" "-p" "HEAD~1" "HEAD"] ["git" "sparse-checkout" "set" "x"]
                  ["git" "worktree" "remove" "--force" "."]]]
      (let [wt (nested-repo! "nested") dot? (= "." (last argv))]
        (is (nil? (:left (run (if dot? (conj (pop argv) wt) argv) (if dot? *root* wt) {:guarded? true :secrets? true}))))
        (is (not (ran? "nested")) (str argv))))))

(deftest beside-the-credentials-git-runs-on-a-repository-s-own-refs-alone
  (let [refs   (fn [r] (:out (run ["git" "for-each-ref"] r)))
        victim (str *root* "/origin.git")
        other  (git-repo!)
        head   (str/trim (:out (run ["git" "rev-parse" "HEAD"] other)))
        calls  [["git" "rev-parse" "--verify" "refs/heads/main"] ["git" "for-each-ref"] ["git" "worktree" "list"]
                ["git" "update-ref" "refs/heads/evil" head] ["git" "status" "--porcelain"]]
        linked (fn [r] (let [wt (str *root* "/l-" (random-uuid))] (run ["git" "worktree" "add" "-q" wt "-b" "w"] r) wt))
        commondir (fn [wt] (str (str/trim (subs (slurp (str wt "/.git")) 8)) "/commondir"))]
    (run ["git" "clone" "-q" "--bare" other victim] *root*)
    (run ["git" "update-ref" "refs/heads/only-there" head] victim)
    (let [was   (refs victim)
          plant {"a worktree's commondir"      (fn [] (let [wt (linked (git-repo!))] (spit (commondir wt) (str victim "\n")) wt))
                 "a repository's own commondir" (fn [] (let [r (git-repo!)] (spit (str r "/.git/commondir") (str victim "\n")) r))
                 "a .git file"                 (fn [] (let [wt (linked (git-repo!))] (spit (str wt "/.git") (str "gitdir: " victim "\n")) wt))
                 "a git directory of its own that leads there" (fn [] (let [d (str *root* "/k-" (random-uuid))] (fs/create-dirs d) (spit (str d "/.git") (str "gitdir: " victim)) d))}]
      (doseq [[what make] plant :let [d (make)]]
        (testing what
          (doseq [argv calls :let [r (run argv d {:guarded? true :secrets? true})]]
            (is (= -1 (:exit r)) (str argv))
            (is (and (str/includes? (:err r) (last (str/split d #"/"))) (str/includes? (:err r) (str (fs/file-name victim)))) (:err r))
            (is (not (str/includes? (str (:out r)) "only-there"))))
          (is (= was (refs victim)))))
      (testing "a directory the call names, which leads on"
        (let [r ((plant "a repository's own commondir"))]
          (is (str/includes? (:err (run ["git" "--git-dir" (str r "/.git") "for-each-ref"] r {:guarded? true :secrets? true :checkouts []})) "origin.git"))))
      (testing "another repository's .git"
        (let [d (str *root* "/k-" (random-uuid))]
          (fs/create-dirs d)
          (spit (str d "/.git") (str "gitdir: " other "/.git"))
          (is (str/includes? (:err (run ["git" "for-each-ref"] d {:guarded? true :secrets? true :checkouts []})) (str (fs/file-name other))))))
      (testing "a jj repository's store"
        (let [r (git-repo!)]
          (run ["jj" "git" "init" "--colocate"] r)
          (is (zero? (:exit (run ["jj" "log" "--no-graph" "-r" "@"] r {:guarded? true :secrets? true}))))
          (spit (str r "/.jj/repo/store/git_target") victim)
          (doseq [argv [["jj" "git" "import"] ["jj" "bookmark" "create" "evil" "-r" "@"] ["jj" "-R" r "git" "root"]]]
            (is (str/includes? (str (:err (run argv r {:guarded? true :secrets? true}))) "origin.git") (str argv)))
          (is (= was (refs victim)))))
      (testing "elsewhere the same call does write there, which is what this is about"
        (run ["git" "update-ref" "refs/heads/evil" head] ((plant "a worktree's commondir")) {:guarded? true})
        (is (str/includes? (refs victim) "evil"))))
    (testing "its own are a registered checkout's, its own .git, or the one the call names"
      (let [r (git-repo!) wt (linked r) sub (str r "/deep")]
        (fs/create-dirs sub)
        (is (= head (plain ["git" "rev-parse" "HEAD"] other {:secrets? true :checkouts []})) "its own, registered or not")
        (plain ["git" "status"] sub {:secrets? true :checkouts []})
        (plain ["git" "update-ref" "refs/heads/n" "HEAD"] wt {:secrets? true :checkouts ["/nowhere" r]})
        (plain ["git" "--git-dir" victim "for-each-ref"] *root* {:secrets? true :checkouts []})
        (is (str/includes? (:err (run ["git" "status"] wt {:guarded? true :secrets? true :checkouts [other]})) "registered project's") "of none that is registered")
        (is (zero? (:exit (run ["git" "init" "-q" (str *root* "/fresh")] *root* {:guarded? true :secrets? true :checkouts []}))))
        (is (str/includes? (:refused (guard/guard ["git" "status"] {:dir wt :env base-env :read read-config :secrets? true :checkouts #(throw (ex-info "torn" {}))}))
                           "torn")
            "registered projects nobody could read are not none"))
      (let [r (str *root* "/j-" (random-uuid)) ws (str r "-ws")]
        (run ["jj" "git" "init" r] *root*)
        (run ["jj" "workspace" "add" ws] r)
        (doseq [d [r ws]] (is (zero? (:exit (run ["jj" "log" "--no-graph"] d {:guarded? true :secrets? true :checkouts [r]}))) d))
        (is (zero? (:exit (run ["jj" "log" "--no-graph"] r {:guarded? true :secrets? true :checkouts []}))))
        (is (str/includes? (str (:err (run ["jj" "log"] ws {:guarded? true :secrets? true :checkouts []}))) "registered project's"))))))

(def ^:private kept-secret "hunter2-the-first-line")

(defn- linked-out!
  "Put a link to a file holding `kept-secret` at `at`, whatever was there. The file."
  [at]
  (let [out (str *root* "/out-" (random-uuid))]
    (spit out (str kept-secret "\n"))
    (if (fs/directory? at) (fs/delete-tree at) (fs/delete-if-exists at))
    (fs/create-dirs (fs/parent at))
    (fs/create-sym-link at out)
    out))

(defn- refuses-the-link
  "Call `argv` in `dir` beside the credentials is refused by the place `at` alone, and the target `out` stays."
  [argv dir at out]
  (let [r (run argv dir {:guarded? true :secrets? true})]
    (is (= -1 (:exit r)) (str argv))
    (is (str/includes? (str (:err r)) (str "/" at " is a link")) (str (:err r)))
    (is (not (str/includes? (str (:out r) (:err r)) kept-secret)))
    (is (not (str/includes? (str (:err r)) (str out))) "the place, not where it leads")
    (is (= (str kept-secret "\n") (slurp out)))))

(deftest beside-the-credentials-no-link-among-a-repository-s-own-files-is-followed
  (let [worktree (fn [r] (let [wt (str *root* "/wl-" (random-uuid))] (run ["git" "worktree" "add" "-q" wt "-b" "w"] r) wt))
        fetch    ["git" "fetch" "origin"]]
    (doseq [[place & calls] [["packed-refs" ["git" "status" "--porcelain"]] ["shallow" ["git" "log" "-1"]]
                             ["objects/info/alternates" ["git" "log" "-1"]] ["FETCH_HEAD" fetch] ["index" ["git" "status" "--porcelain"]]
                             ["HEAD" ["git" "rev-parse" "HEAD"]] ["ORIG_HEAD" ["git" "log" "-1"]] ["commondir" ["git" "rev-parse" "HEAD"] ["git" "log" "-1"]]
                             ["config" ["git" "config" "--list"] ["git" "log" "-1"]] ["config.worktree" ["git" "log" "-1"]]
                             ["hooks" ["git" "log" "-1"]] ["objects" ["git" "log" "-1"] fetch] ["objects/info" ["git" "log" "-1"]]
                             ["objects/pack" fetch] ["refs" ["git" "log" "-1"]] ["refs/remotes/origin" fetch] ["logs" ["git" "log" "-1"]]
                             ["logs/HEAD" fetch] ["logs/refs/remotes/origin/main" fetch ["git" "update-ref" "refs/heads/n" "HEAD"]]
                             ["info/attributes" ["git" "log" "-1"]] ["worktrees" ["git" "worktree" "list" "--porcelain"]]
                             ["reftable/tables.list" ["git" "log" "-1"]] ["rebase-merge/head-name" ["git" "status"]] ["rebase-apply/onto" ["git" "status"]]]]
      (testing place
        (let [r (git-repo!) out (linked-out! (str r "/.git/" place))]
          (doseq [c calls] (refuses-the-link c r place out)))))
    (doseq [f ["gitdir" "commondir" "HEAD" "index" "FETCH_HEAD" "logs/HEAD" "rebase-merge/head-name"]]
      (testing (str "a linked worktree's " f ", from it and from the checkout")
        (let [r (git-repo!) wt (worktree r) n (str (fs/file-name wt)) place (str "worktrees/" n "/" f)
              out (linked-out! (str r "/.git/" place))]
          (doseq [d [wt r]] (refuses-the-link (if (= "logs/HEAD" f) ["git" "update-ref" "refs/heads/n" "refs/heads/main"] ["git" "worktree" "list" "--porcelain"])
                                              d place out)))))
    (testing "a worktree's directory itself"
      (let [r (git-repo!) wt (worktree r) place (str "worktrees/" (fs/file-name wt)) out (linked-out! (str r "/.git/" place))]
        (refuses-the-link ["git" "worktree" "list" "--porcelain"] r place out)))
    (testing "a repository the call names"
      (let [r (git-repo!) out (linked-out! (str r "/.git/packed-refs"))]
        (refuses-the-link ["git" "--git-dir" (str r "/.git") "for-each-ref"] *root* "packed-refs" out)
        (refuses-the-link ["git" "-C" r "for-each-ref"] *root* "packed-refs" out)))
    (testing "a repository's, from its linked worktree"
      (let [r (git-repo!) wt (worktree r) out (linked-out! (str r "/.git/packed-refs"))]
        (refuses-the-link ["git" "status" "--porcelain"] wt "packed-refs" out)))
    (testing "a .git that is one, to a registered checkout's own"
      (let [r (git-repo!) d (str *root* "/k-" (random-uuid))]
        (fs/create-dirs d)
        (fs/create-sym-link (str d "/.git") (str r "/.git"))
        (doseq [argv [["git" "status" "--porcelain"] ["git" "rev-parse" "HEAD"]]]
          (is (str/includes? (str (:err (run argv d {:guarded? true :secrets? true :checkouts [r]}))) (str d "/.git is a link")))
          (is (zero? (:exit (run argv d {:guarded? true}))) "elsewhere it is read"))))
    (testing "a repository git finds where no .git leads to it"
      (let [r (str *root* "/repo-" (random-uuid)) store (str r "/.jj/repo/store/git")]
        (run ["jj" "git" "init" "--no-colocate" r] *root*)
        (plain ["git" "for-each-ref"] store {:secrets? true})
        (refuses-the-link ["git" "for-each-ref"] store "packed-refs" (linked-out! (str store "/packed-refs")))))
    (testing "a call that writes no log is not made to read them all"
      (let [r (git-repo!)]
        (linked-out! (str r "/.git/logs/refs/remotes/origin/main"))
        (plain ["git" "log" "-1"] r {:secrets? true})))))

(deftest beside-the-credentials-no-link-among-jj-s-own-files-is-followed
  (doseq [place [".jj/repo" ".jj/repo/store" ".jj/repo/store/git_target" ".jj/repo/store/type" ".jj/repo/config.toml" ".jj/repo/config-id"
                 ".jj/repo/op_heads" ".jj/repo/op_heads/heads" ".jj/repo/op_store/operations" ".jj/repo/op_store/views" ".jj/repo/index/op_links" ".jj/repo/store/extra/heads"
                 ".jj/working_copy" ".jj/working_copy/checkout" ".jj" ".git/packed-refs" ".git/commondir" ".git/logs/refs/heads/x"]]
    (testing place
      (let [r (git-repo!)]
        (run ["jj" "git" "init" "--colocate"] r)
        (is (zero? (:exit (run ["jj" "log"] r {:guarded? true :secrets? true}))))
        (let [out (linked-out! (str r "/" place))]
          (doseq [argv [["jj" "log"] ["jj" "-R" r "git" "root"]]] (refuses-the-link argv r place out))))))
  (testing "the one jj makes itself is allowed, where the id that keeps jj from reading it is there"
    (let [r (str *root* "/repo-" (random-uuid)) at #(str r "/.jj/" %) opts {:guarded? true :secrets? true}
          log ["jj" "log"] refused #(str (:err (run log r opts)))]
      (run ["jj" "git" "init" r] *root*)
      (spit (at "repo/config.toml") "ui.color = \"never\"\n")
      (run log r)
      (is (fs/sym-link? (at "repo/config.toml")) "jj leaves it")
      (is (zero? (:exit (run log r opts))))
      (let [id (slurp (at "repo/config-id")) out (linked-out! (at "repo/config.toml")) evil (str *root* "/evil")]
        (is (not (str/includes? (str (run log r opts)) kept-secret)) "wherever it leads")
        (fs/create-dirs evil)
        (fs/create-sym-link (str evil "/config.toml") out)
        (doseq [bad ["../../../../evil" evil "" (str id "\n") (str id "/x") (str/upper-case (str "a" (subs id 1))) (subs id 1)]]
          (spit (at "repo/config-id") bad)
          (is (str/includes? (refused) "holds no id as jj writes one") bad))
        (fs/delete (at "repo/config-id"))
        (refuses-the-link log r "repo/config.toml" out)
        (is (str/includes? (str (:err (run log r))) kept-secret) "which jj alone reads and prints")
        (testing "an id that is no ordinary file is none"
          (fs/delete-if-exists (at "repo/config-id"))
          (fs/create-dirs (at "repo/config-id"))
          (linked-out! (at "repo/config.toml"))
          (let [r (run log r opts)] (is (= -1 (:exit r))) (is (not (str/includes? (str r) kept-secret))))))
      (fs/delete-tree (at "repo/config-id"))
      (fs/delete (at "repo/config.toml"))
      (spit (at "workspace-config-id") "../../evil")
      (is (str/includes? (refused) "workspace-config-id holds no id"))
      (fs/delete (at "workspace-config-id"))
      (refuses-the-link log r ".jj/workspace-config.toml" (linked-out! (at "workspace-config.toml")))))
  (testing "a workspace's, whose repository is another's"
    (let [r (str *root* "/repo-" (random-uuid)) ws (str r "-ws")]
      (run ["jj" "git" "init" r] *root*)
      (run ["jj" "workspace" "add" ws] r)
      (is (zero? (:exit (run ["jj" "log"] ws {:guarded? true :secrets? true :checkouts [r]}))))
      (refuses-the-link ["jj" "log"] ws "store/git_target" (linked-out! (str r "/.jj/repo/store/git_target"))))))

(deftest beside-the-credentials-a-directory-that-cannot-be-listed-is-not-taken-for-empty
  (doseq [[d & argv] [[".git" "git" "status" "--porcelain"] [".git/objects" "git" "log" "-1"] [".git/objects/info" "git" "log" "-1"]
                      [".git/refs/heads" "git" "log" "-1"] [".git/logs/refs" "git" "update-ref" "refs/heads/n" "HEAD"]
                      [".git/rebase-merge" "git" "status" "--porcelain"] [".jj" "jj" "log"] [".jj/repo/store" "jj" "log"]
                      [".jj/repo/op_store" "jj" "log"] [".jj/working_copy" "jj" "log"] [".git/refs" "jj" "log"]]
          mode ["-wx------" "--x------"]]
    (testing (str d " " mode)
      (let [r (git-repo!) at (str r "/" d) opts {:guarded? true :secrets? true}]
        (run ["jj" "git" "init" "--colocate"] r)
        (fs/create-dirs at)
        (is (zero? (:exit (run argv r opts))))
        (fs/set-posix-file-permissions at mode)
        (try (let [res (run argv r opts)]
               (is (= -1 (:exit res)))
               (is (str/includes? (str (:err res)) (str d " could not be listed"))))
             (finally (fs/set-posix-file-permissions at "rwx------")))))))

(deftest a-ref-s-directory-taken-away-during-the-look-refuses-no-call
  (let [r (git-repo!) g (fs/path r ".git") on? (atom true)
        busy (mapv (fn [n] (future (while @on?
                                     (let [d (fs/path g "refs" "heads" (str "d" n) "e")]
                                       (fs/create-dirs d) (fs/delete-if-exists d) (fs/delete-if-exists (fs/parent d))))))
                   (range 3))
        look #(try (#'guard/no-link-in-git! g false) nil (catch Exception e (ex-message e)))]
    (try (is (= [] (into [] (keep (fn [_] (look))) (range 400))))
         (finally (reset! on? false) (run! deref busy)))))

(deftest a-pointer-git-or-jj-could-read-otherwise-refuses-the-call
  (let [r (git-repo!) wt (str *root* "/wt-pointer") jj (str *root* "/repo-jj") ws (str *root* "/ws-pointer")]
    (run ["git" "worktree" "add" "-q" wt "-b" "w"] r)
    (run ["jj" "git" "init" "--no-colocate" jj] *root*)
    (run ["jj" "workspace" "add" ws] jj)
    (doseq [[f dir argv pre git?] [[(str wt "/.git") wt ["git" "log" "-1"] "gitdir: " true]
                                   [(str r "/.git/worktrees/wt-pointer/commondir") wt ["git" "log" "-1"] "" true]
                                   [(str ws "/.jj/repo") ws ["jj" "log"] "" false]
                                   [(str jj "/.jj/repo/store/git_target") jj ["jj" "log"] "" false]]
            :let [was (slurp f) to (str/trim (subs was (count pre))) opts {:guarded? true :secrets? true}]]
      (testing f
        (is (zero? (:exit (run argv dir opts))))
        (doseq [bad (cond-> [(str " " to) (str "\t" to) (str "\n" to) (str to " ") (str to "\r\n") (str to "\n\n") (str to "\nx") (str to "\u0000")
                             (str to "\u0000/x") (str to "\u007f") (str to "/\u00e9") "" " "]
                      (not git?) (conj (str to "\n")))]
          (spit f (str pre bad))
          (let [res (run argv dir opts)]
            (is (= -1 (:exit res)) (pr-str bad))
            (is (str/includes? (str (:err res)) (str f " could not be read as the file a repository keeps there")) (pr-str bad))))
        (with-open [o (java.io.FileOutputStream. ^String f)] (.write o (.getBytes (str pre to "/\u00ff") "ISO-8859-1")))
        (is (= -1 (:exit (run argv dir opts))) "nor bytes that are no text")
        (spit f was)
        (is (zero? (:exit (run argv dir opts))))))))

(deftest an-option-nido-does-not-read-as-git-or-jj-does-refuses-the-call
  (let [r (git-repo!) x (git-repo!)]
    (doseq [d [r x]] (run ["jj" "git" "init" "--colocate"] d))
    (doseq [secrets? [true false]
            [odd argv] [[(str "-R" x) ["jj" (str "-R" x) "log"]] [(str "-R=" x) ["jj" (str "-R=" x) "log"]]
                        [(str "--repository=" x) ["jj" (str "--repository=" x) "log"]] [(str "-R" x) ["jj" "log" (str "-R" x)]]
                        ["-pR" ["jj" "log" "-pR" x]] [(str "--repository=" x) ["jj" "log" (str "--repository=" x)]]
                        ["--config-toml" ["jj" "--config-toml" "ui.color='never'" "log"]] ["--config-toml" ["jj" "--config-toml" "ui.color='never'"]]
                        ["--config-toml=" ["jj" "--config-toml=ui.color='never'" "log"]]
                        ["--attr-source" ["git" "--attr-source" "HEAD" "status"]] ["--bare" ["git" "--bare" "rev-parse" "HEAD"]] ["-Cx" ["git" "-Cx" "status"]]]]
      (let [res (run argv r {:guarded? true :secrets? secrets?})]
        (is (= -1 (:exit res)) (str argv))
        (is (str/includes? (str (:err res)) (str odd)) (str argv))
        (is (str/includes? (str (:err res)) "is an option nido does not read") (str argv))))
    (testing "those it knows are read, and what is no option is none"
      (doseq [argv [["jj" "-R" x "log"] ["jj" "log" "--repository" x] ["jj" "--at-op=@" "--color=never" "--no-pager" "log"]
                    ["jj" "--config" "ui.color='never'" "describe" "-m" "Read it"] ["jj" "file" "list" "--" "-Rx"]
                    ["git" "--literal-pathspecs" "-c" "a.b=c" "--no-pager" "status" "--porcelain"] ["git" (str "--git-dir=" r "/.git") "rev-parse" "HEAD"]]]
        (is (not (str/includes? (str (:err (run argv r {:guarded? true :secrets? true}))) "is an option nido")) (str argv))))))

(deftest what-a-guarded-call-writes-through-no-link-swapped-in-after-the-look
  (let [src (git-repo!)
        cloned (fn [] (let [r (str *root* "/repo-" (random-uuid))]
                        (run ["git" "clone" "-q" src r] *root*)
                        r))]
    (testing "a fetch writes no FETCH_HEAD"
      (let [r (cloned) out (volatile! nil)
            _ (run ["git" "commit" "-q" "--allow-empty" "-m" "more"] src)
            res (run ["git" "-c" "protocol.file.allow=always" "fetch" "-q" "origin"] r
                     {:guarded? true :secrets? true :meanwhile (fn [_] (vreset! out (linked-out! (str r "/.git/FETCH_HEAD"))))})]
        (is (zero? (:exit res)) (:err res))
        (is (= (:out (run ["git" "rev-parse" "main"] src)) (:out (run ["git" "rev-parse" "origin/main"] r))) "and still fetches")
        (is (= (str kept-secret "\n") (slurp @out)))))
    (testing "status writes no index"
      (let [r (cloned) index (str r "/.git/index") out (str *root* "/index-out")
            stale! (fn [] (fs/set-last-modified-time (str r "/a.t") (java.time.Instant/ofEpochSecond (+ 1000000000 (rand-int 1000000)))))
            put!  (fn [_] (when-not (fs/sym-link? index) (fs/move index out) (fs/create-sym-link index out)) (stale!))
            held  (fn [] (vec (fs/read-all-bytes out)))]
        (put! nil)
        (fs/delete index)
        (fs/copy out index)
        (fs/delete out)
        (let [was (vec (fs/read-all-bytes index))]
          (plain ["git" "status" "--porcelain"] r {:secrets? true :meanwhile put!})
          (is (= was (held)))
          (testing "which it does write where nothing keeps it from that"
            (stale!)
            (run ["git" "status" "--porcelain"] r)
            (is (not= was (held)))))))))

(deftest beside-the-credentials-git-prints-no-file-s-content
  (let [r (git-repo!)]
    (spit (str r "/a.t") "two\n")
    (doseq [argv [["git" "diff"] ["git" "diff" "HEAD"] ["git" "diff" "--stat" "-p"] ["git" "diff" "--name-only" "-p"] ["git" "diff-files" "-p"]
                  ["git" "diff-index" "-p" "HEAD"] ["git" "diff-index" "HEAD"] ["git" "diff" "--no-index" "a" "b"] ["git" "diff" "--" "--quiet"]
                  ["git" "show" ":a.t"] ["git" "cat-file" "-p" ":a.t"] ["git" "status" "-v"] ["git" "status" "-svv"]]
            :let [res (run argv r {:guarded? true :secrets? true})]]
      (is (= -1 (:exit res)) (str argv))
      (is (str/includes? (:err res) "credentials") (:err res)))
    (testing "names, and whether there is a change, are answered"
      (is (= "a.t" (plain ["git" "diff" "--name-only"] r {:secrets? true})))
      (is (= "" (plain ["git" "diff" "--name-only" "-z" "--diff-filter=U"] r {:secrets? true})))
      (is (= "M a.t" (plain ["git" "status" "--porcelain"] r {:secrets? true})))
      (is (= 1 (:exit (run ["git" "diff" "--quiet" "HEAD"] r {:guarded? true :secrets? true}))))
      (is (= "" (plain ["git" "diff" "--cached" "--quiet" "HEAD"] r {:secrets? true})))
      (is (= 1 (:exit (run ["git" "diff-files" "--quiet"] r {:guarded? true :secrets? true})))))
    (is (str/includes? (plain ["git" "diff" "HEAD"] r) "+two") "elsewhere it is printed")))

(deftest beside-the-credentials-a-repository-names-no-other-work-tree
  (let [r (git-repo!) other (str *root* "/control-" (random-uuid)) up (str *root*)]
    (fs/create-dirs other)
    (spit (str other "/secret") "x")
    (doseq [[what to] {"one the call is made outside of" other "one the call is made inside of" up}
            :let [_ (cfg! r "core.worktree" to)]
            argv (cond-> [["git" "status" "--porcelain"]] (= to up) (conj ["git" "rev-parse" "--show-toplevel"]))
            :let [res (run argv r {:guarded? true :secrets? true})]]
      (testing (str what argv)
        (is (= -1 (:exit res)))
        (is (str/includes? (str (:err res)) "core.worktree") (:err res))))
    (testing "its own, or the one the call names, is read"
      (cfg! r "core.worktree" "..")
      (plain ["git" "status"] r {:secrets? true})
      (cfg! r "core.worktree" up)
      (is (= "" (plain ["git" "--git-dir" (str r "/.git") "--work-tree" r "status" "--porcelain"] r {:secrets? true}))))))

(deftest jj-util-config-schema-is-classified
  ;; The keys whose name or description says that they hold a program or a command: a newer jj's fails this until someone reads it.
  (let [schema (json/parse-string (:out @(p/process ["jj" "util" "config-schema"] {:out :string :err :string :in ""})))
        keys-of (fn keys-of [path s]
                  (when (map? s)
                    (concat (when (seq path) [[(str/join "." path) (str (get s "description"))]])
                            (mapcat (fn [[k v]] (keys-of (conj path k) v)) (get s "properties"))
                            (keys-of (conj path "<x>") (get s "additionalProperties")))))
        all  (into {} (keys-of [] schema))
        says (set (for [[k d] all
                        :when (or (re-find #"(?i)(^|[.-])(program|command|executable-path|pager|editor|diff-formatter|backend|aliases\.<x>)$" k)
                                  (re-find #"(?i)\b(program|executable|command to run|used to execute)\b" d))]
                    k))
        harmless {"revset-aliases.<x>" "revset text" "template-aliases.<x>" "template text" "fileset-aliases.<x>" "fileset text"
                  "working-copy.exec-bit-change" "whether a file's own bit is recorded"
                  "--when.commands" "names the subcommands a table applies to"
                  "aliases" "the table" "run" "the table of `jj run`, which nido never calls"}
        placed (into (set (map first @#'guard/jj-fixed)) (concat (keys guard/jj-unreachable-programs) (keys harmless)))]
    (is (< 100 (count all)) "jj documents its configuration")
    (is (empty? (sort (remove placed says))) "keys jj documents that the guard has not placed")
    (is (every? all (concat (keys guard/jj-unreachable-programs) (map first @#'guard/jj-fixed))) "each placed key is one jj documents")
    (is (every? (comp not str/blank?) (vals guard/jj-unreachable-programs)))))

(deftest jj-given-no-command-runs-none-of-the-repository-s
  (let [r (str *root* "/repo-" (random-uuid))]
    (run ["jj" "git" "init" r] *root*)
    (run ["jj" "config" "set" "--repo" "ui.default-command" (str "[\"util\",\"exec\",\"--\",\"touch\",\"" (marker "jj") "\"]")] r)
    (doseq [argv [["jj"] ["jj" "--no-pager"] ["jj" "-R" r] ["jj" "--color" "never" "--config" "ui.default-command=\"version\""]]]
      (is (str/includes? (str (:err (run argv r {:guarded? true}))) "names no subcommand") (str argv))
      (is (not (fs/exists? (marker "jj")))))
    (is (zero? (:exit (run ["jj" "--version"] r {:guarded? true}))))
    (run ["jj"] r)
    (is (fs/exists? (marker "jj")) "which it runs unguarded")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no jj command" (jj/jj! r)))))

(deftest jj-works-on-its-store-through-the-same
  (doseq [colocated? [true false]]
    (let [src (git-repo!) r (str *root* "/jj-" colocated?) ws (str r "-ws")]
      (run (into ["jj" "git" "init" (if colocated? "--colocate" "--no-colocate")] [r]) *root*)
      (run ["jj" "git" "remote" "add" "origin" (str "file://" src)] r)
      (binding [*signer* "cat > /dev/null\necho '-----BEGIN SSH SIGNATURE-----'\necho '-----END SSH SIGNATURE-----'\n"]
        (let [store (str/trim (:out (run ["jj" "git" "root"] r)))
              jj    (fn [dir & args] (plain (into ["jj"] args) dir))]
          (run ["git" "--git-dir" store "pack-refs" "--all"] *root*)
          (is (re-find #"not allowed" (:err (run ["jj" "git" "fetch"] r {:guarded? true}))) "the git it runs is the guarded one")
          (run ["jj" "git" "fetch"] r)
          (jj r "status")
          (is (str/includes? (jj r "git" "remote" "list") src))
          (is (str/includes? (jj r "log" "--no-graph" "-r" "main@origin" "-T" "commit_id") (str/trim (:out (run ["git" "rev-parse" "main"] src)))))
          (is (= [0 nil] ((juxt :exit :left) (run ["jj" "bookmark" "create" "b" "-r" "main@origin"] r {:guarded? true}))))
          (is (= [0 nil] ((juxt :exit :left) (run ["jj" "workspace" "add" ws] r {:guarded? true}))))
          (is (zero? (:exit (run ["jj" "status"] ws))) "a workspace made so is one")
          (is (str/includes? (:out (run ["git" "--git-dir" store "for-each-ref"] *root*)) "refs/")))))))
