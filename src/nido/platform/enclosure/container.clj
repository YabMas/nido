(ns nido.platform.enclosure.container
  "The container Enclosure driver: the one driver in nido's runtime (`NIDO_RUNTIME=1`, which the
   runtime image sets), where every :job Enclosure is a container of its own, the :operator
   Enclosure is the container the process already runs in, and a :session Enclosure — a Session's
   chat — is the processes that carry its id in a container that runs on past it: the one the
   process that made it runs in, which for `nido work` in `nido shell` is the session's container.

   A :session Enclosure's id names that container. Its members are the container's processes whose
   environment carries NIDO_ENCLOSURE=<id>, which the launcher sets on every process it starts in
   an Enclosure and every descendant inherits; they are read, and ended — SIGTERM, then SIGKILL past
   a ten-second grace — by a shell run in that container: here, where it is this process's own, and
   through `docker exec` otherwise. Ending one never stops its container: a Session's down stops its
   container, and with it every process left. It is not listed by `live`, which would take an exec
   into every container: its members are read by its id.

   A :job Enclosure is one container, named by its id and labelled nido.enclosure=<id>,
   nido.clutch=<clutch> and nido.attempt=<job>/<attempt>, started detached (`docker run -d
   --init`, no --rm) so it depends on no connection to the runtime: the launcher's wrapper inside it
   writes its exit into the Attempt's run directory on the home volume, and `exit-status` reads the
   runtime's record of it — kept, since the container is not removed until its outcome is
   recorded — where it wrote none. It mounts the clutch's named volumes explicitly — the home
   (the core's socket, the Attempt's run directory, the locks), the code, the cache — and a HOME of
   its own on tmpfs whose .claude and .codex are the claude volume's, so the Spend pass reads its
   agent's transcripts where it reads every other's, and whose .m2 is the cache volume's (bb fetches
   its dependencies into $HOME/.m2 whatever else is configured, so every Job shares one fetch). Its caps are --memory, --pids-limit and the
   Job class's --oom-score-adj, under the Jobs' --cgroup-parent; the kernel of the runtime enforces them and its membership is
   exact. Its environment is passed by name, the values read from the runtime CLI's own
   environment, so no value — a token — is written into an argv.

   The runtime it speaks to is DOCKER_HOST's — in the runtime, nido's own Docker gate — and which
   volumes and image a clutch's Jobs get is the environment's: NIDO_CLUTCH, NIDO_RUNTIME_VOLUMES
   (`machine=<volume>,code=…,claude=…,cache=…`, each defaulting to nido-machine — the runtime's
   one machine volume, every clutch's home under its homes/ — nido-<clutch>-code, nido-claude and
   nido-cache) and NIDO_CONTAINER_IMAGE (the release image the
   clutch runs).

   A process of the runtime that reaches no runtime API itself — a Job, the dashboard, the cli
   container: only the core and intake reach nido's gate — asks the core for every runtime command
   it would make for a Job's container (`delegated?`): its start, its members, its exit, its end
   and its removal go to `bb nido:runtime:job`, which hands them to the core over its socket, and
   the core makes them through its gate as it would for a Job of its own (`answer-delegated`),
   with its own image, volumes, clutch and user. So a Job opens Jobs, and the gate is reached by
   the core and intake alone.

   HIDES the container runtime's CLI, its labels, volumes, mounts and credentials. Every runtime
   command other than the run `wrap` builds is made through the bounded call its caller hands it;
   it starts nothing itself. Its public vars are `driver`, `runtime?`, `delegated?`, the pure
   `run-argv` and `answer-delegated`, the core's side of a delegated command."
  (:require [cheshire.core :as json]
            [clojure.edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.clutch :as clutch]
            [nido.platform.docker-gate :as gate]
            [nido.platform.host :as host]
            [nido.platform.lock :as lock]
            [nido.platform.secrets :as secrets]
            [nido.platform.vcs-guard :as vcs-guard])
  (:import [java.nio.file Files LinkOption Paths]
           [java.util.concurrent TimeUnit]
           [java.util.concurrent.locks ReentrantLock]))

