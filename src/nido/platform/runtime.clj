(ns nido.platform.runtime
  "A clutch as containers on nido's runtime (OrbStack's VM on a Mac, Docker on Linux): what runs,
   how it is brought up, and how it moves onto another release.

   A clutch is its named volumes, three networks and seven long-lived containers, every one from the
   release image — run by its content id, `sha256:<id>` (`pin-image`), never by the tag
   `nido:<tag>` it was built under, so a retag changes nothing that runs — but the gate's own run:

     nido-<c>-gate       nido's Docker gate (`nido.platform.docker-gate`), the runtime's socket
                         mounted; on the clutch's API network alone
     nido-<c>-core       the core: murmur.db and core.sock in its home on the machine volume
                         (/nido/machine/homes/<c>), ctl.sock on the control volume; on both networks
     nido-<c>-intake     the intake host; on both networks
     nido-<c>-dashboard  the dashboard, published on the host's loopback at the clutch's port
     nido-<c>-cli        where a person's verbs run (`docker exec`); no runtime API
     nido-<c>-ci-gate    the CI gate (the runtime's socket mounted), on the CI network
                         nido-<c>-ci alone: CI's own Docker, for sessions and :ci Jobs
     nido-<c>-signer     the signer (resources/runtime/nido-signer): alone with the volume of the
                         clutch's signing key, on no network, an ssh-agent's socket on a volume of
                         its own that everything which commits mounts read-only

   The gate answers only the core, intake, the upgrader and verb containers (the API network,
   nido-<c>-api), and of them only the core and the upgrader act on the clutch's own; sessions and :ci Jobs
   reach the CI gate (nido-<c>-ci); everything of the clutch shares nido-<c>. Each container runs as the clutch's user with a HOME of its own on
   tmpfs, the clutch's volumes mounted at fixed paths and the runtime's cgroup tree read-only, which
   admission and Metrology read the machine from (as a Job's container does), its restart
   policy unless-stopped, and a stable hostname — its name — so a core started again under it
   takes back the Jobs its predecessor started (`nido.core.turn/adopt!`). What a clutch was
   brought up with — its user, its port, its volumes — is kept as labels on each of its
   containers (nido.role, nido.clutch, nido.user, nido.port, nido.volumes), so an upgrade reads
   them back off the running core and replaces each container with the same settings on another
   image.

   An upgrade runs in a container of its own, nido-<c>-upgrade, on the API network, from the
   release that runs (`start-upgrader!`): it stops the core and keeps it, starts the new release's
   core under the same name and hostname on the same home volume, and keeps it only once it
   serves; then it replaces intake and the dashboard and keeps them only once intake writes a
   heartbeat and the dashboard answers, and last the cli, once the verdict is out. On any failure
   before the verdict every container is put back as it was. Running Job containers are never
   touched: the core that serves afterwards takes them back. Nor are the gates: a gate's code never
   comes from inside the clutch, and only the person replaces the gates, from the runtime's host
   with its own socket, onto a release built from a checkout they name (`replace-gates!`,
   `nido:runtime:gates:replace`), the signer with them. The release is built from a clean export of a commit nido's main
   holds — fetched from the URL the release's image carries into a store on the control volume
   (`origin-store`, `fetch-origin!`), never from a checkout, its configuration or the projects
   registry, all of which a Job can write (`tasks.nido-container/upgrade-run`) — and the clutch's
   own containers load jars from their image alone (resources/runtime/release.Dockerfile,
   `clutch-mounts`). Its name is its lock: a second upgrade of a clutch cannot start while one
   runs. What it sets aside is recorded on the control volume before anything is stopped
   (`aside-file`), so an upgrade cut off — killed, a reboot — is put back: by the core, which looks
   as it starts, before it opens its store, and every five minutes after (`recover-if-cut-off!`), or, where it left no core running, the core by
   intake, after which the core recovers the rest. The cli reaches no runtime and recovers nothing;
   a person's `nido core:upgrade` there, while a cut-off upgrade is recorded, is refused, its
   upgrader putting the cut-off one back first.

   Within the clutch's gate, only the core and the upgrader create, rename to, act on (but to read)
   or remove the clutch's own containers, join the API network, build, tag or remove a release,
   census or anchor image, or create a container mounting the secrets volume, the control volume
   (but its images/, which a verb's container mounts) or the history; a verb's container still
   builds and tags session images (nido-session-*, nido-ref:*), whose containers it creates anyway
   (`nido.platform.docker-gate`).

   Who may ask what. ctl.sock — mounted by the core, intake, the dashboard, the cli and the
   upgrader alone — is the privileged socket: upgrades, and every session verb. core.sock, which
   every container of the clutch mounts, answers only a container whose token the core handed it,
   and then only for what that container may do: its own Jobs, its own session and its
   workstream's sessions (others' only `up`), the census image, its Claude token, and putting the
   clutch onto a landing of nido's main — built from a clean export of what the store on the control
   volume fetched from the URL the image carries. The token is a cheap separation, not a boundary: inside a
   clutch Jobs and sessions are as trusted as an agent on the host, which reads every clutch's home
   on the machine volume. The boundary held is the runtime host and its Docker daemon, which only
   the gates reach.

   Every runtime command is made through the bounded call its caller hands it, so the same code
   runs on the host (the bootstrap: the runtime's own CLI) and in the runtime (through the gate).

   HIDES the container names, networks, labels, mounts and argv, and the order of the upgrade."
  (:require [cheshire.core :as json]
            [clojure.edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.chat :as chat]
            [nido.platform.clutch :as clutches]
            [nido.platform.config :as config]
            [nido.platform.core :as core]
            [nido.platform.docker-gate :as gate]
            [nido.platform.enclosure.container :as container]
            [nido.platform.host :as host]
            [nido.platform.occupancy :as occupancy]
            [nido.platform.sealed :as sealed]
            [nido.platform.secrets :as secrets]
            [nido.platform.vcs-guard :as vcs-guard]))

;; ── what a clutch is ─────────────────────────────────────────────────────────

(defn- cli [] (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker"))

(def ^{:malli/schema :string} release-src "Where a release image holds its source." "/opt/nido/src")

(def ^{:malli/schema :int} ui-port
  "The port the dashboard binds inside its container; the host's loopback publishes it at the
   clutch's port."
  8800)

(def ^{:malli/schema :int} gate-port
  "The port the gate listens on, on the clutch's API network."
  2375)

(def ^:private runtime-cgroup
  "The runtime's own cgroup v2 tree: bound read-only into every container nido starts
   (`nido.platform.host/runtime-cgroup-mount`), and the one bind mount the gate passes, read-only."
  "/sys/fs/cgroup")

(def ^{:malli/schema [:vector :keyword]} roles
  "The clutch's containers an upgrade replaces as its own, in the order it replaces them. The gates
   are not among them: they hold the runtime's socket, which no role reaches, so the host's
   bootstrap starts them and only the person replaces them, from the host (`replace-gates!`)."
  [:core :intake :dashboard :cli])

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :keyword :string]]}
  names
  "The names of clutch `clutch`'s containers and networks."
  [clutch]
  (let [n #(str "nido-" clutch "-" %)]
    {:network (str "nido-" clutch) :api-network (n "api")
     :gate (n "gate") :core (n "core") :intake (n "intake") :dashboard (n "dashboard") :cli (n "cli")
     :upgrade (n "upgrade") :ci-network (n "ci") :ci-gate (n "ci-gate") :signer (n "signer")}))

(defn ^{:malli/schema [:=> [:cat :string [:? :string]] :string]}
  typed-nido
  "What a command of clutch `clutch`'s nido begins with, typed on the machine the clutch runs on:
   whole, whatever clutch the `nido` of the person's shell drives there, if it has one. `flags` are
   docker exec's own: \"-i\" for a command that reads what is typed. Pure."
  ([clutch] (str "docker exec " (:cli (names clutch)) " nido"))
  ([clutch flags] (str "docker exec " flags " " (:cli (names clutch)) " nido")))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  tag-of
  "The release name an image runs as: its tag (`nido:<tag>` → <tag>), the image itself where it
   carries none. Pure."
  [image]
  (let [i (str/last-index-of image ":")]
    (if (and i (not (str/includes? (subs image i) "/"))) (subs image (inc i)) image)))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  pinned?
  "Whether `image` names an image by its content id — `sha256:<id>` — so no retag of any tag
   changes what it names. Pure."
  [image]
  (boolean (re-matches #"sha256:[0-9a-f]{64}" (str image))))

(def ^:private anchor-repo
  "The repository every image nido pins is also tagged in, under its own id (`anchor-of`): a name no
   tag of the runtime's HTTP API moves (the gates check the id it spells), which keeps the image
   named — never dangling, so never pruned as such. Never read back by its tag: an anchor names
   the id it spells (a BuildKit build may still name its output anything)."
  "nido-pin")

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  anchor-of
  "The content-named tag of pinned image `id` (`anchor-repo`), nil for an image not pinned. Pure."
  [id]
  (when (pinned? id) (str anchor-repo ":" (subs (str id) 7))))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:maybe :string]]}
  pin-image
  "`image` pinned to the content it names now: the id the runtime holds it under (`sha256:<id>`),
   read once through the bounded call `call`, the image anchored under it (`anchor-of`); nil where
   the runtime holds no such image. nido creates every container of its own — the gate, the roles,
   the upgrader, a verb's, a Job's, a session's — from a pinned image, fixed by the host's bootstrap
   or by an upgrade asked on the control socket, so nothing that can tag an image (a CI build)
   changes what nido runs or starts."
  [call image]
  (let [res (call [(cli) "image" "inspect" "-f" "{{.Id}}" image] {:timeout-ms 60000})
        id  (str/trim (str (:out res)))]
    (when (and (= 0 (:exit res)) (pinned? id)
               (or (not (pinned? image)) (= image id)))
      (let [a (anchor-of id)]
        (when-not (= 0 (:exit (call [(cli) "image" "inspect" "-f" "{{.Id}}" a] {:timeout-ms 60000})))
          (call [(cli) "image" "tag" id a] {:timeout-ms 60000})))
      id)))

(defn- release-of
  "The release image `id` names itself — its NIDO_RELEASE (resources/runtime/release.Dockerfile) —
   read through the bounded call `call`; nil where it names none."
  [call id]
  (let [res (call [(cli) "image" "inspect" "-f" "{{range .Config.Env}}{{println .}}{{end}}" id] {:timeout-ms 60000})]
    (when (= 0 (:exit res))
      (some #(second (re-matches #"NIDO_RELEASE=(\S+)" (str/trim %))) (str/split-lines (str (:out res)))))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string] [:maybe :string]] :string]}
  bootstrap-image
  "The content id a bootstrap verb — one run with the runtime's own socket — starts a clutch from:
   `named`, its caller's :image, where that is a content id; with none named, the id of the image
   container `host` (this one, by its hostname) was made from, asked through the bounded call `call`.
   Never what a tag names: a CI build can move any tag, and what a bootstrap starts mounts the
   runtime's socket. Throws, saying what to name, for a tag and where this container's image is not read."
  [call named host]
  (cond
    (pinned? named) named
    (seq named) (throw (ex-info (str "name the release image by its content id, :image sha256:<id>, not " named
                                     ": a build may have moved that tag (bb nido:runtime:image:build prints the id)")
                                {:image named}))
    :else
    (let [res (when (seq host) (call [(cli) "inspect" "--type" "container" "-f" "{{.Image}}" host] {:timeout-ms 60000}))
          id  (str/trim (str (:out res)))]
      (if (and (= 0 (:exit res)) (pinned? id))
        id
        (throw (ex-info (str "the image this container was made from could not be read"
                             (when-let [w (not-empty (str/trim (str (or (:message res) (:err res)))))] (str " (" w ")"))
                             ": name the release image by its content id, :image sha256:<id>")
                        {:host host}))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  pinned-settings
  "Clutch `settings` with its :image pinned (`pin-image`, through the bounded call `call`) and its
   :release the one the image names itself (`release-of`), else the tag it was named by: what every way to bring a clutch up starts it from, since `up!`
   and `ensure-signer!` start nothing from an image a tag names. Throws, naming the image, where the
   runtime holds none such."
  [call {:keys [image release] :as settings}]
  (assoc settings
         :image (or (pin-image call (str image))
                    (throw (ex-info (str "there is no image " image " on this runtime") {:image image})))
         :release (or release (release-of call (str image)) (tag-of (str image)))))

(defn- pinned!
  "`settings`, whose :image is a content id; throws where it is not."
  [{:keys [image] :as settings}]
  (when-not (pinned? image)
    (throw (ex-info (str "a clutch is started from its image's content id, never from " (pr-str image)
                         ", which a build may move (pinned-settings)")
                    {:image image})))
  settings)

(defn ^{:malli/schema [:=> [:cat fn? :string] [:maybe :string]]}
  image-id
  "The content id (`sha256:<id>`) image reference `image` names now, read once through the bounded
   call `call` and tagged nothing — what a caller that may tag no image of nido's (a verb's
   container, `nido.platform.docker-gate/role-refusals`) pins a project's image by before it runs
   it by that id; nil where the runtime holds no such image."
  [call image]
  (let [res (call [(cli) "image" "inspect" "-f" "{{.Id}}" image] {:timeout-ms 60000})
        id  (str/trim (str (:out res)))]
    (when (and (= 0 (:exit res)) (pinned? id) (or (not (pinned? image)) (= image id)))
      id)))

(def ^:dynamic *image-records*
  "Where nido records which content id an image it builds or first resolves by name was: on the
   control volume (`/nido/ctl/images`), which only the core's privileged containers mount — and,
   this directory alone, its verb containers, which build session images — never a Job, a session
   or CI. A record in the runtime's own store (a tag)
   would not do: a BuildKit build names its output inside /grpc, which no gate reads, so any tag —
   nido's included — can be moved by a build (design §7, decision 5)."
  "/nido/ctl/images")

(defn- record-file [k]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str k) "UTF-8"))]
    (java.io.File. (str *image-records*) (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 32))))

