(ns nido.session.container
  "A session in nido's runtime: one long-lived container, `nido-<c>-<p>-<s>`, from its project's
   session image, on the clutch's network as `<s>.<p>`, with the clutch's volumes at their fixed
   paths — the code volume holds its worktree, the home volume its session home, the cache and
   claude volumes what every container of the clutch shares — running its project's `:session`
   services under its own supervision.

   The session image is the project's `:image`: a Dockerfile (in the project's nido config
   directory) built FROM the release the clutch runs (`--build-arg BASE=…`) and tagged for its
   Dockerfile and that release, so a Job in it — a unit's turn — finds nido's own source and
   toolchain as in every container of the clutch; an image name taken as it is; or, undeclared,
   the release image itself.

   Its services are started by a script nido writes into the session's state directory on the
   home volume: it touches `<state>/alive` every fifteen seconds — what every container of the
   clutch reads the session running by — waits for the session's setup to be done, then runs each
   `:session` service's command in the worktree, again whenever it exits, its output to
   `<state>/logs/<name>.log`. The container's init reaps them; the runtime never restarts the
   container itself, so after a reboot a session is a stopped container, which `session:revive`
   starts under the fleet's budget. An
   `:eval` service is a form nido sends to another session service's nREPL once that answers, and
   again whenever an up finds it unhealthy.

   A Job working in the session's worktree runs in the session's image and on the same network,
   so a unit's turn reaches the session's REPL by name and never execs into this container
   (`nido.platform.enclosure.container/image-for`, which reads it from the session's container).

   Every runtime command is made through the bounded call its caller hands it: the core's,
   through nido's gate. A project service's `:refresh` steps are no runtime command of its own:
   each runs as a :service-refresh Job through the job port, accounted and capped as every Job.
   What a session reaches of its services — its REPL, its app, every export — is recorded in its
   state directory at each up (`services-record`), for its briefings.

   HIDES the container's name, labels, mounts and argv, the session image's build, the supervising
   script and how an `:eval` service is evaluated."
  (:require [babashka.fs :as fs]
            [bencode.core :as bencode]
            [clojure.edn]
            [clojure.string :as str]
            [nido.platform.admission :as admission]
            [nido.platform.chat :as chat]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.core :as core]
            [nido.platform.docker-gate :as gate]
            [nido.platform.enclosure.container :as container]
            [nido.platform.heartbeat :as heartbeat]
            [nido.platform.host :as host]
            [nido.platform.lock :as lock]
            [nido.platform.runtime :as runtime]
            [nido.platform.sealed :as sealed]
            [nido.platform.secrets :as secrets]
            [nido.platform.vcs-guard :as vcs-guard]
            [nido.session.declared :as declared]
            [nido.session.service-job :as service-job]
            [nido.session.state :as state]))

;; ── names and argv, pure ─────────────────────────────────────────────────────

(defn- hash8 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 8)))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  session-part
  "Session `session`'s name as a container name's and a DNS label's part, one name to one part: the
   name itself where it is already one — [a-z0-9-], starting with a letter or digit, at most 30
   characters — else every other character a dash, cut to 30, then `-` and eight hex digits of the
   name's SHA-256. So `explore/x` and `explore-x` are two containers, and a long name stays a host
   name. Pure."
  [session]
  (let [s (str session)]
    (if (re-matches #"[a-z0-9][a-z0-9-]{0,29}" s)
      s
      (let [cut (-> (str/lower-case s) (str/replace #"[^a-z0-9-]+" "-") (str/replace #"^-+|-+$" ""))]
        (str (subs cut 0 (min 30 (count cut))) (when (seq cut) "-") (hash8 s))))))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :string]}
  container-name
  "The name of session `session` of project `project`'s container in clutch `clutch`: at most 63
   characters, a longer one cut and ended in a hash of the whole, so the container's hostname is its
   name — what a process in it records as its host is what the runtime finds it by."
  [clutch project session]
  (let [n (str "nido-" clutch "-" project "-" (session-part session))]
    (if (<= (count n) 63) n (str (subs n 0 54) "-" (hash8 n)))))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  host-of
  "The name session `session` of project `project` answers to on its clutch's network, and the
   first part of the host name the dashboard serves its app under (`<s>.<p>.localhost`)."
  [project session]
  (str (session-part session) "." project))

(def ^:private passed-env
  "The clutch's settings a session's container runs with, by value, from the process that starts
   it: none of them a secret."
  ["NIDO_HOME" "NIDO_MACHINE" "NIDO_CLUTCH" "NIDO_RUNTIME_VOLUMES" "NIDO_CONTAINER_IMAGE" "NIDO_RELEASE"
   "NIDO_PORT"
   ;; the zone the clutch runs in: a session's JVMs and tests read the day by it
   "TZ"])