(def ^:private capabilities
  {:enforcement :kernel :measures #{:mem-peak :cpu} :membership :exact})

(def ^:private job-id-pattern #"nido-ctr-[0-9a-f]{16}")
(def ^:private self-id-pattern #"nido-ctr-self-[A-Za-z0-9][A-Za-z0-9_.-]*")
(def ^:private session-id-pattern #"nido-ctr-session-[0-9a-f]{16}-([A-Za-z0-9][A-Za-z0-9_.-]*)")

(def ^:private label gate/enclosure-label)

(def ^:private call-ms 30000)

(def ^:private home-dir
  "The HOME every process in the runtime runs with: a Job's is a tmpfs of its own there."
  "/nido/user")

(def ^:private mount-points
  "Where each of a clutch's named volumes is mounted, the same in every container of the runtime,
   so a path recorded by one reads the same in every other."
  {:machine "/nido/machine" :code "/nido/code" :cache "/nido/cache"})

(def ^:private job-oom-score
  "The kernel's out-of-memory rank of a Job's container: killed first, before a session or a
   service of nido's [CLAUDE.md, where an out-of-memory kill lands]."
  900)

(def ^:private job-cgroup-parent
  "The cgroup the runtime places every Job's container under: a slice both of Docker's cgroup
   drivers take (systemd's nests it under nido.slice, cgroupfs at the root), which Metrology reads
   as one unit — a Job the kernel killed whole is gone before a pass reads it, its kill then in
   the slice's memory.events alone."
  "nido-jobs.slice")

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  runtime?
  "Whether this process runs in nido's runtime — the image sets NIDO_RUNTIME=1 — where every Job is a
   container and this process's own Enclosure is its container."
  []
  (= "1" (System/getenv "NIDO_RUNTIME")))

(defn- runtime []
  (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker"))

(def ^:private release-src
  "Where a release image holds nido's source, and so the bb.edn every container of it runs verbs
   from."
  "/opt/nido/src")

(def ^:private ci-gate-host
  "A DOCKER_HOST naming a clutch's CI gate (`ci-of`): CI's own Docker, which acts on ci-*
   containers only and so answers nothing of nido's."
  #"tcp://nido-.+-ci-gate:\d+/?")

(defn- reaches-runtime?
  "Whether this process reaches nido's runtime API itself: DOCKER_HOST names one (in the runtime,
   the gate the core and intake are given) other than a clutch's CI gate — a session's container
   and a CI Job have that one for CI's own docker calls, and ask the core for everything of nido's
   — or the runtime's socket is mounted here."
  ([] (reaches-runtime? (System/getenv "DOCKER_HOST") (.exists (io/file "/var/run/docker.sock"))))
  ([docker-host socket?]
   (boolean (or (and (not (str/blank? docker-host)) (not (re-matches ci-gate-host docker-host)))
                socket?))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  delegated?
  "Whether this process asks the core for every runtime command it would make for a Job's
   container: it runs in nido's runtime and reaches no runtime API itself — a Job, the dashboard,
   the cli container."
  []
  (and (runtime?) (not (reaches-runtime?))))

(defn- through-core
  "The argv that asks the core to make runtime command `verb` on `arg`: `bb nido:runtime:job`,
   which prints the core's answer as one EDN line."
  [verb arg]
  ["bb" "--config" (str release-src "/bb.edn") "nido:runtime:job" (name verb) (pr-str arg)])

(defn- ask-core
  "The core's answer to runtime command `verb` on `arg`, through the bounded call `call`: the last
   line `bb nido:runtime:job` printed, read as EDN; Unavailable where it printed none, or where the
   core refused to say — neither is ever a word on whether the container is there."
  [call verb arg]
  (let [res (call (through-core verb arg) {:timeout-ms 120000})
        line (last (remove str/blank? (str/split-lines (str (:out res)))))
        v (try (some-> line clojure.edn/read-string) (catch Exception _ nil))]
    (cond
      (:refused v) {:unavailable true :why (:refused v)}
      (map? v)     v
      :else
      {:unavailable true :why (str "the core did not answer " (name verb) ": "
                                   (or (:message res) (str/trim (str (:err res))) (str "exit " (:exit res))))})))

(defn- on-path? [cmd]
  (boolean (some #(.canExecute (io/file % cmd))
                 (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(defn- nonce []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16))

(def ^:private host-name
  (delay (or (System/getenv "HOSTNAME")
             (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil))
             "runtime")))

(defn- own-host
  "This container's name as an Enclosure id holds it: its hostname, every other byte written -."
  []
  (str/replace @host-name #"[^A-Za-z0-9_.-]" "-"))

(defn ^{:malli/schema [:=> [:cat] :string]}
  self-id
  "The id of this container's own Enclosure: what runs in it beside its command, in no Job's or
   session's Enclosure."
  []
  (str "nido-ctr-self-" (own-host)))

(defn- new-id [_owner class]
  (case class
    :operator (self-id)
    :session  (str "nido-ctr-session-" (nonce) "-" (own-host))
    (str "nido-ctr-" (nonce))))

(defn- past-id
  "The id of an :operator Enclosure started past its starter: processes of this container as its own
   Enclosure's are (`self?`), told from them by a nonce, so what ends its starter's leaves it."
  [_owner _class]
  (str (self-id) "." (nonce)))

(defn- self? [id] (boolean (re-matches self-id-pattern (str id))))

(defn- session-host
  "The container a :session Enclosure's members run in, by its id; nil for an id no :session
   Enclosure carries."
  [id]
  (second (re-matches session-id-pattern (str id))))

(defn- owns? [id]
  (boolean (or (re-matches job-id-pattern (str id)) (self? id) (session-host id))))

(defn- default-caps [class]
  (if (#{:operator :session} class) {} {:memory (* 12 1024 1024 1024) :tasks 4096}))

(defn- clutch-name []
  (or (not-empty (System/getenv "NIDO_CLUTCH"))
      (let [[tag c] (try (clutch/current) (catch Exception _ nil))]
        (when (= :clutch tag) (:name c)))
      "legacy"))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] [:map-of :keyword :string]]}
  volumes
  "The named volumes a clutch's containers mount, from `spec` — `machine=<volume>,code=…` as
   NIDO_RUNTIME_VOLUMES writes it — over the defaults for clutch `clutch`."
  [spec clutch]
  (merge {:machine "nido-machine" :code (str "nido-" clutch "-code")
          :claude "nido-claude" :cache "nido-cache"
          ;; mounted only by the core, intake, the dashboard and the cli — never a Job or a session
          :ctl (str "nido-" clutch "-ctl") :secrets (str "nido-" clutch "-secrets")}
         (into {} (keep (fn [kv] (let [[k v] (str/split (str/trim kv) #"=" 2)]
                                   (when (and (seq k) (seq v)) [(keyword k) v]))))
               (str/split (or spec "") #","))))

(defn- unix-id
  "This process's own uid or gid: the owner of /proc/self, which is its process."
  [attr]
  (try (Files/getAttribute (Paths/get "/proc/self" (make-array String 0)) (str "unix:" attr)
                           (make-array LinkOption 0))
       (catch Exception _ nil)))

(def ^:private host-only
  "Variables whose values name this container's own layout — its PATH, its HOME, its toolchain, the
   control socket and secrets only the privileged containers mount — never passed on: the Job's
   image is its toolchain, and its HOME is its own."
  #{"PATH" "HOME" "TMPDIR" "TMP" "TEMP" "SHELL" "PWD" "OLDPWD" "JAVA_HOME" "LD_LIBRARY_PATH"
    "SSH_AUTH_SOCK" "DISPLAY" "HOSTNAME" "DOCKER_HOST" "NIDO_CI_IMAGE"
    ;; the privileged containers' own mounts, which a Job's container never has
    "NIDO_CTL_SOCKET" "NIDO_SECRETS"})

(defn- host-only? [k]
  (or (contains? host-only k)
      (some #(str/starts-with? k %) ["XPC_" "__CF" "DYLD_" "HOMEBREW_" "MISE_" "TERM_PROGRAM" "Apple_"
                                     ;; what steers a runtime CLI: never handed on, never set on the
                                     ;; core's own
                                     "DOCKER_" "BUILDKIT_" "BUILDX_"])))

(def ^:private core-owned
  "Variables the core sets on a Job's container itself, which an asker never names: its token, its
   credentials, the Claude account it runs under, the clutch's layout, a verb container's mark."
  #{"NIDO_JOB_TOKEN" "NIDO_ENCLOSURE" "NIDO_RUNTIME" "NIDO_RUNTIME_VOLUMES" "NIDO_CONTAINER_IMAGE"
    "NIDO_CONTAINER_RUNTIME" "NIDO_CLUTCH" "NIDO_CTL_SOCKET" "NIDO_SECRETS" "NIDO_GITHUB_TOKEN"
    "NOTION_TOKEN" "NOTION_API_TOKEN" "GH_TOKEN" "GITHUB_TOKEN" "NIDO_CLAUDE_ACCOUNT" "NIDO_VERB"})

(def ^{:malli/schema [:vector :string]} turn-vars
  "The variables the core sets on a turn's Job to say which turn it is — its workstream (or
   UnitOfWork), its unit, its Job and the time it ends — which the core labels the Job's container
   with (`scope-labels`). An asker passes them on to a Job it opens only with the values its own
   container was started with (`scoped-env`), so a Job it opens is labelled as its own turn's and no
   other's. A separation inside the clutch, not a boundary: a container can read another turn's
   records on the machine volume, as an agent on the host can."
  gate/turn-vars)

(defn ^{:malli/schema [:=> [:cat [:map-of :string :any]] [:map-of :string :string]]}
  scope-labels
  "The labels a Job's container started with `env` carries to say whose turn it is: one per
   variable of `turn-vars` it holds, nido.core.<VAR>=<value>. Pure."
  [env]
  (into {} (keep (fn [k] (when-let [v (not-empty (str (get env k "")))] [(gate/turn-label k) v]))) turn-vars))

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :any]] [:map-of :string :string]] [:map-of :string :string]]}
  scoped-env
  "Of asker-passed `env`, the variables of `turn-vars` that stay: the workstream, UnitOfWork and unit
   only where they equal what the asker's own container is labelled with (`labels`, from
   `scope-labels`), and the Job and its deadline only where the asker is a turn's at all; every
   other variable of `env` as it is. A container whose labels cannot be read is a turn of none.
   Pure."
  [labels env]
  (let [own #(not-empty (get labels (gate/turn-label %)))
        turn? (or (own "NIDO_CORE_WS") (own "NIDO_CORE_WORK"))]
    (into {} (remove (fn [[k v]]
                       (case k
                         ("NIDO_CORE_WS" "NIDO_CORE_WORK" "NIDO_CORE_UNIT") (not= v (own k))
                         ("NIDO_CORE_JOB" "NIDO_CORE_DEADLINE") (not turn?)
                         false)))
          env)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string] [:maybe :string] [:map-of :string :string]] [:map-of :string :string]]}
  told-env
  "The environment a Job's container is told: `scoped` (`scoped-env` of asker-passed `env`), and
   which Job it is — `env`'s NIDO_CORE_JOB with the workstream or UnitOfWork it is on — where that
   is the Job `attempt` (<stream>/<job>/<n>) the container is started for. A Job opened from a
   session's shell is of no turn, yet must know itself: a verb that runs itself again as its Job
   would open one after another, and what it opens would be owned by nobody. What it is told
   labels nothing, so it gains no other's sessions. Pure."
  [scoped attempt env]
  (let [job (get env "NIDO_CORE_JOB")]
    (if-let [k (and (seq job)
                    (some (fn [k] (when (and (seq (get env k))
                                             (str/starts-with? (str attempt) (str (get env k) "/" job "/")))
                                    k))
                          ["NIDO_CORE_WS" "NIDO_CORE_WORK"]))]
      (merge scoped (select-keys env ["NIDO_CORE_JOB" k]))
      scoped)))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  asker-env?
  "Whether a variable named `k` crosses from a process that asks the core for a Job's container into
   that container's environment — and so into the environment of the core's own runtime CLI that
   starts it: a name of nido's, an agent's, a JVM's or a locale's, never one that steers a runtime
   CLI, a loader or a shell, and never one the core sets itself (`core-owned`). Pure."
  [k]
  (boolean
   (and (re-matches #"[A-Z_][A-Z0-9_]*" (str k))
        (not (host-only? k))
        (not (core-owned k))
        (or (#{"LANG" "TZ" "TERM" "COLORTERM" "JAVA_OPTS" "JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "CI"} k)
            (some #(str/starts-with? k %) ["NIDO_" "CLAUDE_" "ANTHROPIC_" "CODEX_" "OPENAI_" "FUKAN_" "BB_"
                                           "CLOJURE_" "LC_" "GIT_AUTHOR_" "GIT_COMMITTER_"])))))

;; ── who asks: a token per container ──────────────────────────────────────────

(def ^:private token-label gate/token-label)
(def ^:private opener-label gate/opener-label)

(defn- sha256 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn- new-token []
  (let [b (byte-array 32)]
    (.nextBytes (java.security.SecureRandom.) b)
    (apply str (map #(format "%02x" %) b))))

(defn ^{:malli/schema [:=> [:cat] [:map [:argv [:vector :string]] [:env [:map-of :string :string]]]]}
  asker-args
  "What makes a container one that may ask the core for Jobs of its own over core.sock: a fresh
   token handed to it by env (NIDO_JOB_TOKEN, its value in :env, which the caller passes in the
   runtime CLI's environment — only its name is in :argv) and labelled by its SHA-256, which only a
   holder of the runtime's API can read. Every Job's container gets one; a session's container is
   given one by the core that starts it."
  []
  (let [t (new-token)]
    {:argv ["--label" (str token-label "=" (sha256 t)) "-e" "NIDO_JOB_TOKEN"]
     :env {"NIDO_JOB_TOKEN" t}}))

(def ^:private carried-credentials
  "The clutch's credentials a Job's or a session's container is given by env at its start, by the
   variable each is read under there: Notion's for a project's `bb notion:*` tasks, GitHub's for
   the image's git credential helper (resources/runtime/nido-git-credential) and, as GH_TOKEN, for
   `gh`. The notion CLI reads NOTION_TOKEN as well. Beside them goes the name its commits are made
   under (`vcs-guard/identity-env`)."
  {"NOTION_TOKEN" "nido-notion" "NIDO_GITHUB_TOKEN" "nido-github" "GH_TOKEN" "nido-github"})

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :string]]}
  credential-env
  "The clutch's credentials a Job's or a session's container is given at its start, by variable
   name — those this process reaches (the core: `nido.platform.secrets`) and the clutch keeps;
   none where it reaches none. Pass the names in the run argv and the values in its CLI's
   environment, never in an argv."
  []
  (into (vcs-guard/identity-env (secrets/read-secret vcs-guard/identity-service))
        (keep (fn [[k svc]] (when-let [v (secrets/read-secret svc)] [k v])))
        carried-credentials))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string]] [:maybe :string]]}
  asker-of
  "The name of this clutch's running container whose token is `token` (`asker-args`), through the
   bounded call `call`; nil for a token no running container of the clutch carries — one that has
   ended, though kept until its outcome is recorded, is answered nothing — or that more than one
   does. Only those named as nido names what their labels say they are count (`gate/fits-name?`): a
   step of a classic build runs in a container whose labels are its Dockerfile's, a token's hash
   among them, and neither is an asker nor takes the token from the one that is."
  [call token]
  (when (and (string? token) (re-matches #"[0-9a-f]{64}" token))
    (let [c    (clutch-name)
          said ["nido.clutch" "nido.role" "nido.session" label]
          res  (call [(runtime) "ps" "--filter" (str "label=" token-label "=" (sha256 token))
                      "--filter" (str "label=nido.clutch=" c) "--filter" "status=running"
                      "--format" (str/join "\t" (cons "{{.Names}}" (map #(str "{{.Label \"" % "\"}}") said)))]
                     {:timeout-ms call-ms})
          named (when (= 0 (:exit res))
                  (for [row (str/split-lines (str (:out res)))
                        :let [[n & labels] (str/split row #"\t" -1)]
                        :when (gate/fits-name? c n (zipmap said labels))]
                    n))]
      (when (= 1 (count named)) (first named)))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string]] [:maybe [:map-of :string :string]]]}
  labels-of
  "The labels of container `n`, through the bounded call `call`, but those that say nothing, as one
   its image alone gave it is set (`gate/without-image-roles`): {} for one that carries none; nil
   where the runtime holds no such container or did not answer — which every check of who may ask
   for what reads as holding nothing."
  [call n]
  (when (seq n)
    (let [res (call [(runtime) "inspect" "--type" "container" "-f" "{{json .Config.Labels}}" n] {:timeout-ms call-ms})]
      (when (= 0 (:exit res))
        (let [m (try (json/parse-string (str/trim (str (:out res)))) (catch Exception _ ::bad))]
          (cond (nil? m) {} (map? m) (into {} (keep (fn [[k v]] (when (seq (str v)) [(str k) (str v)]))) m) :else nil))))))

(defn- opener-of
  "Who opened Job container `id` (its nido.opener label): the asker's container name; \"\" for one
   the core opened for itself; ::gone where the runtime holds no such container; nil where the
   runtime did not answer, which no asker is let act on."
  [call id]
  (let [res (call [(runtime) "inspect" "--type" "container" "-f" (str "{{index .Config.Labels \"" opener-label "\"}}") id]
                  {:timeout-ms call-ms})]
    (cond (= 0 (:exit res)) (let [v (str/trim (str (:out res)))] (if (= "<no value>" v) "" v))
          (re-find #"(?i)no such (container|object)" (str (:err res))) ::gone)))

(defn- volume-mount [src dst & [subpath]]
  (str "type=volume,src=" src ",dst=" dst (when subpath (str ",volume-subpath=" subpath))))

(defn- job-heap-option
  "The JVM option that sizes the default heap of a JVM in a Job capped as `caps`, which JDK 21 reads
   from the cgroup: unset, a JVM takes a quarter. A caller that names its own memory cap sizes it for
   the one command it starts, whose JVM takes three quarters of it. Under the class's default cap runs
   a whole Job — an agent and every check and test suite it starts — and each JVM grows its heap
   toward its limit whether or not it needs to, so there a JVM takes 30%, which lets two run beside
   the agent. A -Xmx of the program's own (a deps alias's :jvm-opts, a -J flag) comes after it and
   wins."
  [caps]
  (str "-XX:MaxRAMPercentage=" (if (= (:memory caps) (:memory (default-caps :job))) 30 75)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :string]}
  heap-opts
  "The JAVA_OPTS the container of a Job capped as `caps` is given: `job-heap-option` before what the
   Job's own environment held (`existing`). JAVA_OPTS is what the clojure CLI puts on every JVM it
   starts, silently — JAVA_TOOL_OPTIONS and JDK_JAVA_OPTIONS each print a line to stderr in every JVM,
   which a Job's reader reads as its output. The one this set for the opener's own container, first in
   what a Job opened by a Job inherits, is left out: coming later it would win over this cap's. Pure."
  [caps existing]
  (str/trim (str (job-heap-option caps) " "
                 (str/replace-first (str existing) #"^-XX:MaxRAMPercentage=(?:30|75)(?:\s+|$)" ""))))

(def ^{:malli/schema [:map-of :string :string]} work-clojure-env
  "Where the Clojure CLI of a session's container and a Job's keeps its configuration, jars and git
   libs: the release image's work config (/opt/nido/work-clojure, resources/runtime/release.Dockerfile),
   whose local repository is the clutch's cache volume, shared by every session and Job and kept
   across their containers — not the image's own /opt/nido/m2, which only nido's privileged
   containers load from, and where a write stays in the one container's layer (r4-sessions I3)."
  {"CLJ_CONFIG" "/opt/nido/work-clojure" "GITLIBS" "/nido/cache/gitlibs"
   ;; fukan's remembered extractions: a Job's own /tmp goes with it, so none would be read twice
   "FUKAN_CACHE_DIR" "/nido/cache"})

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:map-of :keyword :string]] [:vector :string]]}
  work-mounts
  "What a container that works in the clutch mounts, a Job's and a chat agent's: a HOME of its own on
   tmpfs owned by `user` (\"uid:gid\") whose .claude and .codex are the claude volume's and whose
   .m2 is the cache volume's, and the machine, code and cache `volumes` at their fixed places. Never
   the secrets, nor the control volume. Pure."
  [user volumes]
  (let [[uid gid] (some-> user (str/split #":"))]
    [;; exec: what runs from its HOME — a native library a JVM extracts there (Cozo's) — must map
     ;; executable, which the runtime's default tmpfs (noexec) refuses
     "--tmpfs" (str home-dir ":" (when (and uid gid) (str "uid=" uid ",gid=" gid ",")) "mode=0755,exec")
     "--mount" (volume-mount (:machine volumes) (:machine mount-points))
     "--mount" (volume-mount (:code volumes) (:code mount-points))
     "--mount" (volume-mount (:cache volumes) (:cache mount-points))
     "--mount" (volume-mount (:claude volumes) (str home-dir "/.claude") "claude")
     "--mount" (volume-mount (:claude volumes) (str home-dir "/.codex") "codex")
     "--mount" (volume-mount (:cache volumes) (str home-dir "/.m2") "m2")]))

(defn- on-volume
  "Where absolute path `p` lies on the clutch's volumes, [:machine|:code <subpath>], or nil: outside
   them or a volume's root, with a segment that is . or .. or empty, or holding what a --mount reads
   as its own (a comma, a quote) or no name holds."
  [p]
  (let [p (str p)]
    (when-not (re-find #"[,\"\p{Cntrl}]" p)
      (some (fn [k]
              (let [root (str (mount-points k) "/")]
                (when (str/starts-with? p root)
                  (let [sub (subs p (count root))]
                    (when-not (some #{"" "." ".."} (str/split sub #"/" -1)) [k sub])))))
            [:machine :code]))))

(defn- reads-only-refusal
  "Why `r`, what a Job that only reads is started with ({:writes [<absolute path> …] :agent-home
   \"claude\"|\"codex\"}), is refused, or nil: a path that is on no volume of the clutch's (`on-volume`),
   an agent's directory there is none of, or a CI Job's (`ci?`), whose gate makes containers that write
   its worktree. A Job asked for so is never started able to write more instead. Pure."
  [r & [ci?]]
  (cond
    ci? "a Job that only reads is no CI Job: what its CI creates would write its worktree"
    (not (map? r)) "a Job that only reads says what it writes and whose agent it runs"
    (not (#{"claude" "codex"} (:agent-home r))) (str "no agent keeps its home in " (pr-str (:agent-home r)))
    (not (sequential? (:writes r))) "a Job that only reads names the paths it writes"
    :else (when-let [p (some #(when-not (on-volume %) (str "path " (pr-str %))) (:writes r))]
            (str p " a Job that only reads would write is on no volume of its clutch's"))))

(defn- reading-mounts
  "What the container of a Job that only reads mounts in place of `work-mounts`: the machine, code
   and cache `volumes` read-only, and on them, writable, only `:writes`, each a directory or a file
   that is there; the home of the agent it runs (`:agent-home`), writable, and no other agent's; and
   an empty directory over each of `:hide`."
  [user volumes {:keys [writes agent-home hide]}]
  (let [[uid gid] (some-> user (str/split #":"))
        ro #(str % ",readonly")]
    (-> ["--tmpfs" (str home-dir ":" (when (and uid gid) (str "uid=" uid ",gid=" gid ",")) "mode=0755,exec")]
        (into (mapcat (fn [k] ["--mount" (ro (volume-mount (k volumes) (k mount-points)))])) [:machine :code :cache])
        (into ["--mount" (volume-mount (:claude volumes) (str home-dir "/." agent-home) agent-home)
               "--mount" (ro (volume-mount (:cache volumes) (str home-dir "/.m2") "m2"))])
        (into (mapcat (fn [p] (let [[k sub] (on-volume p)] ["--mount" (volume-mount (k volumes) p sub)]))) (distinct writes))
        (into (mapcat (fn [d] ["--tmpfs" (str d ":mode=0555,size=4k")])) hide))))

(def ^:private kept-from-readers
  "The variables a Job that only reads is not given: the token it would ask the core for a Job that
   writes with, and the credentials it could write elsewhere under."
  #{"NIDO_JOB_TOKEN" "NIDO_GITHUB_TOKEN" "GH_TOKEN" "GITHUB_TOKEN" "NOTION_TOKEN" "NOTION_API_TOKEN"})

(defn- given-to?
  "Whether a Job started with `reads-only` (nil for one that writes) is given variable `k`: a Claude
   account's token only where it runs Claude."
  [reads-only k]
  (not (and reads-only
            (or (kept-from-readers k)
                (and (= "CLAUDE_CODE_OAUTH_TOKEN" k) (not= "claude" (:agent-home reads-only)))))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :string] :map] [:vector :string]]}
  run-argv
  "The detached run argv of `argv` in Job container `id`: run as `user` (\"uid:gid\") with a HOME of
   its own on tmpfs whose .claude and .codex are the claude volume's and whose .m2 is the cache
   volume's; the clutch's `volumes` mounted
   at their fixed places; labelled with its Enclosure, its clutch and its Attempt; working in `dir`;
   its `caps` as --memory, --pids-limit and the Job class's out-of-memory rank — and, capped, a
   JVM's default heap sized to the cap (`heap-opts`); every variable of
   `env` with a value passed by name; `labels` ({name value}) added; on `network` where one is
   named — the clutch's, where it reaches a session's services by name — and, for a CI Job, `ci`
   ({:network :docker-host :tmpdir}): the CI gate's network, it as DOCKER_HOST and TMPDIR; the
   clutch's signer, and the environment jj and git sign through it under, for every Job but a CI
   one, which is given jj's alone: what jj would commit there fails, naming why; `image`,
   then the program. A Job that only reads (`reads-only`) mounts what `reading-mounts` says, is given
   no signer and none of `kept-from-readers`. Pure."
  [{:keys [id caps user clutch attempt volumes image network labels ci reads-only]} argv {:keys [dir env]}]
  (let [heap  (when (:memory caps) (heap-opts caps (get env "JAVA_OPTS")))
        names (filter #(given-to? reads-only %) (sort (distinct (concat (keep (fn [[k v]] (when (and (some? v) (not (host-only? (str k)))
                                                                    (not= "NIDO_ENCLOSURE" (str k))
                                                                    (not (and heap (= "JAVA_OPTS" (str k)))))
                                                           (str k)))
                                            env)
                                      ["CLAUDE_CODE_OAUTH_TOKEN"]))))]
    ;; one command, two requests to the runtime: its client asks for the container to be made, and only
    ;; once that is answered asks, by the id it was answered, for it to be started. A client killed
    ;; before that answer has asked for no start (seen on the wire, docker 29.4.3), and the daemon
    ;; starts none it is removing or has removed (moby 29.4.3, containerStart: "marked for removal")
    (-> [(runtime) "run" "-d" "--init" "--name" id
         "--label" (str label "=" id) "--label" (str "nido.clutch=" clutch)]
        (into (when attempt ["--label" (str "nido.attempt=" attempt)]))
        (into (mapcat (fn [[k v]] ["--label" (str k "=" v)])) (sort labels))
        (into (when network ["--network" network]))
        ;; a CI Job: on the clutch's CI network too, given the CI gate as its runtime and a
        ;; temporary directory on the code volume, whose binds the CI gate rewrites, and its own
        ;; image by content id, which a project's CI may start a container of its own from
        (into (when ci ["--network" (:network ci) "-e" (str "DOCKER_HOST=" (:docker-host ci))
                        "-e" (str "TMPDIR=" (:tmpdir ci)) "-e" (str "NIDO_CI_IMAGE=" image)]))
        (into (when dir ["-w" (str dir)]))
        (into (when user ["-u" user]))
        ;; its Enclosure by value, which every process in it carries: what admission finds a
        ;; process inside a Job's allocation by (`nido.platform.admission/*own-tag*`)
        (into ["-e" (str "NIDO_ENCLOSURE=" id) "-e" (str "HOME=" home-dir)])
        (into (if reads-only (reading-mounts user volumes reads-only) (work-mounts user volumes)))
        ;; what a Job commits is signed by the clutch's signer; a CI Job commits nothing: it gets
        ;; no socket, and its git, which its tests' own repositories use, asks for no signature
        (into (when (and clutch (not ci) (not reads-only)) (vcs-guard/signer-mount clutch)))
        (into (when clutch
                (mapcat (fn [[k v]] ["-e" (str k "=" v)])
                        (sort (if (or ci reads-only) (select-keys vcs-guard/signing-env ["JJ_CONFIG"]) vcs-guard/signing-env)))))
        ;; the runtime's cgroup tree, read-only: admission in a Job reads the runtime's pressure
        (into host/runtime-cgroup-mount)
        (into (when-let [m (:memory caps)] ["--memory" (str m) "--memory-swap" (str m)]))
        (into (when-let [t (:tasks caps)] ["--pids-limit" (str t)]))
        ;; a capped JVM's default heap: three quarters of the cap, not a quarter
        (into (when heap ["-e" (str "JAVA_OPTS=" heap)]))
        ;; its Clojure CLI's jars on the cache volume, where the Job names no config of its own
        (into (mapcat (fn [[k v]] (when-not (contains? env k) ["-e" (str k "=" v)]))) (sort work-clojure-env))
        (into ["--oom-score-adj" (str job-oom-score) "--cgroup-parent" job-cgroup-parent])
        ;; no program gives it another user: CI's root can leave a setuid one on the code volume
        (into ["--security-opt" "no-new-privileges"])
        (into (mapcat (fn [k] ["-e" k])) names)
        (conj image)
        ;; a CI Job's temporary directory is its own, below the code volume: made before it runs
        (into (when ci ["sh" "-c" "mkdir -p \"$TMPDIR\" && exec \"$@\"" "sh"]))
        (into argv))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  own-user
  "This process's own uid:gid, as a container is run as (`-u`), or nil where it cannot be read."
  []
  (let [uid (unix-id "uid") gid (unix-id "gid")]
    (when (and uid gid) (str uid ":" gid))))

(defn- runtime-out
  "What the runtime CLI printed for `args`, run through the spawn seam's bounded call
   (`nido.platform.launch/call!`, resolved when called: the seam requires this driver) within
   `call-ms`; nil where it did not end, or exited non-zero."
  [args]
  (try
    (let [r ((requiring-resolve 'nido.platform.launch/call!) (into [(runtime)] args) {:timeout-ms call-ms})]
      (when (= 0 (:exit r)) (str (:out r))))
    (catch Exception _ nil)))

(def ^:private job-image-pattern
  "The images other than the release's a Job's container may be asked to run in (`:caps :image`):
   an image's anchor (`nido.platform.runtime/anchor-of`, nido-pin:<id>), which names its content id
   by its spelling and is run by that id whatever any tag holds (`image-id-of`) — the census's,
   which the core builds FROM the release and records (`nido.platform.runtime/census-image!`), and
   a session image, which a project service's refresh Job asks for
   (`nido.session.container/refresh!`). No name a build can move (a tag: BuildKit's /grpc names
   anything) is one a Job may ask for."
  #"nido-pin:[0-9a-f]{64}")

(defn- asked-image
  "The image `caps` asks a Job's container to run in, where it is one a Job may (`job-image-pattern`)."
  [caps]
  (let [i (:image caps)] (when (and (string? i) (re-matches job-image-pattern i)) i)))

(defn ^{:malli/schema [:=> [:cat [:sequential [:tuple :string :string :string]] :string :string] [:maybe :string]]}
  image-in
  "Of session containers `rows` ([name working-dir image-id] each) of clutch `clutch`, the image of
   the one whose worktree — its working directory — `dir` lies in, the nearest where they nest; nil
   for none. Only a container named as the clutch's own (`nido-<clutch>-…`) is read. Pure."
  [rows clutch dir]
  (when (seq dir)
    (some->> rows
             (filter (fn [[n wt id]] (and (str/starts-with? (str n) (str "nido-" clutch "-"))
                                          (seq wt) (re-matches #"sha256:[0-9a-f]{64}" (str id))
                                          (or (= dir wt) (str/starts-with? (str dir) (str wt "/"))))))
             (sort-by (comp - count second))
             first last)))

(declare why-not no-such?)

(defn- session-rows
  "Every session container of clutch `c`, as `image-in` reads them. One that goes between the listing
   and the look at it fails that look for all of them, so they are listed again, `tries` times in all.
   Throws where the runtime was not asked, did not answer or refused: what sessions there are is not
   known then, which is no answer that there are none."
  [c tries]
  (let [ask     (fn [args] ((requiring-resolve 'nido.platform.launch/call!) (into [(runtime)] args) {:timeout-ms call-ms}))
        unread! (fn [what res]
                  (throw (ex-info (str "the image its session runs could not be read: " (why-not (str (runtime) " " what) res))
                                  {:reason :session-image-unread})))
        listed  (ask ["ps" "-a" "--filter" (str "label=nido.clutch=" c)
                      "--filter" "label=nido.role=session" "--format" "{{.Names}}"])
        _       (when-not (= 0 (:exit listed)) (unread! "ps" listed))
        names   (remove str/blank? (str/split-lines (str (:out listed))))]
    (when (seq names)
      (let [looked (ask (into ["inspect" "--type" "container" "-f" "{{.Name}}\t{{.Config.WorkingDir}}\t{{.Image}}"] names))]
        (cond
          (= 0 (:exit looked))
          (for [l (str/split-lines (str (:out looked)))
                :let [[n wt id] (str/split l #"\t")]
                :when id]
            [(str/replace (str n) #"^/" "") wt id])

          (and (no-such? looked) (< 1 tries)) (recur c (dec tries))
          :else (unread! "inspect" looked))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  image-for
  "The image a Job working in `dir` runs in: the content id of the image the clutch's session
   container working in the worktree `dir` lies in runs (`image-in`), read from the runtime when
   the Job starts — so it is the one the session runs, and nothing a Job writes chooses it (r4-core
   7); nil where the runtime answers that there is none. Throws, with why, where it could not be
   asked or did not answer: a Job started all the same would run in the clutch's image, without its
   project's toolchain, and say nothing of it."
  [dir]
  (when (seq dir)
    (let [c (clutch-name)]
      (image-in (session-rows c 5) c dir))))

(defn- content-id
  "The content id image `image` names now: a pinned anchor's (`nido-pin:<hex>`) is its own name's —
   the gates let no caller tag an anchor to other content than the id it spells — else read from the
   runtime here; nil where it holds none."
  [image]
  (if-let [[_ hex] (re-matches #"nido-pin:([0-9a-f]{64})" (str image))]
    (str "sha256:" hex)
    (let [id (some-> (runtime-out ["image" "inspect" "-f" "{{.Id}}" image]) str/trim)]
      (when (and id (re-matches #"sha256:[0-9a-f]{64}" id)) id))))

(defn ^{:malli/schema [:function [:=> [:cat :string] :map] [:=> [:cat :string [:maybe :string]] :map]]}
  ci-of
  "Where a session or CI Job of clutch `clutch` working in `worktree` reaches Docker: the clutch's
   CI gate on its CI network (`nido.platform.runtime/ci-gate-argv`), which takes the container it
   is asked from as its asker and the directory it works in as its scope, and the temporary
   directory of that scope on the code volume (`nido.platform.docker-gate/ci-tmpdir`), which the
   container makes as it starts. Without a worktree, the parent of every such directory. Pure."
  ([clutch] (ci-of clutch nil))
  ([clutch worktree]
   {:network (str "nido-" clutch "-ci") :docker-host (str "tcp://nido-" clutch "-ci-gate:2375")
    :tmpdir (if (seq worktree) (gate/ci-tmpdir "/nido/code" worktree) "/nido/code/.ci-tmp")}))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :string]]}
  session-credentials
  "The credentials a session's container is handed when it starts, by name — their values in the
   starting process's environment, never in an argv: the clutch's carried ones (`credential-env`)
   and the token of the Claude account a call now would run under (`accounts/for-call`), where this
   process reads them. Called by the core, which holds the secrets, as it starts a verb container.
   Throws where one is there and could not be read, so nothing starts as if the clutch had none."
  []
  (let [acct (accounts/for-call (System/currentTimeMillis))]
    (cond-> (credential-env)
      (:token acct) (assoc "CLAUDE_CODE_OAUTH_TOKEN" (:token acct)))))

(defn- own-home
  "The clutch's home as this process has it, or nil."
  []
  (let [[tag c] (try (clutch/current) (catch Exception _ nil))]
    (case tag :clutch (:home c) :legacy c nil)))

(defn- ci-command?
  "Whether `x` names a project's command, [project ref], in words that make no path of their own."
  [x]
  (and (vector? x) (= 2 (count x)) (string? (first x)) (keyword? (second x))
       (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" (first x)))))

(defn- ci-cap
  "The most memory one container the CI of project command `command` ([project ref]) creates may
   take, in bytes: its `:cap` in the project's session.edn in the clutch's home, read here — by the
   core, as it starts the CI Job — and never taken from who asks, nor lowered to what the machine
   holds: admission refuses a Job that cannot fit (`nido.platform.admission/try-admit!`). nil, the CI gate's own default, where the command is not
   declared `:ci-gate true` with a cap."
  [command]
  (when (ci-command? command)
    (let [[project ref] command
          declared (try (get-in (clojure.edn/read-string {:default (fn [_ v] v)}
                                                         (slurp (io/file (own-home) "projects" project "session.edn")))
                                [:project-commands ref])
                        (catch Exception _ nil))]
      (when (true? (:ci-gate declared)) (host/size-bytes (:cap declared))))))

(defn- injected-env
  "What the core adds to a Job container's environment `env` itself: the container's token, the
   clutch's credentials it reaches, and — where `env` names the Claude account it runs under
   (NIDO_CLAUDE_ACCOUNT, which only the core sets: a turn's, or the account a call would run
   under now, for a Job another container asked for with one) — that account's token."
  [env]
  (let [acct (get env "NIDO_CLAUDE_ACCOUNT")
        tok  (when (seq acct) (accounts/token-of acct))]
    (cond-> (credential-env)
      tok (assoc "CLAUDE_CODE_OAUTH_TOKEN" tok))))

(defn- zone-env
  "What a Job started with `env` is given of its clutch's zone `tz` (this process's TZ): it, unless
   `env` names one."
  [env tz]
  (when (and (seq tz) (empty? (get env "TZ"))) {"TZ" tz}))

(defn- core-dirs
  "The directory each clutch of this machine keeps its core's sockets and store in, its own first."
  []
  (when-let [home (own-home)]
    (let [beside (.listFiles (.getParentFile (io/file home)))]
      (vec (distinct (for [h (cons (io/file home) beside)
                           :let [d (io/file h "core")]
                           :when (and (on-volume (str d)) (.isDirectory d))]
                       (str d)))))))

(declare without-private)

(defn- job-run
  "The detached run of `argv` in Job container `id` (`run-argv`), as this process's runtime starts
   one: the image `caps` asks for (`asked-image`) by the content id its name holds now, else its
   clutch's image (NIDO_CONTAINER_IMAGE) — or, working in a session's worktree, the image that
   session's container runs (`image-for`, which throws where that could not be read, so nothing starts) — always by content id; volumes, network and name, its own user, a token of its own
   (`asker-args`), the credentials the core hands it (`injected-env`), its clutch's zone (`zone-env`), labelled with who opened it
   where another container asked for it and with the turn `scope` says it is of (`scope-labels`;
   `env` where absent), and on the CI gate's network where `caps` says :ci, then labelled with the
   most memory one container its CI creates may take, where its command declares one (`ci-cap`).
   Where `caps` says it only reads (:reads-only), it is handed no way to the clutch: it is on the
   runtime's default network, not the clutch's, and the directories of the cores' sockets are hidden from
   it (`core-dirs`). That holds what its own container writes, not what a session's nREPL does for whoever
   asks: on OrbStack a container on any network reaches one. Docker on Linux documents that it does not,
   which is not checked.
   Every Job's container is started through here, whichever process asked, so here alone what it is
   given of a list its opener inherited is cut to what both hold (`without-private`).
   Answers {:argv :env}: :env the values its argv names, for the runtime CLI's environment, over the
   `env` it was asked with: what this adds, and each variable of `env` that was cut."
  [{:keys [id caps]} argv {:keys [dir env scope attempt opener image-id]}]
  (let [asked (asked-image caps)
        image (or image-id (when asked (or (content-id asked) (throw (ex-info (str "there is no image " asked) {:image asked}))))
                  (image-for (some-> dir str)) (System/getenv "NIDO_CONTAINER_IMAGE"))
        c     (clutch-name)
        asker (asker-args)
        asked-env env
        env   (without-private (merge env (zone-env env (System/getenv "TZ"))))
        ;; its argv passes a variable by name, so the CLI must hold the value it was cut to
        cut   (into {} (remove (fn [[k v]] (or (nil? v) (host-only? (str k)) (= v (get asked-env k))))) env)
        added (merge (injected-env env) (:env asker))
        tok   (get-in asker [:env "NIDO_JOB_TOKEN"])
        cap   (when (:ci caps) (ci-cap (:ci-command caps)))
        reads (:reads-only caps)]
    (when-let [why (when (some? reads) (reads-only-refusal reads (:ci caps)))]
      (throw (ex-info why {:enclosure id})))
    (when (str/blank? image)
      (throw (ex-info "NIDO_CONTAINER_IMAGE names no image for a Job's container" {:enclosure id})))
    {:argv (run-argv {:id id :caps caps :user (own-user) :clutch c
                      :attempt attempt :volumes (volumes (System/getenv "NIDO_RUNTIME_VOLUMES") c)
                      :image image :network (when-not reads (str "nido-" c))
                      :reads-only (some-> reads (select-keys [:writes :agent-home]) (assoc :hide (core-dirs)))
                      :labels (cond-> (merge (scope-labels (merge (or scope env) added)) {token-label (sha256 tok)})
                                (seq opener) (assoc opener-label opener)
                                cap          (assoc gate/ci-memory-label (str cap)))
                      :ci (when (:ci caps) (ci-of c (some-> dir str)))}
                     argv {:dir dir :env (merge env added)})
     :env (merge cut added)}))

(defn- passed-names
  "The variables of `env` a Job's container is given, by name: every one with a value that names
   no layout of this container's own."
  [env]
  (vec (sort (keep (fn [[k v]] (when (and (some? v) (not (host-only? (str k)))) (str k))) env))))

;; ── a Job is handed no path of its opener's own container ─────────────────────

(def ^:private shared-roots
  "What every Job's container holds at the same path as its opener's: the clutch's volumes, the
   claude and cache volumes' directories in its HOME, and the release's own source in the image."
  (into (vec (vals mount-points))
        [(str home-dir "/.claude") (str home-dir "/.codex") (str home-dir "/.m2") "/opt/nido"]))

(def ^:private private-roots
  "The temporary directories, each container's own."
  ["/tmp" "/var/tmp"])

(defn- below?
  "Whether absolute path `p`, its . and .. resolved, is `root` or lies below it."
  [root p]
  (let [p (str (.normalize (Paths/get p (make-array String 0))))]
    (or (= p root) (str/starts-with? p (str root "/")))))

(defn- private-path
  "The path in a temporary directory that `s` names, or nil: `s` whole, what follows an = in it, or
   one item of a comma- or colon-separated list of either. One with blanks in it names what it begins
   with, or an item of a list of absolute paths alone: prose or a script that mentions one names none."
  [s]
  (let [s     (str s)
        items (str/split s #"[,:]")]
    (some (fn [p] (when (and (str/starts-with? p "/") (some #(and (below? % p) (not (below? p %))) private-roots)) p))
          (cond (not (re-find #"\s" s))                  (str/split s #"[=,:]")
                (every? #(str/starts-with? % "/") items) items
                :else                                    [s]))))

(defn- private-argument
  "The path in a temporary directory that argument `s` names (`private-path`), as a value given to an
   option too, --name=<path with blanks>."
  [s]
  (or (private-path s) (some-> (re-find #"(?s)^-[^\s=]*=(/.*)$" (str s)) second private-path)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :any] :map] [:maybe :string]]}
  unshared
  "Why a Job may not be opened with `dir`, `argv` and `env`, naming the path, or nil: its directory
   lies on nothing its container shares with its opener's, or its argv — or a variable of `env`
   that is not simply `inherited`, its opener's own environment — names a path in a temporary
   directory, which the Job's container has its own of. Such a Job would start and read nothing
   there. Pure."
  [inherited {:keys [dir argv env]}]
  (let [dir (some-> dir str not-empty)
        way "make it with nido.platform.shared-tmp, on a volume every Job mounts"]
    (cond
      (and dir (not (and (str/starts-with? dir "/") (some #(below? % dir) shared-roots))))
      (str "a Job's container does not hold its directory " dir ", which is this container's own: " way)

      :else
      (or (some #(when-let [p (private-argument %)]
                   (str "a Job's container does not hold " p ", which its argv names: it is this container's own; " way))
                argv)
          (some (fn [[k v]]
                  (when-not (or (nil? v) (host-only? (str k)) (= v (get inherited (str k))))
                    (when-let [p (private-path v)]
                      (str "a Job's container does not hold " p ", which its " k " names: it is this container's own; " way))))
                env)))))

(defn- without-private
  "`env` without what its values name in a temporary directory: what a Job is given of what its opener
   inherited (`unshared` refused any the opener set for it). A list loses the items that
   lie there and keeps the rest, in their order; a variable with nothing left is not passed."
  [env]
  (into {}
        (keep (fn [[k v]]
                (if-not (and (some? v) (private-path v))
                  [k v]
                  (let [sep  (some #(when (str/includes? (str v) %) %) [":" ","])
                        left (when sep (remove private-path (str/split (str v) (re-pattern sep))))]
                    (when (some not-empty left) [k (str/join sep left)])))))
        env))

(defn- wrap
  "The argv that starts `argv` in Enclosure `enc`: for the :operator Enclosure — this container —
   and a :session one — processes of this container that carry its id, which the launcher sets —
   `argv` itself, run here; for a Job's, the detached run of it in a container of its own
   (`run-argv`), marked :detached, since that argv ends once the container has started — asked of
   the core, which starts it, where this process reaches no runtime itself (`delegated?`). Throws,
   nothing started, for a Job handed a path of this container's own (`unshared`)."
  [{:keys [id class caps] :as enc} argv {:keys [dir env attempt] :as opts}]
  (cond
    (#{:operator :session} class)
    {:argv (vec argv) :env {}}

    (and (runtime?) (unshared (System/getenv) (assoc opts :argv argv)))
    (throw (ex-info (unshared (System/getenv) (assoc opts :argv argv)) {:reason :unshared-path}))

    (delegated?)
    ;; Only names cross: the values are this call's environment, read by the asking process. The
    ;; core cuts what they name in this container alone, as it starts the Job (`job-run`).
    {:argv (through-core :run {:id id :caps caps :attempt attempt :dir (some-> dir str) :argv (vec argv)
                               :env-names (passed-names env)})
     :env {}
     :detached true}

    :else
    (let [{:keys [argv env]} (job-run enc argv opts)]
      {:argv argv :env env :detached true})))

(defn- why-not [what res]
  (cond
    (:timed-out res) (str what " did not answer within its deadline")
    (:not-started res) (str what " could not be started: " (:message res))
    (not (zero? (:exit res))) (str what " exited " (:exit res) ": " (str/trim (str (:err res))))))

(defn- no-such? [res]
  (and (:exit res) (not (zero? (:exit res))) (re-find #"(?i)no such (container|object)" (str (:err res)))))

(defn- plain-refusal?
  "Whether `err`, what the runtime's CLI said of a `run` that failed, plainly says that no container
   was made: no such image, an argument it does not take, a name in use — and says nothing of a
   connection lost or a time run out, after which it may have been."
  [err]
  (let [err (str err)]
    (boolean
     (and (re-find #"(?i)no such image|pull access denied|manifest unknown|invalid reference format|unknown (shorthand )?flag|invalid argument|invalid mount config|is already in use by container" err)
          (not (re-find #"(?i)error during connect|cannot connect|connection|\bEOF\b|broken pipe|timeout|timed out|deadline|cancell?ed" err))))))

(defn- refused-start?
  "Whether `res`, what the bounded call of a Job container's start answered, says plainly that nothing
   was started: its CLI did not start, or the runtime refused it (`plain-refusal?`) — as the core
   passes it on, where the core made the start, or refused to make it."
  [res]
  (let [said (when (delegated?)
               (try (some->> (str/split-lines (str (:out res))) (remove str/blank?) last clojure.edn/read-string)
                    (catch Exception _ nil)))]
    (cond (:timed-out res) false
          (:not-started res) true
          (not (delegated?)) (and (pos-int? (:exit res)) (plain-refusal? (:err res)))
          (:refused said) true
          :else (and (pos-int? (:exit said)) (plain-refusal? (:err said))))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe :string]]}
  live-jobs-text
  "The directory, argv and environment of every Job container of this clutch that is not ended, as
   one text to look a path up in; nil where the runtime did not answer. It holds the Jobs'
   credentials: it is searched and never printed or kept. Through the bounded call `call`."
  [call]
  (let [ids (call [(runtime) "ps" "-a" "--filter" (str "label=" label)
                   "--filter" (str "label=nido.clutch=" (clutch-name))
                   "--filter" "status=created" "--filter" "status=running" "--filter" "status=paused"
                   "--format" "{{.Names}}"]
                  {:timeout-ms call-ms})]
    (when (= 0 (:exit ids))
      (let [ids (keep #(re-matches job-id-pattern (str/trim %)) (str/split-lines (str (:out ids))))]
        (if (empty? ids)
          ""
          (let [res (call (into [(runtime) "inspect" "--type" "container" "-f"
                                 "{{json .Config.WorkingDir}} {{json .Config.Cmd}} {{json .Config.Env}}"] ids)
                          {:timeout-ms call-ms})]
            ;; one gone since the listing fails the reading whole: the next sweep reads again
            (when (= 0 (:exit res)) (str (:out res)))))))))

(defn- not-running? [res]
  (and (:exit res) (not (zero? (:exit res))) (re-find #"(?i)is not running" (str (:err res)))))

(defn- proc-pids
  "The pids of this container's own processes, read from its /proc."
  []
  (vec (sort (keep #(parse-long (.getName ^java.io.File %)) (.listFiles (io/file "/proc"))))))

(defn ^{:malli/schema [:=> [:cat fn? :string [:maybe :int]] [:maybe :boolean]]}
  host-running?
  "Whether a process started at `since` (epoch ms) in the container whose hostname is `host` — a
   role container's name, a Job container's id — can still run, as far as the runtime can tell from
   outside it: false where the runtime holds no such container, or it is not running, or it was
   started again (or replaced under its name) after the process started; nil where it runs and
   could hold it, which only the container itself could tell. Through the bounded call `call`; nil
   where the runtime does not answer, a gate will not read the container (another clutch's, CI's),
   or this process reaches none (`delegated?`) — a process of a container this one cannot judge is
   held, never read as gone."
  [call host since]
  (when-not (or (delegated?) (str/blank? host))
    (let [res (call [(runtime) "inspect" "--type" "container" "-f" "{{.State.Running}} {{.State.StartedAt}}" host]
                    {:timeout-ms 30000})
          [running started] (str/split (str/trim (str (:out res))) #" " 2)
          started-ms (try (.toEpochMilli (java.time.Instant/parse started)) (catch Exception _ nil))]
      (cond
        ;; only the runtime's own "no such" is gone: a gate's refusal ("is not one the gate acts
        ;; on") names a container of another clutch or CI's, whose process this one cannot judge
        (no-such? res) false
        (not= 0 (:exit res)) nil
        (not= "true" running) false
        (and started-ms (int? since) (pos? since) (> started-ms (+ since 2000))) false
        :else nil))))

(def ^:private session-script
  "The Python that reads — or, given `end`, ends — a :session Enclosure's members in the container it
   runs in. argv: <id> <read or end> <proc root>. A member is a living process whose environment
   carries NIDO_ENCLOSURE=<id>, or one that carries no Enclosure's id, or whose environment cannot be
   read (a program that made itself undumpable, ssh-agent among them), and whose nearest ancestor
   that carries one carries <id>. A zombie is none: it runs nothing. Ending sends each SIGTERM, then
   SIGKILL past a ten-second grace; one seen at the start is followed to its end by its pid and start
   time, since a member's end leaves what it started with no ancestor to be read by. It prints the
   members left, one pid a line, and `undecided <pid>` for a process whose environment cannot be read
   and that no ancestor places: whose it is nothing here tells."
  (str/join
   "\n"
   ["import os,signal,sys,time"
    "me,end,root=sys.argv[1].encode(),sys.argv[2]=='end',sys.argv[3]"
    "def look():"
    " t={}"
    " for n in os.listdir(root):"
    ;; the container's first process is what it runs in, no member
    "  if not n.isdigit() or int(n) in (1,os.getpid()): continue"
    "  try:"
    "   with open('%s/%s/stat'%(root,n),'rb') as h: s=h.read().rsplit(b')',1)[1].split()"
    "  except (OSError,IndexError): continue"
    "  if s[0] in (b'Z',b'X'): continue"
    "  mark=None"
    "  try:"
    "   with open('%s/%s/environ'%(root,n),'rb') as h: e=h.read().split(b'\\0')"
    "   mark=next((v[15:] for v in e if v.startswith(b'NIDO_ENCLOSURE=nido-ctr-')),None)"
    "  except (FileNotFoundError,ProcessLookupError): continue"
    ;; read as unreadable only once it still runs: the read of one that ends meanwhile fails too
    "  except OSError: mark=False"
    "  t[int(n)]=(int(s[1]),mark,s[19])"
    " return t"
    ;; the nearest that carries one, past any that cannot be read; False where it met such a one and
    ;; none placed it
    "def above(t,p):"
    " seen=set();found=None"
    " while p in t and p not in seen:"
    "  seen.add(p)"
    "  if t[p][1]: return t[p][1]"
    "  if t[p][1] is False: found=False"
    "  p=t[p][0]"
    " return found"
    "def read():"
    " t=look();ours={};lost=[]"
    " for p,(up,mark,at) in t.items():"
    "  whose=mark or above(t,up)"
    "  if whose==me: ours[p]=at"
    "  elif not whose and (mark is False or whose is False): lost.append(p)"
    " return t,ours,lost"
    "t,ours,lost=read()"
    "def left():"
    " global t,lost"
    " t,now,lost=read()"
    " ours.update(now)"
    " for p in list(ours):"
    "  if p not in t or t[p][2]!=ours[p]: del ours[p]"
    " return ours"
    "def send(sig):"
    " for p in list(ours):"
    "  try: os.kill(p,sig)"
    "  except OSError: pass"
    "if end and ours:"
    " send(signal.SIGTERM)"
    " for _ in range(10):"
    "  if not left(): break"
    "  time.sleep(1)"
    " if left():"
    "  send(signal.SIGKILL)"
    "  time.sleep(1)"
    "  left()"
    "for p in sorted(ours): print(p)"
    "for p in sorted(set(lost)-set(ours)): print('undecided',p)"]))

(def ^{:malli/schema :string} own-mark
  "The variable `own-exec` gives what it runs, its value the seconds it is nido's own for: what tells
   it from a person's shell there (`nido.platform.occupancy`)."
  "NIDO_OWN_EXEC")

(defn ^{:malli/schema [:=> [:cat [:enum :asks :works] :string :string [:sequential :any] :map] [:vector :any]]}
  own-exec
  "The argv by which nido itself runs `argv` in container `container` through runtime client `cli`,
   in directory `:dir` where given. The one way nido's own code execs into a container. `kind` says
   what it is to whoever would move a session's files:

     :asks   it only looks or asks — a probe, a health check, a sign or a status question. It is
             marked, so it is nobody at work there, until `:timeout-ms`, the deadline of the call
             that makes it: past that nobody waits for it, and it is a program like any other. As
             the container's own user, the probe's, which alone can read the mark; `:user` is refused.
     :works  it may write there — a setup step, a service's init — or has no deadline. It is not
             marked: standing in a session's files, it is somebody. As `:user` where given, its
             input attached with `:stdin?`.

   What opens a shell for a person never goes through here. Pure."
  [kind cli container argv {:keys [timeout-ms user dir stdin?]}]
  (case kind
    :asks  (when (or user (not (pos-int? timeout-ms)))
             (throw (ex-info "An exec that asks has a deadline, and runs as its container's own user."
                             {:container container :argv (vec argv)})))
    :works nil)
  (-> (cond-> [cli "exec"]
        stdin? (conj "-i")
        (= :asks kind) (into ["-e" (str own-mark "=" (quot (+ timeout-ms 999) 1000))])
        user   (into ["-u" user])
        dir    (into ["-w" dir]))
      (conj container)
      (into argv)))

(defn- in-session-host
  "Run :session Enclosure `id`'s script (`session-script`) in its container through `call`: here
   where it is this process's own, else through the runtime's exec. {:gone true} where that
   container is not running, or the runtime holds none; Unavailable where this process reaches no
   runtime to exec into another container."
  [call id end?]
  (let [host (session-host id)
        argv ["python3" "-c" session-script id (if end? "end" "read") "/proc"]
        ms (if end? 60000 call-ms)]
    (cond
      (= host (own-host)) (call argv {:timeout-ms ms})
      (delegated?) {:unavailable true :why (str "a process that reaches no runtime reaches no process of " host)}
      :else (let [res (call (own-exec :asks (runtime) host argv {:timeout-ms ms}) {:timeout-ms ms})]
              (if (or (no-such? res) (not-running? res)) {:gone true} res)))))

(defn- pids-of [res]
  (vec (keep #(parse-long (str/trim %)) (str/split-lines (str (:out res))))))

(defn- session-members [call id]
  (let [res (in-session-host call id false)]
    (cond (:gone res) {:members []}
          (:unavailable res) res
          :else (if-let [why (why-not "the members' reading" res)]
                  {:unavailable true :why why}
                  {:members (pids-of res)}))))

(defn- session-end!
  "End :session Enclosure `id`. A process that may be its — its environment not to be read, and no
   ancestor of it placed anywhere — is named with the end (:undecided) rather than held against it: it
   may as well be another Enclosure's, and lasting, and no end here would ever be confirmed."
  [call id]
  (let [res (in-session-host call id true)]
    (cond (:gone res) {:ended true}
          (:unavailable res) {:ended false :why (:why res)}
          :else (if-let [why (why-not "the members' end" res)]
                  {:ended false :why why}
                  (if-let [left (seq (pids-of res))]
                    {:ended false :why (str "processes " (str/join ", " left) " of " id " still run")}
                    (let [lost (vec (keep #(some-> (re-matches #"undecided (\d+)" (str/trim %)) second parse-long)
                                          (str/split-lines (str (:out res)))))]
                      (if (empty? lost)
                        {:ended true}
                        (do (binding [*out* *err*]
                              (println (str "nido: " id " ended; whether process " (str/join ", " lost) " of "
                                            (session-host id) " was its own is undecided: its environment cannot be read")))
                            {:ended true :undecided lost}))))))))

(defn- members [call id]
  (cond
    (self? id) {:members (proc-pids)}
    (session-host id) (session-members call id)
    (delegated?) (ask-core call :members id)
    :else
    (let [res (call [(runtime) "top" id "-o" "pid"] {:timeout-ms call-ms})]
      (cond
        (or (no-such? res) (not-running? res)) {:members []}
        :else (if-let [why (why-not "container top" res)]
                {:unavailable true :why why}
                {:members (vec (keep #(parse-long (str/trim %)) (rest (str/split-lines (:out res)))))})))))

(def ^:private proc-root "/proc")

(defn- proc-file
  "What file `f` of process `pid`'s /proc directory holds, read as a stream: a length is what the
   kernel cannot tell of it, and `slurp`, which asks one, is refused for a stat."
  [pid f]
  (with-open [in (java.io.FileInputStream. (io/file proc-root (str pid) f))]
    (String. (.readAllBytes in) "UTF-8")))

(defn- stat-of
  "The state and parent's pid of process `pid` of this container, as its stat file writes them after
   the program's name; nil where there is none."
  [pid]
  (try (let [s (proc-file pid "stat")]
         (vec (take 2 (str/split (str/trim (subs s (inc (str/last-index-of s ")")))) #" "))))
       (catch Exception _ nil)))

(defn- marker-in
  "The Enclosure id process `pid` of this container carries in its environment, nil where it carries
   none of this driver's or has ended, a zombie among them; ::unread where it runs and that cannot be
   read, as for one that made itself undumpable."
  [pid]
  (try (some->> (str/split (proc-file pid "environ") #"\u0000")
                (some #(second (re-matches #"(?s)NIDO_ENCLOSURE=(.*)" %)))
                (#(when (owns? %) %)))
       (catch java.io.IOException _
         (when (and (.exists (io/file proc-root (str pid))) (not (#{"Z" "X"} (first (stat-of pid))))) ::unread))))

(defn- placed-by
  "The Enclosure id that places process `pid`: its own marker, else its nearest ancestor's — a program
   started with its environment cleared is where what started it is. Nil where the walk comes to
   `stop`, a set of pids, or to the container's first process, or finds none; ::unread where it comes
   to a process whose marker cannot be read, `pid` itself among them."
  [stop pid]
  (loop [p pid seen #{}]
    (when-not (or (nil? p) (seen p) (and (not= p pid) (or (<= p 1) (stop p))))
      (or (marker-in p)
          (recur (some-> (second (stat-of p)) parse-long) (conj seen p))))))

(defn- elsewhere
  "Which of `pids`, processes of this container, are in another Enclosure than `home`, each by its
   marker or its nearest marked ancestor's (`placed-by`), as a :session Enclosure's members are read:
   a Session's chat runs in one container with its services and with whatever else is called there.
   The walk ends at this process, whose call `pids` are of: one no process beneath it places is in
   the container's own, as a call whose marker names no Enclosure is. One whose place cannot be read
   is named apart, :unread, and says nothing of the others. A Job in a container
   of its own is never among them: no process here is its member."
  [_call home pids]
  (let [own  (if (string? home) home (if (owns? (:marker home)) (:marker home) (self-id)))
        stop #{(.pid (java.lang.ProcessHandle/current))}]
    (if-not (.exists (io/file proc-root "self"))
      {:unavailable true :why (str "no process can be read in " proc-root)}
      (let [read   (mapv (juxt identity #(placed-by stop %)) pids)
            unread (into [] (comp (filter (fn [[_ m]] (= ::unread m))) (map first)) read)]
        (cond-> {:elsewhere (into [] (comp (filter (fn [[_ m]] (and m (not= ::unread m) (not= own m)))) (map first)) read)}
          (seq unread) (assoc :unread unread))))))

(defn- running?
  "Whether container `id` runs: true, false, :gone where the runtime holds none, or the why of a
   reading that did not answer."
  [call id]
  (let [res (call [(runtime) "inspect" "--type" "container" "-f" "{{.State.Running}}" id] {:timeout-ms call-ms})]
    (cond (no-such? res) :gone
          (why-not "container inspect" res) {:why (why-not "container inspect" res)}
          :else (= "true" (str/trim (:out res))))))

(defn- end!
  "Stop container `id` — SIGTERM to its init, which forwards it to the wrapper and through it to
   the program, then SIGKILL past a ten-second grace — and confirm it no longer runs. It is not
   removed: its exit is read from it until its Attempt's outcome is recorded (`remove!`)."
  [call id]
  (cond
    (self? id)
    {:ended false :why "the operator Enclosure is the container this process runs in; nido never ends it"}
    (session-host id) (session-end! call id)
    (delegated?)
    (let [r (ask-core call :end! id)] (if (:unavailable r) {:ended false :why (:why r)} r))
    :else
    (let [stop (call [(runtime) "stop" "-t" "10" id] {:timeout-ms 60000})]
      (if-let [why (when-not (no-such? stop) (why-not "container stop" stop))]
        {:ended false :why why}
        (let [r (running? call id)]
          (cond (or (false? r) (= :gone r)) {:ended true}
                (map? r) {:ended false :why (:why r)}
                :else {:ended false :why (str "container " id " still runs after stop")}))))))

(defn- ci-worktree
  "The worktree CI Job container `id` worked in — its directory, where it is on the clutch's CI
   network — or nil for any other container, or one the runtime does not hold; {:why …} where it did
   not answer."
  [call id]
  (let [res (call [(runtime) "inspect" "--type" "container" "-f"
                   "{{json .Config.WorkingDir}}\t{{json .NetworkSettings.Networks}}" id] {:timeout-ms call-ms})]
    (cond
      (no-such? res) nil
      (why-not "container inspect" res) {:why (why-not "container inspect" res)}
      :else (let [[wd nets] (map #(try (json/parse-string %) (catch Exception _ nil))
                                 (str/split (str/trim (str (:out res))) #"\t" 2))]
              (when (and (seq wd) (contains? (or nets {}) (:network (ci-of (clutch-name)))))
                wd)))))

(defn- live-ci-jobs
  "The CI Jobs' containers of this clutch, but `id`, that have not ended and work in `worktree`: a set
   of ids, or {:why …}."
  [call id worktree]
  (let [res (call [(runtime) "ps" "-a" "--filter" (str "label=" label) "--filter" (str "label=nido.clutch=" (clutch-name))
                   "--filter" (str "network=" (:network (ci-of (clutch-name))))
                   "--filter" "status=created" "--filter" "status=running" "--filter" "status=paused"
                   "--format" "{{.Names}}"] {:timeout-ms call-ms})]
    (if-let [why (why-not "container ps" res)]
      {:why why}
      (reduce (fn [acc n]
                (let [wd (ci-worktree call n)]
                  (cond (:why wd) (reduced wd) (= worktree wd) (conj acc n) :else acc)))
              #{} (disj (into #{} (keep #(re-matches job-id-pattern (str/trim %))) (str/split-lines (str (:out res)))) id)))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string] [:maybe :string]]}
  remove-below!
  "Remove `child`, one name, and all below it from directory `dir` of the code volume, through the
   bounded call `call`: nil, also where there is none, or why not. A CI's own files are written by
   whoever its declaration runs, so `dir` is entered first and removed from only where it is itself
   the path it was asked by, never one a link leads to, and no link below it is followed."
  [call dir child]
  (cond
    (not (re-matches #"[^/\n\x00]+" child)) (str (pr-str child) " is not one name")
    (#{"." ".."} child) (str (pr-str child) " is not one name")
    :else
    (let [res (call ["sh" "-c" (str "[ -e \"$1\" ] || exit 0; cd -- \"$1\" || exit 1; "
                                    "[ \"$(pwd -P)\" = \"$1\" ] || { echo \"$1 is reached through a link\" >&2; exit 1; }; "
                                    "rm -rf -- \"./$2\"")
                     "nido-rm" dir child]
                    {:timeout-ms 300000})]
      (why-not (str "removing " dir "/" child) res))))

(def ^:private checkout-run
  "The name of one run's directory of committed checkouts (`checkout-lock`)."
  #"\d{1,20}-\d{1,9}")

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  checkout-lock
  "The lock a run holds for as long as its committed checkout `run` may be read, its own end included."
  [run]
  (str "run-checkout-" run))

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :string :boolean]]}
  ci-checkouts
  "The committed checkouts the CI runs of `worktree` left where the CI gate gave it alone, by run:
   whether a run holds it still (`checkout-lock`)."
  [worktree]
  (into {} (for [run (seq (.list (io/file (str (gate/ci-tmpdir (:code mount-points) worktree) "/run-checkouts"))))
                 :when (re-matches checkout-run run)]
             [run (some? (lock/holder (checkout-lock run)))])))

(defn- clear-checkouts!
  "Remove the committed checkouts that runs of the CI of `worktree` made and left, killed before they
   removed their own: those no run holds (`checkout-lock`). Answers nil, or that one is held still, so
   the next pass looks again. What cannot be removed at all — a file of another user's — is said and
   left: it would be refused every time."
  [call worktree]
  (let [dir (str (gate/ci-tmpdir (:code mount-points) worktree) "/run-checkouts")
        {held true left false} (update-vals (group-by val (ci-checkouts worktree)) keys)]
    (doseq [run left]
      (if-let [why (remove-below! call dir run)]
        (println "a CI run's checkout was left:" why)
        (lock/release! (checkout-lock run))))
    (when (seq held) (str "the run of checkout " (first held) " of " worktree " has not ended"))))

(defonce ^:private ci-turns
  ;; {worktree ReentrantLock}: whose turn it is with what the CI of a worktree made
  (atom {}))

(defn- in-ci-turn
  "The answer of `f`, run while no CI Job of `worktree` is being started here and nothing of its CI is
   being removed; that of `busy` where that does not come within `wait-ms`. A CI takes over what an
   earlier one of its worktree left by its names, so a start and a removal of it may not cross. One
   process makes both, for every CI Job: the clutch's core."
  [worktree wait-ms f busy]
  (let [k (str/replace (str worktree) #"/+$" "")
        ^ReentrantLock l (get (swap! ci-turns update k #(or % (ReentrantLock.))) k)]
    (if (.tryLock l (long wait-ms) TimeUnit/MILLISECONDS)
      (try (f) (finally (.unlock l)))
      (busy))))

(defn- clear-worktrees-ci!
  "`clear-ci!`'s work, for the ended CI Job `id` of worktree `wt`, in that worktree's turn. A container
   and a network go by the id that was listed, so one made since under the same name stays; a volume,
   which has only its name, goes while that name is still the Job's it was listed as."
  [call id wt]
  (let [others (live-ci-jobs call id wt)
        of-jobs (fn [argv]
                  (let [res (call (into [(runtime)] (concat argv ["--filter" (str "label=" gate/owner-label "=" (clutch-name) ":" wt)]))
                                  {:timeout-ms call-ms})]
                    (if-let [why (why-not (str/join " " (take 2 argv)) res)]
                      {:why why}
                      (let [made (vec (for [l (str/split-lines (str (:out res)))
                                            :let [[ref n by] (str/split (str/trim l) #"\t" 3)]
                                            :when (and (str/starts-with? (str n) "ci-") (re-matches job-id-pattern (str by)))]
                                        [ref by]))
                            ;; again: a start whose call ran out of time may have made its container since
                            live (if (seq made) (live-ci-jobs call id wt) #{})]
                        (if (:why live) live {:made (when (empty? live) made)})))))
        by     (str "{{.Label \"" gate/maker-label "\"}}")
        clear  (fn [what list-argv rm-argv still?]
                 (let [{:keys [why made]} (of-jobs list-argv)
                       asked (map (juxt first still?) made)]
                   (or why
                       (some (comp :why second) asked)
                       (when-let [refs (seq (keep (fn [[ref still]] (when still ref)) asked))]
                         (let [res (call (into [(runtime)] (concat rm-argv refs)) {:timeout-ms 120000})
                               err (str (:err res))]
                           (when-not (re-find #"(?i)in use|active endpoints|no such|not found" err)
                             (why-not (str "removing the CI's " what) res)))))))
        ;; a volume has no id: asked again, right before, whether that name is still that Job's
        still-made (fn [[n maker]]
                     (let [res (call [(runtime) "volume" "inspect" "--format"
                                      (str "{{index .Labels \"" gate/owner-label "\"}}\t{{index .Labels \"" gate/maker-label "\"}}")
                                      n]
                                     {:timeout-ms call-ms})]
                       (when-not (re-find #"(?i)no such volume" (str (:err res)))
                         (if-let [why (why-not "volume inspect" res)]
                           {:why why}
                           (= (str (clutch-name) ":" wt "\t" maker) (str/trim (str (:out res))))))))]
    (cond
      (:why others) (:why others)
      (seq others) nil
      :else
      (or (clear "containers" ["ps" "-a" "--no-trunc" "--format" (str "{{.ID}}\t{{.Names}}\t" by)] ["rm" "-f" "-v"] any?)
          (clear "networks" ["network" "ls" "--no-trunc" "--format" (str "{{.ID}}\t{{.Name}}\t" by)] ["network" "rm"] any?)
          (clear "volumes" ["volume" "ls" "--format" (str "{{.Name}}\t{{.Name}}\t" by)] ["volume" "rm"] still-made)
          (clear-checkouts! call wt)))))

(defn- clear-ci!
  "Remove what the CI of the ended CI Job `id` made and left — a run killed before its own teardown —
   its ci-* containers with their anonymous volumes, then its networks and volumes: those the CI gate
   labelled as this worktree's (`gate/owner-label`) and as asked for by a Job (`gate/maker-label`),
   never by the session, whose own CI containers are its own. Last, the committed checkouts its run left
   (`clear-checkouts!`). Nothing while another CI Job of the worktree has not ended, whoever made it: they
   share names, and one takes over the containers another made as they are, their label with them, so
   the last to end clears for all; and none starts meanwhile (`in-ci-turn`). One still in use by a
   container that is not theirs is left. Answers nil, or why something was left to be tried again."
  [call id]
  (let [wt (ci-worktree call id)]
    (cond
      (nil? wt) nil
      (:why wt) (:why wt)
      :else
      (in-ci-turn wt 2000
       #(clear-worktrees-ci! call id wt)
       (fn [] (str "a CI Job of " wt " is being started, which may take over what this one left"))))))

(defn- remove-container!
  "Remove container `id` in a process that reaches the runtime, with the anonymous volumes its image
   declares — a named one stays — once what its CI left is gone: while that fails the container stays,
   and the next pass tries again."
  [call id]
  (if-let [why (clear-ci! call id)]
    {:removed false :why why}
    (let [rm (call [(runtime) "rm" "-f" "-v" id] {:timeout-ms 60000})]
      (if-let [why (when-not (no-such? rm) (why-not "container rm" rm))]
        {:removed false :why why}
        {:removed true}))))

(declare give-up! being-made?)

(defn- remove!
  "Forget container `id`: nothing makes it afterwards, a start of it the core still makes for
   another process among them, which is waited out by asking again."
  [call id]
  (cond
    (self? id)
    {:removed false :why "the operator Enclosure is the container this process runs in"}
    ;; nothing of it is kept past its end: it is processes, not a container
    (session-host id) {:removed true}
    (delegated?)
    (let [r (ask-core call :remove! id)] (if (:unavailable r) {:removed false :why (:why r)} r))
    :else
    ;; given up before it is looked for: a start that arrives after is refused, and one before is
    ;; seen being made
    (do (give-up! id ::core)
        (if (being-made? id)
          {:removed false :why (str "container " id " is still being made; it is removed once it is")}
          (remove-container! call id)))))

(defn- exit-status
  "How container `id` ended, as the runtime recorded it: {:exit n} — with :oom-killed where the
   kernel killed it for memory — once it has exited, {:running true} while it runs, {:gone true}
   once the runtime holds no such container; or Unavailable."
  [call id]
  (cond
    (self? id) {:running true}
    (session-host id) {:unavailable true :why "a Session's chat Enclosure keeps no exit of its own"}
    (delegated?) (ask-core call :exit-status id)
    :else
    (let [res (call [(runtime) "inspect" "--type" "container" "-f" "{{.State.Status}}|{{.State.ExitCode}}|{{.State.OOMKilled}}" id]
                    {:timeout-ms call-ms})]
      (cond
        (no-such? res) {:gone true}
        :else (if-let [why (why-not "container inspect" res)]
                {:unavailable true :why why}
                (let [[status code oom] (str/split (str/trim (:out res)) #"\|")]
                  (if (#{"exited" "dead"} status)
                    (cond-> {:exit (or (parse-long (str code)) -1)} (= "true" oom) (assoc :oom-killed true))
                    {:running true})))))))

(defn- read-bytes [path]
  (try (String. (Files/readAllBytes (Paths/get (str path) (make-array String 0))) "UTF-8")
       (catch Exception _ nil)))

(def ^:private full-ids
  "Each Job container's full id, by Enclosure id, as the runtime last listed them: what its cgroup
   is named by."
  (atom {}))

(defn- cgroup-dirs
  "Where container `full-id`'s cgroup lies in the runtime's tree mounted at `root`: a Job's under the
   Jobs' cgroup parent — systemd's cgroup driver nests it under nido.slice as docker-<id>.scope,
   cgroupfs places it directly — and one started with no parent named under the driver's own."
  [root full-id]
  [(str root "/nido.slice/" job-cgroup-parent "/docker-" full-id ".scope")
   (str root "/" job-cgroup-parent "/docker-" full-id ".scope")
   (str root "/" job-cgroup-parent "/" full-id)
   (str root "/system.slice/docker-" full-id ".scope")
   (str root "/docker/" full-id)])

(defn- full-id-of
  "Job container `id`'s full id, as {:full id}: the runtime is asked for every Job container's in one
   listing, and again only for one it has not named before. {:gone true} where the runtime runs no
   such container; or {:why why} where its tree of cgroups is not mounted here (every container nido
   starts mounts it read-only, `host/runtime-cgroup-root`) or it does not say."
  [call id]
  (cond
    (not (.isDirectory (io/file host/runtime-cgroup-root)))
    {:why "the runtime's cgroups are not mounted here"}
    (get @full-ids id) {:full (get @full-ids id)}
    :else
    (let [r (call [(runtime) "ps" "--no-trunc" "--filter" (str "label=" label) "--format" "{{.ID}}\t{{.Names}}"]
                  {:timeout-ms call-ms})]
      (if-let [why (why-not "container ps" r)]
        {:why why}
        (let [seen (into {} (keep (fn [l] (let [[full n] (str/split (str/trim l) #"\t" 2)]
                                            (when (and (re-matches #"[0-9a-f]{64}" (str full)) (re-matches job-id-pattern (str n)))
                                              [n full]))))
                         (str/split-lines (str (:out r))))]
          (swap! full-ids #(into (if (> (count %) 512) {} %) seen))
          (if-let [full (get seen id)] {:full full} {:gone true}))))))

(defn- cgroup-peak
  "The memory peak of the container `full-id`, from its own cgroup's memory.peak in the runtime's
   tree, or nil where it cannot be read."
  [full-id]
  (some #(some-> (read-bytes (str % "/memory.peak")) str/trim parse-long)
        (cgroup-dirs host/runtime-cgroup-root full-id)))

(defn- cgroup-used
  "The memory the container `full-id` uses now, from its cgroup in the runtime's tree, as the
   gate counts it: what it holds less its file cache, active and not, which the kernel takes back
   and what the host has available counts already — counted here too, it would be free twice. Shared
   memory, a database's buffers, is no file cache and stays. nil where it cannot be read."
  [full-id]
  (some (fn [d]
          (when-let [held (some-> (read-bytes (str d "/memory.current")) str/trim parse-long)]
            (let [stat (read-bytes (str d "/memory.stat"))]
              (max 0 (- held (reduce + 0 (keep #(some-> (re-find (re-pattern (str "(?m)^" % " (\\d+)")) (str stat)) second parse-long)
                                               ["inactive_file" "active_file"])))))))
        (cgroup-dirs host/runtime-cgroup-root full-id)))

(def ^:private cpu-window-ms
  "The least time a CPU figure is measured over: over less, one burst reads as what the container
   uses."
  1000)

(def ^:private cpu-readings
  "The last reading of each Job container's CPU this process kept, by full id: {:at <nanoTime>
   :usec <the CPU time it had used> :pct <its share since the reading before, once there is one>}."
  (atom {}))

(defn- cgroup-cpu
  "The CPU share of the container `full-id`, a whole percent (100 is one core), from the CPU time
   its cgroup counts: over the time since this process's reading before, or that reading's figure
   where less than `cpu-window-ms` has passed. nil at the first reading and where it cannot be read."
  [full-id]
  (when-let [usec (some #(some->> (read-bytes (str % "/cpu.stat")) (re-find #"(?m)^usage_usec (\d+)") second parse-long)
                        (cgroup-dirs host/runtime-cgroup-root full-id))]
    (let [now (System/nanoTime)]
      (get-in (swap! cpu-readings
                     (fn [m]
                       (let [{:keys [at] was :usec} (get m full-id)
                             ms (when at (quot (- now (long at)) 1000000))]
                         (if (and ms (< ms (long cpu-window-ms)))
                           m
                           (assoc (if (> (count m) 512) {} m) full-id
                                  (cond-> {:at now :usec usec}
                                    ms (assoc :pct (max 0 (Math/round (/ (- usec (long was)) (* ms 10.0)))))))))))
              [full-id :pct]))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string]] [:maybe :boolean]]}
  populated?
  "Whether the cgroup of Job container `id` holds a process now: true where the kernel says so, read
   without asking the runtime of that container; nil where that is not known here — an id of no Job
   container, a process that reaches no runtime, a cgroup that cannot be read or is gone — for the
   caller to ask the runtime (`members`)."
  [call id]
  (when (and (re-matches job-id-pattern (str id)) (not (delegated?)))
    (when-let [full (:full (full-id-of call id))]
      (when (some #(some->> (read-bytes (str % "/cgroup.events")) (re-find #"(?m)^populated 1$"))
                  (cgroup-dirs host/runtime-cgroup-root full))
        true))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe [:map-of :string :int]]]}
  ci-used
  "{Job container id bytes}: the memory the containers each CI Job's CI created use now, by the Job
   they were asked for by (`gate/maker-label`), through the bounded call `call`; nil where they
   could not be listed, which is not that there are none. The runtime lists them; what each uses is read off its cgroup, since the
   clutch's gate answers for none of them."
  [call]
  (let [res (call [(runtime) "ps" "--no-trunc" "--filter" (str "label=" gate/maker-label)
                   "--format" (str "{{.ID}}\t{{.Label \"" gate/maker-label "\"}}")]
                  {:timeout-ms call-ms})]
    (when (= 0 (:exit res))
      (reduce (fn [m l]
                (let [[id by] (str/split (str/trim l) #"\t" 2)]
                  (if (and (re-matches #"[0-9a-f]{64}" (str id)) (re-matches job-id-pattern (str by)))
                    (update m by (fnil + 0) (or (cgroup-used id) 0))
                    m)))
              {} (str/split-lines (str (:out res)))))))

(defn- always-on-here
  "`always-on`, read in a process that reaches the runtime."
  [call]
  (let [c       (clutch-name)
        by-name (into #{} (map #(str "nido-" c "-" %)) ["gate" "ci-gate" "signer"])
        said    ["nido.clutch" "nido.role" "nido.service"]
        res     (call [(runtime) "ps" "--no-trunc" "--format"
                       (str/join "\t" (into ["{{.ID}}" "{{.Names}}"] (map #(str "{{.Label \"" % "\"}}")) said))]
                      {:timeout-ms call-ms})
        ids     (when (= 0 (:exit res))
                  (for [l (str/split-lines (str (:out res)))
                        :let [[id n & labels] (str/split l #"\t" -1)
                              labels (zipmap said labels)]
                        :when (and (re-matches #"[0-9a-f]{64}" (str id))
                                   (or (by-name n)
                                       (and (#{"core" "intake" "dashboard" "cli" "service"} (get labels "nido.role"))
                                            (gate/fits-name? c n labels))))]
                    id))
        used    (map cgroup-used ids)]
    (when (and (= 0 (:exit res)) (every? some? used)) (reduce + 0 used))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe :int]]}
  always-on
  "The memory the clutch's containers that are always up use now, together, in bytes, through the
   bounded call `call`: its core, intake, dashboard and cli, its projects' services, its two gates and
   its signer — what no Job's end gives back. One counts only under the name nido gives it
   (`gate/fits-name?`), its labels alone being anyone's to write. Each is read off its cgroup; where one listed cannot be
   read there is no figure, one that ended since it was listed among them: the next listing no longer
   names that one. A process that reaches no runtime asks the core (`delegated?`). 0 where the
   runtime lists none; nil where it, or the core, does not say, or one could not be read."
  [call]
  (if (delegated?)
    (:bytes (ask-core call :always-on nil))
    (always-on-here call)))

(defn- sample [call id]
  (cond
    (self? id)
    (if-let [m (some-> (read-bytes "/sys/fs/cgroup/memory.current") str/trim parse-long)]
      {:usage (cond-> {:mem-bytes {:value m :partial false}}
                (some-> (read-bytes "/sys/fs/cgroup/memory.peak") str/trim parse-long)
                (assoc :mem-peak {:value (parse-long (str/trim (read-bytes "/sys/fs/cgroup/memory.peak")))
                                  :partial false}))}
      {:unavailable true :why "this container's cgroup could not be read"})
    (session-host id)
    {:unavailable true :why "a Session's chat Enclosure is measured as the container it runs in"}
    ;; read every few seconds while a Job runs: not worth a round trip through the core
    (delegated?)
    {:unavailable true :why "a process that reaches no runtime reads no Job container's usage"}
    :else
    ;; Its own cgroup says all of it at once. Never the runtime's `stats`: it measures for two seconds
    ;; before it answers, and the gate reads every running Job before it admits one.
    (loop [{:keys [full gone why]} (full-id-of call id) again? true]
      (cond
        gone {:usage {}}
        why  {:unavailable true :why why}
        :else
        (if-let [used (cgroup-used full)]
          (let [peak (cgroup-peak full) cpu (cgroup-cpu full)]
            {:usage (cond-> {:mem-bytes {:value used :partial false}}
                      cpu  (assoc :cpu-pct {:value cpu :partial false})
                      peak (assoc :mem-peak {:value peak :partial false}))})
          ;; ended since it was named, or in a cgroup that cannot be read: a new listing tells which
          (if again?
            (do (swap! full-ids dissoc id) (recur (full-id-of call id) false))
            {:unavailable true :why (str "the cgroup of container " id " could not be read")}))))))

(defn- listed
  "The Enclosure ids of this clutch's Job containers `docker ps` lists under `filters`: those named
   as their label says, which a build's step, labelled by its Dockerfile, is not."
  [call what filters]
  (let [res (call (-> [(runtime) "ps"]
                      (into (when (seq filters) ["-a"]))
                      (into (mapcat (fn [f] ["--filter" f])) (concat [(str "label=" label)
                                                                      (str "label=nido.clutch=" (clutch-name))]
                                                                     filters))
                      (into ["--format" (str "{{.Names}}\t{{.Label \"" label "\"}}")]))
                  {:timeout-ms call-ms})]
    (if-let [why (why-not what res)]
      {:unavailable true :why why}
      {:ids (into #{} (keep #(let [[n id] (str/split (str/trim %) #"\t" 2)] (when (= n id) (re-matches job-id-pattern (str id)))))
                  (str/split-lines (str (:out res))))})))

(defn- live [call]
  (if (delegated?)
    {:unavailable true :why "a process that reaches no runtime lists no Job containers"}
  (let [r (listed call "container ps" [])]
    (if (:unavailable r) r {:live (:ids r)}))))

(defn- exited
  "This clutch's Job containers that hold no process — exited, dead, or created and never
   started: `docker ps -a` ORs repeated filters of one key and ANDs different keys."
  [call]
  (if (delegated?)
    {:unavailable true :why "a process that reaches no runtime lists no Job containers"}
  (let [r (listed call "container ps -a" ["status=exited" "status=dead" "status=created"])]
    (if (:unavailable r) r {:exited (:ids r)}))))


(def ^:private delegated-start-ms
  "How long the core's start of a Job's container on another process's behalf may take: as long as
   one the job launcher makes for itself, NIDO_JOB_START_MS or five minutes."
  (or (some-> (System/getenv "NIDO_JOB_START_MS") parse-long) (* 5 60 1000)))

(defn- image-id-of
  "The content id (sha256:<id>) image `image` names now, through the bounded call `call`; nil where
   the runtime holds none such. An anchor (`nido-pin:<hex>`) names `sha256:<hex>` by its spelling
   alone, whether or not the tag exists: only that id is looked up."
  [call image]
  (let [image (if-let [[_ hex] (re-matches #"nido-pin:([0-9a-f]{64})" (str image))] (str "sha256:" hex) image)
        res (call [(runtime) "image" "inspect" "-f" "{{.Id}}" image] {:timeout-ms call-ms})
        id  (str/trim (str (:out res)))]
    (when (and (= 0 (:exit res)) (re-matches #"sha256:[0-9a-f]{64}" id)) id)))

(defn- working-dir-of
  "The directory container `n` was started in (its -w), through the bounded call `call`; nil where
   it cannot be read."
  [call n]
  (let [res (call [(runtime) "inspect" "--type" "container" "-f" "{{.Config.WorkingDir}}" n] {:timeout-ms call-ms})]
    (when (= 0 (:exit res)) (not-empty (str/trim (str (:out res)))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] [:maybe :string]]}
  ci-scope-refusal
  "Why a container working in `own` (its -w; nil unread) may not have a CI Job started in `dir`, or
   nil where it may: `dir` is `own` or below it, and `own` a directory below the code volume — a
   worktree — never the volume itself. Pure."
  [own dir]
  (let [norm #(some-> % str (str/replace #"/+$" ""))
        own (norm own) dir (norm dir)
        code (:code mount-points)]
    (when-not (and own dir
                   (str/starts-with? own (str code "/"))
                   (not (str/includes? own "/../"))
                   (not (str/includes? dir "/.."))
                   (or (= dir own) (str/starts-with? dir (str own "/"))))
      (str "a CI Job works in the asker's own worktree (" (or own "unread") ") or below it, not " (pr-str dir)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]}
  job-caps
  "The caps a Job's container another process asked for is started with: the Job class's own
   (`default-caps`), lowered where `asked` names less, never raised, never absent; :ci kept, with
   the project command it runs (:ci-command, whose declaration says what its containers may take),
   :reads-only kept whatever it says, so that one that cannot be met is refused (`reads-only-refusal`)
   and never dropped, and :image where it names an image a Job may ask for (`asked-image`), any other dropped. Pure."
  [asked]
  (let [{:keys [memory tasks]} (default-caps :job)
        lower (fn [cap v] (if (and (int? v) (pos? v)) (min cap v) cap))]
    (cond-> {:memory (lower memory (:memory asked)) :tasks (lower tasks (:tasks asked))}
      (true? (:ci asked)) (assoc :ci true)
      (some? (:reads-only asked)) (assoc :reads-only (:reads-only asked))
      (and (true? (:ci asked)) (ci-command? (:ci-command asked))) (assoc :ci-command (:ci-command asked))
      (asked-image asked) (assoc :image (asked-image asked)))))

;; ── a start asked for, and given up ──────────────────────────────────────────

(defonce ^:private delegated-starts
  ;; {:making {start [id asker]} — the starts under way for other processes, each its own entry though
  ;;  several may name one container; asker ::core for one on the core's control socket —
  ;;  :given-up {[id asker] at} — the containers whose end each asked for while the runtime held none}
  (atom {:making {} :given-up {}}))

(def ^:private given-up-ms
  "How long an end asked for before its container was made is kept: past any start's deadline."
  (* 2 delegated-start-ms))

(def ^:private ^:dynamic *end-waits-ms*
  "How long an asked-for end waits for the start of that container to return before it answers that it
   is not confirmed."
  60000)

(defn- given-up? [id asker]
  (let [m (:given-up @delegated-starts)] (or (contains? m [id ::core]) (contains? m [id asker]))))
(defn- being-made? [id] (boolean (some #(= id (first %)) (vals (:making @delegated-starts)))))
(defn- making? [id asker]
  (if (= ::core asker) (being-made? id) (boolean (some #{[id asker]} (vals (:making @delegated-starts))))))

(defn- give-up!
  "Keep that `asker` asked for the end of container `id`, which the runtime does not hold yet; given
   up by ::core, the core itself, it is so for every asker."
  [id asker]
  (let [now (System/currentTimeMillis)]
    (swap! delegated-starts update :given-up
           (fn [m] (assoc (into {} (remove (fn [[_ at]] (< at (- now given-up-ms)))) m) [id asker] now)))
    nil))

(defn- made!
  "The answer of `run`, which starts container `id` for `asker`: refused where its end was asked for
   before, and where that was asked for meanwhile the container is ended and removed. `run` returns
   once the runtime's client has answered or been killed at its deadline, so once `id` is no longer
   being made no client is left to ask for its start: a container the runtime makes later from what
   that client had sent is never started, and one whose start it had sent is there to be removed."
  [call id asker run]
  (let [start (Object.)]
    (swap! delegated-starts assoc-in [:making start] [id asker])
    (try
      (if (given-up? id asker)
        {:refused (str "the start of container " id " was given up before it was made")}
        (let [answer (run)]
          (if (given-up? id asker)
            (let [{:keys [ended why]} (end! call id)]
              (when ended (remove-container! call id))
              {:exit -1 :err (str "the start of container " id " was given up; "
                                  (if ended "it was ended" (str "whether it was ended is not known: " why)))})
            answer)))
      (finally (swap! delegated-starts update :making dissoc start)))))

(defn- await-made
  "Wait, for `*end-waits-ms*`, until container `id` is no longer being made for `asker` — for ::core,
   for anyone; whether it is not."
  [id asker]
  (let [until (+ (System/currentTimeMillis) *end-waits-ms*)]
    (loop []
      (cond (not (making? id asker)) true
            (> (System/currentTimeMillis) until) false
            :else (do (Thread/sleep 100) (recur))))))

(defn- end-asked!
  "End container `id` for `asker`, one being made for it once it is: `made!` ends that one, so its end
   is confirmed only once its start has returned."
  [call id asker]
  (when (or (making? id asker) (= :gone (running? call id))) (give-up! id asker))
  (if (await-made id asker)
    (end! call id)
    {:ended false :why (str "container " id " is still being made; it is ended once it is")}))

(defn- remove-asked!
  "Remove container `id` for `asker`, and see that no start of it that `asker` asked for — for ::core,
   that anyone did — makes it afterwards: one under way is waited for, and one that has not reached the core yet is refused."
  [call id asker]
  (give-up! id asker)
  (if (await-made id asker)
    (remove-container! call id)
    {:removed false :why (str "container " id " is still being made; it is removed once it is")}))

(defn ^{:malli/schema [:=> [:cat fn? :map [:? :map]] :map]}
  answer-delegated
  "The core's answer to runtime command `verb` a process that reaches no runtime asked of it
   (`delegated?`), `arg` naming the Job container it is for, made through the bounded call `call`
   as for a Job of the core's own. `opts` says who asks: {:privileged? true} for one on the core's
   control socket (the dashboard, the cli, intake), else {:asker name} — the container its token
   names (`asker-of`), without which nothing is answered.

   :run starts `arg`'s argv detached in the Job container `arg` names, shaped by the core alone:
   this process's image (or the session image recorded for its directory), volumes, clutch, user
   and network, the Job class's caps (`job-caps`), a token of its own, the credentials the core
   hands every Job, and of `env` (the asking process's values of the names it passed) only the
   names `asker-env?` admits — so nothing an asker passes reaches the core's own runtime CLI's
   environment but those — labelled nido.opener=<asker>; answering {:exit :err}. :members,
   :exit-status, :end! and :remove! answer as this driver does — for an asker that is not
   privileged, only of a Job container that asker opened. An :end! of one still being made for that
   asker — for a privileged one, for anyone — or not yet asked for, holds: it is ended and removed once made, or not made; a :remove! answers
   that it is removed only once no such start is under way. A :run that names a Claude account runs
   under the one a call goes to now, without one where the clutch has none to give, and is refused
   where that could not be read. :always-on, of no container,
   answers {:bytes n} (`always-on`). Refuses anything that names no Job
   container of the runtime's — an :operator one included — or any other verb."
  ([call req] (answer-delegated call req {:privileged? true}))
  ([call {:keys [verb arg env]} {:keys [privileged? asker asker-labels]}]
   (let [id (if (map? arg) (:id arg) arg)
         ;; whose starts an end or a removal holds back: the control socket's asker acts for the core
         by (if privileged? ::core asker)]
     (cond
       (not (or privileged? (seq asker)))
       {:refused "the core answers a Job's runtime command only for a container its token names"}

       ;; a figure of the whole clutch's, no container's: any asker sizes its work by it
       (= :always-on verb) {:bytes (always-on-here call)}

       (not (and (string? id) (re-matches job-id-pattern id)))
       {:refused (str "the core acts only on a Job's container, and " (pr-str id) " names none")}

       (= :run verb)
       (let [{:keys [caps attempt dir argv]} arg
             raw env
             env (into {} (filter (fn [[k v]] (and (string? k) (string? v)
                                                   (or (asker-env? k) (some #{k} turn-vars)))))
                       raw)
             scope (if privileged? env (scoped-env (or asker-labels {}) env))
             env   (if privileged? env (told-env scope attempt env))
             ;; an asker that wants its Job to run an agent names an account: the core picks the
             ;; one a call runs under now, as for its own Jobs — never the asker's choice
             {:keys [account unread]}
             (when (seq (get raw "NIDO_CLAUDE_ACCOUNT"))
               (try (accounts/for-call (System/currentTimeMillis))
                    (catch Exception e {:unread (or (ex-message e) (str (class e)))})))
             env (cond-> env account (assoc "NIDO_CLAUDE_ACCOUNT" account))]
         (cond
           ;; that is no clutch without an account: a Job of the core's own does not start then either
           unread
           {:refused (str "the Claude accounts could not be read: " unread)}
           (not (and (sequential? argv) (seq argv) (every? string? argv)))
           {:refused "a Job's container is started with an argv of strings"}
           (not (or (nil? dir) (and (string? dir) (str/starts-with? dir "/") (not (str/includes? dir "\n")))))
           {:refused "a Job's container works in an absolute directory"}
           (unshared {} {:dir dir :argv argv})
           {:refused (unshared {} {:dir dir :argv argv})}
           ;; a CI Job's directory is its CI scope (what the CI gate binds from): an asker gives
           ;; one only its own worktree, or a directory below it
           (and (not privileged?) (true? (:ci caps)) (ci-scope-refusal (working-dir-of call asker) dir))
           {:refused (ci-scope-refusal (working-dir-of call asker) dir)}
           ;; an image asked by its nido name is run by the id the name holds now
           (and (asked-image caps) (nil? (image-id-of call (asked-image caps))))
           {:refused (str "there is no image " (asked-image caps))}
           (and (some? (:reads-only caps)) (reads-only-refusal (:reads-only caps) (true? (:ci caps))))
           {:refused (reads-only-refusal (:reads-only caps) (true? (:ci caps)))}
           :else
           (let [{run :argv added :env why ::unmade}
                 ;; thrown as its argv is put together: nothing was started, and the asker is told so
                 (try (job-run {:id id :caps (job-caps caps)} argv
                               {:dir dir :env env :scope scope :attempt (some-> attempt str)
                                :image-id (some->> (asked-image caps) (image-id-of call))
                                :opener (when-not privileged? asker)})
                      (catch Exception e {::unmade (or (ex-message e) (str (class e)))}))
                 start #(let [res (call run {:timeout-ms delegated-start-ms :env (merge env added)})]
                          {:exit (or (:exit res) -1)
                           :err (str/trim (str (:err res) (when (:timed-out res) " the start did not end within its deadline")
                                               (:message res)))})]
             (if why
               {:refused why}
               (made! call id by
                      (if (true? (:ci caps))
                        #(in-ci-turn dir delegated-start-ms start
                                     (fn [] {:exit -1 :err (str "what an earlier CI Job of " dir " left is still being removed")}))
                        start))))))

       (not (#{:members :exit-status :end! :remove!} verb))
       {:refused (str "no runtime command " (pr-str verb))}

       ;; fails closed: a runtime that does not say who opened it lets no asker act on it
       :else
       (let [o (when-not privileged? (opener-of call id))]
         (cond
           (and (not privileged?) (nil? o))
           {:unavailable true :why (str "the runtime did not say who opened container " id)}
           (not (or privileged? (= ::gone o) (= o asker)))
           {:refused (str "container " id " is not one " asker " opened")}
           (= :members verb) (members call id)
           (= :exit-status verb) (exit-status call id)
           (= :end! verb) (end-asked! call id by)
           :else (remove-asked! call id by)))))))

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        owns?
   ;; the class an id names alone — a Job's container, the container a process runs in, or a
   ;; Session's chat in one — so Metrology's units read back as their class
   ;; (`nido.platform.enclosure/class-of`)
   :class-of     #(cond (self? %) :operator (session-host %) :session :else :job)
   ;; a Job's container has a network of its own; the other two share this process's
   :reached-at   #(if (or (self? %) (session-host %)) "localhost" (str %))
   :available?   #(on-path? (runtime))
   ;; Read by `live` outside the runtime only where an image is named for Job containers, so a
   ;; host whose runtime is installed but runs no Job of nido's never reads it.
   :present?     #(and (some? (System/getenv "NIDO_CONTAINER_IMAGE")) (on-path? (runtime)))
   :capabilities capabilities
   :new-id       new-id
   :past-id      past-id
   :default-caps default-caps
   :wrap         wrap
   :refused-start? refused-start?
   :members      members
   :elsewhere    elsewhere
   :end!         end!
   :remove!      remove!
   :exit-status  exit-status
   :sample       sample
   :live         live
   :exited       exited})