(defn- no-image?
  "Whether the runtime answered `res`, in its own words, which the gates pass on, that it holds no such
   image. A gate's refusal, a deadline or a daemon that does not answer is no such answer."
  [res]
  (boolean (and (not= 0 (:exit res)) (not (:timed-out res))
                (re-find #"(?i)no such image" (str (:err res) " " (:out res))))))

(defn- unread-image!
  "Throw that image `what` could not be read, as `res` says."
  [what res]
  (throw (ex-info (str "the image " what " could not be read: "
                       (cond (:timed-out res) "the runtime did not answer within its deadline"
                             (:not-started res) (:message res)
                             :else (str "exit " (:exit res) " " (str/trim (str (:err res))))))
                  {:image what :unread true})))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:maybe :string]]}
  recorded-image
  "The content id recorded for image key `k` (`record-image!`), where the runtime still holds that
   image, read through the bounded call `call`; nil for none recorded, or one the runtime says it does
   not hold. Throws where it could not be read: read as none, its caller would resolve the name anew
   and record whatever it names now over it."
  [call k]
  (let [f (record-file k)
        id (when (.isFile f) (str/trim (slurp f)))]
    (when (pinned? id)
      (let [res (call [(cli) "image" "inspect" "-f" "{{.Id}}" id] {:timeout-ms 60000})]
        (cond (= 0 (:exit res)) id
              (no-image? res) nil
              :else (unread-image! id res))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :any]}
  record-image!
  "Record content id `id` for image key `k`, where `recorded-image` reads it back."
  [k id]
  (when-not (pinned? id) (throw (ex-info (str "not a content id: " id) {:id id})))
  (sealed/store! (record-file k) id)
  id)

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:vector :string]]}
  platform-args
  "The `--build-arg`s naming BuildKit's automatic platform arguments (TARGETPLATFORM, TARGETOS,
   TARGETARCH, TARGETVARIANT, and the BUILD* twins, the build running where it targets) for an
   image of platform `s`, as `docker image inspect -f '{{.Os}}/{{.Architecture}}/{{.Variant}}'`
   prints it. Empty where `s` names no os and arch. Pure."
  [s]
  (let [[os arch variant] (map str/trim (str/split (str/trim (str s)) #"/" 3))]
    (if (and (not-empty os) (not-empty arch) (not (str/includes? (str os arch) " ")))
      (let [platform (str os "/" arch (when (not-empty variant) (str "/" variant)))]
        (into []
              (mapcat (fn [[k v]] ["--build-arg" (str k "=" v)]))
              (for [pre ["TARGET" "BUILD"]
                    [k v] [["PLATFORM" platform] ["OS" os] ["ARCH" arch] ["VARIANT" (or (not-empty variant) "")]]]
                [(str pre k) v])))
      [])))

(def ^:private build-logs-kept 20)

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe :string]]}
  keep-build-log!
  "Write everything the failed build `r` (a call's answer) of `dockerfile` printed to
   <home>/runtime/builds/<at>-<name>.log on the clutch's volume, the newest `build-logs-kept` kept,
   and answer its path; nil where it could not be written, and outside the runtime, where the
   person who ran the build has it on their terminal."
  [dockerfile r]
  (when (container/runtime?) (try
    (let [dir  (io/file (core/nido-root) "runtime" "builds")
          file (io/file dir (str (System/currentTimeMillis) "-" (.getName (io/file (str dockerfile))) ".log"))]
      (.mkdirs dir)
      (spit file (str "exit " (:exit r) (when (:timed-out r) " (out of time)") (some->> (:message r) (str " ")) "\n"
                      (:out r) "\n" (:err r)))
      (doseq [old (drop build-logs-kept (sort-by #(.getName ^java.io.File %) #(compare %2 %1) (.listFiles dir)))]
        (.delete ^java.io.File old))
      (str file))
    (catch Exception _ nil))))

(defn- last-words
  "The last lines the failed build `r` printed, on one line — its steps' own output, which a quiet
   classic build writes to the error stream, then the command that failed and its exit — without
   terminal colours and blank lines, a long line by its end. Pure."
  [r]
  (->> (str/split-lines (str/replace (str (:out r) "\n" (:err r)) #"\u001b\[[0-9;]*m" ""))
       (map str/trim) (remove str/blank?) (take-last 10)
       (map #(if (< 300 (count %)) (str "…" (subs % (- (count %) 300))) %))
       (str/join " / ")))

(defn ^{:malli/schema [:=> [:cat fn? :map] :string]}
  classic-build!
  "Build `:dockerfile` in `:context` FROM image `:base` — passed as build argument BASE by its
   content id — through the bounded call `call`, tagged `:tag` where given, and answer the content
   id the build itself reports. The daemon's classic builder, not BuildKit: it resolves FROM by a
   local content id and is one /build request the gate reads whole, so no tag moved through
   BuildKit's /grpc meanwhile changes what is built on or what is answered. Throws where it fails, naming the file that keeps what the
   build printed (`keep-build-log!`).

   The classic builder sets none of BuildKit's automatic platform arguments, so a Dockerfile that
   reads `TARGETARCH` (to pick a tool's tarball) would read it empty and fall to its default — an
   x86-64 tool on an arm64 runtime. They are passed here, as the base image's own platform
   (`platform-args`), which is the one the built image runs on (r5-sessions I2)."
  [call {:keys [dockerfile context base tag timeout-ms] :or {timeout-ms 3600000}}]
  (let [base-id (or (when (pinned? base) base)
                    (let [r (call [(cli) "image" "inspect" "-f" "{{.Id}}" base] {:timeout-ms 60000})
                          id (str/trim (str (:out r)))]
                      (when (and (= 0 (:exit r)) (pinned? id)) id))
                    (throw (ex-info (str "the base image " base " is not in the runtime") {:image base})))
        plat (call [(cli) "image" "inspect" "-f" "{{.Os}}/{{.Architecture}}/{{.Variant}}" base-id]
                   {:timeout-ms 60000})
        ;; unread, a Dockerfile would take its default platform's tools, and the image be recorded so
        _ (when-not (or (= 0 (:exit plat)) (no-image? plat)) (unread-image! base-id plat))
        r (call (cond-> [(cli) "build" "-q" "--force-rm" "-f" dockerfile "--label" "nido.build=clutch" "--build-arg" (str "BASE=" base-id)]
                  true (into (platform-args (when (= 0 (:exit plat)) (:out plat))))
                  tag (into ["-t" tag])
                  true (conj context))
                {:timeout-ms timeout-ms :env {"DOCKER_BUILDKIT" "0"}})
        id (some #(re-find #"sha256:[0-9a-f]{64}" %) (reverse (str/split-lines (str (:out r)))))]
    (when-not (and (= 0 (:exit r)) id)
      (throw (ex-info (str "the build of " dockerfile " failed: "
                           (or (:message r) (when (:timed-out r) "out of time")
                               (last-words r))
                           (some->> (keep-build-log! dockerfile r) (str " — all it printed: ")))
                      {:exit (:exit r)})))
    id))

(defn- volume-spec [volumes]
  (str/join "," (for [k [:machine :code :claude :cache :ctl :secrets] :when (get volumes k)] (str (name k) "=" (get volumes k)))))

(def ^{:malli/schema :string} ctl-root
  "Where the clutch's control volume (nido-<c>-ctl) is mounted in the containers that may ask the
   core for what only a person's verbs may — an upgrade, a session verb from the dashboard: the
   core serves its control socket there (`ctl-socket`)."
  "/nido/ctl")

(def ^:private signer-key-root
  "Where the volume of the clutch's signing key is mounted: in its signer and the container that
   makes the key, alone."
  "/nido/signer-key")

(def ^{:malli/schema :string} ctl-socket
  "The core's control socket: on the control volume, which only the core, intake, the dashboard,
   the cli and the core's own upgrade container mount — never a verb's (which mounts its images/
   alone, `clutch-mounts`), a Job's or a session's."
  (str ctl-root "/ctl.sock"))

(def ^{:malli/schema :string} export-root
  "Where an upgrade writes the clean export of the commit it builds (`tasks.nido-container/upgrade-run`):
   on the control volume, which no Job or session mounts, so the tree a release is built from and a
   Surface reload reads (`nido.ui.server`) is the commit's as nido's main holds it, and nothing a
   Job or session wrote."
  (str ctl-root "/exports"))

(def ^{:malli/schema :string} secrets-root
  "Where the clutch's secrets volume (nido-<c>-secrets) is mounted in the same containers as the
   control volume: the clutch's credentials (`nido.platform.secrets`)."
  "/nido/secrets")

(def ^{:malli/schema :string} machine-root
  "Where the runtime's machine volume is mounted in every container of every clutch: the machine
   directory (NIDO_MACHINE) — clutches.edn, the machine's admission log and test slot — whose
   homes/<c> is each clutch's home."
  "/nido/machine")

(def ^{:malli/schema :string} history-root
  "Where a clutch carried in by a cutover reads the history it left on the host: each path of its
   settings' :history ({name host-path}, `tasks.nido-clutch/history-of` — exactly the old host
   home's launch/jobs and runs, `nido.platform.launch/history-trees`, nothing else of it and nothing
   of the person's ~/.claude or ~/.codex) bound read-only at <history-root>/<name> in its own role
   containers only — the core, intake, the dashboard, the cli, the upgrader and the import — never a
   Job's, a verb's or a session's. Old Attempts' and runs' logs stay there rather than being copied
   into the runtime (`tasks.nido-clutch/history-patterns`), until `drop-history!` stops reading
   them."
  "/nido/history")

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :string]}
  history-spec
  "Settings' :history as its label carries it: name=path, comma-separated, by name. Pure."
  [history]
  (str/join "," (for [[k v] (sort-by key history)] (str (name k) "=" v))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe [:map-of :string :string]]]}
  history-of-spec
  "The :history a `history-spec` label names, or nil for none: only absolute paths, each under its
   name. Pure."
  [spec]
  (not-empty (into (sorted-map)
                   (keep (fn [kv] (let [[k v] (str/split kv #"=" 2)]
                                    (when (and (re-matches #"[a-z]+" (str k)) (str/starts-with? (str v) "/")) [k v]))))
                   (str/split (str spec) #","))))

(defn- history-mounts [history]
  (vec (mapcat (fn [[k v]] ["--mount" (str "type=bind,src=" v ",dst=" history-root "/" (name k) ",readonly")])
               (sort-by key history))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  home-path
  "Clutch `clutch`'s home inside every container of the runtime: <machine-root>/homes/<clutch>."
  [clutch]
  (str machine-root "/homes/" clutch))

(def ^:private !ui-key (atom nil))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  ui-key
  "The clutch's dashboard key — what a request that acts through the dashboard carries, as the
   person's browser does once `nido ui:open` handed it the key — made once, by the bring-up that finds
   none (`volume-init-argv`), and kept with the clutch's credentials; nil where this process reaches
   none of those. Throws where it could not be read. Read once: it never changes. A Job or a
   session reaches the dashboard's port (on a Mac even through the host: OrbStack lets a container
   reach the Mac's loopback), so it is the key, not the network, that keeps their requests from
   acting there."
  []
  (or @!ui-key (reset! !ui-key (secrets/read-secret "ui-key"))))

(defn- volume-mount [src dst & [subpath]]
  (str "type=volume,src=" src ",dst=" dst (when subpath (str ",volume-subpath=" subpath))))

(defn- clutch-mounts
  "The clutch's volumes at their fixed paths, a HOME of its own on tmpfs owned by `user` and the
   runtime's cgroup tree read-only (`nido.platform.host/runtime-cgroup-mount`), as a Job's container
   has them (`nido.platform.enclosure.container/run-argv`) — and, for a `privileged?` container, its
   control and secrets volumes. A container that holds the clutch's credentials — `privileged?`, or
   `own-jars?` for one handed them otherwise (a verb's, by env, with the gate) — gets no ~/.m2 of the
   cache volume, which every Job and session writes: what it loads comes from its image's own
   (/opt/nido/m2, resources/runtime/release.Dockerfile). Its signer with them: each may commit."
  [{:keys [clutch user volumes history]} & [privileged? own-jars?]]
  (let [[uid gid] (str/split (str user) #":")]
    (cond-> ["--tmpfs" (str "/nido/user:uid=" uid ",gid=" gid ",mode=0755,exec")
     "--mount" (volume-mount (:machine volumes) machine-root)
     "--mount" (volume-mount (:code volumes) "/nido/code")
     "--mount" (volume-mount (:cache volumes) "/nido/cache")
     "--mount" (volume-mount (:claude volumes) "/nido/user/.claude" "claude")
     "--mount" (volume-mount (:claude volumes) "/nido/user/.codex" "codex")]
      (not (or privileged? own-jars?)) (into ["--mount" (volume-mount (:cache volumes) "/nido/user/.m2" "m2")])
      true (into host/runtime-cgroup-mount)
      (or privileged? own-jars?) (into (vcs-guard/signer-mount clutch))
      (and privileged? (:ctl volumes)) (into ["--mount" (volume-mount (:ctl volumes) ctl-root)])
      ;; a verb's container builds and first resolves session and project images: it records their
      ;; content ids (`record-image!`) in the control volume's images/ alone — never its socket
      (and own-jars? (not privileged?) (:ctl volumes))
      (into ["--mount" (volume-mount (:ctl volumes) (str ctl-root "/images") "images")])
      (and privileged? (:secrets volumes)) (into ["--mount" (volume-mount (:secrets volumes) secrets-root)])
      (and privileged? (seq history)) (into (history-mounts history)))))

(defn- privileged-env
  "What a privileged container is told besides the clutch's environment: where the control socket
   and the secrets are, and where a cutover's history is mounted (`history-root`)."
  [{:keys [volumes history]}]
  (cond-> {}
    (:ctl volumes) (assoc "NIDO_CTL_SOCKET" ctl-socket)
    (:secrets volumes) (assoc "NIDO_SECRETS" secrets-root)
    (seq history) (assoc "NIDO_HISTORY" history-root)))

(defn- clutch-env
  "The environment every container of the clutch runs with, by value: none of it a secret. NIDO_PORT
   is the host port its dashboard is published on, which a session's app URL names. TZ is the clutch's
   zone (`settled-zone`): what a day is, and when a daily trigger is due. What jj and git
   commit is signed by the clutch's signer (`vcs-guard/signing-env`)."
  [{:keys [clutch image release volumes port zone]}]
  (let [gate (:gate (names clutch))]
    (merge vcs-guard/signing-env
           (when zone {"TZ" zone})
           {"NIDO_HOME" (home-path clutch) "NIDO_MACHINE" machine-root "NIDO_CLUTCH" clutch
            "NIDO_PORT" (str port)
            "NIDO_RUNTIME_VOLUMES" (volume-spec volumes) "NIDO_CONTAINER_IMAGE" image
            "NIDO_RELEASE" (or release (tag-of image)) "HOME" "/nido/user"
            ::gate (str "tcp://" gate ":" gate-port)})))

(defn- labels [{:keys [clutch user port volumes image release history zone]} role]
  (mapcat (fn [[k v]] ["--label" (str k "=" v)])
          (cond-> [["nido.clutch" clutch] ["nido.role" (name role)] ["nido.user" user]
                   ["nido.port" port] ["nido.volumes" (volume-spec volumes)]
                   ["nido.release" (or release (tag-of (str image)))]]
            zone (conj ["nido.zone" zone])
            (seq history) (conj ["nido.history" (history-spec history)]))))

(def ^:private read-only-root
  "What a container that holds the clutch's credentials is started with so that none of what it runs
   can be written over: its image's own files read-only, its temporary files in memory, where what
   the JVM unpacks a library to can be loaded."
  ["--read-only" "--tmpfs" "/tmp:mode=1777,exec"])

(defn- role-command [role]
  (case role
    :core      ["clojure" "-J--enable-native-access=ALL-UNNAMED" "-J-Xmx4g" "-J-XX:G1PeriodicGCInterval=60000"
                "-M" "-m" "nido.core.release" "run" release-src]
    :intake    ["bb" "--config" (str release-src "/bb.edn") "nido:intake:run"]
    :dashboard ["bb" "--config" (str release-src "/bb.edn") "nido:ui"]
    :cli       ["sleep" "infinity"]))


(defn ^{:malli/schema [:=> [:cat :map :keyword] [:vector :string]]}
  role-argv
  "The runtime argv that starts `role` — :core, :intake, :dashboard or :cli — of the clutch
   `settings` names ({:clutch :image :user \"uid:gid\" :port :volumes :zone}): detached, with an init,
   restarted unless stopped, named and hostnamed `nido-<c>-<role>`, labelled with the settings,
   on the clutch's network (and its API network for the core and intake, given the gate as
   DOCKER_HOST), the clutch's volumes and environment, the dashboard published on the host's
   loopback at :port. Pure."
  [{:keys [clutch image user port] :as settings} role]
  (let [ns   (names clutch)
        n    (get ns role)
        env  (clutch-env settings)
        api? (#{:core :intake} role)]
    (-> [(cli) "run" "-d" "--init" "--name" n "--hostname" n "--restart" "unless-stopped" "--cap-drop" "NET_RAW"]
        (into (labels settings role))
        (into (if api? ["--network" (:api-network ns) "--network" (:network ns)] ["--network" (:network ns)]))
        (into ["-u" user])
        (into read-only-root)
        (into (clutch-mounts settings true))
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort (merge (dissoc env ::gate) (privileged-env settings)))))
        (into (when api? ["-e" (str "DOCKER_HOST=" (::gate env))]))
        (into (when (= :dashboard role) ["-e" "NIDO_UI_BIND=0.0.0.0" "-p" (str "127.0.0.1:" port ":" ui-port)]))
        (into ["-w" release-src image])
        (into (role-command role)))))

(defn- allowed-volumes
  "The clutch's own named volumes, which its gate passes as a mount source besides any named
   nido-<c>-…: the machine-wide ones (machine, claude, cache) included."
  [volumes]
  (str/join "," (sort (distinct (remove str/blank? (vals volumes))))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :string]]}
  gate-argv
  "The runtime argv that starts clutch `settings`' gate: the runtime's socket mounted, on the
   clutch's API network alone, unlabelled — so nothing that passes through it can act on it —
   acting only on containers labelled for the clutch and passing no bind mount but the runtime's
   cgroup tree, which the core and intake mount read-only. Pure."
  [{:keys [clutch image volumes history]}]
  (let [ns (names clutch)]
    [(cli) "run" "-d" "--init" "--name" (:gate ns) "--hostname" (:gate ns) "--restart" "unless-stopped" "--cap-drop" "NET_RAW"
     "--network" (:api-network ns) "-v" "/var/run/docker.sock:/var/run/docker.sock"
     "-w" release-src image "bb" "--config" (str release-src "/bb.edn") "nido:runtime:gate"
     ":port" (str gate-port) ":clutch" clutch
     ":binds" runtime-cgroup
     ;; the clutch's history (a cutover's), which its role containers bind read-only: each root
     ;; exactly, and only in a container the core or the upgrader creates
     ":history" (str/join "," (map val (sort-by key history)))
     ;; the volumes only the core and the upgrader mount (a verb's container ctl's images/ alone)
     ":ctl-volume" (str (:ctl volumes)) ":secrets-volume" (str (:secrets volumes))
     ":volumes" (allowed-volumes volumes)]))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :string]]}
  ci-gate-argv
  "The runtime argv that starts clutch `settings`' CI gate (design Q1): the runtime's socket
   mounted, on the clutch's CI network alone (nido-<c>-ci), serving the gate in :ci mode — only
   ci-* containers, networks and volumes, each its asker's (the session or CI Job on the CI
   network the request comes from), binds only under the asker's worktree, rewritten into
   volume-subpath mounts of the code volume. A session and a CI Job are given it as DOCKER_HOST
   (`nido.platform.enclosure.container/ci-of`). Unlabelled, as the clutch's gate is. Pure."
  [{:keys [clutch image volumes]}]
  (let [ns (names clutch)]
    [(cli) "run" "-d" "--init" "--name" (:ci-gate ns) "--hostname" (:ci-gate ns) "--restart" "unless-stopped" "--cap-drop" "NET_RAW"
     "--network" (:ci-network ns) "-v" "/var/run/docker.sock:/var/run/docker.sock"
     "-w" release-src image "bb" "--config" (str release-src "/bb.edn") "nido:runtime:gate"
     ":port" (str gate-port) ":mode" "ci" ":clutch" clutch ":code-volume" (str (:code volumes))
     ":code-root" "/nido/code" ":cgroup-parent" "nido-jobs.slice"]))

(def ^{:malli/schema :int} upgrade-limit-ms
  "The longest one upgrader's container runs, a recovery's included. While it runs no other upgrade
   starts and what it set aside is left to it, so one that hangs must end: `timeout` ends it from its
   start, needing no living core. Whoever follows an upgrade waits `upgrade-wait-ms`, which is
   counted from this. It covers the ten minutes its build may wait for the machine's room."
  (* 95 60 1000))

(def ^{:malli/schema :int} upgrade-wait-ms
  "How long whoever started an upgrade waits for its verdict: past the upgrader's own end."
  (+ upgrade-limit-ms (* 5 60 1000)))

(def ^{:malli/schema :int} make-limit-ms
  "The longest one maker's container runs (`start-maker!`): the release image's build, both tries at
   the data its readings go on from (`nido.core.release/readings-ms`), and both waits for the machine's
   memory, the build's and the data's. Ended from its start by `timeout`, as the upgrader is."
  (* 200 60 1000))

(def ^{:malli/schema :int} make-wait-ms
  "How long whoever started a maker waits for its word: past its own end."
  (+ make-limit-ms (* 5 60 1000)))

(def ^:private upgrade-id #"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")

(defn- making-name
  "The name of clutch `clutch`'s container of `role` (\"make\" or \"data\") for upgrade `id`. Pure."
  [clutch role id]
  (str "nido-" clutch "-" role "-" id))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  upgrader-argv
  "The runtime argv that starts the upgrade of clutch `settings` in a container of its own,
   removed once it ends: on the API network and the clutch's, as the clutch's user with its
   volumes, the gate as DOCKER_HOST, from the image `settings` names — the release that runs —
   working in its own source, running `bb nido:runtime:upgrade:run` with `opts` {:id :image :commit
   :recover :landed :only :release :readings :from :from-dashboard :without-data}, ended after `upgrade-limit-ms`. With
   :make in `opts`, the maker's (`start-maker!`) instead, under a name of the upgrade's own, so it is no
   upgrade under way: labelled nido.role=make, ended after `make-limit-ms`, and with no history bound,
   which nothing it does reads. Pure."
  [{:keys [clutch image user] :as given} {:keys [id make] :as opts}]
  (let [settings (cond-> given make (dissoc :history))
        ns  (names clutch)
        n   (if make (making-name clutch "make" id) (:upgrade ns))
        env (clutch-env settings)]
    (-> [(cli) "run" "-d" "--rm" "--init" "--name" n "--hostname" n "--cap-drop" "NET_RAW"]
        (into (labels settings (if make :make :upgrade)))
        (into ["--network" (:api-network ns) "--network" (:network ns) "-u" user])
        (into read-only-root)
        (into (clutch-mounts settings true))
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort (merge (dissoc env ::gate) (privileged-env settings)))))
        (into ["-e" (str "DOCKER_HOST=" (::gate env)) "-w" release-src image
               "timeout" "-k" "30" (str (quot (if make make-limit-ms upgrade-limit-ms) 1000))
               "bb" "--config" (str release-src "/bb.edn") "nido:runtime:upgrade:run" ":id" (str id)])
        (into (mapcat (fn [k] (when-let [v (get opts k)] [(str k) (str v)])) [:image :commit :recover :landed :only :release :readings :from :from-dashboard :without-data :make :prepare :remade])))))

(def ^{:malli/schema :int} data-memory
  "The memory cap of a container that makes what a release's readings go on from (`run-release!`), and
   what its making asks of the machine: a JVM of 4 GiB heap, and what it holds beside that."
  (* 6 1024 1024 1024))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :string] :int] [:vector :string]]}
  data-argv
  "The runtime argv that runs `argv` for upgrade `id` in a container of release image (:image
   `settings`), removed once it ends: as the clutch's user in the release's own source, the machine volume
   alone mounted, so the clutch's home lies at the path the core has it at; on no network, with no gate, no
   credential, no signer and no history; capped at `data-memory`, under the Jobs' cgroup and killed
   before any core; and ended after `limit-ms`, needing no living maker. Pure."
  [{:keys [clutch image user volumes] :as settings} id argv limit-ms]
  (let [[uid gid] (str/split (str user) #":")
        n   (making-name clutch "data" id)
        env (apply dissoc (clutch-env settings) ::gate (keys vcs-guard/signing-env))]
    (-> [(cli) "run" "--rm" "--init" "--name" n "--hostname" n "--cap-drop" "NET_RAW"]
        (into (labels (dissoc settings :history) :data))
        (into ["--network" "none" "-u" (str user)
               "--tmpfs" (str "/nido/user:uid=" uid ",gid=" gid ",mode=0755,exec")
               "--mount" (volume-mount (:machine volumes) machine-root)])
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort env)))
        (into ["--memory" (str data-memory) "--memory-swap" (str data-memory)
               "--oom-score-adj" "900" "--cgroup-parent" "nido-jobs.slice"
               "-w" release-src image "timeout" "-k" "30" (str (quot limit-ms 1000))])
        (into argv))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  settings-of
  "The settings a clutch's container was brought up with, read back off what `docker inspect`
   answers for it ({\"Config\" {\"Image\" … \"Labels\" …}}), or nil where it carries none."
  [inspect]
  (let [l (get-in inspect ["Config" "Labels"])
        vols (into {} (keep (fn [kv] (let [[k v] (str/split kv #"=" 2)] (when (seq v) [(keyword k) v]))))
                   (str/split (str (get l "nido.volumes")) #","))]
    (when (and (get l "nido.clutch") (get l "nido.user") (seq vols))
      (let [image (get-in inspect ["Config" "Image"])]
        (cond-> {:clutch (get l "nido.clutch") :user (get l "nido.user") :port (parse-long (str (get l "nido.port")))
                 :volumes vols :image image :release (or (not-empty (get l "nido.release")) (tag-of (str image)))}
          (not-empty (get l "nido.zone")) (assoc :zone (get l "nido.zone"))
          (history-of-spec (get l "nido.history")) (assoc :history (history-of-spec (get l "nido.history"))))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :map]]}
  own-settings
  "The settings of the clutch this container belongs to, from its environment: what a role
   container was started with (`role-argv`), user and port aside, which the core's labels hold."
  []
  (let [clutch (System/getenv "NIDO_CLUTCH")
        image  (System/getenv "NIDO_CONTAINER_IMAGE")
        zone   (not-empty (System/getenv "TZ"))]
    (when (and (container/runtime?) (seq clutch) (seq image))
      (cond-> {:clutch clutch :image image :release (or (not-empty (System/getenv "NIDO_RELEASE")) (tag-of image))
               :volumes (container/volumes (System/getenv "NIDO_RUNTIME_VOLUMES") clutch)}
        zone (assoc :zone zone)))))

;; ── commands, through the caller's bounded call ──────────────────────────────

(def ^:private call-ms 60000)

(defn- ok? [res] (= 0 (:exit res)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  missing-history
  "Where runtime error text `err` says a bind's source is gone, what to say of it: a clutch's
   history (the old home's launch/jobs and runs, `history-root`) is bound into its own containers at
   every start, so one moved or removed on the host stops them starting. nil for any other error.
   Pure."
  [err]
  (when-let [[_ p] (re-find #"bind source path does not exist: (\S+)" (str err))]
    (str "the host path " p " is gone: a cutover's history stays on the host and is bound read-only"
         " into the clutch's core, intake, dashboard and cli at every start (docs/reference/cutover.md,"
         " \"History, and its end\"); put it back where it was, or stop reading it"
         " (bb nido:runtime:history:drop :clutch <c>), then start the clutch again")))

(defn- why [what res]
  (str what ": " (cond (:timed-out res) "it did not answer within its deadline"
                       (:not-started res) (:message res)
                       :else (str "exit " (:exit res) " " (str/trim (str (:err res)))
                                  (some->> (missing-history (:err res)) (str " — "))))))

(defn- must! [call argv & [ms]]
  (let [res (call argv {:timeout-ms (or ms call-ms)})]
    (when-not (ok? res) (throw (ex-info (why (str/join " " (take 3 argv)) res) {:argv argv :res res})))
    res))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:maybe :map]]}
  inspect
  "What `docker inspect` answers for container `name`, as a map with string keys, or nil where
   the runtime holds no such container, in its own words, which the gate passes on. Throws where it
   could not be read or the gate refuses it: neither says that it is gone."
  [call name]
  (let [res (call [(cli) "inspect" "--type" "container" name] {:timeout-ms call-ms})]
    (cond (ok? res) (first (json/parse-string (:out res)))
          (re-find #"(?i)no such (container|object)" (str (:err res))) nil
          :else (throw (ex-info (why (str "inspecting " name) res) {:res res})))))

(defn- running? [i] (true? (get-in i ["State" "Running"])))

(defn- prev-name [n] (str n "-prev"))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  short-name
  "A name of its own for a container of clutch `clutch` that does `what` and is removed once it ends:
   one of the clutch's, so a clutch taken down while it runs takes it with it (`down!`)."
  [clutch what]
  (str "nido-" clutch "-" what "-" (subs (str/replace (str (random-uuid)) "-" "") 0 12)))

(def ^:private keep-uid
  "The user a clutch's credentials belong to in the runtime, whose setuid bit `nido-keep` has
   (resources/runtime/Dockerfile, keep.c's KEEP_UID): no container runs as it."
  970)

(defn- volume-init-argv
  "The argv that makes clutch `settings`' volumes ready for its user: the directories the
   subpath mounts name, and each volume's root and those directories owned by the user — but the
   secrets', which is their keeper's (`keep-uid`) and gets the dashboard's key where it holds none."
  [{:keys [clutch image user volumes] :as settings}]
  [(cli) "run" "--rm" "--name" (short-name clutch "volume-init") "-u" "0" "--label" (str "nido.clutch=" clutch) "--label" "nido.role=volume-init"
   "--mount" (volume-mount (:machine volumes) "/v/machine") "--mount" (volume-mount (:code volumes) "/v/code")
   "--mount" (volume-mount (:claude volumes) "/v/claude") "--mount" (volume-mount (:cache volumes) "/v/cache")
   "--mount" (volume-mount (:ctl volumes) "/v/ctl") "--mount" (volume-mount (:secrets volumes) "/v/secrets")
   "--entrypoint" "sh" image "-c"
   (str "mkdir -p /v/claude/claude /v/claude/codex /v/cache/m2 /v/machine/homes/" clutch " && "
        ;; the machine's root and homes/ are every clutch's on the runtime: taken by the user of the
        ;; clutch that finds them new (root's), as ~/.nido is the person's; a clutch's home is its user's
        "for d in /v/machine /v/machine/homes; do [ \"$(stat -c %u $d)\" = 0 ] && chown " user " $d; done; "
        "chown " user " /v/machine/homes/" clutch
        " /v/code /v/claude /v/claude/claude /v/claude/codex /v/cache /v/cache/m2 /v/ctl"
        " && chmod 0700 /v/ctl"
        ;; what an older release left there writable, sealed as this one keeps it (`nido.platform.sealed`)
        " && { cd /v/ctl && for p in images upgrades exports/* origin.git; do"
        " [ ! -e \"$p\" ] || chmod -R u-w \"$p\" || exit 1; done; cd /; }"
        ;; the credentials are their keeper's alone (`nido.platform.secrets`), the dashboard's key among
        ;; them, made here where there is none
        " && { [ -s /v/secrets/ui-key ] || { head -c 32 /dev/urandom | od -An -vtx1 | tr -d ' \\n' > /v/secrets/.key"
        " && [ $(wc -c < /v/secrets/.key) -eq 64 ] && mv /v/secrets/.key /v/secrets/ui-key; }; }"
        " && chown -R " keep-uid ":" keep-uid " /v/secrets && chmod -R u=rX,go= /v/secrets && chmod 0700 /v/secrets"
        ;; a CI Job's temporary files, on the code volume where the CI gate can mount them
        " && mkdir -p /v/code/.ci-tmp && chmod 1777 /v/code/.ci-tmp")])

(defn- setup-argv
  "The argv that sets clutch `settings`' core store up — records its operator, the first act on a
   new home (`nido.core.release` setup) — in a container that is removed once it ends, as the
   core is run but for that."
  [settings]
  (let [core (role-argv settings :core)
        i    (.indexOf ^java.util.List core "-w")]
    (-> [(cli) "run" "--rm" "--name" (str (:core (names (:clutch settings))) "-setup")
         "--label" (str "nido.clutch=" (:clutch settings)) "--label" "nido.role=setup"]
        (into (subvec core (.indexOf ^java.util.List core "-u") i))
        (into ["-w" release-src (:image settings)
               "clojure" "-M" "-m" "nido.core.release" "setup"]))))

(def ^:private band-span
  "How many ports above its published one a clutch registered by bring-up holds: the ports its
   processes take inside its containers — a test run's children take a band of 40 each, six for a
   run of five shards and its JVM suite — which the runtime never publishes."
  399)

(defn ^{:malli/schema [:=> [:cat :int] [:tuple :int :int]]}
  band-of
  "The band bring-up registers a clutch whose dashboard is published on `port` with: that port,
   then `band-span` more. Pure."
  [port]
  [port (+ port band-span)])

(defn- register-argv
  "The argv that registers clutch `settings` in the runtime's machine directory — its clutches.edn,
   on the machine volume — unless it is registered already (`nido.platform.clutch/ensure-registered!`),
   its band its one published port and the `band-span` ports above it (`band-of`), in a container
   that is removed once it ends, as its user. A
   clutch a machine's list does not name resolves no home, so this comes before any of its roles."
  [{:keys [clutch image user port] :as settings}]
  (-> [(cli) "run" "--rm" "--name" (short-name clutch "register") "--label" (str "nido.clutch=" clutch) "--label" "nido.role=register" "-u" user]
      (into (clutch-mounts settings))
      (into ["-e" (str "HOME=/nido/user") "-w" release-src image
             "bb" "--config" (str release-src "/bb.edn") "-e"
             (pr-str `(do (require 'nido.platform.clutch)
                          (prn (select-keys ((resolve 'nido.platform.clutch/ensure-registered!)
                                             {:name ~clutch :band ~(band-of port)} ~machine-root)
                                            [:name :band :mothership?]))))])))

(defn- keep-check-argv
  "The argv that asks for clutch `settings`' dashboard key as the clutch's user, in a container
   mounting its secrets alone, removed once it ends. It prints no key. Pure."
  [{:keys [clutch image user volumes]}]
  [(cli) "run" "--rm" "--name" (short-name clutch "keep-check") "--label" (str "nido.clutch=" clutch) "--label" "nido.role=keep-check"
   "--network" "none" "-u" (str user) "--mount" (volume-mount (:secrets volumes) secrets-root)
   "--entrypoint" "sh" image "-c" "nido-keep get ui-key > /dev/null"])

(defn- must-keep!
  "Throw, saying why, where a process of clutch `settings`' user cannot ask for a credential: a
   runtime that starts every container with no-new-privileges, or an image whose `nido-keep` lost its
   setuid bit, would leave the clutch up and without any."
  [call settings]
  (let [r (call (keep-check-argv settings) {:timeout-ms call-ms})]
    (when-not (ok? r)
      (throw (ex-info (str "clutch " (:clutch settings) " could not read its credentials, so it is not brought up: "
                           (why "nido-keep get" r)) {:refused :no-credentials})))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :any]}
  prepare!
  "Make clutch `settings`' networks and volumes where missing and its volumes ready for its user —
   its home among them, an empty directory on the machine volume — and nothing more: what `up!`
   begins with, and what an import into the runtime needs before it moves a home in."
  [call settings]
  (let [uid (some-> (re-matches #"(\d+)(?::\d+)?" (str (:user settings))) second parse-long)]
    (when (contains? #{nil 0 keep-uid} uid)
      (throw (ex-info (str "no clutch runs as user " (pr-str (:user settings)) ": "
                           (condp = uid
                             nil "name it by its number, :user <uid>:<gid>"
                             0   "root opens every file, so nothing would keep a Job's link from its credentials"
                             "its credentials are kept from it by being that user's"))
                      {:refused :keeper}))))
  (let [ns (names (:clutch settings))]
    (doseq [net [(:network ns) (:api-network ns) (:ci-network ns)] :when net]
      (when-not (ok? (call [(cli) "network" "inspect" net] {:timeout-ms call-ms}))
        (must! call [(cli) "network" "create" "--label" (str "nido.clutch=" (:clutch settings)) net])))
    (doseq [v (vals (:volumes settings))]
      (must! call [(cli) "volume" "create" v]))
    (must! call (volume-init-argv settings) 300000)
    (must-keep! call settings)
    nil))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :string]]}
  signer-argv
  "The runtime argv that starts clutch `settings`' signer (resources/runtime/nido-signer) as the
   clutch's user, whose uid an ssh-agent asks of its callers: the signing key's volume, read-only,
   which nothing else that keeps running mounts, and its socket's; no network, no capability, no
   way to gain one. Unlabelled, as the gates are, so nothing that passes a gate acts on it. Pure."
  [{:keys [clutch image user]}]
  (let [n (:signer (names clutch))
        {:keys [socket key]} (vcs-guard/signer-volumes clutch)
        [uid gid] (str/split (str user) #":")]
    [(cli) "run" "-d" "--init" "--name" n "--hostname" n "--restart" "unless-stopped"
     "--network" "none" "--cap-drop" "ALL" "--security-opt" "no-new-privileges"
     "--memory" "256m" "--memory-swap" "256m" "--pids-limit" "64" "--oom-score-adj" "100"
     "-u" user "-e" (str "NIDO_CLUTCH=" clutch) "-e" "HOME=/nido/user"
     "--tmpfs" (str "/nido/user:uid=" uid ",gid=" gid ",mode=0755")
     "--mount" (str (volume-mount key signer-key-root) ",readonly")
     "--mount" (volume-mount socket vcs-guard/signer-dir)
     "--entrypoint" "nido-signer" image "serve"]))

(defn ^{:malli/schema [:=> [:cat :map :boolean] [:vector :string]]}
  signer-key-argv
  "The runtime argv that makes clutch `settings`' signing key where its volume holds none, and
   prints its public half alone, in a container on no network, removed once it ends; `new?` makes
   one even where the clutch signed with a key that is lost. Pure."
  [{:keys [clutch image user]} new?]
  (let [{:keys [socket key]} (vcs-guard/signer-volumes clutch)]
    (cond-> [(cli) "run" "--rm" "--network" "none" "-u" "0" "-e" (str "NIDO_CLUTCH=" clutch)
             "--mount" (volume-mount key signer-key-root) "--mount" (volume-mount socket vcs-guard/signer-dir)
             "--entrypoint" "nido-signer" image "key" user]
      new? (conj "new"))))

(def ^:private signer-serve-ms
  "How long a signer has to sign before `ensure-signer!` says it does not."
  30000)

(defn- signs?
  "Whether signer container `n` signs within `signer-serve-ms`, asked from inside it as every
   container that commits asks (nido-sign --check)."
  [call n]
  (let [end (+ (System/currentTimeMillis) signer-serve-ms)]
    (loop []
      (cond (ok? (call (container/own-exec :asks (cli) n ["nido-sign" "--check"] {:timeout-ms call-ms}) {:timeout-ms call-ms})) true
            (> (System/currentTimeMillis) end) false
            :else (do (Thread/sleep 500) (recur))))))

(defn- must-stand-alone!
  "Throw, naming both, where a clutch on the runtime and clutch `clutch` have names of which one extends
   the other (`clutches/name-refusal`), and where the runtime does not say which clutches it has. They are
   read off the networks as a gate reads them: labelled with a clutch and named as one of its own, a
   clutch taken down with its volumes kept among them. Asked before anything of the clutch is made, by
   each way in from the runtime's host. Two that stand already are both refused here, and nothing of
   theirs is touched: what runs goes on."
  [call clutch]
  (let [out    (:out (must! call [(cli) "network" "ls" "--filter" "label=nido.clutch" "--format" "{{.Name}}\t{{.Label \"nido.clutch\"}}"]))
        others (distinct (for [l (str/split-lines (str out))
                               :let [[n c] (str/split (str/trim l) #"\t")]
                               :when (and (seq c) (some #{n} (vals (select-keys (names c) [:network :api-network :ci-network]))))]
                           c))]
    (when-let [why (clutches/name-refusal clutch others)]
      (throw (ex-info (str why (when (some #{clutch} others)
                                 (str ". Both are on this runtime already: what of them runs goes on, but neither is brought up"
                                      " again until one of the two is taken down with its volumes")))
                      {:refused :clutch-name})))))

(defn ^{:malli/schema [:=> [:cat fn? :map [:? [:maybe :map]]] :map]}
  ensure-signer!
  "Have clutch `settings`' signer sign, through the runtime's own socket: its volumes made where
   missing, a signing key made in them where there is none — never where the clutch signed with one
   that is lost, unless `opts` says :new?, nor for another user than the signer already runs as, whose
   key would be made that user's — and its container started where it is missing or
   stopped. Answers {:name :did (:started, :restarted or :running) :public (the key's public half)
   :made? (whether this made the key)}; throws, naming the signer, where it does not come to sign."
  [call {:keys [clutch] :as settings} & [{:keys [new?]}]]
  (pinned! settings)
  (must-stand-alone! call clutch)
  (let [n (:signer (names clutch))
        {:keys [socket key]} (vcs-guard/signer-volumes clutch)
        as (get-in (inspect call n) ["Config" "User"])]
    (when (and (seq (str as)) (not= (str as) (str (:user settings))))
      (throw (ex-info (str "the clutch's signer " n " runs as " as ", not as " (:user settings)
                           ", so its key would be given to another user: pass :user " as)
                      {:signer n})))
    (doseq [v [key socket]] (must! call [(cli) "volume" "create" v]))
    (let [res (call (signer-key-argv settings (boolean new?)) {:timeout-ms call-ms})
          _   (when-not (ok? res)
                (throw (ex-info (if (= 7 (:exit res))
                                  (str (str/trim (str (:err res)))
                                       ". Put the volume " key " back, or make a new key with"
                                       " bb nido:runtime:signer:key … :new true and add its public half to GitHub"
                                       " as a signing key")
                                  (why (str "the signing key of " n) res))
                                {:signer n :lost? (= 7 (:exit res))})))
          pub (str/trim (str (:out res)))
          i   (inspect call n)
          did (cond (nil? i)     (do (must! call (signer-argv settings)) :started)
                    (running? i) :running
                    :else        (do (must! call [(cli) "start" n]) :restarted))]
      (when-not (signs? call n)
        (throw (ex-info (str "the clutch's signer " n " does not sign, so nothing could be committed: docker logs " n)
                        {:signer n})))
      {:name n :did did :public pub :made? (str/includes? (str (:err res)) "made a new signing key")})))

(defn ^{:malli/schema [:=> [:cat :map :string [:vector :string]] [:vector :string]]}
  import-argv
  "The argv that runs `bb nido:clutch:import` for clutch `settings` in a container removed once it
   ends: as the clutch's user, with every volume of the clutch's — its secrets too, where the
   import stores its credentials — the export at `from` (a path the runtime's daemon can bind)
   mounted at /nido/import, and `args` after the verb. Pure."
  [{:keys [clutch image user] :as settings} from args]
  (let [env (clutch-env settings)]
    (-> [(cli) "run" "--rm" "--name" (str (:core (names clutch)) "-import")
         "--label" (str "nido.clutch=" clutch) "--label" "nido.role=import" "-u" user]
        (into (clutch-mounts settings true))
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort (merge (dissoc env ::gate "NIDO_HOME") (privileged-env settings)))))
        (into ["--mount" (str "type=bind,src=" from ",dst=/nido/import") "-w" release-src image
               "bb" "--config" (str release-src "/bb.edn") "nido:clutch:import" ":from" "/nido/import"])
        (into args))))

(defn ^{:malli/schema [:=> [:cat :map :string :string] [:vector :string]]}
  copy-in-argv
  "The argv that copies directory `from` (a path the runtime's daemon can bind, read-only) into the
   clutch's code volume at /nido/code/`to`, as the clutch's user, in a container removed once it
   ends: how a project's checkout and its worktrees come into the runtime at cutover. A file that
   vanishes while it is copied — a lock a running jj or git held a moment (rsync's exit 24) — is no
   failure: what the checkout holds is copied. Pure."
  [{:keys [clutch image user volumes]} from to]
  [(cli) "run" "--rm" "--name" (short-name clutch "copy-in") "--label" (str "nido.clutch=" clutch) "--label" "nido.role=copy-in" "-u" user
   "--mount" (str "type=bind,src=" from ",dst=/nido/from,readonly")
   "--mount" (volume-mount (:code volumes) "/nido/code")
   "--entrypoint" "sh" image "-c"
   (str "mkdir -p '/nido/code/" to "' && { rsync -a /nido/from/ '/nido/code/" to "/'; r=$?; "
        "[ $r = 0 ] || [ $r = 24 ]; }")])

(defn ^{:malli/schema [:=> [:cat :map [:sequential :string]] [:vector :string]]}
  read-copied-argv
  "The argv that reads every repository a cutover copied into the directories `names` of the clutch's
   code volume (`copy-in-argv`), as the clutch's user, in a container removed once it ends: one jj
   command per jj repository, reading its operation head and every commit its view names, and one git
   command per repository of git alone. A file copied while something on the host was writing the
   repository leaves one that cannot be read, which nothing else would say before the clutch works in
   it. Each that fails is named, `NOT READ · <directory>: <why>`, and the container exits 1; so it
   does where it found none at all, a reading of nothing being no answer. A
   workspace or git worktree, whose store is another directory's, is not read apart. Pure."
  [{:keys [clutch image user volumes]} names]
  (into [(cli) "run" "--rm" "--name" (short-name clutch "copy-in") "--label" (str "nido.clutch=" clutch) "--label" "nido.role=copy-in" "-u" user
         "--mount" (volume-mount (:code volumes) "/nido/code")
         "--entrypoint" "sh" image "-c"
         (str "bad=0; n=0; e=$(mktemp); l=$(mktemp); "
              "for d in \"$@\"; do find \"$d\" -maxdepth 3 -name node_modules -prune -o \\( -path '*/.jj/repo' -o -name .git \\) -type d -print -prune > \"$l\"; "
              ;; read by the line: a directory's name may hold a space
              "while IFS= read -r m; do "
              "case $m in */.jj/repo) w=${m%/.jj/repo}; set -- jj -R \"$w\" --ignore-working-copy log --no-graph -r 'all()' -T 'commit_id ++ description ++ \"\\n\"';; "
              "*) w=${m%/.git}; [ -d \"$w/.jj/repo\" ] && continue; set -- git -c safe.directory='*' -C \"$w\" log --all --format=%H%B;; esac; "
              "n=$((n+1)); \"$@\" < /dev/null > /dev/null 2> \"$e\" || { bad=1; echo \"NOT READ · $w: $(tail -1 \"$e\")\"; }; done < \"$l\"; done; "
              "rm -f \"$e\" \"$l\"; [ $n != 0 ] || { bad=1; echo 'NOT READ · no repository was found in what was copied'; }; "
              "[ $bad = 0 ] && echo \"runtime:import · $n copied repositories read\"; exit $bad")
         "sh"]
        (map #(str "/nido/code/" %))
        names))

(defn ^{:malli/schema [:=> [:cat fn? :map [:map [:wait-ms :int] [:poll-ms {:optional true} :int]]] :map]}
  await-core
  "Wait until clutch `settings`' core answers that it serves, asked as the person would
   (`nido core:status` in the cli container) every `:poll-ms`, for at most `:wait-ms`: {:serves? true}, or
   {:serves? false :log str}, the last lines its container logged — at once where the core said, since
   its container last started, that its store refused it (`nido.core.release/stay-stopped!`), which no
   wait changes; what an earlier start said is not this one's."
  [call settings {:keys [wait-ms poll-ms] :or {poll-ms 3000}}]
  (let [ns   (names (:clutch settings))
        out  (fn [argv] (try (let [r (call argv {:timeout-ms 60000})] (str (:out r) (:err r))) (catch Exception _ "")))
        logs #(out (into [(cli) "logs" "--tail" "20"] (conj (vec %&) (:core ns))))
        ;; the runtime's own clock, which it stamps its log with
        now-says #(let [at (str/trim (out [(cli) "inspect" "--type" "container" "-f" "{{.State.StartedAt}}" (:core ns)]))]
                    (if (re-matches #"\d{4}-\S+" at) (logs "--since" at) ""))
        end  (+ (System/currentTimeMillis) wait-ms)]
    (loop []
      (cond
        (re-find #"(?m)^serving:\s+yes" (out (container/own-exec :asks (cli) (:cli ns) ["nido" "core:status"] {:timeout-ms 60000}))) {:serves? true}
        (or (str/includes? (now-says) "this core serves nothing") (> (System/currentTimeMillis) end))
        {:serves? false :log (str/trim (logs))}
        :else (do (Thread/sleep (long poll-ms)) (recur))))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  aside-file
  "Where an upgrade records what it has set aside, before it stops it: on the clutch's control
   volume — beside the control socket, which only the core, intake, the dashboard, the cli and the
   upgrader mount, so no Job or session can write the record that makes a recovery remove
   containers — where whoever finds an upgrade cut off puts it back: the next upgrade, the core or
   intake as each starts and every five minutes after (`watch-cut-off-upgrades!`). {:old image
   :new image :roles [role …]}, and :kept-core {:image :release} once a new core has served that
   the previous one is never put back over (`upgrade!`); gone once nothing is set aside any longer and
   what was put back was asked whether it serves. :core stays among the roles after its container is put
   back, until that core serves and the others were asked, or it has given way (`serve-again!`): put back
   over a log it cannot read it never serves, and whoever is cut off waiting leaves the record that says
   what to go on with. The verdict is said right after; whoever is cut off just between leaves none.
   Outside the runtime (no control socket), under the home's core/upgrades/."
  []
  (if-let [ctl (some-> (System/getenv "NIDO_CTL_SOCKET") not-empty java.io.File. .getParent)]
    (str ctl "/upgrades/aside.edn")
    (str (or (not-empty (System/getenv "NIDO_HOME")) "/nido/home") "/core/upgrades/aside.edn")))

(defn ^{:malli/schema [:=> [:cat] :string]}
  releases-file
  "Where the clutch records the release it runs and the one before it — {:current image :previous
   image}, each pinned (`pin-image`), and :dashboard, the release a dashboard-only upgrade
   (`upgrade-dashboard!`) moved the dashboard alone onto — beside the upgrade's record: what pruning
   keeps (`prune-images!`), and what `up!` starts a missing dashboard on. Written by an upgrade that
   was decided; a whole-clutch upgrade drops :dashboard, since all roles then run one release. A
   copy lies in the clutch's home (`kept-releases-file`), where every clutch's housekeeping reads it."
  []
  (str (.getParent (java.io.File. (aside-file))) "/releases.edn"))

(defn- kept-releases-file
  "Where home `home` of a clutch on this machine volume says which releases its clutch keeps."
  [home]
  (str home "/core/releases.edn"))

(defn- read-edn [f]
  (try (clojure.edn/read-string (slurp (str f))) (catch Exception _ nil)))

(defn- write-whole!
  "Write `v` to `f` by moving it into place, so a reader sees the old value or the new one whole, in
   a directory kept sealed on the control volume (`sealed/store!`)."
  [f v]
  (sealed/store! f (pr-str v)))

(defn- read-releases [] (read-edn (releases-file)))

(defn- say-releases-kept!
  "Say in the clutch's home which releases it keeps: what it records, and what this process runs."
  []
  (when-let [home (not-empty (System/getenv "NIDO_HOME"))]
    (write-whole! (kept-releases-file home)
                  (merge {:running (System/getenv "NIDO_CONTAINER_IMAGE")} (read-releases)))))

(defn- write-releases! [m]
  (try (write-whole! (releases-file) m) (catch Exception _ nil))
  (try (say-releases-kept!) (catch Exception _ nil)))

(defn- read-aside []
  (try (let [f (java.io.File. (aside-file))] (when (.exists f) (clojure.edn/read-string (slurp f))))
       (catch Exception _ nil)))

(defn- write-aside! [m]
  (if (and (empty? (:roles m)) (not (:kept-core m)))
    (sealed/forget! (aside-file))
    (write-whole! (aside-file) m)))

(defn- settle-aside!
  "Forget, in one write, that `roles` are set aside: their upgrade's verdict is in, or they were put
   back."
  [& roles]
  (when-let [m (read-aside)]
    (write-aside! (update m :roles #(vec (remove (set roles) %))))))

(defn- settle-upgrade!
  "Forget, in one write, all an upgrade recorded but what of `roles` it could not put back: it is
   decided."
  [& roles]
  (when-let [m (read-aside)]
    (write-aside! (-> m (dissoc :kept-core) (update :roles #(vec (filter (set roles) %)))))))

(defn- keep-core-aside!
  "Record, in one write, that the new release's core `kept` ({:image :release}) stays, whatever
   becomes of the upgrade, and that the one it replaced is set aside no longer."
  [kept]
  (let [m (or (read-aside) {:roles []})]
    (write-aside! (-> m (assoc :kept-core kept) (update :roles #(vec (remove #{:core} %)))))))

(defn- aside-words
  "What the record `m` of an upgrade cut off says is unsettled, in words."
  [m]
  (str (if (seq (:roles m)) (str/join ", " (map name (:roles m))) "nothing") " set aside"
       (when-let [k (:kept-core m)] (str " and its core on " (or (:release k) (:image k))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  mixed-line
  "The verdict of an upgrade whose core stays on `mixed` and the rest of whose clutch runs `others`, for
   `why`. Pure."
  [{:keys [mixed others why]}]
  (str "core upgrade MIXED — " why " — the core stays on " mixed ", which may have written what " others
       "'s cannot read; intake, the dashboard and the cli, where your next verb runs, are on " others
       " — repair the release and run nido core:upgrade again"))

(defn- cut-off-line
  "The verdict of an upgrade found cut off: put back on `old` — but for its core, where `kept` names
   the release that one stays on, since it had served, `:went-on`, since the one put back did not, or
   `:neither`, since it was put there from neither of the upgrade's two —
   or not, and why: `:failed`, what could not be put back, or `:unserved`, what is back and does not
   serve. Pure."
  [old kept {:keys [failed unserved went-on neither]}]
  (cond
    (and failed kept)
    (str "core upgrade FAILED — it was cut off, and " failed "; the core stays on " kept
         " — previous " (or old "none") " not restored")
    kept (mixed-line {:mixed kept :others old
                      :why (cond-> (cond went-on (str "it was cut off, and " went-on)
                                         neither (str "it was cut off, and its core was since brought up on " kept)
                                         :else   "it was cut off once its core had served")
                             unserved (str "; and " unserved))})
    (or failed unserved)
    (str "core upgrade FAILED — it was cut off, and " (or failed unserved) " — previous " (or old "none") " not restored")
    :else (str "core upgrade REFUSED — it was cut off — restored " old)))

(defn- say-cut-off!
  "Give upgrade `id`, found cut off, the verdict it never wrote (`cut-off-line`), where it wrote
   none. Whoever follows it waits for its exit file."
  [id old kept ended]
  (when-let [home (and id (not-empty (System/getenv "NIDO_HOME")))]
    (let [f (fn [ext] (java.io.File. (str home "/core/upgrades/" id "." ext)))]
      (when-not (.exists ^java.io.File (f "exit"))
        (.mkdirs (.getParentFile ^java.io.File (f "exit")))
        (spit (f "log") (str (cut-off-line old kept ended) "\n") :append true)
        (write-whole! (f "exit") 1)))))

(declare dashboard-release)

(def ^{:malli/schema :string} zone-arg
  "The words that name the host's zone to a bring-up, as the person's own shell reads it: a bring-up
   runs in a container, which on a Mac is another machine's, so it cannot read it itself."
  ":zone \"$(readlink /etc/localtime | sed 's|.*zoneinfo/||')\"")

(def ^:private zone-files
  "Where the image keeps the zones git, jj and date read: one that has no file there is UTC to them,
   unsaid, whatever Java knows it as."
  "/usr/share/zoneinfo")

(defn- zone-named?
  "Whether `z` names a zone Java and the image's own programs both know."
  [z]
  (and (contains? (java.time.ZoneId/getAvailableZoneIds) z)
       (.isFile (java.io.File. (str zone-files "/" z)))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  settled-zone
  "`settings` with the :zone clutch `settings` runs in. A clutch that has containers keeps the one they
   were brought up with, read off their labels: another that `settings` asks for is kept as
   :zone-asked and not applied, since those containers would go on in theirs. One that has none takes
   the one `settings` names. Throws where that is none, or is no zone, before anything is made: a clutch
   would otherwise run in UTC and nothing would say so. As early it throws where the clutch may not stand
   beside another on the runtime (`must-stand-alone!`)."
  [call {:keys [clutch zone] :as settings}]
  (let [ns    (names clutch)
        asked (not-empty (some-> zone str str/trim))
        ;; one that could not be read throws: taken for none, the clutch would run in two zones
        held  (some #(:zone (settings-of (inspect call %)))
                    (mapcat (fn [r] [(get ns r) (prev-name (get ns r))]) roles))
        refuse! (fn [why] (throw (ex-info (str why ". Name the zone clutch " clutch " runs in, the host's as your shell reads it:\n  "
                                               zone-arg) {:refused :zone})))
        settled (cond
                  (and held asked (not= held asked)) (assoc settings :zone held :zone-asked asked)
                  held                (assoc settings :zone held)
                  (nil? asked)        (refuse! "no zone is named, and the clutch has no container to read one off")
                  (zone-named? asked) (assoc settings :zone asked)
                  :else               (refuse! (str (pr-str asked) " is no zone this image knows")))]
    (must-stand-alone! call clutch)
    settled))

(defn ^{:malli/schema [:=> [:cat fn? :map] [:sequential :map]]}
  up!
  "Bring clutch `settings` up, idempotently: its networks and volumes made where missing, the
   volumes made ready for its user, the clutch registered in the machine's list where it is not
   (`register-argv`) — an imported clutch is already — then its signer,
   before anything that commits (`ensure-signer!`, whose answer comes first); and the gates and each
   role, in order: one an
   upgrade cut off left set aside
   under its -prev name is put back (and one an upgrade running is replacing left to it — never a gate,
   which no upgrade replaces); one missing is started from
   `role-argv` — a missing core after its store is set up, which a set-up store leaves as it is, a
   missing dashboard on the release a dashboard-only upgrade moved it onto (`dashboard-release`) —
   one stopped is started again, one running is left as it is — whatever image it runs, and a core that runs
   under its -prev name is the clutch's core: none is started beside it. An image not named by its content id is
   refused before anything is made (`pinned-settings`), and so is a clutch whose zone nobody names
   (`settled-zone`). Answers what it did, one {:name :did} each, a zone asked for and not applied last."
  [call settings]
  (pinned! settings)
  (let [ns (names (:clutch settings))
        {:keys [zone zone-asked] :as settings} (settled-zone call settings)
        ;; settings that name no history take the one the clutch's core was made with, so a
        ;; clutch brought up again keeps reading what its cutover left on the host. Here and below
        ;; a container that could not be read throws, before anything is made or started
        settings (if (:history settings)
                   settings
                   (let [h (some #(:history (settings-of (inspect call %)))
                                 [(:core ns) (prev-name (:core ns))])]
                     (cond-> settings h (assoc :history h))))
        upgrading? (some-> (inspect call (:upgrade ns)) running?)]
    (prepare! call settings)
    (must! call (register-argv settings) 300000)
    (-> [(ensure-signer! call settings)]
        (into (for [[role argv] (into [[:gate (gate-argv settings)] [:ci-gate (ci-gate-argv settings)]]
                                      (map (fn [r] [r (role-argv settings r)]))
                                      roles)
                    :let [n (get ns role) i (inspect call n)
                          ;; an upgrade cut off after it set this role aside and before it started the
                          ;; next: the one set aside is the clutch's, and is put back
                          aside (when (nil? i) (inspect call (prev-name n)))]]
                (cond
                  ;; an upgrade running is mid-replacement: what it set aside — or has stopped to set
                  ;; aside, still under its own name — is its to keep or put back
                  ;; the gates are never the upgrade's — and it needs the gate to make progress
                  (and upgrading? (not (#{:gate :ci-gate} role)) (or aside (nil? i) (not (running? i))))
                  {:name n :did :upgrading}
                  ;; intake had the old core run under its -prev name (`restore-cut-off-core!`): that is the
                  ;; clutch's core, and its recovery gives it its own; another would write to the same store
                  (and (= :core role) (not (running? i)) (running? (or aside (inspect call (prev-name n)))))
                  {:name (prev-name n) :did :running}
                  aside (do (must! call [(cli) "rename" (prev-name n) n])
                            (must! call [(cli) "start" n])
                            ;; the core settles its own once it is seen to serve (`aside-file`)
                            (when-not (= :core role) (settle-aside! role))
                            {:name n :did :put-back})
                  (nil? i) (do (when (= :core role) (must! call (setup-argv settings) 600000))
                               (must! call (if-let [d (and (= :dashboard role) (dashboard-release call))]
                                             (role-argv (assoc settings :image (:image d) :release (:release d)) role)
                                             argv))
                               {:name n :did :started})
                  (running? i) {:name n :did :running}
                  :else (do (must! call [(cli) "start" n]) {:name n :did :restarted}))))
        (into (when zone-asked
                [{:name (str "nido-" (:clutch settings)) :did :zone-kept
                  :why (str "it runs in " zone ", not in " zone-asked ": to change it, nido:runtime:down :clutch "
                            (:clutch settings) " (its volumes stay), then nido:runtime:up with :zone " zone-asked)}])))))

(defn- gone
  "Remove `n` by `argv`: {:name n :did :removed}, or :did :left with why where the runtime refused."
  [call argv n]
  (let [res (call argv {:timeout-ms call-ms})]
    (if (or (ok? res) (re-find #"(?i)no such|not found" (str (:err res))))
      {:name n :did :removed}
      {:name n :did :left :why (why (str "removing " n) res)})))

(defn ^{:malli/schema [:=> [:cat fn? :map [:maybe [:sequential :string]]] [:sequential :map]]}
  drop-history!
  "Stop clutch `settings` reading the history named `drop` (names of its :history, `history-root`;
   every one where it names none): its gate and each role container that mounts it are removed and
   started again from `role-argv` with the rest — through `up!`, so a core comes back on its store as
   it was, and takes its running turns back — after which the host directories dropped are read by
   nothing of nido's and may be deleted. `settings`' :history is the core's (its labels). Answers
   what it did, one {:name :did} each, the removals first. Refuses, removing nothing, while the
   clutch's upgrader runs: the containers it would remove are the upgrade's to replace, and `up!`
   leaves every role an upgrade holds to it. Refuses as early where the settings' image is not named
   by its content id, which `up!` would refuse once the containers are gone."
  [call settings drop]
  (pinned! settings)
  (let [ns      (names (:clutch settings))
        ;; what cannot be read throws, removing nothing: neither no upgrade nor no history
        _       (when (some-> (inspect call (:upgrade ns)) running?)
                  (throw (ex-info (str "an upgrade of clutch " (:clutch settings) " runs (" (:upgrade ns)
                                       "): drop the history once it has ended") {:refused :upgrading})))
        have    (or (:history settings)
                    (some #(:history (settings-of (inspect call %)))
                          [(:core ns) (prev-name (:core ns))]))
        ;; before the containers that carry it are removed
        settings (settled-zone call settings)
        drop    (set (if (seq drop) drop (keys have)))
        keep    (into (sorted-map) (remove (fn [[k _]] (drop k))) have)
        removed (vec (for [n (concat [(:gate ns)] (map #(get ns %) roles))
                           :when (inspect call n)]
                       (gone call [(cli) "rm" "-f" n] n)))]
    (when-let [left (seq (filter #(= :left (:did %)) removed))]
      (throw (ex-info (str/join "; " (map :why left)) {:left left})))
    ;; an empty :history is no history: `up!` takes none from labels the core no longer carries
    (into removed (up! call (assoc settings :history keep)))))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :string]}
  service-volume
  "The name of the volume clutch `clutch`'s service `svc` of project `project` keeps its data on. Pure."
  [clutch project svc]
  (str "nido-" clutch "-" project "-" svc "-data"))

(defn ^{:malli/schema [:=> [:cat :string [:map-of :string :any]] [:vector :string]]}
  data-volumes
  "The data volumes of clutch `clutch` whose projects declare `declarations` ({project session.edn}):
   one per :project service with a :data mount (`service-volume`), by its exact name. Pure."
  [clutch declarations]
  (vec (for [[p decl] (sort-by key declarations)
             s (:services decl)
             :when (and (= :project (:scope s)) (:data s))]
         (service-volume clutch p (name (:name s))))))

(defn- own-image
  "The release image this process's container runs, by content id: what a short container of its own
   work runs — NIDO_CONTAINER_IMAGE in a clutch's container, else, in the host's bootstrap
   (`docker run <image>`, whose hostname is its container's id), what the runtime says of itself."
  [call]
  (or (not-empty (System/getenv "NIDO_CONTAINER_IMAGE"))
      (when-let [h (not-empty (System/getenv "HOSTNAME"))]
        (try (not-empty (get (inspect call h) "Image")) (catch Exception _ nil)))
      "nido-runtime:latest"))

(defn- carried-declarations
  "Each project's session.edn in clutch `clutch`'s home on the machine volume `machine-vol`, read
   through a container of `image`: {:declared {project map}}, empty where there is no home, or
   {:why …} where they could not be read."
  [call image machine-vol clutch]
  (let [res (call [(cli) "run" "--rm" "--label" "nido.role=home-read"
                   "--mount" (str (volume-mount machine-vol "/v/machine") ",readonly")
                   "--entrypoint" "sh" image "-c"
                   ;; each file after a record separator and its project's name
                   (str "for f in /v/machine/homes/" clutch "/projects/*/session.edn; do [ -f \"$f\" ] || continue; "
                        "d=${f%/session.edn}; printf '\\036%s\\n' \"${d##*/}\"; cat \"$f\" || exit 1; done")]
                  {:timeout-ms call-ms})]
    (if-not (ok? res)
      {:why (why "reading the clutch's declared services" res)}
      (try {:declared (into {} (for [part (remove str/blank? (str/split (str (:out res)) #"\u001e"))
                                     :let [[p text] (str/split part #"\n" 2)]]
                                 [p (try (clojure.edn/read-string {:default (fn [_ v] v)} (str text))
                                         (catch Exception e
                                           (throw (ex-info (str p "'s session.edn does not read: " (ex-message e)) {}))))]))}
           (catch clojure.lang.ExceptionInfo e {:why (ex-message e)})))))

(defn- remove-home!
  "Remove clutch `clutch`'s home from the machine volume `machine-vol`, and what an import that
   failed left of one it was streaming in (.imports/<c>), through a container of `image`."
  [call image machine-vol clutch]
  (let [n   (str "homes/" clutch)
        res (call [(cli) "run" "--rm" "-u" "0" "--label" "nido.role=home-remove"
                   "--mount" (volume-mount machine-vol "/v/machine")
                   "--entrypoint" "sh" image "-c"
                   ;; again where it raced a writer that was still going away (seen on both
                   ;; machines once a rehearsal's clutch had served: "Directory not empty"); what
                   ;; is still there after three tries is named, for whoever reads the :left
                   (str "d=/v/machine/homes/" clutch "; s=/v/machine/.imports/" clutch
                        "; for i in 1 2 3; do rm -rf \"$d\" \"$s\" 2>/tmp/e && exit 0; sleep 2; done; "
                        "cat /tmp/e >&2; echo 'still there:' >&2; find \"$d\" \"$s\" -maxdepth 3 2>&1 | head -20 >&2; exit 1")]
                  {:timeout-ms 600000})]
    (if (ok? res) {:name n :did :removed} {:name n :did :left :why (why (str "removing " n) res)})))

(defn- made-by-ci
  "What the CIs of clutch `clutch` made and the runtime holds, of `kind` (\"container\", \"network\" or
   \"volume\"), as the CI gate labelled it (`gate/owner-label`, <clutch>:<worktree>) and named it
   (ci-*): what each is removed by. Such a one carries no nido.clutch. Throws where the runtime did not
   say."
  [call clutch kind]
  (let [owner (str "{{.Label \"" gate/owner-label "\"}}")
        [argv fmt] (case kind
                     "container" [["ps" "-a"] (str "{{.Names}}\t" owner "\t{{.ID}}")]
                     "network"   [["network" "ls"] (str "{{.Name}}\t" owner "\t{{.ID}}")]
                     "volume"    [["volume" "ls"] (str "{{.Name}}\t" owner)])]
    (vec (for [l (str/split-lines (str (:out (must! call (-> [(cli)] (into argv)
                                                             (into ["--filter" (str "label=" gate/owner-label) "--format" fmt]))))))
               :let [[n by id] (str/split (str/trim l) #"\t")]
               :when (and (str/starts-with? (str n) "ci-") (str/starts-with? (str by) (str clutch ":")))]
           (or (not-empty id) n)))))

(defn ^{:malli/schema [:=> [:cat fn? :map :boolean] [:sequential :map]]}
  down!
  "Take clutch `settings` down: every container labelled for it and named as nido names its own
   (`gate/names-its-own?`) removed — its Jobs' too; one that carries the label alone is kept, and
   said — and the gates and the signer, then what its CIs' containers left running (`made-by-ci`), once no gate
   makes more, each with its anonymous volumes; with `volumes?`, what its CIs made of networks and volumes, its networks, its signing key with its signer's
   volumes, the data volume of each service its projects declare
   (`data-volumes`), its home on the machine volume, and its own volumes (nido-<c>-…) — never one
   shared by the runtime's clutches. A data volume is known only by what the home declares, so the
   home stays while one is left, and running this again finishes. Answers one {:name :did} each.
   Throws, removing nothing, where the runtime did not say which containers there are, or what a CI
   made; where it does not say so again once the gates are gone, that is left, and no volume is
   touched."
  [call {:keys [clutch volumes image]} volumes?]
  (let [ns (names clutch)
        {:keys [socket key]} (vcs-guard/signer-volumes clutch)
        ;; unread is not none: the home would go from under a core that runs
        labelled (for [l (str/split-lines (str (:out (must! call [(cli) "ps" "-a" "--filter" (str "label=nido.clutch=" clutch)
                                                                  "--format" "{{.ID}}\t{{.Names}}"]))))
                       :when (not (str/blank? l))]
                   (str/split (str/trim l) #"\t"))
        ;; the label is anyone's to write in a Dockerfile: a step of another clutch's build carries it
        {own true others false} (group-by (fn [[_ n]] (gate/names-its-own? clutch n)) labelled)
        ids (map first own)
        theirs (mapv (fn [[id n]] {:name (str (or n id)) :did :kept
                                   :why "it carries the clutch's label under no name of the clutch's: a build's step, not the clutch's own"})
                     others)
        rm  (fn [c] (gone call [(cli) "rm" "-f" "-v" c] c))
        ci  (fn [kind] (try {:made (made-by-ci call clutch kind)}
                            (catch clojure.lang.ExceptionInfo e
                              {:unread {:name (str "what the clutch's CIs made (" kind "s)") :did :left :why (ex-message e)}})))]
    (doseq [kind (cond-> ["container"] volumes? (conj "network" "volume"))] (made-by-ci call clutch kind))
    ;; each step is made whole before the next — the containers before the volumes they hold — and
    ;; inside whatever binding its caller made it under: no step is left to a lazy sequence
    (let [nidos (into theirs (mapv rm (concat ids [(:gate ns) (:ci-gate ns) (:signer ns)])))
          ;; read again: until the CI gate was gone, a CI could make another
          cis   (ci "container")
          containers (into nidos (if-let [u (:unread cis)] [u] (mapv rm (:made cis))))
          [ci-nets ci-vols] (when (and volumes? (not (:unread cis))) [(ci "network") (ci "volume")])
          unread (keep :unread [ci-nets ci-vols])]
      (cond
        (or (not volumes?) (:unread cis)) containers
        (seq unread) (into containers unread)
        :else
        (let [networks (mapv (fn [net] (gone call [(cli) "network" "rm" net] net))
                             (concat (:made ci-nets) [(:network ns) (:api-network ns) (:ci-network ns)]))
              gone-volume #(gone call [(cli) "volume" "rm" "-f" %] %)
              ci-data  (mapv gone-volume (:made ci-vols))
              ;; one that was not read counts as there: that a key is gone is said rather than not
              key?     (not (re-find #"(?i)no such volume" (str (:err (call [(cli) "volume" "inspect" key] {:timeout-ms call-ms})))))
              row      (gone-volume key)
              signer   [(gone-volume socket)
                        (cond-> row
                          (and key? (= :removed (:did row)))
                          (assoc :why (str "the clutch's signing key is gone with it: remove its public half from GitHub's signing keys"
                                           " once nothing is left to land (what it signed there stays verified)")))]
              ;; the machine volume holds every clutch of the runtime: only this clutch's home leaves it
              image    (or image (own-image call))
              {:keys [declared] unread :why} (carried-declarations call image (:machine volumes) clutch)
              data     (mapv gone-volume (data-volumes clutch declared))
              home     (str "homes/" clutch)
              home-row (cond unread {:name home :did :left :why unread}
                             (some #(= :left (:did %)) data)
                             {:name home :did :left :why "kept: its projects' declarations name the data volumes still left"}
                             :else (remove-home! call image (:machine volumes) clutch))
              ;; only volumes named for this clutch: the defaults of the machine, the Claude and the
              ;; cache volumes (nido-machine, nido-claude, nido-cache) are every clutch's
              own      (mapv gone-volume
                             (filter #(str/starts-with? (str %) (str "nido-" clutch "-")) (distinct (vals volumes))))]
          (vec (concat containers networks ci-data signer data [home-row] own)))))))

;; ── the upgrade ──────────────────────────────────────────────────────────────

(defn- set-aside!
  "Record container `n` (of `role`) as set aside — before anything is stopped, so an upgrade cut
   off from here on is put back by whoever finds it — then stop it and keep it under its -prev
   name, so its name is free for the new release's and it can be put back. A -prev already there is
   an earlier upgrade's, cut off: it is never removed here (`recover!` puts it back first). The record
   names the upgrade (`id`) and, per role, the image and release that role itself ran (`:by-role`), so a role a
   dashboard-only move left on a release of its own is started again on that one, never on the
   core's; `new-release` names the one the upgrade goes onto."
  [call role n old-image new-image & [old-release id new-release]]
  (when (inspect call (prev-name n))
    (throw (ex-info (str (prev-name n) " is still kept from an earlier upgrade; put it back first") {})))
  (write-aside! (-> (or (read-aside) (cond-> {:old old-image :new new-image :old-release old-release :roles []}
                                           id (assoc :id id)
                                           new-release (assoc :new-release new-release)))
                    (update :roles #(vec (distinct (conj (vec %) role))))
                    (assoc-in [:by-role role] {:old old-image :old-release old-release})))
  (must! call [(cli) "stop" "-t" "30" n] 120000)
  (must! call [(cli) "rename" n (prev-name n)]))

(defn- put-back!
  "Put container `n` back as it ran before an upgrade set it aside: where one is kept under its
   -prev name, the new release's container under `n` (if any) removed and the kept one started
   again under `n`; where none is kept — the rename never happened, or the upgrade was decided and
   removed it — whatever runs under `n` is left to run (started again where it was stopped), never
   removed; where neither is there, nothing is done here and the caller starts it (`recover!`).
   Answers what it did: :restored, :kept or :missing."
  [call n]
  (let [prev (inspect call (prev-name n))
        cur  (inspect call n)]
    (cond
      prev (do (when cur (must! call [(cli) "rm" "-f" n]))
               (must! call [(cli) "rename" (prev-name n) n])
               (must! call [(cli) "start" n])
               :restored)
      cur  (do (when-not (running? cur) (must! call [(cli) "start" n])) :kept)
      :else :missing)))

(defn- drop-stale-prev!
  "Remove `n`'s -prev where `n` runs and no upgrade records `role` set aside: what an upgrade decided
   and cut off between settling its record and removing the one it kept left behind, which would
   otherwise refuse every later upgrade."
  [call role n]
  (let [aside (set (:roles (read-aside)))]
    (when (and (not (aside role)) (some-> (inspect call n) running?) (inspect call (prev-name n)))
      (must! call [(cli) "rm" "-f" (prev-name n)]))))

(defn- record-kept-core!
  "Record the releases of a clutch whose core runs `kept` ({:image :release}) and the rest `old`
   ({:image :release}): the dashboard on the release a dashboard-only move had left it on, where one
   had, so a bring-up starts a missing one where it was."
  [call kept old]
  (let [dash (dashboard-release call)]
    (write-releases! {:current (:image kept) :previous (:image old)
                      :dashboard (:image (or dash old)) :dashboard-release (:release (or dash old))})))

(defn- logs-tail
  "The last few lines container `n` wrote, on one line, so a verdict naming them stays one line."
  [call n]
  (let [res (call [(cli) "logs" "--tail" "15" n] {:timeout-ms call-ms})]
    (->> (str/split-lines (str (:out res) (:err res)))
         (map str/trim) (remove str/blank?) (remove #(str/starts-with? % "nido launcher"))
         (take-last 3) (str/join " / "))))

(def ^:private core-serve-ms
  "How long a core has to serve once started, a new release's and one put back alike."
  180000)

(defn- asked-of
  "What `f` answers, or that `what` could not be read where it throws."
  [f what]
  (try (f) (catch Exception e {:unread (str "whether " what " could not be read: " (or (ex-message e) (class e)))})))

(defn- try-back!
  "Put container `n`, which `what` names, back (`put-back!`), then `settle!`. Answers {} where neither
   threw, else {:threw why}, with :lost why it is not known to be back under its name where it is not.
   One that threw may have put it back all the same: what holds the name is looked at by `id`, the
   container's before it was set aside, since the new release's could answer under that name."
  [call what n id settle!]
  (try (put-back! call n) (settle!) {}
       (catch Exception e
         (let [back? (asked-of #(boolean (and id (= id (get (inspect call n) "Id")))) "it is back")]
           {:threw (str "putting back " what ": " (ex-message e))
            :lost  (cond (map? back?) (str "could not be asked: " (:unread back?))
                         (not back?)  "does not serve: it is not back under its name")}))))

(defn- put-right
  "What a person does about containers `ns` an upgrade put back that do not serve. Where the core is one
   of them (`core-down?`) nothing answers a nido core:upgrade, so what is named needs no core."
  [ns & [core-down?]]
  (if core-down?
    (str "on the runtime's host read `docker logs " (:core ns) "`; once what it names is gone, docker restart " (:core ns)
         " starts it again; onto a repaired release, docker rm -f " (:core ns) " and bb nido:runtime:up with :image sha256:<its id>")
    (str "read `docker logs` of " (:core ns) ", " (:intake ns) " and " (:dashboard ns)
         " on the runtime's host, then run nido core:upgrade again")))

(defn- core-stays!
  "Settle that the core on `new` ({:image :release}) stays and the one set aside for it, of `old`, goes:
   recorded before that one is removed, so nothing that finds this cut off puts it back."
  [call ns new old]
  (keep-core-aside! new)
  ;; one that is not removed here is what a decided upgrade may leave (`drop-stale-prev!`)
  (call [(cli) "rm" "-f" (prev-name (:core ns))] {:timeout-ms call-ms})
  (record-kept-core! call new old)
  (apply settle-upgrade! (:roles (read-aside))))

(declare folds-of unfoldable)

(defn- go-on-with-new!
  "Start the new release's core once more in place of the one put back, which does not serve: the new one
   may have written to the log what the one before cannot read, and then only it opens that log. The one
   put back is set aside for it as an upgrade sets it aside, so one cut off here is found and put back too.
   `successor` is {:settings the clutch's, :old and :new each {:image :release}, :id the upgrade's}. Answers
   {:serves true}, or {:why} where it does not serve either or did not start: then the core left is the
   new one where the old may not read what it writes (`unfoldable`), else the old one. One nobody could ask
   is left running in its place and stays recorded, for the next recovery to ask. One that could not be
   started, a full disk say, was not tried: where only it may read the log, the core stays recorded set
   aside, and the next recovery tries it again. Throws where no container says how to start one."
  [call ns {:keys [serving? clutch]} {:keys [settings old new id]}]
  (when-not settings
    (throw (ex-info (str "no container of the clutch says how to start " (:release new)) {})))
  (let [n     (:core ns)
        stays (fn [] (some? (unfoldable (folds-of call clutch (:image old)) (folds-of call clutch (:image new)))))
        back! (fn [] (put-back! call n) (settle-aside! :core))
        tried (try (set-aside! call :core n (:image old) (:image new) (:release old) id (:release new))
                   (must! call (role-argv (assoc settings :image (:image new) :release (:release new)) :core))
                   nil
                   (catch Exception e (ex-message e)))]
    (if tried
      (let [again? (stays)]
        {:why (str "the core " (:release new) " could not be started in its place: " tried
                   (try (if again? (put-back! call n) (back!)) nil
                        (catch Exception e (str "; putting " (:release old) "'s back: " (ex-message e))))
                   (when again? (str "; only that one may read what it wrote, so the next recovery tries it again")))})
      (let [answer (asked-of #(boolean (serving? (:release new) core-serve-ms)) "the new core serves")
            tail   (when-not (true? answer) (logs-tail call n))]
        (cond
          (true? answer)
          (do (core-stays! call ns new old) {:serves true})
          ;; not known to serve is not known not to: neither is settled
          (:unread answer)
          {:why (str "the core " (:release new) ", tried again in its place: " (:unread answer)
                     (when (seq tail) (str " (its log: " tail ")"))
                     "; it is left running and stays recorded, so the next recovery asks again")}
          :else
          (let [stays? (stays)]
            (if stays? (core-stays! call ns new old) (back!))
            {:why (str "the core " (:release new) ", tried again in its place, "
                       "did not serve either within " (quot core-serve-ms 1000) "s"
                       (when (seq tail) (str " (its log: " tail ")"))
                       "; the core left is " (if stays? (:release new) (:release old)) "'s")}))))))

(defn- serve-again!
  "Whether the clutch serves again once what an upgrade set aside is put back: its core as release
   `core-tag` (`serving?`, within `core-serve-ms`), then intake and the dashboard
   (`others-serve`, within its own bound), asked only of a core that serves. Asked once every
   container is back, so a heartbeat the replaced intake wrote does not count. What an upgrade says
   is restored rests on this alone: a check that throws, or that nobody handed over, is not an
   answer that it serves. A core that was asked and does not serve gives way, once, to the new release's
   (`go-on-with-new!`) where `successor` names that. Only at the end is the core set aside no longer
   (`aside-file`): once it serves and intake and the dashboard were asked, or it was asked, does not and
   nothing is left to go on with. One nobody could ask stays recorded, for another recovery. Answers {:unserved why, and what to do, or nil}, with
   :went-on why where the core now serves as the new release."
  [call ns {:keys [serving? others-serve log] :as opts} core-tag successor]
  (if-not (and serving? others-serve)
    {:unserved (str "whether it serves again was not asked — " (put-right ns))}
    (let [since  (System/currentTimeMillis)
          answer (asked-of #(boolean (serving? core-tag core-serve-ms)) "the core serves again")
          down   (or (:unread answer)
                     (when-not answer
                       (let [t (logs-tail call (:core ns))]
                         (str "the core " core-tag " did not serve again within " (quot core-serve-ms 1000) "s"
                              (when (seq t) (str " (its log: " t ")"))))))
          went   (when (and down successor (not (:unread answer)))
                   (when log (log (str down "; going on with the core of " (get-in successor [:new :release]))))
                   (try (go-on-with-new! call ns opts successor)
                        (catch Exception e {:why (str "going on with the new core failed: " (ex-message e))})))
          ;; one that went on settled its own
          settled! (fn [ended] (when-not (or (:unread answer) went) (settle-aside! :core)) ended)]
      (settled!
       (if (and down (not (:serves went)))
        {:unserved (str down (when went (str "; " (:why went)))
                        ", so intake and the dashboard were not asked — " (put-right ns (not (:unread answer))))}
        (let [others (asked-of #(others-serve since) "intake and the dashboard serve again")
              why    (if (map? others) (:unread others) others)]
          (cond-> {:unserved (when why (str "the core serves " (if went (get-in successor [:new :release]) core-tag) " again, but " why
                                            " — " (put-right ns)))}
            went (assoc :went-on down))))))))

(defn- leave-a-core-of-neither!
  "Where the clutch's core was made from an image that is neither the old nor the new one of the upgrade
   recorded cut off, whoever put it there decided for it: settle the core and leave that one alone,
   giving the upgrade its verdict where nothing else is set aside. Answers it as {:image :release}, or nil,
   also where the upgrade did not set the core aside or its record does not name both its images. The
   container is read before the record, so a later upgrade's record is never held against an earlier core."
  [call ns]
  (let [i (when (read-aside) (inspect call (:core ns)))
        {:keys [id roles by-role old new] :as m} (read-aside)
        ran (into #{} (remove nil?) [(get i "Image") (get-in i ["Config" "Image"])])]
    (when (and (seq ran) old new (or (some #{:core} roles) (:core by-role))
               (not-any? ran [old new (get-in by-role [:core :old]) (get-in m [:kept-core :image])]))
      (let [tag (or (:release (settings-of i)) (release-of call (get i "Image")) (tag-of (str (get i "Image"))))]
        (when (some #{:core} roles)
          (settle-aside! :core)
          (when-not (read-aside)
            (say-cut-off! id (or (:old-release m) old) tag {:neither true})))
        {:image (get i "Image") :release tag}))))

(defn- keep-new-core-that-serves!
  "Where the upgrade recorded set the core aside, the new release's runs in its place, may have written what
   the old one cannot read (`unfoldable`) and serves, or comes to within `core-serve-ms`: record that it
   stays, as an upgrade does once it has seen it serve. So nothing takes down a core that serves to try one
   that may not open the log. One whose log the old one reads is left to be put back. Throws where the core
   could not be read: that is not that it is another's, and the record stands for the next look."
  [call ns clutch {:keys [serving? log] :or {log (fn [_])}}]
  (let [{:keys [new new-release old roles]} (read-aside)
        core (when (and serving? new (not= new old) (some #{:core} roles))
               (inspect call (:core ns)))]
    (when (and (running? core) (= new (get core "Image"))
               (unfoldable (folds-of call clutch old) (folds-of call clutch new)))
      (let [tag (or new-release (release-of call new) (tag-of (str new)))]
        (when (true? (asked-of #(boolean (serving? tag core-serve-ms)) "the new core serves"))
          (log (str "the core " tag " serves, and may have written what the one before it cannot read"))
          (keep-core-aside! {:image new :release tag}))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  recover!
  "Put back every container an upgrade of the clutch recorded as set aside and never settled
   (`aside-file`) — one cut off by a kill, a reboot, a stop that succeeded and a rename that did
   not — so the release that ran before it serves again; its core stays where the record says it
   served and may have written what the one before cannot read (:kept-core), or where it is found so now
   (`keep-new-core-that-serves!`), and the verdict then says
   so. The core stays recorded set aside until it is seen to serve or has given way (`serve-again!`), so a
   recovery cut off as it waits is done again by the next. A core put back that does not serve gives way, once, to the new release's (`serve-again!`): the
   upgrade may have been cut off after that one wrote and before it was seen to serve. A core of a third
   release, neither the old nor the new, is left alone (`leave-a-core-of-neither!`). The verdict says
   restored only once the core, intake and the dashboard all serve again (`:serving?` and `:others-serve`, as `upgrade!` takes them). Answers {:recovered [role …]}, with
   :core the release its core stays on where that is not the one before, :unserved why where one of
   the three does not serve, {:failed
   why} naming what could not be put back (the record kept, for another try), or {:none true}. Throws,
   nothing touched, where the core could not be read."
  [call {:keys [clutch log] :or {log (fn [_])} :as opts}]
  (let [clutch (str (or clutch (System/getenv "NIDO_CLUTCH")))
        ns     (names clutch)
        third  (leave-a-core-of-neither! call ns)]
    (when third (log (str "the core runs " (:release third) ", which this upgrade neither came from nor went to: it is left as it is")))
    (keep-new-core-that-serves! call ns clutch opts)
    (if-let [{:keys [id old old-release new new-release kept-core] aside-roles :roles} (read-aside)]
      (let [kept-core (if (and kept-core third) third kept-core)
            failed (atom [])
            ;; the settings a missing role is started again with: any role's labels, kept or not
            settings (delay (some #(try (settings-of (inspect call %)) (catch Exception _ nil))
                                  (mapcat (fn [r] [(get ns r) (prev-name (get ns r))]) roles)))]
        (log (str "an upgrade was cut off; "
                  (if (seq aside-roles) (str "putting back " (str/join ", " (map name aside-roles)) " on " old) "nothing is set aside")
                  (when kept-core (str "; its core stays on " (:release kept-core)))))
        (doseq [r (reverse aside-roles)]
          (try (when (= :missing (put-back! call (get ns r)))
                 (if-let [st @settings]
                   ;; the role's own image, where the record names one (`set-aside!`): a dashboard a
                   ;; dashboard-only move left on its own release comes back on that one
                   (let [{r-old :old r-rel :old-release} (get-in (read-aside) [:by-role r])
                         img (or r-old old)
                         rel (or (when r-old r-rel) old-release)]
                     (must! call (role-argv (assoc st :image img :release (or rel (tag-of (str img)))) r)))
                   (throw (ex-info (str (get ns r) " is gone and no container of the clutch says how to start it") {}))))
               ;; the core's once it is seen to serve, or has given way
               (when-not (= :core r) (settle-aside! r))
               (catch Exception e (swap! failed conj (str (name r) ": " (ex-message e))))))
        (doseq [r roles] (try (drop-stale-prev! call r (get ns r)) (catch Exception _ nil)))
        (when kept-core
          (record-kept-core! call kept-core {:image old :release (or old-release (tag-of (str old)))})
          (apply settle-upgrade! (:roles (read-aside))))
        (let [;; the release the core is to serve as: the one that stays, the one put back, or — where
              ;; the core was never set aside — the one its container runs
              core-tag (or (:release kept-core)
                           (when (some #{:core} aside-roles) (or old-release (tag-of (str old))))
                           (try (let [s (settings-of (inspect call (:core ns)))] (or (:release s) (some-> (:image s) tag-of)))
                                (catch Exception _ nil))
                           old-release (tag-of (str old)))
              successor (when (and (some #{:core} aside-roles) new (not= new old))
                          {:settings @settings :id id :old {:image old :release core-tag}
                           :new {:image new :release (or new-release (release-of call new) (tag-of (str new)))}})
              {:keys [unserved went-on]}
              (when (empty? @failed)
                (log "what was set aside is back; waiting for the core, intake and the dashboard to serve")
                (serve-again! call ns (assoc opts :clutch clutch :log log) core-tag successor))
              new-core (or (:release third) (:release kept-core) (when went-on (get-in successor [:new :release])))]
          (say-cut-off! id (or old-release old) new-core
                        (cond-> {:failed   (when (seq @failed) (str "putting it back failed: " (str/join "; " @failed)))
                                 :unserved unserved}
                          went-on (assoc :went-on went-on)
                          third   (assoc :neither true)))
          (if (seq @failed)
            {:failed (str "could not put back " (str/join "; " @failed))}
            (cond-> {:recovered (vec (if new-core (remove #{:core} aside-roles) aside-roles))}
              new-core (assoc :core new-core)
              unserved (assoc :unserved unserved)))))
      (do (doseq [r roles] (try (drop-stale-prev! call r (get ns r)) (catch Exception _ nil)))
          (cond-> {:none true} third (assoc :core (:release third)))))))

(def ^:private gate-serve-ms
  "How long a new gate has to say it serves before it is put back."
  60000)

(defn- gate-serves?
  "Whether container `n` — a gate, or the signer — runs and has said it serves (`says`: the first
   line of `tasks.nido-container/gate`, or of resources/runtime/nido-signer) within `gate-serve-ms`."
  [call n says]
  (let [end (+ (System/currentTimeMillis) gate-serve-ms)]
    (loop []
      ;; one look that could not be read ends nothing: it is asked again until the end
      (let [i (try (inspect call n) (catch clojure.lang.ExceptionInfo _ ::unread))
            said? (and (not= ::unread i) (running? i)
                       (str/includes? (str (:out (call [(cli) "logs" n] {:timeout-ms call-ms}))) says))]
        (cond said? true
              (or (nil? i) (> (System/currentTimeMillis) end)) false
              :else (do (Thread/sleep 1000) (recur)))))))

(defn- replace-gate!
  "Replace container `n` — a gate, or the signer — with one `argv` starts on `image`, through the runtime's own socket:
   the one running renamed to its -prev name — still serving what it was serving — the new one run
   under the name, kept once it says it serves (`says`, `gate-serves?`) and the -prev then removed; else the new one
   removed and the -prev renamed back, never stopped. A -prev a cut-off replacement left is removed
   where a gate runs under the name, else put back first. Answers :replaced or :current (it runs
   `image` already), or throws why it was put back."
  [call n argv image says]
  (let [prev (prev-name n)]
    (when (inspect call prev)
      (if (inspect call n)
        (must! call [(cli) "rm" "-f" prev])
        (do (must! call [(cli) "rename" prev n]) (must! call [(cli) "start" n]))))
    (let [cur (inspect call n)]
      (if (and (running? cur) (= image (get cur "Image")))
        :current
        (do (when cur (must! call [(cli) "rename" n prev]))
            (let [res (call argv {:timeout-ms call-ms})]
              (if (and (ok? res) (gate-serves? call n says))
                (do (call [(cli) "stop" "-t" "5" prev] {:timeout-ms call-ms})
                    (call [(cli) "rm" "-f" prev] {:timeout-ms call-ms})
                    :replaced)
                (let [tail (logs-tail call n)]
                  (call [(cli) "rm" "-f" n] {:timeout-ms call-ms})
                  (when cur
                    (must! call [(cli) "rename" prev n])
                    (when-not (running? cur) (must! call [(cli) "start" n])))
                  (throw (ex-info (str (if (ok? res) (str "it did not serve within " (quot gate-serve-ms 1000) "s") (why "starting it" res))
                                       (when (seq tail) (str " — its log: " tail)))
                                  {}))))))))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string] :map]}
  replace-gates!
  "Replace clutch `clutch`'s CI gate, its gate and its signer with ones on release image `image` (pinned),
   through the runtime's own socket — what the person runs from the runtime's host, the one place a
   gate's or the signer's code comes from (`tasks.nido-container/gates-replace`) — each as
   `replace-gate!` does: neither is ever down, what it was serving is dropped only once its successor serves, and nothing else of
   the clutch — no Job, no session — is touched. Its settings are the running core's labels. Answers
   {:ci-gate what :gate what :signer what}, each :replaced, :current or \"kept: <why>\"."
  [call clutch image]
  (let [ns (names clutch)
        st (try (settings-of (inspect call (:core ns))) (catch Exception _ nil))]
    (if-not st
      (zipmap [:ci-gate :gate :signer] (repeat "kept: no core of the clutch carries its settings"))
      (let [st (assoc st :image image)]
        (into {} (for [[role argv says] [[:ci-gate (ci-gate-argv st) "nido gate:"] [:gate (gate-argv st) "nido gate:"]
                                            [:signer (signer-argv st) "nido signer: serving"]]]
                   [role (try (replace-gate! call (get ns role) argv image says)
                              (catch Exception e (str "kept: " (ex-message e))))]))))))

(declare dashboard-release)

(def ^:private fold-values-file
  "Where a release image says what its core folds: each fact family with the values of the
   attribute it is told apart by (resources/nido/core/fold-values.edn, held to
   `nido.core.fold` by its test)."
  (str release-src "/resources/nido/core/fold-values.edn"))

(def ^{:malli/schema :string} outside-dashboard-file
  "Where a release image says what of it the dashboard shares with the core: every namespace outside the
   Surface band to a digest of its source, and a digest of the pinned dependencies, written as the image
   is built (`tasks.nido-container/record-outside-dashboard!`)."
  (str release-src "/outside-dashboard.edn"))

(defn- said-in
  "The map release image `image` holds in `file`, read through `call` in a
   container of it on no network; nil where it says nothing readable."
  [call clutch image file]
  (let [r (call [(cli) "run" "--rm" "--name" (short-name clutch "read") "--network" "none" "--memory" "256m" "--label" (str "nido.clutch=" clutch)
                 "--entrypoint" "cat" image file]
                {:timeout-ms call-ms})
        v (when (ok? r) (try (clojure.edn/read-string (str (:out r))) (catch Exception _ nil)))]
    (when (map? v) v)))

(defn- folds-of
  "What release image `image` says its core folds (`fold-values-file`), or nil."
  [call clutch image]
  (said-in call clutch image fold-values-file))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:maybe :string]]}
  outside-difference
  "What of the release that says `new` (`outside-dashboard-file`) is another than of the one the core
   runs, which says `old` — a dashboard of it could expect rows that core does not serve — or nil where
   both are one tree outside the dashboard. Where either says nothing, that is named. Pure."
  [old new]
  (if-not (and (:sources old) (:sources new) (:pins old) (:pins new))
    "one of the two does not say what it holds there"
    (let [differ (sort-by str (filter #(not= (get-in old [:sources %]) (get-in new [:sources %]))
                                      (distinct (concat (keys (:sources old)) (keys (:sources new))))))]
      (cond (seq differ) (str (first differ) (when (next differ) (str " and " (dec (count differ)) " more")))
            (not= (:pins old) (:pins new)) "a pinned dependency"))))

(def ^:private store-format
  "The key a release says its core's store format under, beside what it folds (`fold-values-file`):
   {:writes the format it writes, :reads the newest one it reads} (`nido.core.store/format-version`,
   `reads-format`, held to them by a test)."
  :nido.core.store/format)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:maybe :string]]}
  store-format-refusal
  "Why no upgrade from a release that says `old` of itself to one that says `new` may begin: the new one's
   core writes its store in a format the old one's does not read, and nothing converts a store back, so
   the old release could not be started again. nil where it may, or where either says no format, which
   `unfoldable` names. Pure."
  [old new]
  (let [writes (get-in new [store-format :writes]) reads (get-in old [store-format :reads])]
    (when (and (int? writes) (int? reads) (> writes reads))
      (str "it writes store format " writes ", the running release reads none past " reads
           ", and no store is converted back to it"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:maybe :map]] [:maybe :string]]}
  unfoldable
  "What a core that folds `new` may write that one that folds `old` cannot read, named, or nil: a
   value of a family `old` knows that it has no reading for, which stops it opening its store. A
   family `old` does not know folds to nothing. Where either is not said (nil), or either's store format
   is not, that is named. A value
   `old` reads and lets fall is not seen here: it stops no core, and what it said is lost to one put
   back. Pure."
  [old new]
  (cond
    (not (and old new)) "facts one of the two releases does not say it folds"
    (not (and (int? (get-in new [store-format :writes])) (int? (get-in old [store-format :reads]))))
    "a store whose format one of the two releases does not say"
    :else
    (not-empty
     (str/join ", " (for [[family values] (sort-by key new)
                          :when (and (not= store-format family) (contains? old family))
                          v (sort (remove (set (get old family)) values))]
                      (str (name family) " " (name v)))))))

(defn ^{:malli/schema [:=> [:cat fn? :string [:maybe :string]] [:maybe :string]]}
  dashboard-image
  "The image clutch `clutch`'s dashboard runs, or ran where it is stopped. Where there is none, or it is
   not read, the one a bring-up would start it on: what a dashboard-only move recorded
   (`dashboard-release`), else `core`, the image the core runs."
  [call clutch core]
  (or (try (not-empty (get-in (inspect call (:dashboard (names clutch))) ["Config" "Image"])) (catch Exception _ nil))
      (:image (dashboard-release call))
      core))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  upgrade!
  "Move the clutch this container belongs to onto release image `:image`, keeping today's gates:
   start its core on the same home volume, keep it only once it serves, then replace intake, the
   dashboard and the cli, keeping them only once they serve; on any failure put every container
   back as it was and check that the previous core, intake and the dashboard serve again. Where the new core folds facts the
   running one cannot (`unfoldable`), it is said first, and once the new core has served the previous
   one is never put back over a store it may not open: intake and the dashboard alone are. Options:
     :image         the release to move onto
     :clutch        the clutch, by default this container's (NIDO_CLUTCH)
     :id            the upgrade's id, which its record carries: one cut off is given its verdict
     :serving?      (fn [rev timeout-ms]) whether the core serves, as release `rev`, within the wait
     :others-serve  (fn [since-ms]) nil once intake and the dashboard serve, started at `since-ms`,
                    or why not
     :log           (fn [line]) says each step
     :from          the image the core ran when what this upgrade goes onto was made; where it runs another
                    by now, nothing is stopped
     :from-dashboard  the image the dashboard ran then (`dashboard-image`), held to the same
     :readings      where the release has data its readings go on from: {:stands? (fn []) :why (fn [tag])
                    :forget! (fn [])}. Not standing, nothing is stopped; :why, asked once the core
                    serves and before anything else is replaced, answers why its core does not go on
                    from that data, or nil; :forget! deletes the data a release could not go on from
     :before-cli    (fn [verdict]) told {:live tag} once it is decided, before the cli — where the
                    person's verb follows the upgrade — is replaced last
   A release whose core does not go on from its data is put back like one that does not serve, but where
   the previous core may not be: then it stays, and the board shows no rows until it has made them. The
   previous release is started again whether or not its own data still stands. Where its core, put back,
   does not serve, the new release's core, which may have written what it cannot read, is started once
   more and stays where it serves (`serve-again!`).
   Answers {:live tag :cli what-became-of-it}, {:refused why} where nothing was stopped (with
   `:unprepared?` where the data is what is missing, `:put-back?` where one cut off was put back first,
   which stops and starts containers, and `:again?` where what refused it says nothing of the release and may be gone at the next try), {:restored
   tag :why} where the previous release serves again, {:mixed tag :others tag :why} where the core
   stays on the new release and intake and the dashboard are back on theirs, or {:unrestored tag
   :why} — a core that did not serve said with the last lines of its log. Job containers are never touched, and neither are the gates: their
   code never comes from inside the clutch, and only the person replaces them, from the runtime's host (`replace-gates!`)."
  [call {:keys [image serving? others-serve log before-cli from from-dashboard readings] :as opts}]
  (let [clutch  (or (:clutch opts) (System/getenv "NIDO_CLUTCH"))
        ns      (names (str clutch))
        ;; one cut off is recovered before anything of this upgrade's own is looked for
        cut-off (read-aside)
        core-i  (when-not cut-off (try (inspect call (:core ns)) (catch Exception e {::failed (ex-message e)})))
        old     (settings-of core-i)
        ;; the image must be there before anything is stopped, and is run by its content from here
        ;; on: a retag of its tag meanwhile changes nothing this upgrade starts
        pinned  (when-not cut-off (try (pin-image call image) (catch Exception _ nil)))
        ;; which of the two runs another image than when what this goes onto was made
        moved   (when old
                  (cond-> []
                    (and from (not= from (:image old))) (conj "the core")
                    (and from-dashboard (not= from-dashboard (dashboard-image call clutch (:image old)))) (conj "the dashboard")))]
    (cond
      (::failed core-i) {:again? true :refused (str "the running core could not be read: " (::failed core-i))}
      ;; this upgrader holds the clutch's upgrade (its container's name): it puts back what one cut
      ;; off left, rather than leave it to the next five-minute look of the core or intake
      cut-off      (let [was   (aside-words cut-off)
                         rec   (try (recover! call (assoc (select-keys opts [:serving? :others-serve]) :clutch clutch :log log))
                                    (catch Exception e {:failed (ex-message e)}))]
                     {:again? true :put-back? true
                      :refused (str "an earlier upgrade was cut off with " was "; "
                                    (cond
                                      (:failed rec)   (str "putting it back failed (" (:failed rec) ")")
                                      (:unserved rec) (str "its containers are put back now, but do not all serve: " (:unserved rec))
                                      (:core rec)     (str "it is put back now, but for its core, which stays on " (:core rec)
                                                           ": run the upgrade again")
                                      :else           "it is put back now, so run the upgrade again"))})
      (nil? old) {:refused (str "no core of clutch " clutch " carries the settings an upgrade replaces it with")}
      (nil? pinned) {:refused (str "there is no image " image " to upgrade onto")}
      (seq moved)
      {:again? true :refused (str "another upgrade moved the services meanwhile (" (str/join " and " moved) "); run it again")}
      (and readings (not ((:stands? readings))))
      {:again? true :unprepared? true :refused "the board's data for it does not stand"}
      :else
      (let [folds-old (folds-of call clutch (:image old))
            folds-new (folds-of call clutch pinned)]
       (if-let [why (store-format-refusal folds-old folds-new)]
        {:refused why}
      (let [new-tag  (if (pinned? image) (or (:release opts) (release-of call pinned) (tag-of image)) (tag-of image))
            new      (assoc old :image pinned :release new-tag)
            old-tag  (or (:release old) (tag-of (:image old)))
            set-aside (atom [])
            stopped-at (atom {})
            ids      (atom {})
            beyond   (unfoldable folds-old folds-new)
            dataless (atom nil)
            core-log (fn [] (let [t (logs-tail call (:core ns))] (when (seq t) (str " — its log: " t))))
            ;; what is set aside put back, each tried: :threw and :lost as `try-back!` says them, of all.
            ;; One whose putting back threw stays recorded until `served!`: it may not have been started
            put-all! (fn []
                       (let [did (vec (for [r (reverse @set-aside)]
                                        (assoc (try-back! call (name r) (get ns r) (get @ids r)
                                                          ;; the core's once it is seen to serve, or has given way
                                                          #(when-not (= :core r) (settle-aside! r)))
                                               :role r)))
                             threw (filter :threw did)]
                         {:threw   (not-empty (str/join "; " (map :threw threw)))
                          :lost    (not-empty (str/join "; " (keep (fn [{:keys [role lost]}] (when lost (str (name role) " " lost))) did)))
                          :served! (fn []
                                     (when-let [roles (seq (remove #{:core} (map :role threw)))]
                                       (try (apply settle-aside! roles)
                                            (catch Exception e (log (str "that they are back was not recorded: " (ex-message e)))))))}))
            restore! (fn [why]
                       (log (str "putting back " old-tag ": " why))
                       (let [{:keys [threw lost served!]} (put-all!)
                             why (cond-> why threw (str "; " threw))]
                         ;; its core is gone, and what it could not go on from is no other's
                         (when @dataless
                           (try ((:forget! readings))
                                (catch Exception e (log (str "the board's data it could not go on from was not deleted: " (ex-message e))))))
                         (when-not lost
                           (log (str old-tag "'s containers are back; waiting for the core, intake and the dashboard to serve")))
                         (let [{:keys [unserved went-on]}
                               (if lost
                                 {:unserved (str lost ", so whether the others serve was not asked — " (put-right ns))}
                                 (serve-again! call ns (assoc opts :clutch clutch) old-tag
                                               (when (and (some #{:core} @set-aside) (not= pinned (:image old)))
                                                 {:settings old :id (:id opts) :old {:image (:image old) :release old-tag}
                                                  :new {:image pinned :release new-tag}})))]
                           (when-not unserved (served!))
                           (cond
                             went-on  {:mixed new-tag :others old-tag :why (cond-> (str why "; " went-on) unserved (str "; " unserved))}
                             unserved {:unrestored old-tag :why (str why "; " unserved)}
                             :else    {:restored old-tag :why why}))))
            ;; the core stays: what was set aside besides it is put back on the release it ran
            keep-core! (fn [why]
                         (log (str "keeping the core on " new-tag " and putting intake and the dashboard back: " why))
                         (let [{:keys [threw lost served!]} (put-all!)]
                           (record-kept-core! call {:image pinned :release new-tag} {:image (:image old) :release old-tag})
                           (apply settle-upgrade! (:roles (read-aside)))
                           (let [still (or lost
                                           (try (others-serve (System/currentTimeMillis))
                                                (catch Exception e (str "whether they serve could not be read: " (or (ex-message e) (class e))))))]
                             (when-not still (served!))
                             {:mixed new-tag :others old-tag
                              :why (cond-> why threw (str "; " threw) still (str "; and on " old-tag " again, " still))})))
            replace! (fn [r]
                       ;; a -prev an upgrade decided and was cut off before removing: removed; any
                       ;; other is an older upgrade's, never put back over this one
                       (drop-stale-prev! call r (get ns r))
                       (when (inspect call (prev-name (get ns r)))
                         (throw (ex-info (str (prev-name (get ns r)) " is kept from an earlier upgrade; remove it or put it back first") {})))
                       ;; what it is known by where putting it back throws
                       (swap! ids assoc r (get (inspect call (get ns r)) "Id"))
                       ;; recorded as set aside before its stop: a failure from here on puts it back
                       (swap! set-aside conj r)
                       ;; each role recorded as what it ran: the dashboard, where a dashboard-only
                       ;; move left it on a release of its own, as that one, not the core's
                       (let [own (when (= :dashboard r) (dashboard-release call))]
                         (set-aside! call r (get ns r) (or (:image own) (:image old)) pinned
                                     (or (:release own) old-tag) (:id opts) new-tag))
                       (swap! stopped-at assoc r (System/currentTimeMillis))
                       (must! call (role-argv new r)))]
        (log (str "upgrading clutch " clutch " from " old-tag " to " new-tag))
        (when beyond
          (log (str "release " new-tag " may write what " old-tag "'s core cannot read (" beyond
                    "): once its core has served, " old-tag "'s is not put back")))
        (let [core-why (try (replace! :core)
                            (log "core started; waiting for it to serve")
                            (if-not (serving? new-tag core-serve-ms)
                              (str "release " new-tag " did not serve within " (quot core-serve-ms 1000) "s" (core-log))
                              (when-let [why (when readings
                                               (try ((:why readings) new-tag)
                                                    (catch Exception e (str "whether release " new-tag " has the board's data could not be read: "
                                                                            (ex-message e)))))]
                                (if beyond
                                  (do (log (str why "; " old-tag "'s core may not be put back, so " new-tag
                                                " goes on, and the board shows no rows until it has made them"))
                                      nil)
                                  (reset! dataless why))))
                            (catch Exception e (str "starting the new core failed: " (ex-message e))))]
          (if core-why
            (restore! core-why)
            (let [_ (when beyond
                      ;; it has served, so the store may hold what the previous core cannot open:
                      ;; from here on nothing, a recovery included, puts that one back
                      (keep-core-aside! {:image pinned :release new-tag})
                      (swap! set-aside #(vec (remove #{:core} %)))
                      (call [(cli) "rm" "-f" (prev-name (:core ns))] {:timeout-ms call-ms}))
                  others-why (try (doseq [r [:intake :dashboard]]
                                    (log (str "replacing " (name r)))
                                    (replace! r))
                                  ;; since the old intake stopped: a heartbeat it wrote before then
                                  ;; is not the new one's
                                  (others-serve (get @stopped-at :intake))
                                  (catch Exception e (str "replacing the others failed: " (ex-message e))))]
              (if others-why
                ((if beyond keep-core! restore!) (str "release " new-tag " served, but " others-why))
                (do (write-releases! {:current pinned :previous (:image old)})
                    (settle-upgrade!)
                    (doseq [r @set-aside]
                      ;; decided: every role is settled, in one write, before what the record names
                      ;; is removed, so a cut here leaves a stale -prev (`drop-stale-prev!`), never a
                      ;; record whose recovery would put some roles back on the previous release
                      (call [(cli) "rm" "-f" (prev-name (get ns r))] {:timeout-ms call-ms}))
                    ;; Decided. The gates are not the upgrade's: they are replaced from the
                    ;; runtime's host alone (`replace-gates!`, `nido:runtime:gates:replace`).
                    ;; The person's verb, following the upgrade from the cli, reads the verdict
                    ;; before the cli is replaced under it.
                    (when before-cli (before-cli {:live new-tag}))
                    (let [n (:cli ns)]
                      (log "replacing cli")
                      (try (set-aside! call :cli n (:image old) pinned old-tag (:id opts))
                           (must! call (role-argv new :cli))
                           (settle-aside! :cli)
                           (call [(cli) "rm" "-f" (prev-name n)] {:timeout-ms call-ms})
                           {:live new-tag :cli "replaced"}
                           (catch Exception e
                             {:live new-tag
                              :cli (try (put-back! call n) (settle-aside! :cli)
                                        (str "the previous cli was kept: " (ex-message e))
                                        (catch Exception e2 (str "it was not replaced (" (ex-message e) "), and the previous one"
                                                                 " could not be put back: " (ex-message e2)
                                                                 " — the core's next look puts it back")))}))))))))))))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe [:map [:image :string] [:release [:maybe :string]]]]]}
  dashboard-release
  "The release a dashboard-only upgrade moved the clutch's dashboard alone onto, as the releases
   record names it (`releases-file`) — {:image sha256:<id> :release tag} — or nil where the
   dashboard runs the core's release: none recorded since the last whole-clutch upgrade, or the
   runtime says it no longer holds its image. One that could not be read stands as recorded, so no
   failed look starts, or records, the dashboard on another release."
  [call]
  (let [{:keys [dashboard dashboard-release]} (read-releases)]
    (when (and (pinned? (str dashboard))
               (not (no-image? (try (call [(cli) "image" "inspect" "-f" "{{.Id}}" dashboard] {:timeout-ms 60000})
                                    (catch Exception _ nil)))))
      {:image dashboard :release dashboard-release})))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  upgrade-dashboard!
  "Move the clutch's dashboard ALONE onto release image `:image` — what a Surface-only landing and
   `nido core:upgrade :only dashboard` do: the core, intake and the cli keep running, on their
   release, and nothing of theirs is stopped. Refused, nothing moved, where the image is another tree
   outside the dashboard than the core's (`outside-difference`), whoever says otherwise. The dashboard is set aside as an upgrade sets aside
   any role (`set-aside!`: recorded on the control volume before it is stopped, so one cut off is
   put back by the same recovery, `recover!`), started on the new release from the running core's
   settings, and kept only once it serves; otherwise the one set aside is put back and must serve
   again. Options:
     :image             the release to move the dashboard onto
     :clutch            the clutch, by default this container's (NIDO_CLUTCH)
     :id                the upgrade's id, which its record carries
     :dashboard-serves  (fn [since-ms]) nil once the dashboard, started at `since-ms`, serves, or why
     :log               (fn [line]) says each step
   Answers {:live tag :only :dashboard :core core-tag}, {:refused why} where nothing was stopped, with
   :wider? where that is for the tree: the same landing is to be put on the whole clutch, or not at all,
   {:restored tag :why} where the previous dashboard serves again, or {:unrestored tag :why}. A
   decided move records the dashboard's release (`releases-file` :dashboard), which `up!` starts a
   missing dashboard on and the next whole-clutch upgrade drops."
  [call {:keys [image dashboard-serves log] :as opts}]
  (let [clutch  (or (:clutch opts) (System/getenv "NIDO_CLUTCH"))
        ns      (names (str clutch))
        n       (:dashboard ns)
        core-i  (try (inspect call (:core ns)) (catch Exception e {::failed (ex-message e)}))
        dash-i  (try (inspect call n) (catch Exception e {::failed (ex-message e)}))
        old     (settings-of core-i)
        pinned  (try (pin-image call image) (catch Exception _ nil))]
    (cond
      (::failed core-i) {:again? true :refused (str "the running core could not be read: " (::failed core-i))}
      (::failed dash-i) {:again? true :refused (str "the running dashboard could not be read: " (::failed dash-i))}
      (read-aside) {:again? true
                    :refused (str "an earlier upgrade was cut off with " (aside-words (read-aside))
                                  "; put it back first (nido core:upgrade puts it back)")}
      (nil? old) {:refused (str "no core of clutch " clutch " carries the settings the dashboard is started with")}
      (nil? dash-i) {:refused (str "clutch " clutch " runs no dashboard to move (nido runtime:up starts one)")}
      (nil? pinned) {:refused (str "there is no image " image " to move the dashboard onto")}
      :else
      (if-let [what (outside-difference (said-in call clutch (:image old) outside-dashboard-file)
                                        (said-in call clutch pinned outside-dashboard-file))]
       {:wider? true
        :refused (str "release " (or (:release opts) (release-of call pinned) (tag-of image)) " differs from the running core ("
                      (or (:release old) (tag-of (str (:image old)))) ") outside the dashboard: " what
                      ". Upgrade all three with nido core:upgrade")}
      (let [new-tag  (or (:release opts) (release-of call pinned) (tag-of image))
            dash-old (get-in dash-i ["Config" "Image"])
            old-tag  (or (not-empty (get-in dash-i ["Config" "Labels" "nido.release"])) (tag-of (str dash-old)))
            core-tag (or (:release old) (tag-of (str (:image old))))
            since    (atom (System/currentTimeMillis))
            restore! (fn [why]
                       (log (str "putting the dashboard back on " old-tag ": " why))
                       (let [{:keys [threw lost]} (try-back! call "the dashboard" n (get dash-i "Id") #(settle-aside! :dashboard))
                             a     (or lost (asked-of #(dashboard-serves (System/currentTimeMillis)) "it serves"))
                             again (if (map? a) (str "could not be asked: " (:unread a)) a)
                             why   (cond-> why threw (str "; " threw))]
                         (if again
                           {:unrestored old-tag :why (str why "; the previous dashboard " again)}
                           (do (when threw (try (settle-aside! :dashboard)
                                              (catch Exception e (log (str "that it is back was not recorded: " (ex-message e))))))
                               {:restored old-tag :why why}))))]
        (log (str "moving the dashboard of clutch " clutch " alone from " old-tag " to " new-tag
                  " · the core and intake keep running " core-tag))
        (let [why (try (drop-stale-prev! call :dashboard n)
                       (when (inspect call (prev-name n))
                         (throw (ex-info (str (prev-name n) " is kept from an earlier upgrade; remove it or put it back first") {})))
                       (set-aside! call :dashboard n dash-old pinned old-tag (:id opts))
                       (reset! since (System/currentTimeMillis))
                       (must! call (role-argv (assoc old :image pinned :release new-tag) :dashboard))
                       (log "dashboard started; waiting for it to serve")
                       (dashboard-serves @since)
                       (catch Exception e (str "starting the new dashboard failed: " (ex-message e))))]
          (if why
            (restore! (str "release " new-tag " did not serve on the dashboard: " why))
            (do (write-releases! (assoc (or (read-releases) {}) :dashboard pinned :dashboard-release new-tag))
                (settle-aside! :dashboard)
                (call [(cli) "rm" "-f" (prev-name n)] {:timeout-ms call-ms})
                {:live new-tag :only :dashboard :core core-tag}))))))))

(defn- free-name!
  "Remove the container read as `held`, which has ended or is ending, and wait up to ten seconds for its
   name `n` to be free of it. It is removed by its id: under the name another asker may have started its own
   since `held` was read. Unless `force?`, one that runs by now is left running."
  [call n held & [force?]]
  (let [id (get held "Id")]
    (call (cond-> [(cli) "rm"] force? (conj "-f") true (conj id)) {:timeout-ms call-ms})
    (loop [i 0]
      (when (and (< i 40) (when-let [now (inspect call n)] (and (= id (get now "Id")) (not (running? now)))))
        (Thread/sleep 250)
        (recur (inc i))))))

(defn- unanswered?
  "Whether `res`, of a container that was to start, leaves it open whether it does: the runtime gave no
   answer, by deadline, a lost connection or the gate's word that it did not. A command that never ran, and
   a refusal in the runtime's or the gate's words, do not. Pure."
  [{:keys [timed-out not-started err]}]
  (boolean (and (not not-started)
                (or timed-out (not (re-find #"(?i)daemon: " (str err)))
                    (re-find #"nido gate: the runtime did not answer" (str err))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  start-upgrader!
  "Start the upgrade of the clutch this core belongs to in nido-<c>-upgrade, from the release
   that runs — its settings the running core's labels, its image this process's own — with `opts`
   {:id :image :commit …} (`upgrader-argv`). Answers {:started name} or {:refused why}: one already running is a
   refusal naming it, with :running; a start the runtime did not answer, and of which nothing is seen
   running, is one with :unanswered, since it may still come through."
  [call opts]
  (let [own (own-settings)
        ns  (names (str (:clutch own)))
        runs {:running true :refused (str "an upgrade of clutch " (:clutch own) " runs (" (:upgrade ns) ")")}
        ;; the core's labels — or, where an upgrade cut off left it set aside, its -prev's
        old (try (or (settings-of (inspect call (:core ns))) (settings-of (inspect call (prev-name (:core ns)))))
                 (catch Exception _ nil))
        up  (try (inspect call (:upgrade ns)) (catch Exception _ nil))]
    (cond
      (nil? own) {:refused "this process runs in no clutch of the runtime"}
      ;; the upgrader's container is the upgrade's lock: one runs while it runs
      (and up (running? up)) runs
      (nil? old) {:refused "the running core carries no settings to upgrade it with"}
      :else
      (do
        ;; one left by a runtime that stopped before it removed it holds nothing; one that just
        ;; ended may still be being removed (--rm), so its name is awaited free
        (when up
          (free-name! call (:upgrade ns) up))
        (let [res (call (upgrader-argv (assoc old :image (:image own) :release (:release own)) opts) {:timeout-ms call-ms})
              now (when-not (ok? res) (try (inspect call (:upgrade ns)) (catch Exception _ nil)))]
          (cond
            (ok? res) {:started (:upgrade ns)}
            ;; its own, whose start was not answered: its command line names this upgrade
            (and (running? now) (:id opts) (some #{(str (:id opts))} (get-in now ["Config" "Cmd"]))) {:started (:upgrade ns)}
            ;; the name went to another asker's upgrader since it was looked at
            (or (running? now)
                (and now (not= (get now "Id") (get up "Id")) (re-find #"(?i)already in use" (str (:err res))))) runs
            :else (cond-> {:refused (why "starting the upgrade" res)} (unanswered? res) (assoc :unanswered true))))))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe :string]]}
  core-image
  "The content id of the image the core of the clutch this process belongs to runs, or nil where it is
   not read."
  [call]
  (try (:image (settings-of (inspect call (:core (names (str (System/getenv "NIDO_CLUTCH")))))))
       (catch Exception _ nil)))

(defn- running-settings
  "The settings the running core of the clutch whose container names are `ns` was brought up with, read off
   it or, while an upgrade has it set aside, off its -prev; nil where neither is read."
  [call ns]
  (try (or (settings-of (inspect call (:core ns))) (settings-of (inspect call (prev-name (:core ns)))))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat fn? :any] [:or [:map [:running :boolean]] [:map [:refused :string]]]]}
  maker-running
  "Whether the maker of upgrade `id` of the clutch this process belongs to runs (`start-maker!`), as the
   runtime answers now: {:running true|false}, or {:refused why} where that is not known."
  [call id]
  (if-not (and (string? id) (re-matches upgrade-id id))
    {:refused (str "an upgrade's id is one plain name: " (pr-str id))}
    (try {:running (boolean (some-> (inspect call (making-name (System/getenv "NIDO_CLUTCH") "make" id)) running?))}
         (catch Exception e {:refused (or (ex-message e) (str (class e)))}))))

(defn- end-orphaned-makings!
  "End, by its id, every container of clutch `clutch` that still makes what readings go on from
   (`data-argv`) and whose maker runs no longer: nobody waits for it, no lease holds its memory, and it
   keeps the next making from the store. One whose maker runs is left alone. Nil, or why that is not done."
  [call clutch]
  (let [pre (making-name clutch "data" "")
        res (call [(cli) "ps" "-a" "--no-trunc" "--filter" (str "label=nido.clutch=" clutch) "--filter" "label=nido.role=data"
                   "--format" "{{.ID}} {{.Names}}"] {:timeout-ms call-ms})]
    (if-not (ok? res)
      (why "listing what still makes the board's data" res)
      (some (fn [line]
              (let [[cid n] (str/split (str/trim line) #" ")]
                (when (str/starts-with? (str n) pre)
                  (let [{:keys [running refused]} (maker-running call (subs n (count pre)))]
                    (cond
                      refused (str "whether the maker of " n " runs is not known: " refused)
                      (not running)
                      (let [r (call [(cli) "rm" "-f" cid] {:timeout-ms call-ms})]
                        (when-not (or (ok? r) (re-find #"(?i)no such container" (str (:err r)))) (why (str "ending " n ", whose maker is gone") r))))))))
            (str/split-lines (str (:out res)))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  start-maker!
  "Start the making of what an upgrade of the clutch this process belongs to goes onto — the release's
   image, and the data its readings go on from — in a container of its own, nido-<c>-make-<id>, from the
   release that runs, with `opts` {:id :image :commit :landed :prepare} (`upgrader-argv`): beside the
   services and any upgrade, and past this process's end, so a core that starts again meanwhile ends no
   making. One of the same upgrade that ended is out of its way first, and what a maker that was killed left
   running (`end-orphaned-makings!`). With :prepare it stops there; else it starts the upgrader once the data stands
   (`tasks.nido-container/upgrade-run`). Answers {:started name} or {:refused why}."
  [call {:keys [id] :as opts}]
  (let [own (own-settings)
        old (running-settings call (names (str (:clutch own))))]
    (cond
      (nil? own) {:refused "this process runs in no clutch of the runtime"}
      (nil? old) {:refused "the running core carries no settings to upgrade it with"}
      :else
      (let [n (making-name (:clutch own) "make" id)]
        (when-let [held (try (inspect call n) (catch Exception _ nil))] (free-name! call n held true))
        (if-let [left (end-orphaned-makings! call (str (:clutch own)))]
          {:refused left}
          (let [res (call (upgrader-argv (assoc old :image (:image own) :release (:release own)) (assoc opts :make true))
                          {:timeout-ms call-ms})]
            (if (ok? res) {:started n} {:refused (why "starting its making" res)})))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  start-upgrade!
  "Start the upgrade request `arg` asks for (`upgrade-refusal`'s): the maker of what it goes onto, which
   starts the upgrader after it (`start-maker!`), or the upgrader at once (`start-upgrader!`) where there
   is nothing to make first: a recovery, the dashboard alone, or one asked to go without its data."
  [call {:keys [recover only without-data] :as arg}]
  (if (or recover only without-data) (start-upgrader! call arg) (start-maker! call arg)))

(defn ^{:malli/schema [:=> [:cat fn? :map :string [:sequential :string] :map] :map]}
  run-data!
  "Run `argv` for upgrade `id` in a container of the release image clutch `settings` names, within
   `timeout-ms` (`data-argv`), and answer as the bounded call `call` does: {:not-started true :message
   why} where the runtime started none. One an earlier run of the same name left is out of its way first,
   and one still running past its time is removed."
  [call settings id argv {:keys [timeout-ms]}]
  (let [n    (making-name (:clutch settings) "data" id)
        drop! #(call [(cli) "rm" "-f" n] {:timeout-ms call-ms})]
    (when (try (inspect call n) (catch Exception _ nil)) (drop!))
    (let [res (call (data-argv settings id argv (+ timeout-ms 30000)) {:timeout-ms timeout-ms})]
      (when (:timed-out res) (drop!))
      ;; 125 is the runtime's own: it made no container
      (if (= 125 (:exit res)) {:not-started true :message (why "starting it" res)} res))))

(defn ^{:malli/schema [:=> [:cat fn? :map :string [:sequential :string] :map] :map]}
  run-release!
  "`run-data!` of `argv` for upgrade `id` in a container of release image `image` (its content id, its
   release name `release`), of the clutch this process belongs to, with its core's settings
   (`running-settings`)."
  [call {:keys [image release]} id argv opts]
  (let [own (own-settings)
        old (when own (running-settings call (names (str (:clutch own)))))]
    (if-not old
      {:not-started true :message "the running core carries no settings to run it with"}
      (run-data! call (assoc old :image image :release release) id argv opts))))

(defn ^{:malli/schema [:=> [:cat fn?] :boolean]}
  upgrading?
  "Whether an upgrade of the clutch this process belongs to is under way: its upgrader's container
   runs. Read from the runtime, never from a record, so one that died under way is not taken for one
   that runs; what it left set aside is put back on its own (`recover-if-cut-off!`)."
  [call]
  (boolean (some-> (try (inspect call (:upgrade (names (str (System/getenv "NIDO_CLUTCH"))))) (catch Exception _ nil))
                   running?)))

(def ^:private recovery-tries
  "How many recoveries the core starts of one upgrade cut off, before it leaves it to the person."
  5)

(def ^:private look-every-ms
  "How often a cut-off upgrade is looked for, and the least time between two recoveries of one: a
   core that ends and starts over and over looks at every start."
  300000)

(defn- now-ms [] (System/currentTimeMillis))

(defn- recoveries-file
  "Where the core counts the recoveries it started of the upgrade recorded set aside: {:of the
   upgrade :tries :at :id, and :over why once it starts no more}. A file of its own, never the
   record: written there, a count made as an upgrade settled its record would bring it back."
  []
  (str (.getParent (java.io.File. (str (aside-file)))) "/recoveries.edn"))

(defn- aside-of [m] [(:id m) (:old m) (:new m)])

(defn- recoveries-of
  "The recoveries counted of the upgrade record `m` names; none where they are another's."
  [m]
  (let [r (read-edn (recoveries-file))]
    (if (= (aside-of m) (:of r)) r {:of (aside-of m) :tries 0})))

(defn- recovery-said
  "Why recovery `id` left something set aside, as its log ends (`tasks.nido-container/upgrade-run`)."
  [id]
  (let [f    (str (System/getenv "NIDO_HOME") "/core/upgrades/" id ".log")
        last (try (clojure.edn/read-string (last (str/split-lines (slurp f)))) (catch Exception _ nil))]
    (or (when (map? last) (or (:failed last) (:unserved last)))
        (str "it ended without saying why; read " f))))

(defn- way-back-words
  "What a person does on the runtime's host where the core does not serve and upgrade record `m` still
   stands. Removing the core is named only where intake then puts the old one back
   (`restore-cut-off-core!`): the record holds the core, and its -prev container was read to be there.
   Anywhere else it would leave the clutch with no core: there a stopped or missing core is brought
   up, and one that runs, which bringing the clutch up leaves as it is, is restarted."
  [call m]
  (let [core (:core (names (str (System/getenv "NIDO_CLUTCH"))))
        prev (prev-name core)
        up   (str "bb nido:runtime:up, or docker restart " core " where it runs; ")
        kept (when (some #{:core} (:roles m))
               (try (if (inspect call prev) :there :gone) (catch Exception _ :unread)))]
    (case kept
      :there  (str "docker rm -f " core ", and intake puts the old core, kept as " prev ", back")
      :unread (str up "whether the old core is kept as " prev " could not be read, so do not remove " core)
      (str up "no old core is kept for intake to put back, so do not remove " core))))

(defn ^{:malli/schema [:=> [:cat] [:maybe [:map [:id :string] [:words :string]]]]}
  recovery-given-up
  "The upgrade cut off that the core tried to put back as often as it may (`recovery-tries`), and
   whose record still stands: {:id its upgrade's, :words what stayed set aside and the last reason},
   or nil. Read off the control volume, which the dashboard and intake mount too."
  []
  (when-let [m (read-aside)]
    (when-let [why (:over (recoveries-of m))]
      {:id    (str (or (:id m) (:old m)))
       :words (str (aside-words m) ", and " recovery-tries " recoveries failed: " why)})))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe :map]]}
  recover-if-cut-off!
  "Where an upgrade of the clutch this process belongs to was cut off — something is recorded set
   aside (`aside-file`) and no upgrade runs — start a recovery in the upgrader's container
   (`recover!`), which survives the containers it replaces. nil where nothing was cut off. What the
   core runs: only it and the upgrader start an upgrader (`nido.platform.docker-gate/role-refusals`).

   The first is started at once, a later one no sooner than `look-every-ms` after the last, and at
   most `recovery-tries` of one upgrade, however often the core starts; then it answers {:over why}
   once and starts none (`recovery-given-up`)."
  [call]
  ;; the record read again once no upgrader runs: one that ended well settled it before it went
  (when (and (read-aside) (not (upgrading? call)))
    (when-let [m (read-aside)]
      (let [{:keys [tries at id over] :as was} (recoveries-of m)
            now  (now-ms)
            say! (fn [& words] (binding [*out* *err*] (println (apply str "nido upgrade recovery - " words)) (flush)))]
        (cond
          over nil
          (and at (< now (+ at look-every-ms))) nil
          (>= tries recovery-tries)
          (let [why (recovery-said id)]
            (write-whole! (recoveries-file) (assoc was :over why))
            (say! "given up after " tries " recoveries: " why
                  " - run nido core:upgrade, which tries again; where the core does not serve, on the runtime's host: "
                  (way-back-words call m))
            {:over why})
          :else
          (let [id (str "recover-" (subs (str/replace (str (random-uuid)) "-" "") 0 12))
                ;; counted before it starts: this core may be the first thing it removes
                _  (write-whole! (recoveries-file) (assoc was :tries (inc tries) :at now :id id))
                r  (start-upgrader! call {:id id :recover true})]
            (cond
              (:started r) (say! "an upgrade was cut off with " (aside-words m) "; recovery " (inc tries) " of " recovery-tries
                                 " started, " id)
              ;; it may still come through: counted, as one that ran
              (:unanswered r) (say! "whether recovery " (inc tries) " of " recovery-tries " started is not known, " id ": " (:refused r))
              :else (do (write-whole! (recoveries-file) was)
                        (say! "a recovery did not start: " (:refused r))))
            r))))))

(defn- start-refused?
  "Whether `e`, thrown starting a container, says that the runtime refused to: its own words, not a
   deadline or a lost connection, after which that start may still come through."
  [e]
  (let [{:keys [timed-out not-started err]} (:res (ex-data e))]
    (boolean (and (not timed-out) (not not-started)
                  (re-find #"(?i)daemon: (?!nido gate:)" (str err))))))

(defn ^{:malli/schema [:=> [:cat fn? [:? [:maybe :string]]] [:maybe :keyword]]}
  restore-cut-off-core!
  "Where an upgrade cut off left the clutch's core set aside — recorded so (`aside-file`) — and none
   runs, have one run: kept under its -prev name with no core under its own, it is renamed back and
   started; stopped under its own name, cut off before the rename, it is started. Where the one under its
   own name is the new release's, made and refused by the runtime as it starts (`start-refused?`), the one kept is started under its -prev name:
   intake may remove no core, so none can take the name, and the old core as it starts finds the record and
   have the recovery put it in its place. After a start that was not answered nothing else is started: it may
   come through yet. A core of neither of the upgrade's releases is left alone. Not while an upgrade runs,
   which is replacing it, and never a core no upgrade recorded, which a person stopped. What intake runs, which may start no upgrader: the core,
   serving again, recovers what the record names (`recover-if-cut-off!`) and gives the upgrade its
   verdict, so the record stays — of the core alone too: starting it is not seeing it serve. Answers
   :restored, or nil where there was nothing of the core's to put back. `clutch` is this
   container's (NIDO_CLUTCH) unless named."
  [call & [clutch]]
  (let [ns (names (str (or clutch (System/getenv "NIDO_CLUTCH"))))
        n  (:core ns)]
    (when (and (some #{:core} (:roles (read-aside)))
               (not (some-> (inspect call (:upgrade ns)) running?))
               (not (leave-a-core-of-neither! call ns)))
      (let [core (inspect call n)
            prev (inspect call (prev-name n))]
        (cond
          (or (running? core) (running? prev)) nil
          core (do (try (must! call [(cli) "start" n])
                        (catch Exception e
                          (if (and prev (start-refused? e) (not (running? (inspect call n))))
                            (must! call [(cli) "start" (prev-name n)])
                            (throw e))))
                   :restored)
          prev (do (must! call [(cli) "rename" (prev-name n) n])
                   (must! call [(cli) "start" n])
                   :restored))))))

(defn ^{:malli/schema [:=> [:cat fn? :int [:? :map]] :any]}
  watch-cut-off-upgrades!
  "Look for an upgrade of the clutch cut off `first-ms` after now and every five minutes after, on a
   daemon thread, for as long as this process runs. The core runs it whole (`recover-if-cut-off!`);
   intake, with `opts` {:core-only? true}, only puts back a core one left set aside
   or only stopped (`restore-cut-off-core!`) — an upgrade sets the core aside first, so a cut-off one that left no
   core running is recovered by intake, and the core, serving again, recovers the rest. The cli
   reaches no runtime and runs none."
  [call first-ms & [{:keys [core-only?]}]]
  (doto (Thread. ^Runnable
         (fn []
           (Thread/sleep (long first-ms))
           (loop []
             (try (if core-only? (restore-cut-off-core! call) (recover-if-cut-off! call))
                  (catch Throwable _ nil))
             (Thread/sleep (long look-every-ms))
             (recur))))
    (.setDaemon true)
    (.setName "nido-upgrade-recovery")
    (.start)))

(def ^{:malli/schema :string} origin-store
  "The repository an upgrade fetches nido's main into and builds from: a bare git store on the
   control volume, which no Job or session mounts — never a checkout on the code volume, whose
   store, configuration and remotes every Job and session can write."
  (str ctl-root "/origin.git"))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  origin-url
  "Where nido's main is fetched from: the URL this release's image carries
   (resources/runtime/release.origin, in the image's own copy of the source), never one a checkout, its
   configuration or the projects registry names. nil where the image carries none."
  []
  (some-> (try (slurp (str release-src "/resources/runtime/release.origin")) (catch Exception _ nil))
          str/trim not-empty))

(defn- git-in-store [call args & [ms]]
  (call (into ["git" (str "--git-dir=" origin-store)] args) {:timeout-ms (or ms call-ms)}))

(defn- fetch-mark [k] (str origin-store "/nido-fetch." (name k)))

(defn ^{:malli/schema [:=> [:cat] [:map [:started [:maybe :int]] [:succeeded [:maybe :int]]]]}
  origin-fetched
  "When a fetch of nido's main into `origin-store` last started and last succeeded
   (`fetch-origin!`), in epoch ms — each nil where none is recorded."
  []
  (into {} (for [k [:started :succeeded]]
             [k (some-> (try (slurp (fetch-mark k)) (catch Exception _ nil)) str/trim parse-long)])))

(declare fetch-origin-locked!)

(defonce ^:private store-monitor (Object.))

(defn- with-store-lock
  "Run `f` holding an exclusive lock on the origin store's lock file — beside it, on the control
   volume, so the dashboard's standing fetch and an upgrader's, in two containers, take turns
   rather than one failing on git's ref lock — and answer what it does. Where the lock file cannot
   be made, `f` runs unlocked."
  [f]
  (let [lf (java.io.File. (str origin-store ".lock"))
        ch (try (.mkdirs (.getParentFile lf))
                (java.nio.channels.FileChannel/open
                 (.toPath lf)
                 (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                       java.nio.file.StandardOpenOption/WRITE]))
                (catch Exception _ nil))]
    ;; a file lock is held by a process, not a thread: two fetches of one process take turns on
    ;; the monitor first
    (locking store-monitor
      (if-not ch
        (f)
        ;; closing the channel releases its lock
        (with-open [ch ch]
          (.lock ^java.nio.channels.FileChannel ch)
          (f))))))

(defn ^{:malli/schema [:=> [:cat fn?] [:maybe :string]]}
  fetch-origin!
  "Fetch nido's main and its release tags (`release/*`, as origin holds them, pruned of any origin
   no longer holds) from `origin-url` into `origin-store` (made whole and sealed first where missing,
   `sealed/make-repository!`), through the
   bounded call `call`, one fetch at a time across the clutch's containers (`with-store-lock`),
   recording when it started and, once it succeeded, when (`origin-fetched`): nil, or why not. The
   store can be written for as long as the fetch takes alone (`sealed/repository-unsealed`)."
  [call]
  (with-store-lock (fn [] (fetch-origin-locked! call))))

(defn- fetch-origin-locked!
  [call]
  (let [url (origin-url)
        out #(or (:message %) (when (:timed-out %) "out of time") (last (str/split-lines (str/trim (str (:err %))))))
        mark! #(try (sealed/write-new! (fetch-mark %) (str (System/currentTimeMillis))) (catch Exception _ nil))]
    (cond
      (nil? url) "this release carries no origin to fetch nido's main from (resources/runtime/release.origin)"
      :else
      (let [init (sealed/make-repository! origin-store #(call ["git" "init" "-q" "--bare" %] {:timeout-ms call-ms}))]
        (if (and init (not (ok? init)))
          (str "making " origin-store " failed: " (out init))
          (sealed/repository-unsealed
           origin-store
           (fn []
              (mark! :started)
              ;; a local origin (a rehearsal's) is fetched by its own leave: the guarded call
              ;; refuses every transport to a local path (`nido.platform.vcs-guard`), and this
              ;; store and its URL are nothing a Job writes
              (let [local? (or (str/starts-with? url "/") (str/starts-with? url "file:"))
                    r (git-in-store call (cond->> ["fetch" "-q" "--no-write-fetch-head" "--no-tags" "--force" "--prune" url "+refs/heads/main:refs/heads/main"
                                                   "+refs/tags/release/*:refs/tags/release/*"]
                                           local? (into ["-c" "protocol.file.allow=always"]))
                                    600000)]
                (if (ok? r)
                  (do (mark! :succeeded) nil)
                  (str "fetching main from " url " failed: " (out r)))))))))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string]]
                        [:or [:map [:commit :string]] [:map [:none [:= true]]] [:map [:unread :string]]]]}
  origin-reading
  "What `rev` names in `origin-store` where nido's main, as last fetched, holds it — main itself where
   `rev` is nil: {:commit id}, in full; {:none true} where git answers that main does not hold it; or
   {:unread why} where git gave no such answer, which says nothing of `rev`."
  [call rev]
  (let [ask    (fn [& args] (git-in-store call (vec args)))
        unread (fn [r] {:unread (str "nido's main could not be read (" (why "git in the origin store" r) ")")})
        named  (fn [r] (when (ok? r) (not-empty (str/trim (str (:out r))))))
        main-r (ask "rev-parse" "--verify" "-q" "refs/heads/main^{commit}")
        main   (named main-r)]
    (cond
      (nil? main) (unread main-r)
      (nil? rev)  {:commit main}
      :else
      (let [r (ask "rev-parse" "--verify" "-q" (str rev "^{commit}")) c (named r)]
        (cond
          c (let [in (ask "merge-base" "--is-ancestor" c main)]
              (cond (ok? in) {:commit c} (= 1 (:exit in)) {:none true} :else (unread in)))
          (= 1 (:exit r)) {:none true}
          :else (unread r))))))

(defn ^{:malli/schema [:=> [:cat fn? [:maybe :string]] [:maybe :string]]}
  origin-commit
  "The full commit id `rev` names in `origin-store` where nido's main, as last fetched, holds it —
   main itself where `rev` is nil — else nil, where it could not be read too (`origin-reading`)."
  [call rev]
  (:commit (origin-reading call rev)))

(defn- holds
  "Whether the commit release `release` names itself after holds commit `commit`: true or false as git
   answers in `origin-store`, or nil where that is not known — the release names no commit, or one the
   store does not have, or git gave no answer. A commit the store does not have yet is held by none it has."
  [call commit release]
  (when-let [base (re-find #"^[0-9a-f]{7,64}" (str release))]
    (let [r     (git-in-store call ["merge-base" "--is-ancestor" commit base])
          there #(git-in-store call ["rev-parse" "--verify" "-q" (str % "^{commit}")])]
      (cond (ok? r) true
            (= 1 (:exit r)) false
            (and (ok? (there base)) (= 1 (:exit (there commit)))) false))))

(defn- serving
  "The releases a landing's upgrade moves something off: the dashboard's, and unless `dashboard-only?` the
   one the core runs too (NIDO_RELEASE, or `release`)."
  [call dashboard-only? release]
  (let [core (or release (System/getenv "NIDO_RELEASE"))]
    (cond-> [(or (:release (dashboard-release call)) core)] (not dashboard-only?) (conj core))))

(defn ^{:malli/schema [:=> [:cat fn? :string :boolean [:? [:maybe :string]]] :boolean]}
  landing-served?
  "Whether every release that serves already holds landed commit `commit` (`serving`), each read as the
   commit it was built from. So an upgrade somebody ran themselves pays for a landing as the landing's
   own would. False where one cannot be read: ask `landing-unread` before anything is moved on that."
  [call commit dashboard-only? & [release]]
  (every? true? (map #(holds call commit %) (serving call dashboard-only? release))))

(defn ^{:malli/schema [:=> [:cat fn? :string :boolean [:? [:maybe :string]]] [:maybe :string]]}
  landing-unread
  "Why it is not known whether what serves holds landed commit `commit` (`serving`, `holds`), naming the
   release, or nil where it is: moved onto that commit then, a service could be taken back from a release
   that is past it [landing-upgrade-takes-no-service-back]."
  [call commit dashboard-only? & [release]]
  (when-let [[rel] (seq (filter #(nil? (holds call commit %)) (serving call dashboard-only? release)))]
    (str "whether " (or (some->> (not-empty (str rel)) (str "release ")) "what serves") " holds the landing " (subs commit 0 (min 12 (count commit)))
         " could not be read in the store of nido's main (one built by hand from a commit nido's main does not hold reads so: "
         "`bb nido:core:upgrade` moves what serves onto nido's main)")))

(def ^:private release-tag-re
  "A release tag's name, as `bb nido:release` cuts it: its date and its count within that day."
  #"^release/(\d{4}-\d{2}-\d{2})-(\d+)$")

(defn- release-tag-key
  "The order of release tag `tag`: by date, then n; nil for a name that is no release tag."
  [tag]
  (when-let [[_ date n] (re-matches release-tag-re (str tag))]
    [date (parse-long n)]))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  follows-releases?
  "Whether the clutch `current` names — platform-clutch's `current` answer — follows nido's release
   tags rather than nido's main: every clutch but the mothership and the legacy home, one that did
   not resolve included, so a clutch is never moved onto main by default [follows-main-or-releases].
   Pure."
  [current]
  (let [[tag c] current]
    (not (or (= :legacy tag) (and (= :clutch tag) (true? (:mothership? c)))))))

(defn- tags-read
  "The release tags `origin-store` holds, oldest first, {:tags [tag …]}, or {:unread why}."
  [call]
  (let [r (git-in-store call ["for-each-ref" "--format=%(refname:strip=2)" "refs/tags/release/"])]
    (if (ok? r)
      {:tags (->> (str/split-lines (str (:out r))) (map str/trim) (filter release-tag-key) distinct
                  (sort-by release-tag-key) vec)}
      {:unread (str "nido's release tags could not be read (" (why "git in the origin store" r) ")")})))

(defn ^{:malli/schema [:=> [:cat fn?] [:vector :string]]}
  release-tags
  "The release tags (`release/<yyyy-mm-dd>-<n>`) `origin-store` holds, as last fetched from origin
   (`fetch-origin!`), oldest first: by date, then n."
  [call]
  (:tags (tags-read call) []))

(defn ^{:malli/schema [:=> [:cat fn? :boolean [:? :string]]
                        [:or [:map [:target :string] [:commit :string]] [:map [:refused :string]]]]}
  release-target
  "What a clutch's release follows, read in `origin-store` as last fetched: where `releases?` is
   false (the mothership, `follows-releases?`) nido's main, {:target \"main@origin\" :commit <its
   tip>}; otherwise the newest release tag origin holds — the greatest by date, then n — that names a
   commit nido's main holds (`origin-commit`) and is dated no later than `today` (yyyy-mm-dd, UTC,
   today by default): {:target <tag> :commit <the commit it names>}. A tag dated in the future, or
   naming a commit off main, is passed over rather than followed or let freeze every follower — any
   holder of the clutch's GitHub token can push a release/* name. Never main for a clutch that
   follows releases: with no such tag, {:refused why}; and so where git did not say which tags there are,
   or what one newer than the first it answers for names, since an older one is no answer then."
  [call releases? & [today]]
  (if-not releases?
    (if-let [c (origin-commit call nil)]
      {:target "main@origin" :commit c}
      {:refused (str "nido's main could not be read in " origin-store)})
    (let [today (or today (str (java.time.LocalDate/now java.time.ZoneOffset/UTC)))
          {:keys [tags unread]} (tags-read call)
          dated (remove #(pos? (compare (first (release-tag-key %)) today)) tags)
          hit   (some (fn [t] (let [{:keys [commit unread]} (origin-reading call (str "refs/tags/" t))]
                                (cond commit {:target t :commit commit}
                                      unread {:refused (str "what the release tag " t " names is not known: " unread)})))
                      (reverse dated))]
      (or (when unread {:refused unread})
          hit
          {:refused (cond (empty? tags) "origin holds no release tag (release/<yyyy-mm-dd>-<n>), and this clutch follows releases, never main"
                          (empty? dated) (str "every release tag origin holds is dated after " today ", and this clutch follows releases, never main")
                          :else (str "no release tag origin holds names a commit nido's main holds (newest: " (last tags) "), and this clutch follows releases, never main"))}))))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:maybe :string]]}
  tag-naming
  "The newest release tag in `origin-store` that names commit `commit`, or nil when none does:
   what a release built from that commit records (`nido.core.release/record-release-facts!`)."
  [call commit]
  (let [r (git-in-store call ["tag" "--points-at" commit "-l" "release/*"])]
    (when (ok? r)
      (->> (str/split-lines (str (:out r))) (map str/trim) (filter release-tag-key)
           (sort-by release-tag-key) last))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string] [:maybe [:vector :string]]]}
  changed-paths
  "Every path commit `to` changes against commit `from`, as `origin-store` holds both — a rename's
   source and its target alike (no rename detection) — or nil when git cannot say: what a landing's
   footprint is read over, by the upgrader itself, never from what an asker claims."
  [call from to]
  (let [r (git-in-store call ["diff" "--name-only" "--no-renames" from to])]
    (when (ok? r)
      (->> (str/split-lines (str (:out r))) (map str/trim) (remove str/blank?) distinct vec))))

(defn ^{:malli/schema [:=> [:cat fn? :string :string] [:maybe :string]]}
  export-origin!
  "Write commit `commit`'s tree, as committed in `origin-store`, into directory `dest`: what a
   release is built from and a Surface-only landing reloads, sealed once written
   (`sealed/seal-tree!`). nil, or why not."
  [call commit dest]
  (.mkdirs (java.io.File. (str dest)))
  (let [tar (str dest ".tar")
        r (git-in-store call ["archive" "--format=tar" "-o" tar commit] 600000)
        x (when (ok? r) (call ["tar" "-x" "-f" tar "-C" (str dest)] {:timeout-ms 600000}))]
    (.delete (java.io.File. tar))
    (sealed/seal-tree! dest)
    (when-not (and (ok? r) (ok? x) (.exists (java.io.File. (str dest "/bb.edn"))))
      (str "exporting " commit " from " origin-store " failed: "
           (str/trim (str (:err r) " " (:err x) " " (:message r) " " (:message x)))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  landing-refusal
  "Why request `arg` ({:commit :surface-only? :prepare?}) to put the clutch onto a landing is not one the core
   starts, or nil: its commit a commit id, :surface-only? and :prepare? booleans where given. Pure."
  [{:keys [commit surface-only? prepare?]}]
  (cond
    (not (and (string? commit) (re-matches #"[0-9a-f]{7,64}" commit))) (str "a landing names the commit it landed: " (pr-str commit))
    (not (or (nil? surface-only?) (boolean? surface-only?))) (str "a landing's :surface-only? is true or false: " (pr-str surface-only?))
    (not (or (nil? prepare?) (boolean? prepare?))) (str "a landing's :prepare? is true or false: " (pr-str prepare?))))

(defn ^{:malli/schema [:=> [:cat fn? :string [:? :boolean] [:? [:maybe :string]]] [:maybe :string]]}
  landing-onto
  "The commit an upgrade that landed commit `commit` is owed goes onto: the furthest on of those the services
   it moves run (`serving`), where one is past `commit`, so none is moved back; else `commit` itself — never
   main's tip, whose data nobody made. In full where `origin-store` holds it. Nil where it cannot be read
   whether one is past it, or where one is, on a commit nido's main is not read to hold."
  [call commit & [dashboard-only? release]]
  (reduce (fn [onto rel]
            (let [past? (holds call onto rel)]
              (cond (nil? past?) (reduced nil)
                    past?        (or (origin-commit call (re-find #"^[0-9a-f]{7,64}" (str rel))) (reduced nil))
                    :else        onto)))
          (or (origin-commit call commit) commit)
          (distinct (serving call dashboard-only? release))))

(defn ^{:malli/schema [:=> [:cat fn? :map [:? :any] [:? fn?]] :map]}
  start-landing!
  "Put the clutch onto a landing of nido, as any container of it may ask — the one thing a token
   holder may ask that moves a release (`answer`), and only onto what nido's main holds. With :prepare?,
   start the maker of what it goes onto (`start-maker!`), which moves nothing: it fetches main from the
   URL its image carries into the store on the control volume (`fetch-origin!`), builds the release from
   a clean export of `landing-onto`'s commit and makes the data its readings go on from, and its word is
   what `prepared` (fn [commit]) answers later: {:groups :onto :image :release} while that data stands.
   Without, start the upgrader onto that very image; where nothing prepared stands, or it is of another
   commit than the landing would go onto now, or its image is gone, {:refused why :unprepared? true},
   nothing started. With :surface-only?, start the upgrader to move the dashboard alone onto the
   landing: it reads itself whether the release is the core's outside the dashboard
   (`upgrade-dashboard!`), never the asker's word. Nothing the asker names but the commit says what is
   built, and nothing on the code volume is read. Only the mothership lands: a clutch that follows release tags
   (`follows-releases?` of `current`, platform-clutch's `current` by default) is refused, nothing
   started, so no token holder there can put it onto nido's main past its release
   [only-the-mothership-lands]. {:started name :id id}, {:already commit} where what serves holds the
   landing, or {:refused why} — where it cannot be read whether it does, too, but for the two that fetch
   main themselves and ask it then (`tasks.nido-container/upgrade-run`). The id says which it is: prep-… of
   one that only prepares, which is no upgrade to whoever lists them, else land-…."
  [call {:keys [commit surface-only? prepare?] :as arg} & [current prepared]]
  (let [current (or current ((requiring-resolve 'nido.platform.clutch/current)))]
    (if-let [why (or (landing-refusal arg)
                     (when (follows-releases? current)
                       "only the mothership lands: this clutch follows nido's release tags, never main"))]
      {:refused why}
      (let [id     (str (if (and prepare? (not surface-only?)) "prep-" "land-") (subs (str/replace (str (random-uuid)) "-" "") 0 12))
            start! (fn [f opts] (let [r (f call (assoc opts :id id :landed commit))] (cond-> r (:started r) (assoc :id id))))]
        (cond
          (landing-served? call commit (boolean surface-only?)) {:already commit}
          surface-only? (start! start-upgrader! {:only "dashboard"})
          prepare?      (start! start-maker! {:prepare true})
          :else
          (let [{:keys [groups onto image release]} (when prepared (prepared commit))
                unread (landing-unread call commit false)
                now    (when-not unread (landing-onto call commit))]
            (cond
              (nil? now) {:refused (or unread "whether what serves runs a release past the landing could not be read")}
              (not (and (pinned? (str image)) (= onto now) (image-id call image)))
              {:refused "the board's data for it does not stand" :unprepared? true}
              :else (start! start-upgrader! (cond-> {:image image :release release} groups (assoc :readings groups))))))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  upgrade-refusal
  "Why upgrade request `arg` ({:id :image :commit :only :without-data}) is not one the core starts, or nil: its id one
   plain name (it names files under the home's core/upgrades/), an image named by its content
   (`sha256:<id>`, resolved on the person's side — a tag is never resolved here, where a CI build
   may have moved it), a commit a plain name (built from nido's main, `fetch-origin!`). Pure."
  [{:keys [id image commit only without-data]}]
  (cond
    (not (and (string? id) (re-matches upgrade-id id))) (str "an upgrade's id is one plain name: " (pr-str id))
    (and (some? image) (not (pinned? (str image))))
    (str "an upgrade moves onto a release named by its content, sha256:<id> — resolve the tag where "
         "you built it (docker image inspect -f '{{.Id}}' " image "), not " (pr-str image))
    (and (some? commit) (not (re-matches #"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}" (str commit))))
    (str "a commit is one plain name: " (pr-str commit))
    (and (some? only) (not= "dashboard" (name only)))
    (str "an upgrade moves the whole clutch, or the dashboard alone (:only dashboard), not " (pr-str only))
    (not (or (nil? without-data) (boolean? without-data)))
    (str "an upgrade's :without-data is true or false: " (pr-str without-data))))

;; ── housekeeping: old releases and what runs left behind ──────────────────────

(defn ^{:malli/schema [:=> [:cat fn? [:? :map]] :map]}
  prune-images!
  "Remove the release images of the runtime — tagged nido:<tag> — their anchors (`anchor-of`) and
   the runtime images they were built on (nido-runtime:<version>, and nido-runtime:b-<id>, which a
   build cut off left), a day old, through the bounded call `call` (the clutch's gate). Kept are
   every release a clutch of this machine volume records — current, previous, the dashboard's own
   (`releases-file`) and the one it runs — what each of those was built on, and any image a container
   of any clutch, running or not, was created from; one younger than a day may be built and not yet
   run. Where what is to be kept cannot be told — a clutch's record that cannot be read, a release
   named by a tag the runtime no longer resolves — nothing is removed, and :why says so; a clutch
   listed whose home is known to be gone keeps nothing. Each tag is
   removed without force. `opts` {:keep #{id …} :reference glob :until age} adds ids to keep and
   narrows the images looked at. Answers {:removed [tag …] :kept [tag …] :why}."
  [call & [{extra :keep reference :reference until :until :or {until "24h"}}]]
  (try (say-releases-kept!) (catch Exception _ nil))
  (let [inspected (fn [fmt i] (let [r (call [(cli) "image" "inspect" "-f" fmt i] {:timeout-ms call-ms})]
                                (when (ok? r) (str/trim (str (:out r))))))
        own    (cons (System/getenv "NIDO_CONTAINER_IMAGE") (vals (select-keys (read-releases) [:current :previous :dashboard])))
        others (for [{:keys [name home]} ((requiring-resolve 'nido.platform.clutch/clutches))
                     :when (and (not= name (System/getenv "NIDO_CLUTCH"))
                                (not ((requiring-resolve 'nido.platform.presence/gone?) home)))]
                 {:clutch name :record (read-edn (kept-releases-file home))})
        named  (remove str/blank? (concat own (mapcat #(vals (select-keys (:record %) [:running :current :previous :dashboard])) others)))
        ids    (into {} (for [n (distinct named)] [n (if (pinned? n) n (let [i (inspected "{{.Id}}" n)] (when (pinned? i) i)))]))
        keep-ids (into (set extra) (vals ids))
        bases  (delay (into {} (for [i keep-ids] [i (inspected "{{index .Config.Labels \"nido.base\"}}" i)])))
        lists (for [r (if reference [reference] ["nido" anchor-repo "nido-runtime"])]
                (call [(cli) "images" "--filter" (str "reference=" r) "--filter" (str "until=" until)
                       "--format" "{{.Repository}}:{{.Tag}} {{.ID}}" "--no-trunc"] {:timeout-ms call-ms}))
        rows (for [res lists :when (ok? res)
                   l (str/split-lines (str (:out res)))
                   :let [[tag id] (str/split (str/trim l) #" ")]
                   :when (and (seq tag) (not (str/ends-with? tag ":<none>")) (pinned? id)
                              ;; of the runtime images, those a build of nido's names
                              (or (not (str/starts-with? tag "nido-runtime:"))
                                  (re-matches #"nido-runtime:(b-)?[0-9a-f]{12}" tag)))]
               [tag id])
        held? (memoize (fn [id] (let [r (call [(cli) "ps" "-aq" "--filter" (str "ancestor=" id)] {:timeout-ms call-ms})]
                                  ;; unread is held: an image is never removed on a guess
                                  (or (not (ok? r)) (not (str/blank? (:out r)))))))
        base? (fn [tag id] (or (some #{id} (vals @bases))
                               ;; a kept release that does not say what it was built on: any may be it
                               (and (str/starts-with? tag "nido-runtime:") (some #(not (pinned? %)) (vals @bases)))))
        why (cond
              (not-every? ok? lists) (why "listing images" (first (remove ok? lists)))
              (some (comp nil? :record) others)
              (str "what clutch " (:clutch (first (remove :record others))) " keeps cannot be read")
              (some nil? (vals ids))
              (str "the release " (key (first (remove val ids))) " names no image here, so which one it keeps is not known")
              (empty? keep-ids) "this process names no release of its own to keep")]
    (if why
      {:removed [] :kept [] :why why}
      (reduce (fn [acc [tag id]]
                (if (or (keep-ids id) (held? id) (base? tag id))
                  (update acc :kept conj tag)
                  (let [r (call [(cli) "image" "rm" tag] {:timeout-ms call-ms})]
                    (update acc (if (ok? r) :removed :kept) conj tag))))
              {:removed [] :kept []} rows))))

(defn- older-than? [^java.io.File f ms]
  (< (.lastModified f) (- (System/currentTimeMillis) ms)))

(defn ^{:malli/schema [:=> [:cat fn? :string] :map]}
  sweep!
  "Remove what the clutch's runs leave behind on its home `home` and in the runtime, through the
   bounded call `call`: a verb container that ended a day ago or more, whether or not it wrote its
   exit (one the kernel killed writes none); a chat's agent's container that has ended
   (`nido.platform.chat/sweep!`); a verb's directory (runtime/verbs/<id>) a week old
   that no container holds; a declared build's context (runtime/build/<id>) a day old; an
   upgrade's files (core/upgrades/<id>.*) a month old, and its export (`export-root`) a day old.
   Answers {:containers n :files n}."
  [call home]
  (let [day (* 24 3600 1000)
        clutch (System/getenv "NIDO_CLUTCH")
        ps (call [(cli) "ps" "-a" "--filter" (str "label=nido.clutch=" clutch) "--filter" "label=nido.role=verb"
                  "--filter" "status=exited" "--filter" "status=dead" "--filter" "status=created"
                  "--format" "{{.Names}}|{{.CreatedAt}}"] {:timeout-ms call-ms})
        stale (for [l (str/split-lines (str (:out ps)))
                    :let [[n created] (str/split (str/trim l) #"\|" 2)
                          t (try (.toEpochMilli (.toInstant (java.time.ZonedDateTime/parse
                                                             (str/replace (str/trim (str created)) #" [A-Z]{2,5}$" "")
                                                             (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss Z"))))
                                 (catch Exception _ nil))]
                    :when (and (re-matches #"nido-.+-verb-[0-9a-f]{12}" (str n)) t (< t (- (System/currentTimeMillis) day)))]
                n)
        removed (+ (count (filter #(ok? (call [(cli) "rm" "-f" %] {:timeout-ms call-ms})) (when (ok? ps) stale)))
                   ;; a chat's agent's container that has ended: a turn's end is in its transcript
                   (let [{:keys [gone why]} (chat/sweep! call (cli) (str clutch))]
                     (when why (println "housekeeping:" why))
                     gone))
        verbs (call [(cli) "ps" "-a" "--filter" (str "label=nido.clutch=" clutch)
                     "--filter" "label=nido.role=verb" "--format" "{{.Names}}"] {:timeout-ms call-ms})
        live-verbs (set (keep #(second (re-matches #"nido-.+-verb-([0-9a-f]{12})" %))
                              (str/split-lines (str (:out verbs)))))
        files (atom 0)
        rm-tree! (fn [^java.io.File f]
                   ;; a Job writes there: what a link of its leads to is not swept
                   (try (babashka.fs/delete-tree f) (catch Exception _ nil))
                   (swap! files inc))]
    (doseq [^java.io.File d (when (ok? verbs) (.listFiles (java.io.File. (str home "/runtime/verbs"))))
            :when (and (.isDirectory d) (older-than? d (* 7 day)) (not (live-verbs (.getName d))))]
      (rm-tree! d))
    (doseq [^java.io.File d (.listFiles (java.io.File. (str home "/runtime/build")))
            :when (older-than? d day)]
      (rm-tree! d))
    (doseq [^java.io.File f (.listFiles (java.io.File. (str home "/core/upgrades")))
            :when (and (.isFile f) (not= "aside.edn" (.getName f)) (older-than? f (* 30 day)))]
      (.delete f) (swap! files inc))
    ;; an upgrade's clean export (`export-root`) a day old: one cut off left it
    (when (System/getenv "NIDO_CTL_SOCKET")
      (doseq [^java.io.File d (.listFiles (java.io.File. ^String export-root))
              :when (older-than? d day)]
        ;; sealed as it was written
        (try (babashka.fs/delete-tree d {:force true}) (swap! files inc) (catch Exception _ nil))))
    {:containers removed :files @files}))

(defn ^{:malli/schema [:=> [:cat fn?] :any]}
  watch-housekeeping!
  "Prune old release images (`prune-images!`) and sweep what runs left behind (`sweep!`) ten
   minutes after now and every hour after, on a daemon thread: what the core runs."
  [call]
  (doto (Thread. ^Runnable
         (fn []
           (Thread/sleep 600000)
           (loop []
             (try (when-let [w (:why (prune-images! call))] (println "housekeeping: no image was removed:" w))
                  (catch Throwable _ nil))
             (try (sweep! call (str (System/getenv "NIDO_HOME"))) (catch Throwable _ nil))
             (Thread/sleep 3600000)
             (recur))))
    (.setDaemon true)
    (.setName "nido-housekeeping")
    (.start)))

;; ── session verbs, run detached ─────────────────────────────────────────────────

(def ^:private session-verbs
  "The session verbs a verb container runs: each makes runtime commands — a session's container,
   its project's services."
  #{"up" "down" "restart" "reset" "destroy" "service" "provision"})

(def ^:private landing-upgrade
  "The verb of the container that puts the services onto what the landings owe, which the core alone
   starts (`start-landing-upgrade!`): no session verb, so no container may ask for it."
  "land-upgrade")

(def ^{:malli/schema [:map-of :keyword :int]} landing-run-ms
  "How long each run of the `landing-upgrade` verb may take: past what the making or the upgrade it
   follows may, and ten minutes to read main for a push nobody answered for."
  {:upgrade (+ upgrade-wait-ms (* 10 60 1000))
   :prepare (+ make-wait-ms (* 10 60 1000))
   :settle  (* 10 60 1000)})

(def ^:private verb-memory
  "A verb container's memory cap: a bring-up reads its project's declaration, makes its worktree
   and drives the runtime; what it builds, BuildKit builds."
  (* 4 1024 1024 1024))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  verb-dir
  "Where verb container `id` writes its output (`out`), its heartbeat and, once it ends, its exit
   (`exit`): under the clutch's home, which every container of the clutch mounts, so whoever asked
   for it reads it from its own container."
  [id]
  (str (or (not-empty (System/getenv "NIDO_HOME"))
           (str "/nido/machine/homes/" (System/getenv "NIDO_CLUTCH")))
       "/runtime/verbs/" id))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  verb-refusal
  "Why session verb request `req` ({:verb :session :opts}) is not one a verb container runs, or
   nil where it is: a verb of `session-verbs`, a session name of one line, `opts` a map of plain
   data. Pure."
  [{:keys [verb session opts]}]
  (cond
    (not (session-verbs (str verb))) (str "no session verb " (pr-str verb) " a verb container runs")
    (not (and (string? session) (re-matches #"[^\n\r\x00]{1,200}" session))) "the request names no session"
    (not (map? opts)) "the request's opts are no map"
    (not (try (= opts (clojure.edn/read-string (pr-str opts))) (catch Exception _ false)))
    "the request's opts are not plain data"))

(defn ^{:malli/schema [:=> [:cat :map :string :map] [:vector :string]]}
  verb-argv
  "The runtime argv that runs session verb request `req` ({:verb :session :opts}) in verb container
   `id` of clutch `settings`, detached and kept once it ends — so its exit outlives whoever asked,
   and a core upgrade meanwhile, as a Job's does: the release image, as the clutch's user with its
   volumes, on both networks with the gate as DOCKER_HOST (it makes the verb's runtime commands),
   capped and under the Jobs' cgroup, NIDO_VERB=<id> marking it, running `bb nido:session:exec`
   (`bb nido:land:upgrade` for the `landing-upgrade` verb, ended after `landing-run-ms`);
   its output, a heartbeat every ten seconds and its exit written into `verb-dir`. Pure."
  [{:keys [clutch image user] :as settings} id {:keys [verb session opts]}]
  (let [ns  (names clutch)
        env (clutch-env settings)
        n   (str "nido-" clutch "-verb-" id)
        script (str "D=\"$NIDO_HOME/runtime/verbs/" id "\"; mkdir -p \"$D\"; "
                    "( while :; do touch \"$D/heartbeat\"; sleep 10; done ) & hb=$!; "
                    (when (= landing-upgrade verb)
                      (str "timeout -k 30 " (quot (landing-run-ms (:run opts :upgrade)) 1000) " "))
                    "bb --config " release-src "/bb.edn "
                    (if (= landing-upgrade verb) "nido:land:upgrade" "nido:session:exec")
                    " \"$@\" > \"$D/out\" 2>&1; rc=$?; "
                    "kill $hb 2>/dev/null; echo $rc > \"$D/exit.tmp\" && mv \"$D/exit.tmp\" \"$D/exit\"; exit $rc")]
    (-> [(cli) "run" "-d" "--init" "--name" n "--hostname" n "--cap-drop" "NET_RAW"]
        (into (labels settings :verb))
        (into ["--label" (str "nido.verb=" verb " " session)])
        (into ["--network" (:api-network ns) "--network" (:network ns) "-u" user])
        (into (clutch-mounts settings false true))
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)]) (sort (dissoc env ::gate))))
        ;; the credentials a bring-up hands its session's container, by name: their values the
        ;; asking process's own, never in this argv (`nido.session.container/credential-names`)
        (into (mapcat (fn [k] ["-e" k]) (into ["CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "GH_TOKEN" "NOTION_TOKEN"]
                                              vcs-guard/identity-vars)))
        (into ["-e" (str "DOCKER_HOST=" (::gate env)) "-e" (str "NIDO_VERB=" id)
               "--memory" (str verb-memory) "--memory-swap" (str verb-memory)
               "--oom-score-adj" "900" "--cgroup-parent" "nido-jobs.slice"
               "-w" release-src image "sh" "-c" script "sh"])
        (into (if (= landing-upgrade verb)
                (case (:run opts :upgrade) :upgrade [] :prepare [":prepare" "true"] :settle [":settle" "true"])
                [(str verb) session (pr-str opts)])))))

(defn- verb-nonce [] (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 12))

(defn- sweep-verbs!
  "Remove the clutch's verb containers that have ended and whose exit is written: what a waiter
   that went away left."
  [call clutch]
  (let [r (call [(cli) "ps" "-a" "--filter" (str "label=nido.clutch=" clutch) "--filter" "label=nido.role=verb"
                 "--filter" "status=exited" "--format" "{{.Names}}"] {:timeout-ms call-ms})]
    (doseq [n (str/split-lines (str (:out r)))
            :let [id (second (re-matches #"nido-.+-verb-([0-9a-f]{12})" (str/trim n)))]
            :when (and id (.exists (java.io.File. (str (verb-dir id) "/exit"))))]
      (call [(cli) "rm" "-f" (str/trim n)] {:timeout-ms call-ms}))))

(defn- start-verb!
  "`start-session-verb!` of a request already found one a verb container runs, handed the `creds`
   ({env value}) its argv names."
  [call req creds]
  (let [own (own-settings)
        ns  (names (str (:clutch own)))
        held (when own (try (settings-of (inspect call (:core ns))) (catch Exception _ nil)))]
    (cond
      (nil? own) {:refused "this process runs in no clutch of the runtime"}
      (nil? held) {:refused "the running core carries no settings to run a verb with"}
      :else
      (let [id (verb-nonce)]
        (try (sweep-verbs! call (:clutch own)) (catch Exception _ nil))
        (.mkdirs (java.io.File. (verb-dir id)))
        ;; the subpath a verb's container mounts must exist (`clutch-mounts`)
        (.mkdirs (java.io.File. (str *image-records*)))
        (let [env (try (creds) (catch Exception e {::unread (or (ex-message e) (str (class e)))}))
              res (when-not (::unread env)
                    (call (verb-argv (assoc held :image (:image own) :release (:release own)) id req)
                          {:timeout-ms call-ms :env env}))]
          (cond
            (::unread env) {:refused (str "its credentials could not be read: " (::unread env))}
            (ok? res) {:started id :dir (verb-dir id)}
            :else {:refused (why "starting the verb" res)}))))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  start-session-verb!
  "Start session verb request `req` ({:verb :session :opts}) in a verb container of the clutch this
   process belongs to (`verb-argv`): its settings the running core's labels, its image this
   process's own. Answers {:started id :dir} at once, or {:refused why}."
  [call req]
  (if-let [why (verb-refusal req)]
    {:refused why}
    ;; the session's credentials, read here where the secrets are, handed by name
    (start-verb! call req container/session-credentials)))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  start-landing-upgrade!
  "Start, for the core alone, the verb that puts the clutch's services onto `commit`, which its
   landings owe (`run` :upgrade), has what that upgrade goes onto made (:prepare), or only reads main for
   the pushes nobody answered for (:settle) — in a verb
   container: it outlives the core that upgrade replaces, and tells the next one how it went.
   Answered as `start-session-verb!`; whether it runs, `verb-running?` says."
  [call {:keys [commit run] :or {run :upgrade}}]
  (start-verb! call {:verb landing-upgrade :session (str commit) :opts {:run run}}
               (constantly nil)))

(defn- chat-agent!
  "The core's answer to a dashboard's request `req` for a chat's agent (`nido.platform.chat/ask!`),
   under the running core's settings and this process's own image."
  [call req]
  (let [own  (own-settings)
        held (when own (try (settings-of (inspect call (:core (names (str (:clutch own)))))) (catch Exception _ nil)))]
    (cond
      (nil? own) {:refused "this process runs in no clutch of the runtime"}
      (nil? held) {:refused "the running core carries no settings to start a chat's agent with"}
      :else
      (let [s (assoc held :image (:image own) :release (:release own))]
        (chat/ask! call
                   (assoc s :cli (cli) :home (str (System/getenv "NIDO_HOME")) :code "/nido/code" :source release-src
                          :env (dissoc (clutch-env s) ::gate))
                   req)))))

(defn ^{:malli/schema [:=> [:cat fn? :string] :map]}
  session-verb-state
  "Where verb container `id` is: {:exit n} once it wrote its exit — its container then removed —
   {:running true} while it runs, {:exit n :why} where its container ended without writing one (the
   kernel killed it, the runtime lost it), and {:refused why} for an id no verb carries."
  [call id]
  (if-not (re-matches #"[0-9a-f]{12}" (str id))
    {:refused "no verb carries that id"}
    (let [clutch (or (:clutch (own-settings)) (System/getenv "NIDO_CLUTCH"))
          n      (str "nido-" clutch "-verb-" id)
          exit-f (java.io.File. (str (verb-dir id) "/exit"))
          exit   #(some-> (try (slurp exit-f) (catch Exception _ nil)) str/trim parse-long)]
      (if-let [e (exit)]
        (do (call [(cli) "rm" "-f" n] {:timeout-ms call-ms}) {:exit e})
        (let [i (try (inspect call n) (catch Exception _ ::unknown))]
          (cond
            (= ::unknown i) {:running true}
            (running? i)    {:running true}
            ;; it ended between the two readings, its exit written meanwhile
            (exit)          (do (call [(cli) "rm" "-f" n] {:timeout-ms call-ms}) {:exit (exit)})
            (nil? i)        {:exit -1 :why (str n " is gone and wrote no exit")}
            :else (let [oom (true? (get-in i ["State" "OOMKilled"]))
                        code (get-in i ["State" "ExitCode"])]
                    (call [(cli) "rm" "-f" n] {:timeout-ms call-ms})
                    {:exit (if (and (int? code) (pos? code)) code -1)
                     :why (if oom "the kernel ended it out of memory" (str "it ended " code " without writing its exit"))})))))))

(defn ^{:malli/schema [:=> [:cat fn? :string] :map]}
  end-verb!
  "End verb container `id`, whatever it is at, and remove it: {:ended true} once the runtime says so,
   else {:ended false :why}. For whoever started one and gave up on it: left alone it runs on,
   holding what it took."
  [call id]
  (let [clutch (or (:clutch (own-settings)) (System/getenv "NIDO_CLUTCH"))
        r (when (re-matches #"[0-9a-f]{12}" (str id))
            (call [(cli) "rm" "-f" (str "nido-" clutch "-verb-" id)] {:timeout-ms call-ms}))]
    (cond (nil? r) {:ended false :why "no verb carries that id"}
          (ok? r)  {:ended true}
          :else    {:ended false :why (why "ending the verb" r)})))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  verb-running?
  "Whether verb container `id` still runs, as any container of the clutch reads it off the home
   volume: it wrote no exit, and its heartbeat — or, before its first, its directory — is under a
   minute old."
  [id]
  (let [d (java.io.File. (verb-dir (str id)))
        hb (java.io.File. d "heartbeat")
        t (cond (.exists hb) (.lastModified hb) (.exists d) (.lastModified d))]
    (boolean (and (re-matches #"[0-9a-f]{12}" (str id))
                  t (not (.exists (java.io.File. d "exit")))
                  (< (- (System/currentTimeMillis) t) 60000)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :int]]}
  verb-exit
  "What verb container `id` exited with, as its wrapper wrote it off the home volume (`verb-dir`): nil
   while it runs, and for one that was killed before it could say."
  [id]
  (when (re-matches #"[0-9a-f]{12}" (str id))
    (try (parse-long (str/trim (slurp (str (verb-dir (str id)) "/exit")))) (catch java.io.IOException _ nil))))

(defn ^{:malli/schema [:=> [:cat :map fn? [:? :map]] :map]}
  await-verb!
  "Wait for the verb `started` ({:started id :dir}) to end, reading where it is through `state-of`
   (fn [id] -> `session-verb-state`'s answer, or an Unavailable {:unavailable …} while nothing
   answers — a core being upgraded), handing each line of its output to `:on-line` as it is
   written. A verb that is not read for `:unreached-ms` (ten minutes) is given up on. Answers {:exit
   :out :why}; :exit nil where it was given up on."
  [{:keys [started dir]} state-of & [{:keys [on-line poll-ms unreached-ms deadline-ms] :or {poll-ms 1000 unreached-ms 600000}}]]
  (let [out-f (java.io.File. (str dir "/out"))
        seen  (atom 0)
        drain! (fn []
                 (when (.exists out-f)
                   (let [txt (try (slurp out-f) (catch Exception _ ""))]
                     (when (> (count txt) @seen)
                       (let [fresh (subs txt @seen)
                             upto  (inc (or (str/last-index-of fresh "\n") -1))]
                         (when (pos? upto)
                           (when on-line (doseq [l (str/split-lines (subs fresh 0 upto))] (on-line l)))
                           (swap! seen + upto)))))))]
    (loop [last-reached (System/currentTimeMillis)]
      (drain!)
      (if (and deadline-ms (> (System/currentTimeMillis) deadline-ms))
        {:exit nil :out (if (.exists out-f) (slurp out-f) "") :why (str "verb " started " did not end within its deadline")}
      (let [st (try (state-of started) (catch Exception e {:unavailable true :why (ex-message e)}))]
        (cond
          (some? (:exit st))
          (do (Thread/sleep 200)
              (drain!)
              (when (and on-line (.exists out-f))
                (let [txt (slurp out-f)] (when (> (count txt) @seen) (on-line (subs txt @seen)))))
              {:exit (:exit st) :out (if (.exists out-f) (slurp out-f) "") :why (:why st)})
          (:refused st) {:exit nil :out "" :why (:refused st)}
          (:running st) (do (Thread/sleep poll-ms) (recur (System/currentTimeMillis)))
          (> (- (System/currentTimeMillis) last-reached) unreached-ms)
          {:exit nil :out (if (.exists out-f) (slurp out-f) "")
           :why (str "nothing said where verb " started " is for " (quot unreached-ms 60000) " minutes: "
                     (or (:why st) (:message st) "unavailable"))}
          :else (do (Thread/sleep (* 2 poll-ms)) (recur last-reached))))))))

(def ^:private others-verbs
  "The session verbs a container may ask on core.sock of a session that is not its own nor its
   workstream's: a bring-up, which a recovery Job restores another workstream's failed session
   with, and which destroys nothing."
  #{"up"})

(defn- req-project [opts]
  (let [p (:project opts)] (cond (keyword? p) (name p) (symbol? p) (name p) (string? p) p)))

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :string]] fn? :map] [:maybe :string]]}
  session-scope-refusal
  "Why the container labelled `labels` (nil where they could not be read) may not ask, on core.sock,
   for session verb request `req` ({:verb :session :opts {:project …}}), or nil where it may: a
   session's container (nido.session=<project>/<session>) for its own session, a turn's Job
   (`nido.platform.enclosure.container/scope-labels`) for the sessions of its workstream's units —
   `ws-sessions` (fn [ws-key]) answers them as #{\"<project>/<session>\" …} from the core's state —
   — those its UnitOfWork's payload names included (a session recovery's failed sessions) — and
   each such session's probes, `<session>-probe-<n>` of its project, which a recovery starts to
   reproduce a failure and destroys after; and anyone for `others-verbs` alone. Every reading that
   fails leaves the scope empty. Destroying, resetting, stopping or restarting another's session is
   asked on the control socket (the cli) — or by the operator's chat, the one container the core
   started as that (`nido.platform.chat/operator?`), which may ask any session verb of any session
   of its clutch. A Job it opens is no such container: it carries none of those labels."
  [labels ws-sessions {:keys [verb session opts]}]
  (let [target (str (req-project opts) "/" session)
        ;; a Job a turn's own Job opened carries its opener's workstream and the UnitOfWork it
        ;; passed on (each only as the opener's own, `container/scoped-env`): either's sessions
        wss    (keep #(not-empty (get labels %)) ["nido.core.NIDO_CORE_WS" "nido.core.NIDO_CORE_WORK"])
        mine   (cond-> #{}
                 (get labels "nido.session") (conj (get labels "nido.session"))
                 true (into (mapcat #(try (set (ws-sessions %)) (catch Exception _ #{}))) wss))
        probe? (some #(re-matches (re-pattern (str (java.util.regex.Pattern/quote (str %)) "-probe-[A-Za-z0-9]+")) target)
                     mine)]
    (when-not (or (and (req-project opts) (or (mine target) probe? (chat/operator? labels))) (others-verbs (str verb)))
      (str "session " target " is neither this container's own nor its workstream's, and only "
           (str/join ", " (sort others-verbs)) " of another's session is asked on the core's socket: "
           "`nido session:" verb "` it from the cli (the control socket)"))))

;; ── the clutch's containers, read ──────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string] [:maybe :string]] [:vector :map]]}
  container-rows
  "The containers runtime listing `out` (`ps -a --format '{{json .}}'`, one JSON object a line)
   holds, as [{:name :state :status :image :labels}] — :labels only the nido.* ones — narrowed to
   project `project`'s (its sessions' and its services') and, with `session` too, to that session's
   own container, its project's service containers and the verb containers working on a session of
   that name. Pure."
  [out project session]
  (let [rows (for [l (str/split-lines (str out)) :when (str/starts-with? (str/trim l) "{")
                   :let [m (try (json/parse-string l) (catch Exception _ nil))] :when m]
               {:name   (get m "Names") :state (get m "State") :status (get m "Status") :image (get m "Image")
                :labels (into (sorted-map)
                              (keep (fn [kv] (let [[k v] (str/split kv #"=" 2)]
                                               (when (and (str/starts-with? k "nido.") (seq v)) [k v]))))
                              (str/split (str (get m "Labels")) #","))})
        of-project? (fn [{:keys [labels]}]
                      (let [sess (get labels "nido.session") svc (get labels "nido.service")]
                        (or (some-> sess (str/starts-with? (str project "/")))
                            (some-> svc (str/starts-with? (str project "/"))))))
        of-session? (fn [{:keys [labels]}]
                      (let [sess (get labels "nido.session") svc (get labels "nido.service")]
                        (or (= sess (str project "/" session))
                            (some-> svc (str/starts-with? (str project "/"))))))
        ;; a verb container's label names its verb and session alone: `<verb> <session>`
        verb-of?    (fn [{:keys [labels]}] (some-> (get labels "nido.verb") (str/ends-with? (str " " session))))]
    (vec (sort-by :name (cond
                          (and (seq project) (seq session)) (filter #(or (of-session? %) (verb-of? %)) rows)
                          (seq project) (filter of-project? rows)
                          :else rows)))))

(defn ^{:malli/schema [:=> [:cat fn? :map] :map]}
  containers
  "The clutch's containers, through the bounded call `call`, as `container-rows` reads them —
   narrowed by `:project` and `:session` where given: {:containers [...]}, or {:refused why}.
   Read-only, so any container of the clutch may ask it on core.sock: what a recovery's Job reads
   where it reaches no runtime (`nido session:containers`)."
  [call {:keys [project session]}]
  (let [c   (or (:clutch (own-settings)) (System/getenv "NIDO_CLUTCH"))
        res (call [(cli) "ps" "-a" "--filter" (str "label=nido.clutch=" c) "--format" "{{json .}}"] {:timeout-ms call-ms})]
    (if (= 0 (:exit res))
      {:containers (container-rows (:out res) (some-> project str not-empty) (some-> session str not-empty))}
      {:refused (str "the runtime did not list the clutch's containers: " (str/trim (str (:err res))))})))

;; ── the census's image ──────────────────────────────────────────────────────

(defn- census-dockerfile
  "The census image's Dockerfile, in the release the core runs."
  []
  (str release-src "/resources/runtime/census.Dockerfile"))

(defn- release-image "The release image this core runs." [] (System/getenv "NIDO_CONTAINER_IMAGE"))

(defonce ^:private census-builds
  ;; tag -> :building while its build runs, {:failed why} once one failed
  (atom {}))

(defn- sha12 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 12)))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  census-image-tag
  "The tag of the census's image built from Dockerfile text `dockerfile` FROM release image
   `release` (its name and, where it can be read, its id): versioned by both, so another release,
   or another Dockerfile, is another image. Pure."
  [dockerfile release]
  (str "nido-census:" (sha12 (str dockerfile "\n" release))))

(defn ^{:malli/schema [:=> [:cat fn?] :map]}
  census-image!
  "The census's image of the release this core runs (NIDO_CONTAINER_IMAGE), made ready through the
   bounded call `call`: {:image anchor} — the anchor (`anchor-of`, nido-pin:<id>) of the content id
   its build reported, recorded on the control volume (`record-image!`) under a key named for the
   release's id and the Dockerfile (`census-image-tag`), so a Job's start runs that id and no tag
   anyone moves changes it — once it is built. Else its build — FROM the release's content id, by
   the classic builder (`classic-build!`), never into it — is started once, in the background, and
   the answer is {:building key} while it runs; a build that failed is answered {:refused why}
   once, and the next ask starts it again."
  [call]
  (let [release (release-image)
        df      (census-dockerfile)
        txt     (try (slurp df) (catch Exception _ nil))]
    (cond
      (str/blank? release) {:refused "this core names no release image (NIDO_CONTAINER_IMAGE)"}
      (nil? txt) {:refused (str "the release holds no " df)}
      :else
      (let [res (call [(cli) "image" "inspect" "-f" "{{.Id}}" release] {:timeout-ms 60000})
            id  (str/trim (str (:out res)))
            tag (census-image-tag txt (if (str/blank? id) release (str release "@" id)))
            ;; unread is not unbuilt: it would be built again, under another key
            {:keys [built unread]} (try (when-not (or (= 0 (:exit res)) (no-image? res)) (unread-image! release res))
                                        {:built (recorded-image call tag)}
                                        (catch clojure.lang.ExceptionInfo e {:unread (ex-message e)}))]
        (cond
          unread {:refused unread}
          built  {:image (anchor-of built)}
          :else
          (let [[before _] (swap-vals! census-builds
                                       (fn [m] (if (= :building (get m tag)) m (assoc m tag :building))))
                was (get before tag)]
            (cond
              (= :building was) {:building tag}
              (:failed was) (do (swap! census-builds dissoc tag) {:refused (:failed was)})
              :else
              (do (future
                    (let [ctx (str (java.nio.file.Files/createTempDirectory
                                    "nido-census-" (make-array java.nio.file.attribute.FileAttribute 0)))
                          r   (try (let [built (classic-build! call {:dockerfile df :context ctx
                                                                     :base (if (pinned? id) id release)})]
                                     ;; the anchor keeps it named, so never pruned as dangling
                                     (call [(cli) "image" "tag" built (anchor-of built)] {:timeout-ms 60000})
                                     (record-image! tag built)
                                     nil)
                                   (catch Throwable t (or (ex-message t) (str t)))
                                   (finally (.delete (java.io.File. ctx))))]
                      (swap! census-builds
                             (fn [m] (if (nil? r)
                                       (dissoc m tag)
                                       (assoc m tag {:failed (str "the census image " tag " did not build: " r)}))))))
                  {:building tag}))))))))

(defn ^{:malli/schema [:function [:=> [:cat fn? :map] :map] [:=> [:cat fn? :map :map] :map]]}
  answer
  "The core's answer to runtime command `req` ({:verb :arg :env :token}) a process that reaches no
   runtime asked of it, on the socket `opts` names: {:privileged? true} for the control socket
   (`ctl-socket`), which only the core's privileged containers mount; else core.sock, which every
   container of the clutch mounts, where only a container whose token (`req` :token) the core
   handed it is answered, and never for an upgrade. :upgrade starts the clutch's upgrade
   (`start-upgrade!`) once `upgrade-refusal` passes it; :session starts a session verb in a verb
   container of its own (`start-session-verb!`) — on core.sock only for the asker's own sessions
   and its workstream's, but `up` for any (`session-scope-refusal`) — and :session-wait reads where it is
   (`session-verb-state`) — on either socket, since a recovery Job restores sessions; :chat starts,
   finds or ends the container of a dashboard chat's agent (`nido.platform.chat/ask!`), on the control
   socket alone; :maker says whether an upgrade's maker runs (`maker-running`), on either socket; :containers
   lists the clutch's containers (`containers`), on either socket; :occupancy says whether somebody
   is in a session (`nido.platform.occupancy`), on either socket; :census-image
   makes the census's image ready (`census-image!`), on either socket; :prune-images prunes now
   (`prune-images!`), on the control socket alone; :claude-token answers the
   Claude account a call now runs under; :land-upgrade puts the clutch onto a landing of nido
   (`start-landing!`, handed `opts`' :prepared), on either socket — the one move of a release core.sock is asked, and only
   onto nido's main as the store on the control volume fetched it; every other
   verb is a Job container's (`nido.platform.enclosure.container/answer-delegated`), which on
   core.sock acts only on Jobs the asker opened."
  ([call req] (answer call req {:privileged? true}))
  ([call {:keys [verb arg token] :as req} {:keys [privileged? ws-sessions prepared] :or {ws-sessions (constantly #{})}}]
   (let [asker (when-not privileged? (container/asker-of call token))
         labels (delay (when asker (try (container/labels-of call asker) (catch Exception _ nil))))]
     (cond
       ;; on core.sock, every container of the clutch reaches the core: only one whose token the
       ;; core handed it is answered at all
       (and (not privileged?) (nil? asker))
       {:refused "the core answers a runtime command on its socket only for a container its token names"}

       (= :upgrade verb)
       (if-not privileged?
         {:refused "an upgrade is asked for on the core's control socket alone (nido core:upgrade, from the host or the cli)"}
         (let [a (select-keys arg [:id :image :commit :recover :only :without-data])]
           (if-let [why (upgrade-refusal a)] {:refused why} (start-upgrade! call a))))

       (= :census-image verb) (census-image! call)
       ;; read-only: whether the maker of an upgrade still runs, which its follower asks before it says
       ;; that it is gone
       (= :maker verb) (maker-running call (:id arg))
       ;; housekeeping now, rather than at its next hour: the control socket's alone
       (= :prune-images verb)
       (if-not privileged?
         {:refused "pruning is asked for on the core's control socket alone"}
         (prune-images! call (select-keys arg [:reference :until])))
       ;; the one move of a release a token holder may ask: onto what nido's main landed
       (= :land-upgrade verb) (start-landing! call (select-keys arg [:commit :surface-only? :prepare?]) nil prepared)
       (= :session verb)
       (let [r (select-keys arg [:verb :session :opts])]
         (if-let [why (and (not privileged?) (session-scope-refusal @labels ws-sessions r))]
           {:refused why}
           (start-session-verb! call r)))
       (= :session-wait verb) (session-verb-state call (:id arg))
       ;; a chat's agent counts as the person's: only the dashboard, which mounts the control
       ;; socket, has one started or ended
       (= :chat verb)
       (if-not privileged?
         {:refused "a chat's agent is asked for on the core's control socket alone"}
         (chat-agent! call (select-keys arg [:chat :role :dir :session :renew? :end?])))
       ;; read-only: the clutch's containers, what a recovery's Job reads in place of `docker ps -a`
       (= :containers verb) (containers call (select-keys arg [:project :session]))
       ;; read-only too, and it names no command line: whether somebody is in a session, which the
       ;; core's rebase step asks before it moves a file. The asker's own container is nobody
       (= :occupancy verb)
       (occupancy/occupancy call {:cli (cli) :asker asker
                                  :clutch (or (:clutch (own-settings)) (System/getenv "NIDO_CLUTCH"))}
                            (select-keys arg [:worktree :home :nrepl-ports]))
       ;; the Claude account a call now would run under: what the asker was started with, as it
       ;; stands now (`token:use`, a spent account) — parity with its env, read again
       (= :claude-token verb)
       (try (if-let [{:keys [account token]} ((requiring-resolve 'nido.platform.claude-accounts/for-call)
                                              (System/currentTimeMillis))]
              {:account account :token token}
              {:refused "no Claude account is listed, or every one is spent"})
            (catch Exception e {:unread true :refused (str "the Claude account could not be read: " (ex-message e))}))
       :else (container/answer-delegated call req {:privileged? (boolean privileged?) :asker asker
                                                   :asker-labels (when-not privileged? @labels)})))))