(def ^{:malli/schema [:vector :string]} credential-names
  "The credentials a session's container is given by name — its value the starting process's own,
   never written into an argv: the clutch's Claude token (the token manager's current account),
   its GitHub token (the git credential helper's, and `gh`'s as GH_TOKEN) and its Notion token
   (the `notion` CLI's and a project's `bb notion:*`). A session never mounts the clutch's secrets.
   With them goes the name its commits are made under (`vcs-guard/identity-vars`).
   The Claude token is the one at the container's start: an agent started later in it asks the
   core for the current one (`claude-token`)."
  (into ["CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "GH_TOKEN" "NOTION_TOKEN"] vcs-guard/identity-vars))

(def ^:private session-oom-score
  "The kernel's out-of-memory rank of a session's container: after every Job, before nido's own
   services [CLAUDE.md, where an out-of-memory kill lands]."
  200)

(def ^:private session-cgroup-parent
  "The cgroup the runtime places every session's container under, which Metrology reads as one
   unit: a slice both of Docker's cgroup drivers take."
  "nido-sessions.slice")

(defn- clutch-env
  "The clutch's settings, by value, as this process has them (`passed-env`)."
  []
  (into {} (keep (fn [k] (when-let [v (not-empty (System/getenv k))] [k v]))) passed-env))

(defn- volume-mount [src dst & [subpath]]
  (str "type=volume,src=" src ",dst=" dst (when subpath (str ",volume-subpath=" subpath))))

(defn- clutch-mounts
  "A HOME of its own on tmpfs owned by `user`, whose .claude, .codex and .m2 are the clutch's, the
   clutch's `volumes` at their fixed paths, and the runtime's cgroup tree read-only — as every
   container of the clutch has them."
  [user volumes]
  (let [[uid gid] (some-> user (str/split #":"))]
    (into
     ["--tmpfs" (str "/nido/user:" (when (and uid gid) (str "uid=" uid ",gid=" gid ",")) "mode=0755,exec")
     "--mount" (volume-mount (:machine volumes) "/nido/machine")
     "--mount" (volume-mount (:code volumes) "/nido/code")
     "--mount" (volume-mount (:cache volumes) "/nido/cache")
     "--mount" (volume-mount (:claude volumes) "/nido/user/.claude" "claude")
     "--mount" (volume-mount (:claude volumes) "/nido/user/.codex" "codex")
     "--mount" (volume-mount (:cache volumes) "/nido/user/.m2" "m2")]
     ;; the runtime's cgroup tree, read-only: admission in a session reads the runtime's pressure
     host/runtime-cgroup-mount)))

(defn- env-args [env]
  (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort (assoc env "HOME" "/nido/user"))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :string]]}
  run-argv
  "The runtime argv that starts the container of `s` ({:clutch :project :session :worktree :user
   :volumes :image :env :memory :script :cli}): detached with an init, never restarted by the
   runtime, named and hostnamed for the session (`container-name`), on the clutch's network under its host name, labelled for
   the clutch (nido.clutch, nido.role=session, nido.session=<p>/<s>), as the clutch's user with a
   HOME of its own on tmpfs whose .claude, .codex and .m2 are the clutch's, the clutch's volumes at
   their fixed paths, its signer with the environment jj and git sign what is committed there under
   (`vcs-guard/signing-env`), `env` by value, the `credential-names` by name, capped at `memory` where given, at the session's
   out-of-memory rank, working in the worktree, running `sh script`. Pure."
  [{:keys [clutch project session worktree user volumes image env memory script cli]}]
  (let [n (container-name clutch project session)]
    (-> [(or cli "docker") "run" "-d" "--init" "--name" n "--hostname" n
         "--network" (str "nido-" clutch) "--network-alias" (host-of project session)
         ;; never restarted by the runtime: its services are supervised inside it, and a reboot
         ;; leaves it stopped, for `session:revive` to start under the fleet's budget
         "--restart" "no"
         "--label" (str "nido.clutch=" clutch) "--label" "nido.role=session"
         "--label" (str "nido.session=" project "/" session)]
        (into (when user ["-u" user]))
        (into (clutch-mounts user volumes))
        (into (vcs-guard/signer-mount clutch))
        ;; the signing settings after the session's own: no variable of a project's turns them off
        (into (env-args (merge env vcs-guard/signing-env)))
        (into (mapcat (fn [k] ["-e" k]) credential-names))
        ;; the clutch's CI gate: a session is where brian's `bb ci` / ci/checks.sh run, so it
        ;; reaches a Docker API of its own there — only ci-* containers, binds under /nido/code
        ;; its CI scope is its worktree (its -w), and its temporary directory that worktree's own;
        ;; NIDO_CI_IMAGE is what a CI Job there is told too
        (into (let [{:keys [network docker-host tmpdir]} (container/ci-of clutch worktree)]
                ["--network" network "-e" (str "DOCKER_HOST=" docker-host) "-e" (str "TMPDIR=" tmpdir)
                 "-e" (str "NIDO_CI_IMAGE=" image)]))
        (into (when memory ["--memory" (str memory) "--memory-swap" (str memory)]))
        ;; no program gives it another user: CI's root can leave a setuid one in its worktree
        (into ["--security-opt" "no-new-privileges"
               "--oom-score-adj" (str session-oom-score) "--cgroup-parent" session-cgroup-parent
               "-w" worktree image "sh" script]))))

(def ^:private token-retry-ms
  "How long after a first try that said nothing the current token is asked for again."
  1000)

(defn- known-token
  "The newest Claude token known here, or nil: the last one the shell this was called from learnt
   (nido-shellrc exports each), else the one the container was given when it started."
  []
  (not-empty (System/getenv "CLAUDE_CODE_OAUTH_TOKEN")))

(defn- current-account
  "The account a call now would go to, as `accounts/for-call` answers, {} where there is none; or
   {:why} where that could not be learnt."
  []
  (try
    (if (container/delegated?)
      (let [r (service-job/claude-token)]
        (cond (or (nil? r) (:unread r) (:unavailable r)) {:why (or (:refused r) (:why r) "the core did not answer")}
              :else (select-keys r [:account :token])))
      (or (accounts/for-call (System/currentTimeMillis)) {}))
    (catch Exception e {:why (or (ex-message e) (str e))})))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  claude-token
  "The Claude token an agent started now in this container runs under: the token of the account
   a call now would go to (`accounts/for-call`) — asked of the core, which reads the clutch's
   secrets, over core.sock with this container's own token where this process reaches no runtime
   itself (a session's container, a Job's); read directly where it reaches the secrets — else the
   newest one known here (`known-token`). So a session that outlives a `token:use` or a
   spent account starts its next agent on the account in use now, not the one it was created
   with (r2-sessions 8). One that could not be learnt is asked for once more, and then the newest
   known is answered and stderr says so: it may be of an account the person has moved off."
  []
  (let [{:keys [token why]} (let [r (current-account)]
                              (if (:why r) (do (Thread/sleep (long token-retry-ms)) (current-account)) r))]
    (when why
      (binding [*out* *err*]
        (println (str "nido: the Claude account in use now could not be read (" why "): "
                      (if (known-token) "going on with the newest token known here, perhaps another account's"
                                         "there is none")))
        (flush)))
    (or (not-empty (str token)) (known-token))))

(defn- sq
  "`s` quoted for a POSIX shell."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :any]] :string]}
  service-script
  "The script that runs session service `s` once: its `:env` exported, rendered under `vars`, then
   its `:command` — a string run by the shell, or an argv — in place of the shell. Pure."
  [s vars]
  (let [cmd (declared/render-all (:command s) vars)]
    (str "# nido: session service " (name (:name s)) "\n"
         (apply str (for [[k v] (sort-by (comp str key) (:env s))]
                      (str "export " (name k) "=" (sq (declared/render (str v) vars)) "\n")))
         (if (string? cmd) (str "exec " cmd "\n") (str "exec " (str/join " " (map sq cmd)) "\n")))))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :string]}
  supervise-script
  "The script a session's container runs: it waits for the session's setup to be done (`flag`),
   then runs each `:session` service with a `:command` of `decl` in the worktree from its script in
   `state-dir`, again three seconds after it exits, its output appended to
   `<state-dir>/logs/<name>.log`; and then holds the container. Every fifteen seconds it touches
   `<state-dir>/alive` and writes its container's memory peak to `<state-dir>/memory-peak`. Pure."
  [decl state-dir worktree]
  (let [logs (str state-dir "/logs")
        procs (filter :command (declared/of-scope decl :session))]
    (str "#!/bin/sh\n# nido: a session's services, supervised\n"
         "mkdir -p " (sq logs) "\n"
         ;; the temporary directory the CI gate binds from for this worktree (TMPDIR)
         "[ -n \"$TMPDIR\" ] && mkdir -p \"$TMPDIR\"\n"
         ;; its heartbeat: what every container of the clutch reads it running by
         ;; (`nido.session.state/container-alive?`), with no runtime to ask; and beside it the
         ;; container's memory peak since it started, its own cgroup's, which the :session-start
         ;; bench reads a bring-up's peak from (`nido.bench.memory`)
         "( while :; do touch " (sq (heartbeat/file state-dir)) "; "
         "cat /sys/fs/cgroup/memory.peak > " (sq (str state-dir "/memory-peak.tmp")) " 2>/dev/null"
         " && mv " (sq (str state-dir "/memory-peak.tmp")) " " (sq (str state-dir "/memory-peak")) "; "
         "sleep " heartbeat/beat-s "; done ) &\n"
         "while [ ! -f " (sq (str state-dir "/setup-done")) " ]; do sleep 1; done\n"
         "cd " (sq worktree) " || exit 1\n"
         "svc() { while :; do echo \"nido: $1 starting $(date -u +%FT%TZ)\"; sh \"$2\"; "
         "echo \"nido: $1 exited $? — again in 3s\"; sleep 3; done >> \"$3\" 2>&1; }\n"
         (apply str (for [s procs :let [n (name (:name s))]]
                      (str "svc " (sq n) " " (sq (str state-dir "/svc-" n ".sh")) " "
                           (sq (str logs "/" n ".log")) " &\n")))
         "while :; do sleep 3600; done\n")))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  route-service
  "The session service of `decl` whose port the dashboard serves as the session's app: the one
   marked `:route true`, else the one named :app; nil for none. Pure."
  [decl]
  (let [ss (declared/of-scope decl :session)]
    (or (first (filter :route ss)) (first (filter #(= :app (keyword (name (:name %)))) ss)))))

;; ── the session image ───────────────────────────────────────────────────────

(defn- ok? [r] (= 0 (:exit r)))

(defn- why [what r]
  (str what ": " (cond (:timed-out r) "it did not end within its deadline"
                       (:not-started r) (:message r)
                       :else (str "exit " (:exit r) " " (str/trim (str (:err r) " " (:out r)))))))

(defn- must! [call argv & [ms env]]
  (let [r (call argv (cond-> {:timeout-ms (or ms 120000)} env (assoc :env env)))]
    (when-not (ok? r) (throw (ex-info (why (str/join " " (take 4 argv)) r) {:argv argv})))
    r))

(defn- sha12 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 12)))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :string]}
  image-tag
  "The tag of project `project`'s session image built from Dockerfile text `dockerfile` FROM
   release image `release`: named for the project, versioned by both. Pure."
  [project dockerfile release]
  (str "nido-session-" project ":" (sha12 (str dockerfile "\n" release))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] :string]}
  session-image!
  "The image session containers of `ctx`'s project ({:project :config-dir :release-image :cli
   :log}) run, made ready: `decl`'s `:image` — {:dockerfile path [:context dir]}, both relative to
   the project's config directory, built FROM the release where it is not built yet; or an image
   name, pulled where missing — else the release image. Answered as the content id it names now
   (`runtime/image-id`, `sha256:<id>`), as nido runs every image of its own: a
   session's container holds the clutch's credentials, so no retag of its tag (a CI build) may
   change what it runs (decision 2). A build runs inside `ctx`'s `:in-turn`, a function of it, where
   one is given: how a caller the machine has not admitted waits for that build's memory
   (`refresh!`), one built meanwhile being taken instead."
  [call {:keys [project config-dir release-image cli log in-turn] :or {log (fn [_]) in-turn #(%)}} decl]
  (let [img (:image decl)
        docker (or cli "docker")
        ;; by its content id, tagging nothing: a session's up runs in a verb container, which the
        ;; clutch gate lets put no anchor (nido-pin:<id>) on an image (`runtime/image-id`)
        pin (fn [i] (or (runtime/image-id call i)
                        (throw (ex-info (str "the session image " i " is not in the runtime") {:image i}))))]
    (pin
     (cond
      (nil? img) release-image
      ;; a reference resolved once, at the first up that uses it, and recorded (r4-core 6)
      (string? img) (declared/resolve-image!
                     call {:cli cli}
                     #(when-not (ok? (call [docker "image" "inspect" img] {:timeout-ms 60000}))
                        (must! call [docker "pull" "-q" img] 1800000))
                     img false)
      :else
      (let [df  (str (fs/path config-dir (:dockerfile img)))
            ;; a Job can write the home too: a link there would have the build read, and say, another
            ;; file's text
            txt (or (sealed/read-text df) (throw (ex-info (str "no session Dockerfile at " df) {:dockerfile df})))
            tag (image-tag project txt release-image)]
        ;; built once, FROM the release's content id by the classic builder, and run by the id the
        ;; build reported, recorded where no Job, session or CI writes (`runtime/record-image!`):
        ;; its tag only names it, since a BuildKit build may move any tag (r4-core 5)
        (or (runtime/recorded-image call tag)
            (in-turn
             #(or (runtime/recorded-image call tag)
                  (let [_   (log (str "building the session image " tag " from " df))
                        tmp (when-not (:context img) (str (fs/create-temp-dir {:prefix "nido-session-image-"})))
                        context (if tmp tmp (str (fs/path config-dir (:context img))))]
                    (try
                      (runtime/record-image!
                       tag (runtime/classic-build! call {:dockerfile df :context context :base release-image :tag tag}))
                      (finally (when tmp (fs/delete-tree tmp)))))))))))))

;; ── an :eval service, over nREPL ────────────────────────────────────────────

(defn- text [v] (if (bytes? v) (String. ^bytes v "UTF-8") (str v)))

(defn ^{:malli/schema [:=> [:cat :string :int :string :int] :map]}
  nrepl-eval!
  "Evaluate `form` on the nREPL at `host`:`port` within `ms`: {:out :value :err}, :err carrying
   the exception an eval threw; throws where it cannot be reached or does not answer in time."
  [host port form ms]
  (with-open [s (doto (java.net.Socket.) (.connect (java.net.InetSocketAddress. ^String host (int port)) 5000)
                  (.setSoTimeout (int ms)))]
    (let [out (java.io.BufferedOutputStream. (.getOutputStream s))
          in  (java.io.PushbackInputStream. (.getInputStream s))]
      (bencode/write-bencode out {"op" "eval" "code" form "id" "nido-eval"})
      (.flush out)
      (loop [acc {:out "" :value nil :err ""}]
        (let [m (bencode/read-bencode in)
              acc (cond-> acc
                    (get m "out")   (update :out str (text (get m "out")))
                    (get m "value") (assoc :value (text (get m "value")))
                    (get m "err")   (update :err str (text (get m "err")))
                    (get m "ex")    (update :err str " " (text (get m "ex"))))]
          (if (some #(= "done" (text %)) (get m "status")) acc (recur acc)))))))

;; ── what a session's container was made with ─────────────────────────────────

(def ^{:malli/schema [:vector :string]} kept-credentials
  "The clutch's credentials a session's container is given at its start and keeps as they were then
   (`credential-names`), by the service each is stored under. The Claude token is none: an agent
   started later asks for the current one (`claude-token`)."
  ["nido-committer" "nido-github" "nido-notion"])

(def ^:private made-with-file "made-with.edn")

(def ^:private handover-s
  "The most seconds between the core reading the credentials it hands a verb's container and that
   container's process starting: the bound on the call that starts it, and as much again."
  120)

(defn- credentials-read-at
  "An instant no later than the reading of the credentials this process hands a session's container:
   the core reads them before it starts the verb's container this runs in
   (`nido.platform.runtime/start-session-verb!`). Early by up to `handover-s`, so a credential stored
   meanwhile reads as newer than the container, never as in it."
  []
  (.minusSeconds ^java.time.Instant
                 (or (.orElse (.startInstant (.info (java.lang.ProcessHandle/current))) nil) (java.time.Instant/now))
                 handover-s))

(defn- note-made-with!
  "Record in `state-dir` what the session's container was just made with: its credentials as of
   when, and its `memory` cap."
  [state-dir memory]
  (spit (str (fs/path state-dir made-with-file))
        (pr-str {:credentials-at (str (credentials-read-at)) :memory (some-> memory str)})))

(defn- made-with [state-dir]
  (let [m (try (clojure.edn/read-string (slurp (str (fs/path state-dir made-with-file)))) (catch Exception _ nil))]
    (when (map? m) m)))

(defn- newer-credentials
  "The `kept-credentials` stored or removed since the container of the session at `state-dir` was made
   (`secrets/changed-at`); every one ever stored where it records no time."
  [state-dir]
  (let [at (try (.toEpochMilli (java.time.Instant/parse (str (:credentials-at (made-with state-dir))))) (catch Exception _ nil))]
    (vec (for [svc kept-credentials
               :let [changed (secrets/changed-at svc)]
               :when (and changed (or (nil? at) (> changed at)))]
           svc))))

(defn- outdated
  "What the container of the session at `state-dir` was made with that is no longer what one made now
   would be, by name: each newer credential, and its memory cap where `memory` is another."
  [state-dir memory]
  (cond-> (newer-credentials state-dir)
    (not= (some-> memory str) (:memory (made-with state-dir))) (conj "its memory cap")))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  running-before
  "The running sessions of the clutch, each `<project>/<session>`, whose container was made before
   credential `service` was last stored or removed, and so still has it as it was; [] for a
   credential no session's container keeps."
  [service]
  (if-not (some #{service} kept-credentials)
    []
    (->> (vals (state/read-registry))
         (filter state/container-alive?)
         (filter (fn [{:keys [project-name session-name]}]
                   (some #{service} (newer-credentials (state/instance-state-dir (state/session-key project-name session-name))))))
         (map #(str (:project-name %) "/" (:session-name %)))
         sort vec)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  running-before-note
  "What a verb that just stored credential `service` tells the person of the sessions that still have
   the old one (`running-before`), or nil where none does."
  [service]
  (when-let [ss (seq (running-before service))]
    (str "Still running with the old " service ": " (str/join ", " ss)
         ". Each takes the new one when you bring it down and up again (nido session:down :project <project> <session>, then nido session:up with the same).")))

;; ── a session's container ────────────────────────────────────────────────────

(defn- none?
  "Whether the runtime answered, in its own words, which the clutch's gate passes on, that it holds
   no such container. A gate's refusal, or its word that it could not read one, is no such answer."
  [r]
  (boolean (and (not (ok? r)) (not (:timed-out r))
                (re-find #"(?i)no such (container|object)" (str (:err r) " " (:out r))))))

(defn- state-of
  "\"<running> <image>\" of container `n`, or nil where the runtime holds none. Throws where it could
   not be read: read as none, a session that runs would be made anew over itself, and its container
   stopped once that failed."
  [call docker n]
  (let [r (call [docker "inspect" "--type" "container" "-f" "{{.State.Running}} {{.Config.Image}}" n]
                {:timeout-ms 60000})]
    (cond (ok? r) (str/trim (str (:out r)))
          (none? r) nil
          :else (throw (ex-info (why (str "inspecting " n) r) {:container n})))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string] :string] :boolean]}
  gone?
  "Whether the runtime ANSWERED that it holds no container `n`, read through `call` with the
   runtime's CLI `cli` (\"docker\" when nil). A call the runtime did not answer — its gate or daemon
   unreachable, a deadline — is not a container gone: whoever asks keeps what names it
   (r8-sessions N1)."
  [call cli n]
  (let [r (call [(or cli "docker") "inspect" "--type" "container" "-f" "{{.Id}}" n] {:timeout-ms 60000})]
    (none? r)))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string] :string] [:maybe :boolean]]}
  runs?
  "Whether session container `n` runs, as the runtime says through `call` with its CLI `cli`
   (\"docker\" when nil): false for one stopped or gone, nil where the runtime did not answer."
  [call cli n]
  (let [r (call [(or cli "docker") "inspect" "--type" "container" "-f" "{{.State.Running}}" n] {:timeout-ms 60000})]
    (cond (ok? r)   (= "true" (str/trim (str (:out r))))
          (none? r) false)))

(defn- write-scripts!
  "Write the session's supervising script and each command service's script into `state-dir`, and
   answer the supervising script's path. Where the session's container runs (`running?`), its
   supervisor already runs the script it started with and starts no service added since, so a
   supervising script naming other services than the running one's is not written: the up throws, naming the way out, rather than
   wait out the ready timeout of a service nothing starts (r4-sessions I10). A changed service
   script is written either way: its supervisor runs it at that service's next start."
  [decl vars state-dir worktree running?]
  (fs/create-dirs (fs/path state-dir "logs"))
  (doseq [s (filter :command (declared/of-scope decl :session))]
    (spit (str state-dir "/svc-" (name (:name s)) ".sh") (service-script s vars)))
  (let [f   (str state-dir "/supervise.sh")
        new (supervise-script decl state-dir worktree)
        old (when (fs/exists? f) (slurp f))
        ;; the services each script supervises, by the script each runs
        svcs (fn [txt] (set (re-seq #"/svc-[^/']+\.sh" (str txt))))]
    (if (and running? old (not= (svcs old) (svcs new)))
      (throw (ex-info (str "the session's container runs the session services it started with, and the "
                           "declaration's have changed since: bring the session down and up again to start them")
                      {:reason :session-services-changed}))
      (spit f new))
    f))

(defn- unsigned-note
  "What an up says of session container `n`, just made on `image`, where the image holds no signing
   program (`vcs-guard/sign-program`) — so nothing can be committed in it — or nil where it does or
   the runtime did not say."
  [call docker n image]
  (let [r (call (container/own-exec :asks docker n ["test" "-x" vcs-guard/sign-program] {:timeout-ms 60000}) {:timeout-ms 60000})]
    (when (= 1 (:exit r))
      (str n ": no commit can be made in it: every commit is signed by " vcs-guard/sign-program ", which " image
           " does not hold. A project's own image is built FROM nido's release: declare :image {:dockerfile …}"
           " whose Dockerfile starts with ARG BASE and FROM ${BASE}"))))

(defn- setup-steps
  "The setup steps of `decl` run in the session's container: `:command` shell steps, today's
   `{:type :shell}` included; a step of another type is not one the runtime runs."
  [decl]
  (filter #(and (:command %) (contains? #{nil :shell} (:type %))) (:setup decl)))

(defn- run-setup!
  "Run each setup step of `decl` in session container `n`; a `:required?` step that fails throws.
   Answers the names of the steps that failed without being required, which the next up runs
   again (`setup-incomplete`)."
  [call docker n user worktree decl log]
  (vec
   (for [{:keys [name command skip-if-exists] :as st} (setup-steps decl)
         :let [failed
               (if (and skip-if-exists (fs/exists? (fs/path worktree skip-if-exists)))
                 (do (log (str "setup " name ": skipped, " skip-if-exists " exists")) false)
                 (let [ms (or (:timeout-ms st) 1800000)
                       r  (call (container/own-exec :works docker n ["sh" "-c" command] {:user user :dir worktree})
                                {:timeout-ms ms :err :out})]
                   (log (str "setup " name ": " (if (ok? r) "done" (why "failed" r))))
                   (when (and (not (ok? r)) (:required? st))
                     (throw (ex-info (why (str "setup step " name) r) {:step name})))
                   (not (ok? r))))]
         :when failed]
     name)))

(defn- await-session-services!
  "Await each `:session` service of `decl` healthy on the session's container `n`, reached by its
   network alias `h` (`host-of`: a DNS name whatever the container name's length — a name over 63
   characters is no host name); an `:eval` service found unhealthy is evaluated on its nREPL
   first, then awaited. One that does not come up is reported with the end of its own log under
   `state-dir` — an `:eval` service's, which has none, with its nREPL's."
  [call docker n h decl vars state-dir log]
  (let [ss (declared/of-scope decl :session)
        by-name (into {} (map (juxt #(name (:name %)) identity)) ss)
        where {:cli docker}
        await! (fn [s ms]
                 (let [logged (if (:eval s) (name (get-in s [:eval :repl])) (name (:name s)))]
                   (declared/await-healthy! call where
                                            {:name (name (:name s)) :container n :host h :health (:health s) :port (:port s)
                                             :log-file (str (fs/path state-dir "logs" (str logged ".log")))}
                                            ms)))]
    (doseq [s ss :let [nm (name (:name s)) ms (or (:ready-timeout-ms s) 300000) t0 (System/currentTimeMillis)]]
      (if-let [{:keys [repl form]} (:eval s)]
        (when-not (declared/healthy? call where n h (:health s) (:port s))
          (let [r (by-name (name repl))
                _ (when-not r (throw (ex-info (str nm " evaluates on " repl ", which the declaration names no session service") {})))
                res (nrepl-eval! h (int (:port r)) (declared/render form vars) ms)]
            (log (str nm ": evaluated on " (name repl) " → " (or (:value res) "no value")
                      (when (seq (str/trim (str (:err res)))) (str " — " (str/trim (str (:err res)))))))
            ;; a form that threw answers no value: what it printed to *err* says why, and no wait
            ;; for a service it did not start would
            (when (nil? (:value res))
              (throw (ex-info (str nm " did not start: its form threw on " (name repl) ": "
                                   (str/join " / " (take 6 (remove str/blank? (str/split-lines (str (:err res)))))))
                              {:container n :service nm})))
            (await! s ms)))
        (await! s ms))
      (log (str nm ": healthy on " n (when (:port s) (str ":" (:port s)))
                " in " (- (System/currentTimeMillis) t0) " ms")))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  repl-service
  "The session service of `decl` that is the session's REPL: the one the routed service's `:eval`
   is sent to, else the one named :repl; nil for none. Pure."
  [decl]
  (let [ss (declared/of-scope decl :session)
        by-name #(first (filter (fn [s] (= (keyword (name %)) (keyword (name (:name s))))) ss))]
    (or (some-> (route-service decl) :eval :repl by-name) (by-name :repl))))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  app-url
  "Where a person's browser reaches session `session` of project `project`'s app: the dashboard
   serves it under `<s>.<p>.localhost`, on the port the clutch's dashboard is published on
   (NIDO_PORT)."
  [project session]
  (str "http://" (host-of project session) ".localhost"
       (some->> (not-empty (System/getenv "NIDO_PORT")) (str ":"))))

(defn- services-file
  "Where a session's services, as its latest up brought them up, are recorded: in its state
   directory `state-dir`, read by its briefings."
  [state-dir]
  (str (fs/path state-dir "services.edn")))

(defn ^{:malli/schema [:=> [:cat :map :string :string :string] :map]}
  services-record
  "What session `session` of project `project`, in container `n`, reaches of the services `decl`
   declares, for its briefings: its container, its REPL's host — the container's network alias
   (`host-of`), never its name, which past 63 characters is no host name — and port (`repl-service`), its
   app's URL where the dashboard serves one, and every export it reads, as
   `services.<name>.<export>` (`declared/session-exports`). Pure."
  [decl project session n]
  (let [repl (repl-service decl)
        h    (host-of project session)]
    (cond-> {:container n
             :exports (into (sorted-map) (declared/session-exports decl project session h))}
      (:port repl) (assoc :repl {:host h :port (:port repl)})
      (route-service decl) (assoc :app {:url (app-url project session)}))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  read-services
  "Session state directory `state-dir`'s services record (`services-record`), or nil where its
   session is not up."
  [state-dir]
  (let [f (services-file state-dir)]
    (when (fs/exists? f)
      (try (clojure.edn/read-string (slurp f)) (catch Exception _ nil)))))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  forget-services!
  "Remove session state directory `state-dir`'s services record (`services-record`): nothing of
   what it names is known to run."
  [state-dir]
  (fs/delete-if-exists (services-file state-dir)))

(defn- run-container!
  "Run session container argv `argv`, made one that may ask the core over core.sock — a session
   verb, a recovery restore run in it — by a token of its own handed by env
   (`container/asker-args`): its name alone in the argv, before the image."
  [call argv]
  (let [{a :argv env :env} (container/asker-args)
        i (.indexOf ^java.util.List argv "-w")]
    (must! call (if (neg? i) (into argv a) (vec (concat (subvec argv 0 i) a (subvec argv i)))) 120000 env)))

(declare down!)

(defn- own-id
  "The id of the container that is session `ctx`'s by its labels (`declared/own-container`), nil
   where there is none."
  [call {:keys [clutch project session cli]}]
  (declared/own-container call {:clutch clutch :cli cli} (container-name clutch project session)
                          "session" (str project "/" session)))

(defn- own-id-or-said
  "`own-id`, but where the name is another's: then the session has no container, which is said, and nil."
  [call {:keys [log] :or {log (fn [_])} :as ctx}]
  (try (own-id call ctx)
       (catch clojure.lang.ExceptionInfo e
         (if (:another (ex-data e))
           (do (log (str "warning: left alone: " (ex-message e))) nil)
           (throw e)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] [:sequential :map]] :any]}
  refuse-a-taken-name!
  "Throw, naming both, where session `ctx`'s container has the name of another's: a service its
   project's `decl` declares, running yet or not, or another session of the registry `entries`. Pure."
  [{:keys [clutch project session]} decl entries]
  (let [n (container-name clutch project session)]
    (when-let [whose (or (some #(when (= n (declared/container-name clutch project (name (:name %))))
                                  (str "service " project "/" (name (:name %))))
                               (declared/of-scope decl :project))
                         (some (fn [{:keys [container project-name session-name]}]
                                 (when (and (= n container) (not= [project session] [project-name session-name]))
                                   (str "session " project-name "/" session-name)))
                               entries))]
      (throw (ex-info (str "session " project "/" session " and " whose " would both be container " n
                           ": give the session another name")
                      {:reason :another-s-container :container n :another whose})))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :any]}
  stop-failed!
  "Stop session `ctx`'s container after the bring-up that made or started it failed, and keep it,
   so its log can still be read. One that could not be stopped is said, never thrown: the
   bring-up's own failure is what its caller hears."
  [call {:keys [log] :or {log (fn [_])} :as ctx}]
  (try (let [{:keys [container did]} (down! call ctx)]
         (log (str container ": " (name did) ", its bring-up failed")))
       (catch Exception e
         (log (str "warning: the container of a failed bring-up was left running: " (ex-message e))))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] :map]}
  up!
  "Bring session `ctx` names up in the runtime, idempotently: its project's services
   (`nido.session.declared/services-up!`), its copy of each (`provision!`), its config rendered
   into its worktree, its session image, its container started — made where missing, started again
   where stopped, left where it runs — its setup run in it on its first start and its services awaited
   healthy. A stopped container on another image, or made before a credential it was given was last
   stored or under another memory cap (`outdated`), is made again, and its setup run again in the new
   one: what outlives it is on the clutch's volumes — its worktree, its state, its home. A running one
   is left, and the log says what a down and an up would take. One that fails stops the container it
   made or started, kept with its log (`stop-failed!`), and leaves one that ran before alone. A session whose container's
   name is another's is refused before anything is made (`refuse-a-taken-name!`, `own-id`). `ctx` is {:clutch :project :session :worktree
   :state-dir :config-dir :release-image :user :volumes :cli :log}. Answers {:container :started?
   :host :image :vars :route}, :started? whether this made or started the container, :route {:host :port} of the service the dashboard serves, or nil."
  [call {:keys [clutch project session worktree state-dir user volumes cli memory log]
         :or {log (fn [_])} :as ctx} decl]
  (when-let [bad (seq (declared/built-in-kinds decl))]
    (throw (ex-info (str project "'s session.edn declares " (str/join ", " bad)
                         " in a built-in kind; in nido's runtime every service is declared with a :scope")
                    {:services (vec bad)})))
  (refuse-a-taken-name! ctx decl [])
  (own-id call ctx)
  (let [docker (or cli "docker")
        n      (container-name clutch project session)
        where  {:clutch clutch :project project :cli cli :log log}]
    (declared/services-up! call where decl)
    (doseq [s (declared/provision! call where decl session state-dir)]
      (log (str s ": " session "'s copy made")))
    (let [vars  (merge (declared/session-exports decl project session (host-of project session))
                       {"session.id" (declared/session-id session) "session.name" session
                        "session.worktree" worktree "project.name" project})
          _     (doseq [f (declared/write-config! decl vars worktree (str state-dir))] (log (str "wrote " f)))
          image (session-image! call ctx decl)
          st0   (state-of call docker n)
          script (write-scripts! decl vars state-dir worktree
                                 (boolean (and st0 (str/starts-with? st0 "true"))))
          memory (or memory (get-in decl [:session-container :memory]))
          argv  (run-argv {:clutch clutch :project project :session session :worktree worktree :user user
                           :volumes volumes :image image :script script :cli cli
                           :memory memory
                           :env (merge container/work-clojure-env (clutch-env))})
          st    (state-of call docker n)
          runs? (boolean (and st (str/starts-with? st "true")))
          old   (when st (outdated state-dir memory))
          ;; setup goes with the container it ran in: forgotten before the new one starts, whose
          ;; services wait for it
          make! (fn []
                  (fs/delete-if-exists (fs/path state-dir "setup-done"))
                  (run-container! call argv)
                  (note-made-with! state-dir memory)
                  (some-> (unsigned-note call docker n image) log))]
      (try
        (cond
          (nil? st) (do (make!) (log (str n ": started on " image)))
          runs?
          (do (log (if (str/ends-with? st (str " " image))
                     (str n ": running")
                     (str n ": running on " (subs st (inc (str/index-of st " "))) ", not " image
                          " — a down and an up takes the newer image")))
              (when (seq old)
                (log (str n ": changed since it was made: " (str/join ", " old) " — a down and an up takes "
                          (if (next old) "them" "it")))))
          (or (seq old) (not (str/ends-with? st (str " " image))))
          (do (some->> (own-id call ctx) (conj [docker "rm" "-f" "-v"]) (must! call)) (make!)
              (log (str n ": made again on " image (when (seq old) (str ", for " (str/join ", " old))))))
          ;; by its id: gone since it was looked at, its name may be another's by now
          :else (if-let [id (own-id call ctx)]
                  (do (must! call [docker "start" id]) (log (str n ": started again")))
                  (do (make!) (log (str n ": gone meanwhile, made again on " image)))))
        ;; Setup runs once — and again at every later up while a step that need not succeed
        ;; failed (a registry's transient refusal): `setup-incomplete` names them (r2-sessions 9).
        ;; Every step is idempotent, and a `:skip-if-exists` sentinel makes a done one cheap.
        (when (or (not (fs/exists? (fs/path state-dir "setup-done")))
                  (fs/exists? (fs/path state-dir "setup-incomplete")))
          (let [failed (run-setup! call docker n user worktree decl log)]
            (if (seq failed)
              (do (spit (str (fs/path state-dir "setup-incomplete")) (pr-str failed))
                  (log (str "setup: " (str/join ", " failed) " failed — the next up runs setup again")))
              (fs/delete-if-exists (fs/path state-dir "setup-incomplete")))
            (spit (str (fs/path state-dir "setup-done")) (str (java.time.Instant/now)))))
        (await-session-services! call docker n (host-of project session) decl vars state-dir log)
        (spit (services-file state-dir) (pr-str (services-record decl project session n)))
        (catch Throwable e
          (when-not runs? (stop-failed! call ctx))
          (throw e)))
      {:container n :started? (not runs?) :host (host-of project session) :image image :vars vars
       :route (when-let [r (route-service decl)] {:host (host-of project session) :port (:port r)})})))

(defn ^{:malli/schema [:=> [:cat fn? :map] [:map [:gone :int] [:why {:optional true} :string]]]}
  end-chats!
  "End the containers of the dashboard chats whose agents work in session `ctx`, whatever they do.
   A chat started while the session goes down may make its container after this looked: it then
   outlives the down, until nobody is connected to it or it is idle. Answers how many went, and :why where one may be
   left."
  [call {:keys [clutch project session cli]}]
  (chat/sweep! call (or cli "docker") clutch (str project "/" session)))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  down!
  "Stop session `ctx`'s container and keep it: its worktree, state and copies of its project's
   services stay. A container of that name that is another's is left, and the session has none. The dashboard's chats in it end first (`end-chats!`). Answers {:container :did},
   and :chats-left where one may be left: the container's stop does not wait on it."
  [call {:keys [clutch project session state-dir cli] :as ctx}]
  (let [n (container-name clutch project session)
        left (:why (end-chats! call ctx))
        id (own-id-or-said call ctx)
        r (when id (call [(or cli "docker") "stop" "-t" "30" id] {:timeout-ms 120000}))]
    (when state-dir
      (forget-services! state-dir)
      ;; read down at once, not a lease later
      (fs/delete-if-exists (heartbeat/file state-dir)))
    (cond-> (cond (ok? r) {:container n :did :stopped}
                  (or (nil? id) (none? r)) {:container n :did :absent}
                  :else (throw (ex-info (why (str "stopping " n) r) {})))
      left (assoc :chats-left left))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] :map]}
  destroy!
  "Remove session `ctx`'s container (one of its name that is another's is left) with the anonymous volumes its image declares, release its copy of each of its project's services and forget
   its image, and remove what its CI runs kept in the directory the CI gate gave its worktree alone
   (`gate/ci-tmpdir`), their logs and any checkout, with the locks no run holds; a run that was going
   is said. The dashboard's chats in it end first (`end-chats!`). Answers {:container :released},
   and :chats-left as `down!` does."
  [call {:keys [clutch project session worktree state-dir cli log] :or {log (fn [_])} :as ctx} decl]
  (let [n (container-name clutch project session)
        left (:why (end-chats! call ctx))
        id (own-id-or-said call ctx)
        r (when id (call [(or cli "docker") "rm" "-f" "-v" id] {:timeout-ms 120000}))]
    ;; one refused or not read may still run, on the copies released below
    (when-not (or (nil? id) (ok? r) (none? r))
      (throw (ex-info (why (str "removing " n) r) {})))
    (when state-dir
      (forget-services! state-dir)
      (fs/delete-if-exists (heartbeat/file state-dir)))
    (let [released (declared/release! call {:clutch clutch :project project :cli cli :log log} decl session state-dir)]
      (doseq [s released] (log (str s ": " session "'s copy released")))
      ;; what its CI kept beside the worktree, in the directory the CI gate gave it alone
      (when (and worktree (container/runtime?))
        (let [d (gate/ci-tmpdir "/nido/code" worktree)
              checkouts (container/ci-checkouts worktree)]
          (when (some val checkouts)
            (log (str "a CI run of " session " was going: the checkout it works in is removed with the session, and the run fails")))
          (if-let [why (container/remove-below! call (str (fs/parent d)) (str (fs/file-name d)))]
            (log (str "the session's CI files were left: " why))
            (doseq [[run held?] checkouts :when (not held?)] (lock/release! (container/checkout-lock run))))))
      (cond-> {:container n :released released} left (assoc :chats-left left)))))

(def ^:private refresh-step-ms (* 6 60 60 1000))


(defn- job-runner
  "The runner of a command as a Job of JobType `type` for `ctx`: its `:run-job`, else the job
   port's (`nido.session.service-job/command-runner`). Throws where neither is: a project's
   steps run only as Jobs."
  [ctx type]
  (or (:run-job ctx) (service-job/command-runner type)
      (throw (ex-info (str "no job port is bound: a project's " (name type) " steps run only as Jobs")
                      {:reason :no-job-port}))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map :string] [:vector :string]]}
  refresh!
  "Renew project service `svc`'s data by its declaration's `:refresh` steps, each a shell line run
   once as a :service-refresh Job — opened through the core, its Attempt a container of its own
   from the project's session image on the clutch's network, capped and accounted as every Job —
   working in the project's checkout `ctx` names (:project-dir), its output logged; the first that
   fails ends the refresh, throwing. A session image not built yet is built first, admitted as the
   session start that would else build it, and its room given back before a step asks for its own.
   A step reads `ctx`'s :vars besides the service's host and the
   project's name and checkout: {{refresh.dump}}, a dump the person named, empty for none. Answers
   the steps run."
  [call {:keys [project project-dir log vars] :or {log (fn [_])} :as ctx} decl svc]
  (let [s (or (first (filter #(= svc (name (:name %))) (declared/of-scope decl :project)))
              (throw (ex-info (str project " declares no project service " svc) {})))
        run   (job-runner ctx :service-refresh)
        ;; the session image, asked by its pinned anchor (nido's name, which no CI build may
        ;; tag) and run by the content id it names (`nido.platform.enclosure.container/asked-image`)
        in-turn #(admission/with-lease :session-start
                   {:on-wait (fn [why] (log (str "waiting to build the session image — " why)))} %)
        image (runtime/anchor-of (session-image! call (assoc ctx :in-turn in-turn) decl))
        vars  (merge {"refresh.dump" ""} vars
                     {"service.host" (declared/host-of project svc) "project.name" project "project.dir" project-dir})]
    (vec (for [step (:refresh s)
               :let [line (declared/render (if (string? step) step (:run step)) vars)
                     _ (log (str svc " refresh: " line))
                     r (run ["sh" "-c" (str "cd " (sq project-dir) " && " line)]
                            {:dir project-dir :env (clutch-env) :timeout-ms refresh-step-ms
                             :caps (cond-> {} image (assoc :image image))})]]
           (do (doseq [l (take-last 40 (str/split-lines (str (:out r) (:err r))))] (log (str "  " l)))
               (if (ok? r) line (throw (ex-info (why (str svc " refresh step failed: " line) r) {:step line}))))))))
