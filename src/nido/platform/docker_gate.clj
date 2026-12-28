(ns nido.platform.docker-gate
  "nido's own gate in front of the runtime's Docker socket: an HTTP proxy from a TCP port to the
   socket that reads what a caller asks before it passes it on, and the only container that holds
   that socket. Each clutch runs two: its gate (:clutch mode), which the core and intake reach
   Docker through and no Job or session reaches; and its CI gate (:ci mode), which a session and a
   CI Job reach for CI's own containers and nothing of nido's.

   What a request may hold is a list of what is known, never of what is refused: the head and the
   framing it reads one way only (`nido.platform.plain-http`, which states what is plain), and the
   endpoints, their parameters, their content type and every key of their bodies, letter for letter
   (`nido.platform.docker-api`). Everything else is refused by name. What it passes on it writes
   itself, from what it read: the head, the query and every JSON body, in both modes — so the
   runtime never reads a byte the gate did not judge, but a build's tar and a taken-over stream.

   It passes an endpoint only where the allowlist names it, refuses every container create that
   asks for more than a Job's container may have — privileged, added capabilities, the host's
   network, pid, ipc, uts, user or cgroup namespace, devices, an unconfined security profile,
   another container's volumes, or a bind mount outside the allowed paths — and acts on a container
   only where it is one of its own: in `:clutch` mode one labelled nido.clutch=<its clutch>
   (a gate that names no clutch does not serve); in `:ci` mode one named ci-*, created only under such a
   name, whose bind mounts must lie under the asker's worktree and are rewritten into a
   volume-subpath mount of the code volume — CI's containers are the runtime's siblings, which see no path of the
   CI asker's own. It sets no deadline on a connection: a build, a log follow or an attach streams
   through for as long as it runs.

   One connection carries one request (`relay!`): its declared body goes to the runtime and nothing
   after it, whatever the request was, until the runtime's own answer takes the connection over —
   101, or a raw stream's head on a route that can be taken over. Until then what else the client
   writes stays unread in its connection; any other answer is passed back, and both connections
   closed. Expect: 100-continue is answered here, and the answer to a body the runtime refuses
   early reaches the client, whose remaining bytes are read and dropped for a while.

   Who may do what is read from what its asker cannot choose: a caller's container by its address
   on the gate's network — which no container there can take from another, since every one nido
   starts or either gate creates is without NET_RAW (`without-raw-sockets`) and none is given
   NET_ADMIN — and its nido.role label: the core's, a role's or a chat's the gate lets nobody else give a container —
   not in a create, and not through an image's own labels, which it overrides
   (`without-image-roles`); a container acted on by the id the gate read it under, which is what it
   passes on. A container's NAME only ever costs a right. A volume or a network is judged and passed
   on by its name, which nothing can rename: one removed and made again by another asker of the
   clutch's between the two is the one used. A bind's source is judged as it is written: a symlink
   the asker made in its worktree may lead a mount elsewhere on the code volume, which every session
   of the clutch mounts whole anyway.

   Volumes are created only with the local driver and no options (a local volume's options can
   bind any host path), named as the clutch's own; a container mounts only the clutch's own named
   volumes (`own-volume?`) and no volume driver's configuration; it joins, and is connected to,
   only the clutch's own networks (never the API network by a connect); it removes only its own
   volumes and networks (never a machine-wide volume the clutch shares). A clutch's own name is
   nido-<clutch> or nido-<clutch>-…, and never one of a longer clutch on the runtime (nido-a-b-… is
   clutch a-b's, not a's). A create keeps the runtime's masked and read-only system paths, its
   default seccomp, AppArmor and label confinement, its runtime and capability set, and publishes
   a port only on 127.0.0.1. An exec is never privileged; in :clutch mode it names no root user —
   it runs as the container's own user, which is the clutch's for every container nido starts.
   A build never runs on the host's network where its query says so. A build runs
   on the default bridge, none, or in :ci mode a ci-* network of the asker's (`build-network-why`).
   What a build inside BuildKit's own stream asks for no gate reads: the clutch's gate passes /session
   and /grpc whatever the runtime's builder grants, so to nido's own verbs, its only callers there, the
   host's network is refused by the daemon's setting alone.

   The boundary the gates hold is the runtime's host and its daemon: nothing that passes through
   them gets root on the host, a host path, the raw socket, or code into the gate. A gate's code
   never comes from inside its clutch: no route of a gate's replaces one, no caller creates or
   renames a container to a gate's name, and the gates are replaced only by the person, from the
   runtime's host with its own socket (`nido:runtime:gates:replace`). Root inside a container that
   keeps the defaults above is not root on the host, so a CI container may run as root, and an
   exec into one may too. A create carries no negative out-of-memory score, no disabled
   out-of-memory kill, and no cgroup parent but nido's own slices (none in :ci mode), the clutch's
   core aside (`oom-refusals`).

   In :clutch mode the gate knows which of the clutch's containers asks — the one on its API
   network the connection comes from — and holds the clutch's own containers for its core and its
   upgrader (`clutch-privileged?`): only they create, rename to or act on (but to read) a role's
   container (nido-<c>-core|intake|dashboard|cli|upgrade), create a container on the API network,
   build, tag or pull a release, census or anchor image (nido:*, nido-runtime*, nido-census*,
   nido-pin:*), remove an image, connect or disconnect a role's container from a network, or create
   a container that mounts the clutch's secrets volume, its control volume (but its images/
   subpath, which a verb's container records image ids in) or a cutover's history — each history
   root bound exactly, never a path below it (`privileged-mount-refusals`); intake and a verb's
   container do not (`role-refusals`, `act-refusals`). Nobody mounts the volume of the clutch's
   signing key through the gate, and its signer's socket only a container that commits does —
   a role, a verb's, a session, a Job off the CI network — read-only; a declared service never
   (`signer-refusals`). A verb's container still builds and tags a
   session's image (nido-session-*, nido-ref:*): it chooses every session container's image
   anyway — parity inside a clutch.

   In :ci mode the gate knows who asks — the container on its CI network the connection comes
   from, labelled the clutch's, working in a worktree under the code root (`asker-scope`) — and
   answers nothing to a caller it cannot name, as the clutch's gate does. Only ci-* names throughout — a container created
   unnamed is named ci-… by the gate — each container, network and volume created labelled
   nido-ci.owner=<clutch>:<worktree> and acted on only by that asker; binds only under the asker's
   worktree and its temporary directory (`ci-tmpdir`); no nido.* label on
   anything it creates, nor one the runtime reads: none a request says (`label-refusals`), and one an
   image carries set to nothing (`without-image-roles`). What a build's own steps run in, the
   runtime creates and labels as the Dockerfile says, unseen by the gate: such a container is
   nobody to the core, since its name is none nido gives (`fits-name?`); no port a dashboard is published
   on (`port-refusals`); a rename only to a ci-*
   name; every container capped as a Job is (`ci-capped`: memory — at most what the project declares
   one may take, which the core puts on the CI Job's container, `ci-memory-label` — out-of-memory
   score, the Jobs' cgroup parent); no build, tag, pull or import of an image of nido's by name (`nido-ref?`); and
   BuildKit's /session and /grpc only where the runtime's builder refuses the host's network
   (`builder-entitlement`), which the gate cannot see inside the stream. Inside /grpc a build may
   name its output anything, nido's names and its bases' among them: what holds there is that
   nothing nido runs resolves an image by a tag (`nido.platform.runtime/pin-image`), and nothing
   nido builds is built on one — the runtime image pulls its external bases by digest, and a
   release, census or session image is built FROM a content id (`tasks.nido-container/build-images!`).
   Nor is BuildKit's cache trusted: a build inside /grpc can import cache metadata of its own making
   into the cache every build on the runtime shares, so the runtime image and the release on it —
   what the gates and every role run — are built with no layer taken from a cache (`--no-cache`).

   HIDES the socket, how a request is relayed, and the rules of who may do what; `decide`,
   `create-refusals` and `ci-rewrite` are pure, and `serve!` is the proxy."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [nido.platform.docker-api :as api]
            [nido.platform.plain-http :as http]
            [nido.platform.vcs-guard :as vcs-guard])
  (:import [java.io BufferedInputStream ByteArrayOutputStream InputStream OutputStream]
           [java.net InetSocketAddress ServerSocket Socket StandardProtocolFamily URLEncoder UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent Semaphore]))

;; ── the rules, pure ──────────────────────────────────────────────────────────

(defn- strip-version [path] (:path (api/split-version path)))

(defn ^{:malli/schema [:=> [:cat :string :string] :boolean]}
  hijack?
  "Whether a request of `method` on `path` is one the runtime may take the connection of over — an
   attach, an exec's start, BuildKit's session and gRPC — and so the only kind passed with its
   Upgrade. Whether it did is read from its answer (`taken-over?`). Pure."
  [method path]
  (boolean (some->> (strip-version path) (api/endpoint method) :hijack?)))

(defn ^{:malli/schema [:=> [:cat :string :string] :map]}
  decide
  "What the gate does with a request of `method` on `path` (its query apart): {:pass true} for an
   endpoint it passes as it is, {:list true} for the container listing, {:create true},
   {:volume-create true}, {:network-create true}, {:network-connect n} or {:exec-create id} for one
   whose body it must read, {:container id :action a} (a the route's last part — json, start, stop,
   rename … — or delete) or {:exec id} for one acting on a container it must first know is its own, {:volume-delete v} or {:network-delete n} for a removal of one it must
   first know is its own, {:image-delete name} for an image removal (`image-delete-refusals`),
   {:image-tag name} for a tag put on an image, else {:refuse why}. Pure."
  [method path]
  (let [{p :path refused :refused} (api/split-version path)
        {:keys [is names]} (when p (api/endpoint method p))]
    (cond
      refused {:refuse refused}
      (nil? is) {:refuse (str method " " p " is not an endpoint the gate passes")}
      (= :container is) {:container (first names) :action (or (second names) "delete")}
      :else {is (or (first names) true)})))

(def owner-label
  "The label the CI gate puts on every container, network and volume it creates, naming the asker
   it is the asker's — <clutch>:<worktree>. A caller never sets it."
  "nido-ci.owner")

(def maker-label
  "The label beside `owner-label` that names the container that asked for it: a CI Job's or a
   session's, which one worktree may both have. A caller never sets it."
  "nido-ci.by")

(def ci-memory-label
  "The label the core gives a CI Job's container: the most memory, in bytes, one container its CI
   creates may take, as the project declares it (`nido.platform.enclosure.container`). What CI
   creates carries no nido.* label (`label-refusals`), and a container's labels are fixed as it is
   created, so no run changes its own."
  "nido.ci-memory")

(def ^{:malli/schema [:vector :string]} turn-vars
  "The variables the core sets on a turn's Job to say which turn it is, each of which it labels the
   Job's container with (`turn-label`)."
  ["NIDO_CORE_WS" "NIDO_CORE_WORK" "NIDO_CORE_UNIT" "NIDO_CORE_JOB" "NIDO_CORE_DEADLINE"])

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  turn-label
  "The label a Job's container carries variable `k` of `turn-vars` under. Pure."
  [k]
  (str "nido.core." k))

(def enclosure-label
  "The label of a Job's container that names its Enclosure, which is its name too."
  "nido.enclosure")

(def token-label
  "The label of a container that may ask the core: its token's SHA-256."
  "nido.token-sha")

(def opener-label
  "The label of a Job's container that names the container that asked for it."
  "nido.opener")

(def ^{:malli/schema [:vector :string]} nido-labels
  "Every label nido gives a container of its own: what the core and the gates read as saying whose
   and what one is. A label a source of nido's reads or writes and this does not hold fails the
   suite (nido.platform.docker-gate-test), since an image could then say it (`without-image-roles`)."
  (into ["nido.clutch" "nido.role" enclosure-label "nido.session" "nido.service" "nido.chat.role" token-label
         opener-label ci-memory-label "nido.attempt" "nido.verb" "nido.user" "nido.port" "nido.volumes" "nido.release"
         "nido.history" "nido.zone" "nido.pin" "nido.ref" "nido.import.holder" "nido.import.by"]
        (map turn-label) turn-vars))

(def ^:private gates-own
  "The labels the gate alone says."
  #{owner-label maker-label})

(defn- nidos-or-runtimes?
  "Whether label `k` is one nothing CI makes carries: nido's, or one the runtime itself reads."
  [k]
  (or (str/starts-with? (str k) "nido.") (str/starts-with? (str k) "dev.orbstack.")))

(defn- label-refusals
  "Why the labels `labels` (a map) of `what` CI creates are refused, or []: nido.* labels are what nido
   knows its own by — a network labelled nido.clutch names a clutch to every gate on the runtime
   (`clutches-on-runtime`) — the gate alone says whose it is and who asked for it (`gates-own`), and dev.orbstack.*
   ones the runtime itself reads, giving a container a host name of its choice."
  [what labels]
  (vec (for [k (map str (keys labels))
             :when (or (nidos-or-runtimes? k) (gates-own k))]
         (if (gates-own k)
           (str "the " k " label is the gate's to set")
           (str what " of CI's carries no label " k)))))

(defn- under? [root path]
  (let [r (str/replace (str root) #"/+$" "")
        p (str path)]
    (and (seq r) (str/starts-with? p "/") (not (str/includes? p "/../"))
         (not (str/ends-with? p "/..")) (or (= p r) (str/starts-with? p (str r "/"))))))

(def ^:private bind-options
  "The options a Binds entry may carry: none relabels a host path or shares its mounts."
  #{"ro" "rw" "nocopy" "cached" "delegated" "consistent" "private" "rprivate"})

(defn- parse-bind
  "Binds entry `b` as {:src :dst :opts}, or nil where it is not <source>:</path>[:<options>] with
   options of `bind-options` alone."
  [b]
  (let [[src dst opts :as parts] (str/split (str b) #":" -1)
        opts (when opts (str/split opts #"," -1))]
    (when (and (<= 2 (count parts) 3) (seq src) (str/starts-with? dst "/") (every? bind-options opts))
      {:src src :dst dst :opts (set opts)})))

(defn- path? [src] (str/starts-with? (str src) "/"))

(defn- bind-sources
  "Every host path a create's HostConfig binds: each Binds entry whose source is a path, and each
   Mounts entry of type bind."
  [host-config]
  (concat (filter path? (keep (comp :src parse-bind) (get host-config "Binds")))
          (keep (fn [m] (when (= "bind" (get m "Type")) (str (get m "Source")))) (get host-config "Mounts"))))

(defn- writable-bind-sources
  "The host paths a create's HostConfig binds writable: a Binds entry whose source is a path and
   whose options carry no `ro`, and a bind Mounts entry not ReadOnly."
  [host-config]
  (concat (keep (fn [b] (let [{:keys [src opts]} (parse-bind b)] (when (and (path? src) (not (contains? opts "ro"))) src)))
                (get host-config "Binds"))
          (keep (fn [m] (when (and (= "bind" (get m "Type")) (not (true? (get m "ReadOnly"))))
                          (str (get m "Source"))))
                (get host-config "Mounts"))))

(defn- host-ns? [v] (let [v (str v)] (or (= "host" v) (str/starts-with? v "container:"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe [:sequential :string]] [:maybe :string]] :boolean]}
  own-name?
  "Whether `n` is a name of clutch `clutch`'s own — nido-<clutch> or nido-<clutch>-… — and not
   one of a longer clutch among `others` (the clutches on the runtime, as their networks' labels
   name them), whose names it would otherwise prefix: nido-a-b-machine is clutch a-b's, not a's.
   Where `clutch` is nil, any nido-… name. Pure."
  [clutch others n]
  (let [n (str n)
        of? (fn [c] (or (= n (str "nido-" c)) (str/starts-with? n (str "nido-" c "-"))))]
    (boolean
     (if clutch
       (and (of? clutch)
            (not-any? (fn [o] (and (str/starts-with? (str o) (str clutch "-")) (of? o))) others))
       (str/starts-with? n "nido-")))))

(defn- ci-owned?
  "Whether ci-* resource `n` of `kind` (\"volumes\" or \"networks\") is the asker's under `cfg`: its
   owner as the gate read it (`:owners`, kind → name → {:exists? :owner}) names the asker, or it does
   not exist yet. A volume and a network may bear one name, each its own maker's. A name the gate
   read nothing of under that kind is not. Pure."
  [{:keys [owner owners]} kind n]
  (let [r (get-in owners [kind (str n)])]
    (boolean (and (seq owner) r (or (not (:exists? r)) (= owner (:owner r)))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :boolean]}
  own-volume?
  "Whether named volume `v` is one a container the gate creates may mount: in :clutch mode one of
   the clutch's own — one the gate is told the clutch's (`:volumes`: the machine-wide ones it
   shares), or named as the clutch's (`own-name?`) — and in :ci mode one named ci-… that is the
   asker's (`ci-owned?`). Pure."
  [{:keys [mode clutch volumes others] :as cfg} v]
  (let [v (str v)]
    (boolean
     (and (seq v)
          (if (= :ci mode)
            (and (str/starts-with? v "ci-") (ci-owned? cfg "volumes" v))
            (or (some #{v} volumes)
                (and (own-name? clutch others v)
                     ;; a clutch may be named <c>-signer: its volumes are then named as another's signer's are
                     (not-any? (fn [o] (and (not= o clutch) (some #{v} (vals (vcs-guard/signer-volumes (str o)))))) others))))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :boolean]}
  own-network?
  "Whether network `n` (by name) is one the gate lets a container join: the runtime's default
   bridge or none, else in :clutch mode the clutch's own (`own-name?`) and in :ci mode one named
   ci-… that is the asker's (`ci-owned?`). Pure."
  [{:keys [mode clutch others] :as cfg} n]
  (let [n (str n)]
    (boolean
     (or (#{"" "default" "bridge" "none"} n)
         (if (= :ci mode)
           (and (str/starts-with? n "ci-") (ci-owned? cfg "networks" n))
           (own-name? clutch others n))))))

(defn- joins?
  "Whether a container or a build may be put on network `n` under `cfg`: one of `own-network?`, and in
   :ci mode one that exists — a ci-* name nobody holds yet may be another asker's by the time the
   runtime looks."
  [{:keys [mode owners] :as cfg} n]
  (and (own-network? cfg n)
       (or (not= :ci mode) (not (str/starts-with? (str n) "ci-")) (boolean (:exists? (get-in owners ["networks" (str n)]))))))

(defn- named-binds
  "The named volumes a create's Binds mount (`name:/path`), each Binds entry whose source is no path."
  [host-config]
  (remove path? (keep (comp :src parse-bind) (get host-config "Binds"))))

(defn- volume-refusals
  "Why a create's volume mounts are refused under `cfg`: a volume driver's configuration (which
   can bind any host path), a path inside a volume that climbs with .., labels CI gives nothing
   (`label-refusals`) on the volume a mount makes, or a named volume not its own (`own-volume?`)."
  [cfg hc]
  (concat
   (for [m (get hc "Mounts") :when (= "volume" (get m "Type"))
         :when (seq (get-in m ["VolumeOptions" "DriverConfig"]))]
     (str "a volume mount's driver configuration is refused (" (get m "Target") ")"))
   ;; the runtime refuses one that leaves the volume; which volume is mounted is not left to it
   (for [m (get hc "Mounts")
         :let [sub (str (get-in m ["VolumeOptions" "Subpath"]))]
         :when (some #{".."} (str/split sub #"/"))]
     (str "a volume's path " sub " climbs with .. and is refused (" (get m "Target") ")"))
   (for [m (get hc "Mounts")
         :let [labels (get-in m ["VolumeOptions" "Labels"])]
         why (label-refusals "a mount's volume" (cond-> labels (not= :ci (:mode cfg)) (select-keys gates-own)))]
     why)
   (for [m (get hc "Mounts") :when (= "volume" (get m "Type"))
         :let [src (get m "Source")] :when (and (seq (str src)) (not (own-volume? cfg src)))]
     (str "volume " src " is not one of the " (if (= :ci (:mode cfg)) "CI's" "clutch's")))
   (for [src (named-binds hc) :when (not (own-volume? cfg src))]
     (str "volume " src " is not one of the " (if (= :ci (:mode cfg)) "CI's" "clutch's")))
   (when (seq (get hc "VolumeDriver")) ["a volume driver is refused"])))

(defn- network-refusals [cfg body hc]
  (concat
   (let [m (get hc "NetworkMode")]
     (when (and (seq (str m)) (not (host-ns? m)) (not (joins? cfg m)))
       [(str "network " m " is not one the gate lets a container join")]))
   (for [n (keys (get-in body ["NetworkingConfig" "EndpointsConfig"])) :when (not (joins? cfg n))]
     (str "network " n " is not one the gate lets a container join"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] :string]}
  ci-tmpdir
  "The temporary directory a CI asker working in `root` is given, on the code volume below
   `code-root` — <code-root>/.ci-tmp/<root below code-root, written as one name: _ as __, then / as
   _->: what its CI binds from a mktemp lie under, and no other asker's, since no two worktrees are
   written alike (a/b is a_-b, a--b itself, a_-b a__-b). Pure."
  [code-root root]
  (let [cr (str/replace (str (or code-root "/nido/code")) #"/+$" "")
        rel (if (str/starts-with? (str root) (str cr "/")) (subs (str root) (inc (count cr))) (str root))]
    (str cr "/.ci-tmp/" (-> rel (str/replace #"^/+|/+$" "") (str/replace "_" "__") (str/replace #"/+" "_-")))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe :map]]}
  asker-scope
  "Who a CI gate's caller is, from `inspect` (its container's JSON as the runtime reads it): its
   worktree — the directory it works in, under the code root and not the code root itself nor its
   .ci-tmp — the owner its CI's resources are labelled with, and its own name, {:root :owner :by}; nil for a container
   not of the gate's clutch, or working anywhere else, which the gate answers nothing. With
   :memory, the most one container it creates may take, where the core labelled it with one
   (`ci-memory-label`). Pure."
  [{:keys [clutch code-root]} inspect]
  (let [cr (str/replace (str (or code-root "/nido/code")) #"/+$" "")
        wd (str/replace (str (get-in inspect ["Config" "WorkingDir"])) #"/+$" "")]
    (when (and inspect (seq clutch)
               (= clutch (get-in inspect ["Config" "Labels" "nido.clutch"]))
               (under? cr wd) (not= cr wd) (not (under? (str cr "/.ci-tmp") wd)))
      (let [by  (str/replace (str (get inspect "Name")) #"^/" "")
            cap (some->> (get-in inspect ["Config" "Labels" ci-memory-label]) str (re-matches #"[1-9][0-9]{0,15}") parse-long)]
        (cond-> {:root wd :owner (str clutch ":" wd)} (seq by) (assoc :by by) cap (assoc :memory cap))))))

(def ^:private kept-security-opts
  "The only SecurityOpt entries a create may carry: no-new-privileges, which confines further.
   Every other — a seccomp profile of the caller's (unconfined or its own JSON), an AppArmor
   profile, an SELinux label, systempaths, writable cgroups, no-new-privileges=false — loosens or
   replaces the runtime's confinement."
  #{"no-new-privileges" "no-new-privileges=true" "no-new-privileges:true"})

(defn- host-ports
  "The range of host ports a binding's HostPort asks for — `<p>` or `<p>-<q>` — as [lo hi], [] where
   it leaves the port to the runtime, nil where it is neither."
  [v]
  (let [v (str v)]
    (if (= "" v)
      []
      (when-let [[_ lo hi] (re-matches #"(\d{1,5})(?:-(\d{1,5}))?" v)]
        [(parse-long lo) (parse-long (or hi lo))]))))

(defn- port-refusals
  "Why a create's published ports are refused under `cfg`: every binding is to 127.0.0.1 (or ::1), and
   publishing every exposed port is refused — anything else listens on the runtime host's
   interfaces, the devbox's external ones among them. In :ci mode a binding also takes no port a
   clutch's dashboard is published on (`:dashboards`, as the gate read them of the runtime), on
   either address: what answers there is what the person opens as nido. Where the gate could not
   read them (nil), CI publishes nothing."
  [{:keys [mode dashboards]} hc]
  (concat
   (when (true? (get hc "PublishAllPorts")) ["publishing every exposed port is refused"])
   (when (= :ci mode)
     (for [[port bs] (get hc "PortBindings") b bs
           :let [asked (get b "HostPort") [lo hi :as range] (host-ports asked)
                 why (cond (nil? range) (str "is published on " (pr-str asked) ", which is no port")
                           (nil? dashboards) "is not published: the runtime did not say which ports the dashboards hold"
                           (and lo (some #(<= lo % hi) dashboards)) (str "is not published on " asked ": a clutch's dashboard holds it"))]
           :when why]
       (str "port " port " " why)))
   (for [[port bs] (get hc "PortBindings") b bs
         :let [ip (str (get b "HostIp"))]
         :when (not (#{"127.0.0.1" "::1"} ip))]
     (str "port " port " is published only on 127.0.0.1, not on " (if (seq ip) ip "every interface")))))

(defn- joinable?
  "Whether `mode` (a NetworkMode) is another container's network a CI create may join: in :ci
   mode, one of the asker's own ci-* containers (`:joinable`, as the gate read them) — compose's
   network_mode: service:<x>. Pure."
  [{:keys [mode joinable]} m]
  (let [m (str m)]
    (boolean (and (= :ci mode) (str/starts-with? m "container:") (contains? (set joinable) (subs m 10))))))

(def ^:private role-names
  "The part after nido-<c>- of the names of a clutch's own containers — its roles and its
   upgrader — which only its core and its upgrader create, rename to, or act on but to read."
  #{"core" "intake" "dashboard" "cli" "upgrade"})

(def ^:private making-name
  "The part after nido-<c>- of the names of the containers that make what a release goes on from, each
   named for its upgrade's id (`nido.platform.runtime/start-maker!`, `run-release!`): the maker, which
   acts for the upgrade before its upgrader starts, and the one of the new release's image it runs, which
   an import runs as well."
  #"data-import|(make|data)-((land|prep)-[0-9a-f]{12}|\d{8}-\d{6}(-\d{3})?-[0-9a-f]{6})")

(def ^:private gate-names
  "The part after nido-<c>- of a clutch's gates' names and its signer's: no caller of a gate creates
   or renames to them — they are made and replaced from the runtime's host alone, with its own
   socket."
  #{"gate" "ci-gate" "gate-replace" "signer"})

(def ^:private chat-role
  "The nido.role label of a chat's agent's container, which the core alone creates
   (`nido.platform.chat`): its nido.chat.role says what the core lets it ask."
  "chat")

(def ^:private role-labels
  "The nido.role labels of a clutch's own containers (`role-names`), of the short ones a bring-up,
   an upgrade (its maker and that one's data container among them) or an import runs, which hold the clutch's volumes whole — its secrets among them — and
   of a chat's agent's."
  #{"core" "intake" "dashboard" "cli" "upgrade" "setup" "import" "volume-init" "keep-check" "register" "copy-in" "import-home"
    "make" "data" chat-role})

(def ^:private read-actions
  "The acts on a container that only read it, which any caller of the clutch's gate may make on
   one of the clutch's own."
  #{"json" "top" "stats" "logs" "changes" "wait"})

(def ^:private end-actions
  "The acts that end a container, which any caller of the clutch's gate may make on a chat's agent's:
   the verb container that takes a session down ends its chats with it."
  #{"stop" "kill" "delete"})

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :any] [:maybe :keyword]]}
  reserved-name
  "What container name `n` is of clutch `clutch`'s: :gate for one of its gates' or its signer's (`gate-names`),
   :role for one of its roles', its upgrader's (`role-names`) or its makings' (`making-name`) — each also with -prev, -setup or
   -import after it — or for a chat's agent's (`nido.platform.chat`), else nil. Pure."
  [clutch n]
  (let [n (str/replace (str n) #"^/" "")
        pre (str "nido-" clutch "-")]
    (when (and (seq clutch) (str/starts-with? n pre))
      (let [base (str/replace (subs n (count pre)) #"-(prev|setup|import)$" "")]
        (cond (gate-names base) :gate
              (role-names base) :role
              (some #(re-matches making-name %) [base (subs n (count pre))]) :role
              (re-matches #"chat-[0-9a-f]{16}" base) :role)))))

(def ^:private job-name
  "The name of a Job's container: its Enclosure's id (`nido.platform.enclosure.container`)."
  #"nido-ctr-[0-9a-f]{16}")

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string] [:maybe [:map-of :string :string]]] :boolean]}
  fits-name?
  "Whether `n` is the name nido gives the container of clutch `clutch` its `labels` say it is — a
   Job's its Enclosure's id, a chat's agent's and a session's as each is named, a project's service's after what it serves, a role's its own —
   by the rules a create or a rename through a gate is held to (`reserved-name`, `job-name`,
   `own-name?`). Labels alone make a container none: a classic build runs each step in a container
   labelled as its Dockerfile says, which no gate sees and the runtime names. Pure."
  [clutch n labels]
  (let [n    (str/replace (str n) #"^/" "")
        role (not-empty (get labels "nido.role"))
        encl (not-empty (get labels enclosure-label))
        pre  (str "nido-" clutch "-")]
    (boolean
     (and (seq clutch) (= clutch (get labels "nido.clutch"))
          (cond
            (= chat-role role) (and (= :role (reserved-name clutch n)) (str/starts-with? n (str pre "chat-")))
            (= "session" role) (let [[project session] (str/split (str (get labels "nido.session")) #"/" 2)
                                     ;; a name too long is cut, a hash after it (`nido.session.container/container-name`)
                                     of (str pre project "-")]
                                 (and (seq project) (seq session) (own-name? clutch [] n) (nil? (reserved-name clutch n))
                                      (str/starts-with? n (subs of 0 (min 54 (count of))))))
            ;; `nido.session.declared/container-name`
            (= "service" role) (let [[project svc] (str/split (str (get labels "nido.service")) #"/" 2)]
                                 (and (seq project) (seq svc) (= n (str pre project "-" svc))
                                      (nil? (reserved-name clutch n))))
            (#{"make" "data"} role) (and (= :role (reserved-name clutch n)) (str/starts-with? n (str pre role "-")))
            role (and (role-names role) (= n (str pre role)))
            encl (and (= encl n) (re-matches job-name n))
            :else false)))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string]] :boolean]}
  names-its-own?
  "Whether `n` is a name only nido and the callers of clutch `clutch`'s gate give a container: one of
   the clutch's own (nido-<clutch>-…), or a Job's. A container that carries the clutch's label under
   any other is not known to be the clutch's: a classic build's step carries what its Dockerfile
   says, whichever clutch's build it is, under a name the runtime makes up. Pure."
  [clutch n]
  (let [n (str/replace (str n) #"^/" "")]
    (boolean (and (seq clutch) (or (str/starts-with? n (str "nido-" clutch "-")) (re-matches job-name n))))))

(defn- nameable?
  "Whether a caller of clutch `clutch`'s gate may give a container name `n`, at its create or by a
   rename: one of the clutch's own (`own-name?`), or a Job's. Which of the clutch's own is left to
   nobody or to its core is `reserved-name`'s."
  [{:keys [clutch others]} n]
  (boolean (or (not (seq clutch)) (own-name? clutch others n) (re-matches job-name (str n)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :map]] :boolean]}
  clutch-privileged?
  "Whether the clutch gate's caller, its container as the runtime answers it (`inspect`), is the
   clutch's core or its upgrader — the maker of what the upgrader's release goes on from being one:
   labelled the clutch's, and nido.role=core, upgrade or make. A label
   stays as it was at the container's create, and through the gate only the core and the upgrader
   create one so labelled (`role-refusals`) — nor does an image's own label make one
   (`without-image-roles`). Its name says nothing: a container can be renamed. Pure."
  [clutch inspect]
  (let [labels (get-in inspect ["Config" "Labels"])]
    (boolean (and (seq clutch) (= clutch (get labels "nido.clutch"))
                  (#{"core" "upgrade" "make"} (get labels "nido.role"))))))

(defn- role-container?
  "Whether a container, as `inspect` reads it, is one of clutch `clutch`'s own (`reserved-name`, or
   labelled with a role of `role-labels`)."
  [clutch inspect]
  (boolean (and inspect (or (reserved-name clutch (get inspect "Name"))
                            (role-labels (get-in inspect ["Config" "Labels" "nido.role"]))))))

(defn- api-network-named? [cfg body hc]
  (let [api (str "nido-" (:clutch cfg) "-api")]
    (boolean (or (= api (str (get hc "NetworkMode")))
                 (contains? (set (keys (get-in body ["NetworkingConfig" "EndpointsConfig"]))) api)))))

(defn- trimmed [p] (let [t (str/replace (str p) #"/+$" "")] (if (seq t) t "/")))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  privileged-mount-refusals
  "Why a clutch-gate create's mounts (HostConfig `hc`) are refused by who asks, under `cfg`
   ({:clutch :privileged? :history [path …] :ctl-volume :secrets-volume}): the clutch's secrets
   volume, its control volume — but, as a volume mount of its images/ subpath alone, which a verb's
   container records image ids in — and a bind of a cutover's history (`:history`) are mounted only
   by a container the clutch's core or its upgrader creates; and a history root is bound exactly,
   never a path below it, since the history trees hold absolute symlinks to host paths outside
   them, which a bind's source would follow on the runtime's host. (A symlink inside a bound tree
   is read in the container's own namespace, where it names the container's paths, not the host's:
   harmless.) [] in :ci mode, or for a gate that names no clutch. Pure."
  [{:keys [mode clutch privileged? history ctl-volume secrets-volume]} hc]
  (if (or (= :ci mode) (not (seq clutch)))
    []
    (let [ctl (or ctl-volume (str "nido-" clutch "-ctl"))
          secrets (or secrets-volume (str "nido-" clutch "-secrets"))
          roots (set (map trimmed history))
          vol-mounts (concat (for [m (get hc "Mounts") :when (= "volume" (get m "Type"))]
                               [(str (get m "Source")) (get-in m ["VolumeOptions" "Subpath"])])
                             (for [src (named-binds hc)] [src nil]))]
      (vec
       (concat
        (when-not privileged?
          (concat
           (for [[v _] vol-mounts :when (= v secrets)]
             (str "only the clutch's core and its upgrader mount its secrets volume " v))
           (for [[v sub] vol-mounts :when (and (= v ctl) (not= "images" (str sub)))]
             (str "only the clutch's core and its upgrader mount its control volume " v
                  " (another container its images/ subpath alone)"))
           (for [src (bind-sources hc) :when (roots (trimmed src))]
             (str "only the clutch's core and its upgrader bind the clutch's history " src))))
        (for [src (bind-sources hc)
              :let [t (trimmed src)]
              :when (and (not (roots t)) (some #(under? % t) roots))]
          (str "a bind of " src " is below a history root: a history root is bound whole, never a path below it")))))))

(def ^:private committing-roles
  "The nido.role labels of the containers that commit for the clutch, and so are given its signer's
   socket: its own, a verb's, a session's and a chat's agent's. A Job carries nido.enclosure instead."
  #{"core" "intake" "dashboard" "cli" "upgrade" "make" "verb" "session" "chat"})

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  signer-refusals
  "Why a clutch-gate create of `body` is refused for what it mounts of the clutch's signer
   (`nido.platform.vcs-guard/signer-volumes`), whoever asks: the key's volume, always — only the
   runtime's host starts the signer; and the socket's, but read-only, as a volume mount, in a
   container that commits: one labelled with a role of `committing-roles`, or a Job
   (nido.enclosure) not on the CI network. A declared service, or a container that says nothing of
   what it is, gets neither. [] in :ci mode, whose callers mount ci-* volumes alone
   (`own-volume?`), or for a gate that names no clutch. Pure."
  [{:keys [mode clutch]} body]
  (if (or (= :ci mode) (not (seq clutch)))
    []
    (let [hc     (or (get body "HostConfig") {})
          labels (or (get body "Labels") {})
          {:keys [socket key]} (vcs-guard/signer-volumes clutch)
          mounts (filter #(and (= "volume" (get % "Type")) (#{socket key} (str (get % "Source")))) (get hc "Mounts"))
          binds  (filter #{socket key} (named-binds hc))
          named  (set (concat (map #(str (get % "Source")) mounts) binds))
          role   (get labels "nido.role")
          ci     (str "nido-" clutch "-ci")
          ci?    (or (= ci (str (get hc "NetworkMode")))
                     (contains? (set (keys (get-in body ["NetworkingConfig" "EndpointsConfig"]))) ci))
          commits? (if (some? role)
                     (committing-roles role)
                     (and (seq (str (get labels "nido.enclosure"))) (not ci?)))]
      (cond-> []
        (named key) (conj (str "nothing mounts the volume of the clutch's signing key " key " but its signer, which the runtime's host starts"))
        (and (named socket) (not commits?))
        (conj (str "the clutch's signer " socket " is given only to what commits: a role, a session, a Job off the CI network — not "
                   (cond role (str "a " role) ci? "a CI Job" :else "a container that says nothing of what it is")))
        (and (named socket) (or (some #{socket} binds)
                                (some #(and (= socket (str (get % "Source"))) (not (true? (get % "ReadOnly")))) mounts)))
        (conj (str "the clutch's signer " socket " is mounted read-only, as a volume mount"))))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:vector :string]]}
  role-refusals
  "Why a clutch-gate create of `body` named by `query` is refused by who asks it, under `cfg`
   (:privileged? — the clutch's core or its upgrader, `clutch-privileged?`): a gate's name, or one
   not the clutch's (`nameable?`), for every caller; and for any other caller — intake, a verb's container — a role's name, a role's
   nido.role label (`role-labels`), or the API network. [] in :ci mode, or for a gate that names no
   clutch. Pure."
  [{:keys [mode clutch privileged?] :as cfg} body query]
  (if (or (= :ci mode) (not (seq clutch)))
    []
    (let [kind (reserved-name clutch (get query "name"))
          hc (or (get body "HostConfig") {})]
      (cond-> []
        (and (seq (get query "name")) (nil? kind) (not (nameable? cfg (get query "name"))))
        (conj (str "a container is created only under a name of the clutch's, not " (get query "name")))
        (= :gate kind) (conj "a gate's name, as the signer's, is the runtime host's to give: they are replaced from there alone")
        (and (not privileged?) (= :role kind))
        (conj "only the clutch's core and its upgrader create the clutch's own containers")
        (and (not privileged?) (role-labels (get-in body ["Labels" "nido.role"])))
        (conj (str "only the clutch's core and its upgrader create a container labelled nido.role="
                   (get-in body ["Labels" "nido.role"])))
        (and (not privileged?) (api-network-named? cfg body hc))
        (conj "only the clutch's core and its upgrader create a container on the API network")))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :string :map] [:vector :string]]}
  act-refusals
  "Why act `action` (`decide`'s :action: json, start, rename, delete …) with query `query` on the
   container `inspect` reads is refused by who asks, under `cfg`: in :ci mode a rename to a name
   not ci-*; in :clutch mode a copy into or out of any container, which nothing of nido's asks for,
   a rename to a name no create may give (`nameable?`) or a gate's, and for a caller neither the clutch's core
   nor its upgrader (`clutch-privileged?`) a rename to a role's name, or any act on one of the
   clutch's own containers (`role-container?`) but a read (`read-actions`) or putting one an
   upgrade set aside back — its -prev renamed to its own name, and started — which revives only what
   the core or the upgrader made (intake's recovery of a cut-off core) — or, of a chat's agent's
   alone, one that ends it (`end-actions`). Pure."
  [{:keys [mode clutch privileged?] :as cfg} inspect action query]
  (let [to (str (get query "name"))]
    (if (= :ci mode)
      (cond-> []
        (and (= "rename" action) (not (str/starts-with? to "ci-")))
        (conj "a CI container is renamed only to a name starting ci-"))
      (let [from (str/replace (str (get inspect "Name")) #"^/" "")
            role (role-labels (get-in inspect ["Config" "Labels" "nido.role"]))
            ;; putting back one an upgrade set aside: a role's container — by its label — renamed
            ;; from its -prev to that role's own name, started. A chat's is never set aside.
            put-back? (or (and (= "start" action) (not= chat-role role))
                          (and (= "rename" action) role (= to (str "nido-" clutch "-" role)) (= from (str to "-prev"))))]
        (cond-> []
          (= "archive" action) (conj "a copy into or out of a container is passed to CI alone")
          (and (= "rename" action) (nil? (reserved-name clutch to)) (not (nameable? cfg to)))
          (conj (str "a container is renamed only to a name of the clutch's, not " to))
          (and (= "rename" action) (= :gate (reserved-name clutch to)))
          (conj "a gate's name, as the signer's, is the runtime host's to give: they are replaced from there alone")
          (and (not privileged?) (seq clutch) (= "rename" action) (= :role (reserved-name clutch to))
               (not put-back?))
          (conj "only the clutch's core and its upgrader rename a container to one of the clutch's own")
          (and (not privileged?) (seq clutch) (not (read-actions action)) (not put-back?)
               (not (and (= chat-role role) (end-actions action)))
               (role-container? clutch inspect))
          (conj (str "only the clutch's core and its upgrader act on " from " but to read it, or to put it back")))))))

(def ^:private nido-slices
  "The cgroup parents nido places its own Jobs', verbs' and sessions' containers under."
  #{"nido-jobs.slice" "nido-sessions.slice"})

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:vector :string]]}
  oom-refusals
  "Why a create's out-of-memory and cgroup settings (HostConfig `hc`) are refused under `cfg`,
   since each would defeat the ranking the kernel kills by (CLAUDE.md, where an out-of-memory kill
   lands): a negative OomScoreAdj, OomKillDisable, and a CgroupParent — in :clutch mode one but
   nido's own slices (`nido-slices`). The clutch's core — a create the core or the upgrader asks for
   (:privileged?) of a `body` labelled nido.role=core — is exempt. Pure."
  [{:keys [mode clutch privileged?]} hc body]
  (if (and (not= :ci mode) (seq clutch) privileged? (= "core" (get-in body ["Labels" "nido.role"])))
    []
    (let [adj (get hc "OomScoreAdj")
          parent (str (get hc "CgroupParent"))]
      (cond-> []
        (and (number? adj) (neg? adj)) (conj "a negative out-of-memory score is refused")
        (true? (get hc "OomKillDisable")) (conj "disabling the out-of-memory kill is refused")
        (and (seq parent) (or (= :ci mode) (not (nido-slices parent))))
        (conj (str "cgroup parent " parent " is refused"))))))

(defn- rule-refusals
  "Why a container create whose every key is known is refused by the gate's rules (`create-refusals`)."
  [{:keys [mode clutch binds root code-root] :as cfg} body query]
  (let [hc     (or (get body "HostConfig") {})
        labels (or (get body "Labels") {})
        ;; a cutover's history roots are passed exactly, and to the core and the upgrader alone
        ;; (`privileged-mount-refusals`)
        roots (set (map trimmed (:history cfg)))
        allowed (if (= :ci mode) (when (seq root) [root (ci-tmpdir code-root root)]) binds)]
    (cond-> []
      (and (= :ci mode) (not (seq root))) (conj "the CI gate names no asker for this connection")
      ;; unnamed, the gate names it ci-… itself (`ci-name`)
      (and (= :ci mode) (seq (get query "name")) (not (str/starts-with? (str (get query "name")) "ci-")))
      (conj "a CI container is created only under a name starting ci-")
      (= :ci mode) (into (label-refusals "a container" labels))
      (and (not= :ci mode) (or (empty? clutch) (not= clutch (get labels "nido.clutch"))))
      (conj (str "a container is created only labelled nido.clutch=" clutch))
      (true? (get hc "Privileged")) (conj "privileged containers are refused")
      (seq (get hc "CapAdd")) (conj (str "added capabilities are refused: " (str/join "," (get hc "CapAdd"))))
      (seq (get hc "Capabilities")) (conj "a capability set of the caller's is refused")
      (and (host-ns? (get hc "NetworkMode")) (not (joinable? cfg (get hc "NetworkMode"))))
      (conj "the host's or another container's network is refused")
      ;; what each may say, not what it may not: its own namespace, asked for or left unsaid
      (not (contains? #{nil ""} (get hc "PidMode"))) (conj "the host's or another container's pid namespace is refused")
      ;; the host's is made private for CI (`ci-rewrite`)
      (not (contains? (cond-> #{nil "" "none" "private" "shareable"} (= :ci mode) (conj "host")) (get hc "IpcMode")))
      (conj "the host's or another container's ipc namespace is refused")
      (not (contains? #{nil ""} (get hc "UTSMode"))) (conj "the host's uts namespace is refused")
      (not (contains? #{nil ""} (get hc "UsernsMode"))) (conj "the host's user namespace is refused")
      (not (contains? #{nil "" "private"} (get hc "CgroupnsMode"))) (conj "the host's cgroup namespace is refused")
      (seq (get hc "Devices")) (conj "devices are refused")
      (seq (get hc "DeviceRequests")) (conj "device requests are refused")
      (seq (get hc "DeviceCgroupRules")) (conj "device cgroup rules are refused")
      (some #(not (kept-security-opts %)) (get hc "SecurityOpt"))
      (conj (str "a security option loosening the runtime's confinement is refused: "
                 (str/join "," (remove kept-security-opts (get hc "SecurityOpt")))))
      ;; `--security-opt systempaths=unconfined` reaches the daemon as these, emptied
      (some? (get hc "MaskedPaths")) (conj "masked paths of the caller's are refused (systempaths)")
      (some? (get hc "ReadonlyPaths")) (conj "read-only paths of the caller's are refused (systempaths)")
      (not (contains? #{nil "" "runc"} (get hc "Runtime"))) (conj (str "runtime " (get hc "Runtime") " is refused"))
      true (into (port-refusals cfg hc))
      (seq (get hc "VolumesFrom")) (conj "another container's volumes are refused")
      (some #(not (#{"bind" "volume" "tmpfs"} (get % "Type"))) (get hc "Mounts"))
      (conj "only bind, volume and tmpfs mounts are passed")
      true (into (for [b (get hc "Binds") :when (not (parse-bind b))]
                   (str "bind " (pr-str b) " is not <source>:</path> with plain options")))
      true (into (for [src (bind-sources hc)
                       :when (and (not-any? #(under? % src) (remove nil? allowed))
                                  (not (and (not= :ci mode) (roots (trimmed src))))
                                  (not (and (not= :ci mode) (some #(under? % (trimmed src)) roots))))]
                   (str "a bind mount of " src " is outside the allowed paths")))
      ;; the runtime's cgroup tree is passed to be read: written, it would move the runtime's limits
      (not= :ci mode) (into (for [src (writable-bind-sources hc)]
                              (str "a bind mount of " src " is passed read-only only")))
      true (into (volume-refusals cfg hc))
      true (into (network-refusals cfg body hc))
      true (into (role-refusals cfg body query))
      true (into (privileged-mount-refusals cfg hc))
      true (into (signer-refusals cfg body))
      true (into (oom-refusals cfg hc body)))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:vector :string]]}
  create-refusals
  "Why a container create of `body` (its JSON as a map) named by `query` ({\"name\" …}) is refused
   under gate settings `cfg` — {:mode :clutch|:ci :clutch :binds :history :others :privileged?} in :clutch
   mode, {:mode :ci :code-root :root :owner :owners :joinable} in :ci mode, :root the asker's
   worktree — or [] where it is passed: first any key or value the gate does not know
   (`nido.platform.docker-api/body-refusals`), then the host-root knobs, the mounts, the networks, who asks
   (`role-refusals`, `privileged-mount-refusals`), the signer (`signer-refusals`) and the
   out-of-memory settings (`oom-refusals`). Pure."
  [cfg body query]
  (or (not-empty (api/body-refusals :container-create body))
      (rule-refusals cfg body query)))

(defn- signers-volume?
  "Whether volume `v` is one of the two of the clutch's signer (`nido.platform.vcs-guard/signer-volumes`)."
  [{:keys [clutch]} v]
  (boolean (some #{(str v)} (vals (vcs-guard/signer-volumes (str clutch))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  volume-create-refusals
  "Why a volume create of `body` is refused under `cfg`, or []: only the local driver with no
   options (a local volume's options can bind any host path — `type=none,o=bind,device=/`), named
   as one of its own (`own-volume?`) and never as its signer's, which the runtime's host makes. Pure."
  [cfg body]
  (cond-> (api/body-refusals :volume-create body)
    (not (contains? #{nil "" "local"} (get body "Driver"))) (conj (str "volume driver " (get body "Driver") " is refused"))
    (seq (get body "DriverOpts")) (conj "a volume's driver options are refused")
    (not (own-volume? cfg (get body "Name"))) (conj (str "a volume is created only under a name of its own, not "
                                                          (pr-str (get body "Name"))))
    (signers-volume? cfg (get body "Name"))
    (conj (str "volume " (get body "Name") " is the clutch's signer's, which the runtime's host makes"))
    true (into (label-refusals "a volume" (cond-> (get body "Labels") (not= :ci (:mode cfg)) (select-keys gates-own))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  network-create-refusals
  "Why a network create of `body` is refused under `cfg`, or []: a bridge network, named as one of
   its own (`own-network?`, the default names aside), and labelled as no other clutch's — in :ci mode
   with no nido.* label at all (`label-refusals`) — since a network's nido.clutch label is what names
   a clutch to every gate on the runtime (`clutches-on-runtime`). Pure."
  [cfg body]
  (let [n (str (get body "Name"))]
    (cond-> (api/body-refusals :network-create body)
      (not (contains? #{nil "" "bridge"} (get body "Driver"))) (conj (str "network driver " (get body "Driver") " is refused"))
      (or (#{"" "default" "bridge" "none" "host"} n) (not (own-network? cfg n)))
      (conj (str "a network is created only under a name of its own, not " (pr-str n)))
      true (into (label-refusals "a network" (cond-> (get body "Labels") (not= :ci (:mode cfg)) (select-keys gates-own))))
      (and (not= :ci (:mode cfg)) (seq (:clutch cfg))
           (not (contains? #{nil (:clutch cfg)} (get-in body ["Labels" "nido.clutch"]))))
      (conj (str "a network is labelled nido.clutch=" (:clutch cfg) " or not at all")))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  exec-refusals
  "Why an exec create of `body` is refused under `cfg`: a privileged exec; and in :clutch mode one
   naming its user any way but <uid> or <uid>:<gid> in digits, neither of them root's (nido execs as
   the clutch's user, uid:gid, or names none): a name is looked up in the container's own
   /etc/passwd, which may call any name root. An exec naming no user runs as the container's own —
   root, in an image whose user is — which in a container keeping the runtime's defaults is not root
   on the host, so a CI gate passes root. Pure."
  [{:keys [mode]} body]
  (let [u (str (get body "User"))
        ids (when-let [[_ uid gid] (re-matches #"(\d{1,10})(?::(\d{1,10}))?" u)] (map parse-long (remove nil? [uid gid])))]
    (cond-> (api/body-refusals :exec-create body)
      (true? (get body "Privileged")) (conj "a privileged exec is refused")
      (and (not= :ci mode) (not= "" u) (not (and ids (every? #(< 0 % 2147483648) ids))))
      (conj (str "an exec names its user as <uid> or <uid>:<gid>, neither of them root's, not " (pr-str u))))))

(defn- image-repo
  "The repository of image reference `r` — its registry and path, without a tag or a digest —
   lower-cased: localhost:5000/nido:x@sha256:… → localhost:5000/nido."
  [r]
  (let [s (str/lower-case (str/trim (str r)))
        s (first (str/split s #"@" 2))
        i (str/last-index-of s ":")]
    (if (and i (not (str/includes? (subs s i) "/"))) (subs s 0 i) s)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  nido-ref?
  "Whether image reference `r` names one of nido's images — a repository whose last path segment
   begins nido (nido, nido-runtime, …) — on any registry, under any tag or digest, in any case.
   Pure."
  [r]
  (let [last-seg (last (str/split (image-repo r) #"/"))]
    (boolean (and (seq last-seg) (str/starts-with? last-seg "nido")))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  release-ref?
  "Whether image reference `r` names an image the clutch's own containers are built or run from —
   a release (nido:<tag>), the runtime image it is built on (nido-runtime…) or the census's image
   (nido-census…) — on any registry, in any case: what only the clutch's core and its upgrader
   build, tag or pull. Pure."
  [r]
  (let [last-seg (last (str/split (image-repo r) #"/"))]
    (boolean (or (= "nido" last-seg) (str/starts-with? (str last-seg) "nido-runtime")
                 (str/starts-with? (str last-seg) "nido-census")))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  anchor-ref?
  "Whether image reference `r` names one of nido's anchors (nido-pin:<id>,
   `nido.platform.runtime/anchor-of`): a tag only ever put on the image whose content id it names
   (`anchor-refusal`). Pure."
  [r]
  (= "nido-pin" (last (str/split (image-repo r) #"/"))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:vector :string]]}
  anchor-refusal
  "Why tag query `q` ({\"repo\" \"tag\"}) naming an anchor (`anchor-ref?`) is refused for the image
   the runtime answers as `image-json` (its JSON, or nil): an anchor names its image by content, so
   it goes only on the image whose id it carries — from any caller, so no anchor a build is based
   on can be moved. [] for a tag naming no anchor. Pure."
  [q id]
  (if-not (anchor-ref? (get q "repo"))
    []
    (let [tag (str (get q "tag"))]
      (cond-> []
        (not (and (re-matches #"[0-9a-f]{64}" tag) (= (str "sha256:" tag) (str id))))
        (conj (str "an anchor nido-pin:<id> goes only on the image whose content id it names, not on " id))))))

(defn ^{:malli/schema [:=> [:cat :map :string :map] [:vector :string]]}
  image-delete-refusals
  "Why removing image `name` with query `q` (a map) is refused under `cfg`, or [] where it is
   passed: only the clutch's gate removes an image — the core pruning nido's own releases — and
   only one named by a nido repository (`nido-ref?`: nido:<tag>, nido-pin:<id>, nido-census:…,
   nido-session-…), never by a bare id, and never forced, so the runtime refuses one a container
   still uses. Pure."
  [{:keys [mode clutch privileged?]} name q]
  (cond-> []
    (= :ci mode) (conj "the CI gate removes no image")
    (and (not= :ci mode) (seq clutch) (not privileged?)) (conj "only the clutch's core removes an image")
    (not (and (nido-ref? name) (not (str/starts-with? (str/lower-case (str name)) "sha256:"))))
    (conj (str "image " name " is not one of nido's, by name"))
    (not (contains? #{nil "" "0" "false"} (get q "force"))) (conj "an image removal is never forced")))

(defn- build-network-why
  "Why a build may not run on network `n` under `cfg`, or nil: it runs on the runtime's default
   bridge or on none, and in :ci mode on a ci-* network of the asker's — never the host's, another
   container's, or one of any clutch's: a build step on an API network would be a caller of that
   clutch's gate."
  [{:keys [mode] :as cfg} n]
  (let [n (str n)]
    (cond
      (#{"" "default" "bridge" "none"} n) nil
      (host-ns? n) "a build on the host's network is refused"
      (and (= :ci mode) (joins? cfg n)) nil
      :else (str "a build runs on no network of a name: " n " is refused"))))

(defn ^{:malli/schema [:=> [:cat :map :string :string :map] [:vector :string]]}
  query-refusals
  "Why a passed request of `method` on `path` with `query` is refused under `cfg`, or []: a build
   on a network `build-network-why` refuses, or of a remote context (`remote`, which the
   daemon fetches from the host's network itself); in :ci mode any build, tag, pull or import
   naming one of nido's images (`nido-ref?`), and in :clutch mode, for a caller other than the
   clutch's core and its upgrader (intake, a verb's container: `clutch-privileged?`), one naming an
   image the clutch's own containers are built or run from (`release-ref?`) or an anchor
   (`anchor-ref?`) — a session's image (nido-session-*, nido-ref:*), which a verb's container makes
   and whose containers it creates anyway, stays its to build and tag (parity inside a clutch,
   design §7); for every caller a build or pull naming an anchor (tagged by content alone);
   and in :ci mode BuildKit's /session and /grpc, and a BuildKit build by /build, unless the runtime's builder refuses the host's
   network (`:builder` :refused, `builder-entitlement`). A name a BuildKit build gives its output
   travels inside /grpc, which the gate passes unread: what holds there is that nothing nido runs
   resolves an image by a tag (`nido.platform.runtime/pin-image`) and nothing nido builds is built
   on one (`tasks.nido-container/build-images!`), so a tag moved changes nothing nido starts or
   builds. Pure."
  [{:keys [mode builder clutch privileged?] :as cfg} method path query]
  (let [p (strip-version path)
        ci? (= :ci mode)
        ;; what the caller may not name: every image of nido's for CI; the images the clutch's own
        ;; containers are built or run from for intake and a verb's container
        guarded (cond ci? nido-ref? (and (seq clutch) (not privileged?)) release-ref? :else (constantly false))
        who (if ci? "CI" "only the clutch's core and its upgrader")
        build? (and (= "POST" method) (= "/build" p))
        network-why (when build? (build-network-why cfg (get query "networkmode")))]
    (cond-> []
      network-why (conj network-why)
      ;; the daemon would fetch a remote context itself, from the runtime host's network
      (and build? (seq (str (get query "remote"))))
      (conj "a build's remote context is refused: the daemon would fetch it from the runtime host's network")
      (and build? ci?)
      (into (label-refusals "a build" (let [v (:value (api/read-json (.getBytes (str (or (not-empty (get query "labels")) "{}")) "UTF-8")))]
                                        (when (map? v) v))))
      (and build? (guarded (get query "t")))
      (conj (if ci? "CI builds no image of nido's" (str who " build an image of nido's releases")))
      (and build? (anchor-ref? (get query "t")))
      (conj "an anchor (nido-pin:<id>) is never a build's name: it is put on an image by its content id alone")
      (and (not ci?) (seq clutch) (not privileged?) (= "POST" method) (re-matches #"/images/.+/tag" p)
           (anchor-ref? (get query "repo")))
      (conj "only the clutch's core and its upgrader put an anchor (nido-pin:<id>) on an image")
      (and (= "POST" method) (re-matches #"/images/.+/tag" p) (guarded (get query "repo")))
      (conj (if ci? "CI tags no image as nido's" (str who " tag an image as one of nido's releases")))
      (and (= "POST" method) (= "/images/create" p)
           (or (guarded (get query "fromImage")) (guarded (get query "repo"))
               (anchor-ref? (get query "fromImage")) (anchor-ref? (get query "repo"))))
      (conj (if ci? "CI pulls or imports no image of nido's" (str who " pull or import an image of nido's")))
      (and ci? (= "POST" method) (not= :refused builder)
           (or (#{"/session" "/grpc"} p) (and build? (= "2" (get query "version")))))
      (conj (str "BuildKit's " p " is passed to CI only where the runtime's builder refuses the host's network"
                 " (daemon.json {\"builder\": {\"entitlements\": {\"network-host\": false, \"security-insecure\": false, \"device\": false}}}) — it reads "
                 (name (or builder :unknown)))))))

(def ^{:malli/schema :int} ci-memory
  "The memory cap of a container CI creates, where it asks for none or for more, and its project
   declares no cap of its own (`ci-memory-label`): a Job's (`nido.platform.enclosure.container`'s
   default for a Job)."
  (* 12 1024 1024 1024))

(def ^{:malli/schema :int} ci-pids
  "The most processes a container CI creates may hold, where it asks for none or for more: a Job's
   (`nido.platform.enclosure.container`), so a fork bomb in one stops at its own cap."
  4096)

(def ^:private ci-oom-score
  "The least out-of-memory score a container CI creates runs with: a Job's, so the kernel kills it
   before a session or a service of nido's."
  900)

(defn- ci-capped
  "HostConfig `hc` capped as a Job is: memory at most `cap` and no swap beyond it, processes at most
   `ci-pids`, an out-of-memory score no lower than a Job's (`ci-oom-score`), and — where the gate is
   given one — under the Jobs' cgroup parent `parent`."
  [hc cap parent]
  (let [m (get hc "Memory")
        m (if (and (number? m) (pos? m) (<= m cap)) m cap)
        n (get hc "PidsLimit")
        n (if (and (number? n) (pos? n) (<= n ci-pids)) n ci-pids)
        adj (get hc "OomScoreAdj")]
    (cond-> (assoc hc "Memory" m "MemorySwap" m "PidsLimit" n
                   "OomScoreAdj" (max ci-oom-score (if (number? adj) (long adj) 0)))
      (seq parent) (assoc "CgroupParent" parent))))

(defn ^{:malli/schema [:=> [:cat [:maybe :int] :map] :map]}
  build-capped
  "Parameters `params` of a build by the runtime's classic builder with each step's memory capped at
   what it asks for, at most `cap` (`ci-memory` where nil), and no swap beyond it. BuildKit reads
   neither: its steps have no cap. Pure."
  [cap params]
  (let [cap (or cap ci-memory)
        m   (some-> (get params "memory") not-empty parse-long)
        m   (if (and m (< 0 m cap)) m cap)]
    (assoc params "memory" (str m) "memswap" (str m))))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  ci-rewrite
  "Create body `body` with every bind mount under the CI checkout made a mount of the code volume
   at the same path below `code-root` (a volume-subpath mount), since CI's containers are the
   runtime's siblings and see none of the CI Job's paths, and capped as a Job is (`ci-capped`:
   memory, processes, out-of-memory score, the Jobs' cgroup parent). `cfg` is {:code-volume :code-root
   [:memory :cgroup-parent]}. The host's ipc namespace becomes one of the container's own, its
   shared memory the size it asks for: a project's compose file asks for the host's to be given
   more shared memory than the runtime's default, states that size beside it, and shares nothing
   through it — refused, the project's CI would not run as it is written; passed, it would read
   the shared memory of everything on the runtime. Pure;
   a body whose binds lie elsewhere is refused before it is rewritten (`create-refusals`)."
  [{:keys [code-volume code-root] :as cfg} body]
  (let [hc   (or (get body "HostConfig") {})
        root (str/replace (str code-root) #"/+$" "")
        ;; the code root itself is the whole volume
        sub  (fn [src] (when (> (count src) (count root)) (subs src (inc (count root)))))
        mnt  (fn [src dst ro?] (cond-> {"Type" "volume" "Source" code-volume "Target" dst}
                                 (sub src) (assoc "VolumeOptions" {"Subpath" (sub src)})
                                 ro? (assoc "ReadOnly" true)))
        {binds true named false} (group-by #(str/starts-with? (str %) "/") (get hc "Binds"))
        from-binds (for [b binds :let [[src dst opts] (str/split (str b) #":")]]
                     (mnt src dst (some #{"ro"} (str/split (str opts) #","))))
        mounts (for [m (get hc "Mounts")]
                 (if (= "bind" (get m "Type")) (mnt (get m "Source") (get m "Target") (get m "ReadOnly")) m))]
    (assoc body
           "HostConfig" (-> hc
                                 (assoc "Binds" (vec named))
                                 (assoc "Mounts" (vec (concat mounts from-binds)))
                                 (cond-> (= "host" (get hc "IpcMode")) (assoc "IpcMode" "private"))
                                 (ci-capped (or (:memory cfg) ci-memory) (:cgroup-parent cfg))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] :boolean]}
  own-container?
  "Whether a container, as `inspect` reads it (its JSON as a map), is one the gate acts on under
   `cfg`: in :ci mode named ci-* and labelled the asker's (`owner-label` = `:owner`); else labelled
   nido.clutch=<clutch>; none where `cfg` names no clutch. Pure."
  [{:keys [mode clutch owner]} inspect]
  (boolean
   (when inspect
     (if (= :ci mode)
       (and (str/starts-with? (str (get inspect "Name")) "/ci-")
            (seq owner)
            (= owner (get-in inspect ["Config" "Labels" owner-label])))
       (and (seq clutch) (= clutch (get-in inspect ["Config" "Labels" "nido.clutch"])))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] [:maybe :string]] :boolean]}
  clears-ci?
  "Whether the caller under `cfg` may remove the CI container, volume or network named `n` whose owner
   label is `owner`: in :clutch mode alone, for the clutch's core or its upgrader
   (`clutch-privileged?`), what a CI of this clutch made — which the core clears after a CI Job that
   ended without doing so (`nido.platform.enclosure.container/driver`'s removal). Pure."
  [{:keys [mode clutch privileged?]} n owner]
  (boolean (and (not= :ci mode) privileged? (seq clutch)
                (str/starts-with? (str n) "ci-")
                (str/starts-with? (str owner) (str clutch ":/")))))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]}
  ci-list-params
  "Listing parameters `m` narrowed to the ci-* containers labelled the asker's (`owner`), whatever
   filters it already holds. Label filters are all to hold, so its own sit beside the owner's; name
   filters are any of, so a name filter it gives is kept alone — whatever it matches is still only
   the asker's, since only the asker's carry its owner label. Pure."
  [m owner]
  (let [given (:value (api/read-json (.getBytes (str (or (not-empty (get m "filters")) "{}")) "UTF-8")))
        ;; the legacy shape {"label": {"x": true}} as a list
        as-list (fn [v] (cond (map? v) (vec (keep (fn [[k on]] (when on k)) v)) (sequential? v) (vec v) :else []))
        filters (-> (or given {})
                    (assoc "name" (or (not-empty (as-list (get given "name"))) ["^/ci-"]))
                    (assoc "label" (conj (as-list (get given "label")) (str owner-label "=" owner))))]
    (assoc m "filters" (json/generate-string filters))))

;; ── a bind's missing source ──────────────────────────────────────────────────

(defn- labelled
  "`body` with the asker's owner label, and its own name (`maker-label`), among its Labels."
  [body {:keys [owner by]}]
  (update body "Labels" #(cond-> (assoc (or % {}) owner-label owner) (seq by) (assoc maker-label by))))

(defn- made-where-missing
  "The host paths HostConfig `hc` binds whose directory the runtime makes where it is missing: a
   Binds entry's, and a bind Mounts entry's that asks for it (CreateMountpoint). Any other bind of a
   missing path is refused by the runtime, as it stays here."
  [hc]
  (vec (distinct (concat (filter path? (keep (comp :src parse-bind) (get hc "Binds")))
                         (for [m (get hc "Mounts") :when (and (= "bind" (get m "Type")) (true? (get-in m ["BindOptions" "CreateMountpoint"])))]
                           (str (get m "Source")))))))

(defn- mkdir-create
  "The create body of the container that makes the directories `paths` on the code volume for the
   asker of `cfg`, as `user` (uid:gid) and from the image `image` (a content id): it mounts, at their
   own paths, only the asker's worktree and temporary directory — those of the two `paths` lie
   under, which is what each was judged by (`rule-refusals`) — so nothing a path or a link in it
   names is anywhere else; it has no network, no capability and a read-only root, and is the
   asker's CI's, so what clears a killed run's leftovers clears it. Pure."
  [{:keys [root code-root code-volume cgroup-parent] :as cfg} user image paths]
  (let [cr     (trimmed (or code-root "/nido/code"))
        scopes (filter (fn [s] (some #(under? s %) paths)) [root (ci-tmpdir code-root root)])]
    (labelled
     {"Image" image "User" user "Entrypoint" ["mkdir"] "Cmd" (into ["-p" "--"] paths) "WorkingDir" "/"
      "HostConfig" (ci-capped {"NetworkMode" "none" "CapDrop" ["ALL"] "ReadonlyRootfs" true
                               "SecurityOpt" ["no-new-privileges"]
                               "Mounts" (vec (for [s scopes]
                                               {"Type" "volume" "Source" code-volume "Target" s
                                                "VolumeOptions" {"Subpath" (subs s (inc (count cr)))}}))}
                              (* 128 1024 1024) cgroup-parent)}
     cfg)))

;; ── the socket ───────────────────────────────────────────────────────────────

(def ^:private json-limit
  "The most bytes a JSON body may hold: a create with every variable of a large environment fits."
  1048576)

(def ^:private max-connections
  "The connections a gate serves at once, whoever asks; one past it is closed."
  1024)

(def ^:private max-connections-each
  "The connections a gate serves at once from one address, so no one caller holds the gate's memory
   or its room from the others."
  128)

(def ^:private head-ms
  "How long a client may leave the gate waiting for the next byte of its head or its JSON body."
  60000)

(def ^:private linger-ms
  "How long a connection's unread bytes are read and dropped once its answer is written: closed with
   bytes unread, it would be reset, and the client would lose the answer."
  5000)

(def ^:private ^:dynamic *serving*
  "The request this thread serves, an atom of {:up :over}: its connection to the runtime, and whether
   its time is over (`ended-after`), after which it opens no other. nil where none is served."
  nil)

(defn- open-upstream ^SocketChannel [socket]
  (let [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (try
      ;; known before it is connected: a runtime that accepts nothing holds that up too
      (when (and *serving* (:over (swap! *serving* assoc :up ch)))
        (throw (java.io.IOException. "the request's time is over")))
      (.connect ch (UnixDomainSocketAddress/of (str socket)))
      ch
      (catch Throwable t (.close ch) (throw t)))))

(defn- write-all! [^SocketChannel ch ^bytes b]
  (let [bb (ByteBuffer/wrap b)] (while (.hasRemaining bb) (.write ch bb))))

(defn- ascii ^bytes [s] (.getBytes (str s) StandardCharsets/ISO_8859_1))

(defn- upstream!
  "Send `method` on `path` to the socket, with JSON `body` where given; answers {:status :body}, the
   body parsed as JSON where it is (nil else), :status the status code as a string."
  [socket method path & [body]]
  (with-open [ch (open-upstream socket)]
    (let [payload (when body (api/json-bytes body))]
      (write-all! ch (ascii (str method " " path " HTTP/1.1\r\nHost: docker\r\nConnection: close\r\n"
                                 (when payload (str "Content-Type: application/json\r\nContent-Length: " (alength ^bytes payload) "\r\n"))
                                 "\r\n")))
      (when payload (write-all! ch payload)))
    (let [in  (BufferedInputStream. (java.nio.channels.Channels/newInputStream ch))
          {:keys [status framing]} (http/read-answer in method)
          raw (cond (nil? status) nil
                    (:to-end framing) (.readAllBytes in)
                    :else (http/read-body in framing Integer/MAX_VALUE))]
      {:status status
       :body (try (json/parse-string (String. ^bytes raw "UTF-8")) (catch Exception _ nil))})))

(defn- upstream-json
  "The JSON body of a GET of `path` on the socket, as a map, or nil where it answers no 200."
  [socket path]
  (let [{:keys [status body]} (upstream! socket "GET" path)]
    (when (= "200" status) body)))

(defn- enc [s] (URLEncoder/encode (str s) "UTF-8"))

(def ^:private reasons {403 "Forbidden" 404 "Not Found" 502 "Bad Gateway"})

(defn- respond!
  "Answer `status` with JSON `body` on `out`."
  [^OutputStream out status body]
  (let [body ^bytes (api/json-bytes body)]
    (.write out (ascii (str "HTTP/1.1 " status " " (get reasons status "") "\r\n"
                            "Content-Type: application/json\r\nContent-Length: " (alength body)
                            "\r\nConnection: close\r\n\r\n")))
    (.write out body)
    (.flush out)))

(defn- say!
  "Answer `status` on `out`, saying `msg` as the gate's."
  [out status msg]
  (respond! out status {"message" (str "nido gate: " msg)}))

(defn- address-of [^Socket c] (some-> (.getInetAddress c) .getHostAddress))

(defn- linger!
  "End `client`'s answer and drop what it still writes, until it closes or `linger-ms` pass."
  [^Socket client ^InputStream in]
  (try
    (.shutdownOutput client)
    (.setSoTimeout client 500)
    (let [buf (byte-array 65536) end (+ (System/currentTimeMillis) linger-ms)]
      (loop []
        (when (and (< (System/currentTimeMillis) end)
                   (not (neg? (try (.read in buf) (catch java.net.SocketTimeoutException _ 0)))))
          (recur))))
    (catch Exception _ nil)))

(defn- pipe!
  "Copy `from` to `to` until `from` ends, then close `to`'s writing side."
  [^InputStream from ^SocketChannel to]
  (let [buf (byte-array 65536)]
    (try (loop [] (let [n (.read from buf)]
                    (when (pos? n) (write-all! to (java.util.Arrays/copyOf buf n)) (recur))))
         (catch Exception _ nil))
    (try (.shutdownOutput to) (catch Exception _ nil))))

(defn- pipe-back!
  "Copy stream `from` to `to` until `from` ends, each part as it arrives."
  [^InputStream from ^OutputStream to]
  (let [buf (byte-array 65536)]
    (try (loop [] (let [n (.read from buf)]
                    (when (pos? n) (.write to buf 0 n) (.flush to) (recur))))
         (catch Exception _ nil))))

;; ── one request, relayed ─────────────────────────────────────────────────────

(def ^:private passed-headers
  "The request headers the gate passes on, beside those it writes itself; any other is dropped."
  #{"user-agent" "accept" "x-registry-auth" "x-registry-config"})

(def ^:private stream-types
  "The content types of an answer that is a raw stream."
  #{"application/vnd.docker.raw-stream" "application/vnd.docker.multiplexed-stream"})

(defn- taken-over?
  "Whether `answer` (`http/read-answer`) to a request says the runtime took the connection over:
   101 Switching Protocols, or 200 with a raw stream's type and no length or chunks of its own — a
   log's answer is of the same type and is chunked. Only where the endpoint can be (`hijack?`)."
  [hijack? {:keys [status framing] :as answer}]
  (boolean (and hijack?
                (or (= "101" status)
                    (and (= "200" status) (:to-end framing) (stream-types (http/header answer "content-type")))))))

(def ^:private tar-bodies
  "The kinds of body that are a tar: a build's context, and what a copy puts into a container."
  #{:tar :copied-tar})

(defn- content-type-why
  "Why request `req` is refused for its Content-Type at an endpoint taking `body` (:tar, :copied-tar,
   a JSON body's kind, or nil), or nil: a build and a copy take a tar's, a JSON body application/json,
   letter for letter, and nothing else a body at all. A copy may say no type, as the docker CLI does:
   the runtime takes that for bytes, never for a form. A client says text/plain of a body it does not
   send."
  [req body]
  (let [t (http/header req "content-type")
        body? (not (contains? #{nil {:length 0}} (:framing req)))]
    (cond
      (tar-bodies body)
      (when (and (or body? t)
                 (not (and (nil? t) (= :copied-tar body)))
                 (not (#{"application/x-tar" "application/tar"} t)))
        (str "a tar's content type is application/x-tar, not " (pr-str t)
             ": a form body is refused, which the runtime would read as parameters"))
      body (when (not= "application/json" t) (str "this request's content type is application/json, not " (pr-str t)))
      body? "this request takes no body"
      (not (contains? #{nil "text/plain"} t))
      (str "this request takes no content type " (pr-str t)
           ": a form body is refused, which the runtime would read as parameters"))))

(defn- head-bytes
  "The head the gate passes on for `req`, written from what was read of it: its method, `path` and
   `params`, the headers of `passed-headers` and BuildKit's session names, the type and framing of
   its body, and Connection: close — or, where the endpoint can be taken over, the Upgrade it asks for."
  ^bytes [{:keys [method headers] :as req} {:keys [path params body framing hijack?]}]
  (let [up (when hijack? (http/header req "upgrade"))
        t  (cond (tar-bodies body) (http/header req "content-type") body "application/json")]
    (ascii (str method " " path (when (seq params) (str "?" (http/query-string params))) " HTTP/1.1\r\nHost: docker\r\n"
                (str/join (for [[k v] headers :let [n (str/lower-case k)]
                                :when (or (passed-headers n) (str/starts-with? n "x-docker-expose-session-"))]
                            (str k ": " v "\r\n")))
                (if up (str "Connection: Upgrade\r\nUpgrade: " up "\r\n") "Connection: close\r\n")
                (when (and t framing) (str "Content-Type: " t "\r\n"))
                (cond (:chunked framing) "Transfer-Encoding: chunked\r\n"
                      framing (str "Content-Length: " (:length framing) "\r\n")
                      (#{"POST" "PUT"} method) "Content-Length: 0\r\n")
                "\r\n"))))

(defn- answer-head ^bytes [{:keys [status reason headers]} connection]
  (ascii (str "HTTP/1.1 " status " " reason "\r\n"
              (str/join (for [[k v] headers :when (or (nil? connection) (not (#{"connection" "keep-alive"} (str/lower-case k))))]
                          (str k ": " v "\r\n")))
              (when connection (str "Connection: " connection "\r\n"))
              "\r\n")))

(defn- send-body!
  "Pass the body `framing` declares on `in` to `up`, streaming; where the runtime takes no more,
   read on and drop it, so the client reaches the runtime's answer. A body not framed plainly ends
   the runtime's connection short, and is kept in `why`."
  [in framing ^SocketChannel up why]
  (let [gone (atom false)
        write! (fn [b] (when-not @gone (try (write-all! up b) (catch java.io.IOException _ (reset! gone true)))))
        {:keys [part end]} (http/body-writer framing write!)]
    (try (http/each-part! in framing part)
         (end)
         (catch Exception e
           (reset! why (:refused (ex-data e)))
           (try (.close up) (catch Exception _ nil))))))

(def ^:private stop-wait-s
  "The longest, in seconds, a container is given to end once told to, when a caller of the gate stops
   or restarts it."
  300)

(def ^:private held-ms
  "How long a request may hold names, from the moment it does: past any wait the gate passes on
   (`stop-wait-s`), so only a runtime that does not answer reaches it."
  (* 1000 (+ stop-wait-s 60)))

(def ^:private let-go-ms
  "How long, once a request that holds names has run out of time, its client is given to take the
   answer that says so."
  5000)

(defn- ended-after
  "What ends the request `serving` (`*serving*`) once `ms` have passed — its connection to the runtime,
   whichever of those it makes, and every later one — and `client` `let-go-ms` after that, which may
   hold up the request by not reading its answer; unless it is closed first."
  ^java.io.Closeable [serving ^Socket client ms]
  (let [done (java.util.concurrent.CountDownLatch. 1)
        over? #(not (.await done (long %) java.util.concurrent.TimeUnit/MILLISECONDS))]
    (doto (Thread. ^Runnable (fn [] (when (over? ms)
                                      (when-let [up (:up (swap! serving assoc :over true))]
                                        (try (.close ^SocketChannel up) (catch Exception _ nil)))
                                      (when (over? let-go-ms)
                                        (try (.close client) (catch Exception _ nil)))))
                   "nido-gate-hold-deadline")
      (.setDaemon true) (.start))
    (reify java.io.Closeable (close [_] (.countDown done)))))

(defn- relay!
  "Pass request `req` on as `pass` says ({:path :params :body :framing :hijack? :bytes}, :bytes the
   body the gate wrote, else its body streams from `in`) and its answer back. The one place a
   client's bytes reach the runtime: its declared body, and after it nothing, until the runtime's
   answer has taken the connection over (`taken-over?`) — only then do both sides stream. Any other
   answer is passed back whole, and both connections end. One whose time is over (`ended-after`) ends
   as one the runtime closed does. Its client leaving does not end it: the runtime goes on with
   what it was asked, and by the names it was asked it for."
  [cfg ^Socket client ^InputStream in ^OutputStream out req {:keys [framing hijack? bytes] :as pass}]
  (with-open [up (open-upstream (:socket cfg))]
    ;; a runtime that takes no more may have answered already: its answer, or none, is read below
    (try (write-all! up (head-bytes req pass)) (catch java.io.IOException _ nil))
    (let [why    (atom nil)
          sender (when (and framing (not bytes))
                   (.setSoTimeout client 0)
                   ((:before-body! req))
                   (doto (Thread. ^Runnable #(send-body! in framing up why)) (.setDaemon true) (.start)))
          _      (when bytes (try (write-all! up bytes) (catch java.io.IOException _ nil)))
          uin    (BufferedInputStream. (java.nio.channels.Channels/newInputStream up))
          answer (try (http/read-answer uin (:method req)) (catch Exception _ nil))]
      (cond
        (nil? answer)
        (do (some-> ^Thread sender (.join 1000))
            (if-let [w @why]
              (say! out 403 w)
              (say! out 502 "the runtime closed the connection without an answer")))

        (taken-over? hijack? answer)
        (do (.write out (answer-head answer nil))
            (.flush out)
            (.setSoTimeout client 0)
            (let [t (doto (Thread. ^Runnable #(pipe! in up)) (.setDaemon true) (.start))]
              (pipe-back! uin out)
              (try (.shutdownInput client) (catch Exception _ nil))
              (.join t 1000)))

        :else
        (do (.write out (answer-head answer "close"))
            (.flush out)
            (if (:to-end (:framing answer))
              (pipe-back! uin out)
              (let [{:keys [part end]} (http/body-writer (:framing answer) #(do (.write out ^bytes %) (.flush out)))]
                (http/each-part! uin (:framing answer) part)
                (end)))
            ;; the client's own upload, where the runtime answered before its end, goes on being read
            ;; and dropped a while (`linger!`), so the answer is not lost to a reset
            (some-> ^Thread sender (.join linger-ms)))))))

;; ── what the gate reads of the runtime ───────────────────────────────────────

(defn- clutches-on-runtime
  "The clutches on the runtime, as its networks name them: labelled nido.clutch=<c> and named as one of
   that clutch's three (nido-<c>, nido-<c>-api, nido-<c>-ci) — a label alone names none, since it is
   what its creator wrote. nil where the runtime does not answer."
  [socket]
  (some->> (upstream-json socket (str "/networks?filters=" (enc (json/generate-string {"label" ["nido.clutch"]}))))
           (keep (fn [n] (let [c (get-in n ["Labels" "nido.clutch"])]
                           (when (and (seq c) (contains? (set (map #(str "nido-" c %) ["" "-api" "-ci"])) (get n "Name"))) c))))
           distinct vec))

(defn- dashboard-ports
  "The host ports the dashboards of the clutches on the runtime are published on, as the labels of their
   containers say (nido.port, on every role's, running or not), a set; nil where the runtime does not
   answer."
  [socket]
  (some->> (upstream-json socket (str "/containers/json?all=1&filters=" (enc (json/generate-string {"label" ["nido.port"]}))))
           (map #(get % "Labels"))
           ;; an image's own labels are its containers' too, and CI's have the clutch and role emptied
           (filter #(and (seq (get % "nido.clutch")) (role-names (get % "nido.role"))))
           (keep #(parse-long (str (get % "nido.port"))))
           set))

(defn- others-now
  "The clutches on the runtime (`clutches-on-runtime`), read at most every five seconds per gate
   (`:others-cache`); a clutch registered since is seen within that."
  [{:keys [socket others-cache]}]
  (let [now (System/currentTimeMillis)
        [at v] (some-> others-cache deref)]
    (if (and at (< (- now at) 5000))
      v
      (let [v (clutches-on-runtime socket)]
        ;; unanswered is asked again by the next request, never kept
        (when v (some-> others-cache (reset! [now v])))
        v))))

(defn- caller-on
  "The container holding address `ip` on network `net`, as the runtime answers it, or nil."
  [socket net ip]
  (when (seq ip)
    (when-let [cid (some (fn [[id c]] (when (= ip (first (str/split (str (get c "IPv4Address")) #"/"))) id))
                         (get (upstream-json socket (str "/networks/" (enc net))) "Containers"))]
      (upstream-json socket (str "/containers/" (enc cid) "/json")))))

(defn- owners-of
  "Each ci-* name in `names`, as the runtime reads it under `kind` (\"volumes\" or \"networks\"):
   {kind {name {:exists? :owner}}}. A name the runtime does not answer for at all is left out, so it
   reads as no one's (`ci-owned?`)."
  [socket kind names]
  {kind
   (into {} (for [n (distinct names) :when (re-matches #"ci-[a-zA-Z0-9_.-]+" (str n))
                 :let [{:keys [status body]} (upstream! socket "GET" (str "/" kind "/" (enc n)))]
                 :when (#{"200" "404"} status)]
             [n {:exists? (= "200" status) :owner (get-in body ["Labels" owner-label]) :id (get body "Id")}]))})

(def ^:private hold-ms
  "How long a request waits for a name another one is acted on by."
  60000)

(defn- wait-capped
  "Parameters `params` of a stop or a restart (`action`) of the container inspected as `i`, its wait no longer
   than `stop-wait-s`: to the runtime a negative one is no end. One the caller does not give is the
   container's own (its StopTimeout), which its maker chose, so it is given where it would be past
   that. Any other action's as they are. Pure."
  [action i params]
  (if-not (#{"stop" "restart"} action)
    params
    (let [asked (not-empty (str (get params "t")))
          t     (or (some-> asked parse-long) (get-in i ["Config" "StopTimeout"]))]
      (if (and (or asked t) (not (and (int? t) (<= 0 t stop-wait-s))))
        (assoc params "t" (str stop-wait-s))
        params))))

(defn- hold!
  "Hold every ci-* name of `names`, \"<kind>/<name>\" each, for the request that keeps what it holds in
   `mine`, until `let-go!`: whose a name is, read once they are held, stays so until the runtime has
   answered what is passed on by it, for whatever comes through this gate. `alone?` for a request that
   makes or removes what the names name; those that only use it hold it together, as the containers of
   one stack started at once do. All of them at once or none, so no two requests wait for each other.
   Refuses the request past `hold-ms`."
  [{:keys [held]} mine alone? names]
  (let [names (into #{} (filter #(re-matches #"(volumes|networks)/ci-.+" (str %))) names)
        until (+ (System/currentTimeMillis) hold-ms)
        ;; how many hold a name, or :alone
        free? (fn [h n] (if alone? (nil? (get h n)) (not= :alone (get h n))))
        take-it (fn [h n] (if alone? (assoc h n :alone) (update h n (fnil inc 0))))]
    (loop []
      (let [h @held]
        (cond
          (empty? names) nil
          (and (every? #(free? h %) names) (compare-and-set! held h (reduce take-it h names))) (swap! mine into names)
          (< until (System/currentTimeMillis))
          (http/refuse! (str (str/join ", " (sort names)) " is still being acted on by another request: ask again"))
          :else (do (Thread/sleep 20) (recur)))))))

(defn- let-go!
  "Hold none of the names the request of `mine` held any longer."
  [{:keys [held]} mine]
  (let [names @mine]
    (reset! mine #{})
    (swap! held (fn [h] (reduce (fn [h n] (let [c (get h n)] (if (and (int? c) (< 1 c)) (assoc h n (dec c)) (dissoc h n)))) h names)))))

(defn- create-names
  "The named volumes and networks a create's body uses: [volumes networks]."
  [body]
  (let [hc (or (get body "HostConfig") {})]
    [(concat (named-binds hc) (keep #(when (= "volume" (get % "Type")) (get % "Source")) (get hc "Mounts")))
     (concat (let [m (str (get hc "NetworkMode"))] (when (and (seq m) (not (host-ns? m))) [m]))
             (keys (get-in body ["NetworkingConfig" "EndpointsConfig"])))]))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  without-image-roles
  "Create body `body` with the labels that say whose and what a container is set to nothing where
   the caller gives none, under `cfg`: a container takes the labels of its image too, which anyone
   may build, and its own win over them. Whoever asks and in both modes, every label nido gives a
   container (`nido-labels`), whatever the image holds, and each other nido.* or dev.orbstack.* one
   the image was read to carry (`:image-labels`, `image-labels-of`) — of the first, a Job's
   Enclosure in :clutch mode only where the image carries it, since that a container has the label
   at all is how the clutch's Jobs are listed. Pure."
  [{:keys [mode image-labels]} body]
  (let [names (concat (cond->> nido-labels (not= :ci mode) (remove #{enclosure-label}))
                      (filter nidos-or-runtimes? image-labels))]
    (update body "Labels" #(merge (zipmap names (repeat "")) %))))

(defn- image-labels-of
  "The names of the labels image `ref` carries, as the runtime answers for it: [] where it holds no
   such image, which the create it is asked for is answered too; nil where it did not say. An image
   named by a tag may be another by the time it is created from: what nido reads is set to nothing
   whatever this answers (`nido-labels`)."
  [socket ref]
  (cond
    (str/blank? (str ref)) []
    (and (re-matches #"[A-Za-z0-9][A-Za-z0-9._/:@-]*" (str ref)) (not (str/includes? ref "..")))
    (let [{:keys [status body]} (upstream! socket "GET" (str "/images/" ref "/json"))]
      (cond (and (= "200" status) (map? body)) (mapv str (keys (get-in body ["Config" "Labels"])))
            (= "404" status) []))))

(defn- make-missing!
  "Make, for the asker of `cfg`, whose container is `caller`, each directory of `paths`
   (`made-where-missing`) that is not there, as Docker makes the missing source of a bind, which a
   volume's subpath is refused for: nil, or why it could not. The asker's own container is asked
   first whether each is there, which costs the runtime a stat apiece: it sees the code volume at the
   same paths, and what it answers only decides whether a container is started that can touch
   nothing but the asker's own (`mkdir-create`), from this gate's own image. Only where one is
   missing is that container made, waited for and removed."
  [{:keys [socket clutch] :as cfg} caller paths]
  (let [there? (fn [p] (= "200" (:status (upstream! socket "HEAD" (str "/containers/" (enc (get caller "Id")) "/archive?path=" (enc p))))))
        gone   (vec (remove there? paths))
        user   (str (get-in caller ["Config" "User"]))
        image  (when (seq gone) (str (get (upstream-json socket (str "/containers/" (enc (str "nido-" clutch "-ci-gate")) "/json")) "Image")))
        because (fn [w] (str "the missing directory of a bind could not be made (" (str/join "," gone) "): " w))]
    (cond
      (empty? gone) nil
      (not (re-matches #"\d+:\d+" user)) (because "the container that asks runs as no uid:gid")
      (not (re-matches #"sha256:[0-9a-f]{64}" image)) (because "this gate's own image could not be read")
      :else
      (let [n (str "ci-nido-mkdir-" (subs (str/replace (str (random-uuid)) "-" "") 0 12))
            {:keys [status body]} (upstream! socket "POST" (str "/containers/create?name=" n)
                                             (without-image-roles cfg (mkdir-create cfg user image gone)))
            id (get body "Id")]
        (if-not (and (= "201" status) (seq id))
          (because (str (or (get body "message") status)))
          (try
            (let [{:keys [status body]} (upstream! socket "POST" (str "/containers/" id "/start"))]
              (if-not (= "204" status)
                (because (str (or (get body "message") status)))
                (let [code (get-in (upstream! socket "POST" (str "/containers/" id "/wait")) [:body "StatusCode"])]
                  (when-not (= 0 code) (because (str "mkdir exited " code))))))
            (finally (upstream! socket "DELETE" (str "/containers/" id "?force=1")))))))))

(defn- drops-raw?
  "Whether HostConfig `hc` leaves its container no raw sockets: it drops NET_RAW, or every capability."
  [hc]
  (boolean (some #(#{"NET_RAW" "CAP_NET_RAW" "ALL" "CAP_ALL"} (str/upper-case (str %))) (get hc "CapDrop"))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  without-raw-sockets
  "Create body `body` with NET_RAW dropped, which the runtime gives a container by default: a gate
   knows its caller by the address its connection comes from, and raw sockets are what a container
   could answer for another's address on its network with. Pure."
  [body]
  (cond-> body
    (not (drops-raw? (get body "HostConfig")))
    (update-in ["HostConfig" "CapDrop"] #(conj (vec %) "NET_RAW"))))

(def ^:private unasked-routes
  "What a gate answers before it knows who asks: the CLI's handshake."
  #{"/_ping" "/version"})

(defn- joined-networks
  "The networks container `inspect` joins as it starts, by name."
  [inspect]
  (distinct (concat (keys (get-in inspect ["NetworkSettings" "Networks"]))
                    (let [m (str (get-in inspect ["HostConfig" "NetworkMode"]))] (when-not (host-ns? m) [m])))))

(defn- judge
  "What to do with request `req` (`http/parse-head`'s) under `cfg`, its body on `in`: {:pass …}
   (`relay!`'s) or {:status :body} to answer. A body it must read is read here, once all else of
   the request is passed; it throws {:refused why} for one not plain."
  [cfg req in ip]
  (let [{:keys [method params framing]} req
        {:keys [version] p :path} (api/split-version (:path req))
        socket (:socket cfg)
        ci?    (= :ci (:mode cfg))
        decided (decide method (:path req))
        {:keys [body hijack?] :as endpoint} (when-not (:refuse decided) (api/endpoint method p))
        refuse (fn [& whys] {:status 403 :body {"message" (str "nido gate: " (str/join "; " whys))}})
        base   {:path (str version p) :params params :body body :framing framing :hijack? hijack?}
        pass   (fn [& {:as m}] {:pass (cond-> (merge base m) (:path m) (assoc :path (str version (:path m))))})
        shape-whys (when endpoint
                     (if-let [w (content-type-why req body)] [w] (api/param-refusals endpoint params)))]
    (cond
      (:refuse decided) (refuse (:refuse decided))
      (seq shape-whys) (apply refuse shape-whys)
      :else
      (let [caller (when (and (seq (:clutch cfg)) (not (unasked-routes p)))
                     (caller-on socket (str "nido-" (:clutch cfg) (if ci? "-ci" "-api")) ip))
            asker (when ci? (asker-scope cfg caller))
            cfg (cond-> (assoc cfg :builder (some-> (:builder-state cfg) deref))
                  asker (merge asker)
                  (not ci?) (assoc :others (others-now cfg))
                  (and (not ci?) (seq (:clutch cfg)))
                  (assoc :privileged? (clutch-privileged? (:clutch cfg) caller))
                  (and ci? asker (= "/build" p))
                  (assoc :owners (owners-of socket "networks" [(get params "networkmode")])))
            ;; once a request: what it acts on by name is read only while it holds the names
            hold (fn [alone? vols nets]
                   (hold! cfg (:holds req) alone? (concat (map #(str "volumes/" %) vols) (map #(str "networks/" %) nets)))
                   ((:held! req)))
            json-body (fn []
                        ((:before-body! req))
                        (let [{:keys [value refused]} (api/read-json (http/read-body in framing json-limit))]
                          (when refused (http/refuse! (str "its body is refused: " refused)))
                          (when-not (map? value) (http/refuse! "its body is no JSON object"))
                          value))
            send (fn [m & more] (let [b (api/json-bytes m)]
                                  (apply pass :bytes b :framing {:length (alength ^bytes b)} more)))
            ;; what `path` names, as the runtime answers it: a map; else ::absent, its own answer that
            ;; it holds none; else ::unread, why nothing is known of it
            looked (fn [path] (let [{:keys [status body]} (try (upstream! socket "GET" path)
                                                               (catch Exception _ nil))]
                                (cond (and (= "200" status) (map? body)) body
                                      (= "404" status) {::absent (or body {})}
                                      :else {::unread (if status (str "the runtime answered " status) "the runtime did not answer")})))
            inspect-of (fn [c] (looked (str "/containers/" c "/json")))
            ;; neither gone nor refused, in words no reader of either takes for it
            unread (fn [what why] {:status 502 :body {"message" (str "nido gate: " what " could not be read, so nothing was done to it: " why)}})
            ;; `f` on the container `c` names, where it is the gate's own and the asker may do `act`
            ;; to it. One the runtime does not hold is answered as the runtime answers it, by the
            ;; clutch's gate alone: its caller reads gone, not refused. The CI gate refuses it as it
            ;; does another's: which names the runtime holds is not CI's to learn.
            on-own (fn [c act f]
                     (let [i (inspect-of c)]
                       (cond
                         (::unread i) (unread (str "container " c) (::unread i))
                         (and (::absent i) (not ci?)) {:status 404 :body (::absent i)}
                         (not (and (seq (get i "Id"))
                                   (or (own-container? cfg i)
                                       (and (= "delete" act)
                                            (clears-ci? cfg (str/replace (str (get i "Name")) #"^/" "")
                                                        (get-in i ["Config" "Labels" owner-label]))))))
                         (refuse (str "container " c " is not one the gate acts on"))
                         (and (= "network" act) (str/ends-with? p "/connect") (not ci?) (not (drops-raw? (get i "HostConfig"))))
                         (refuse (str "container " c " may open raw sockets, so it could answer for another's address: it is connected to no network"))
                         :else (if-let [w (seq (act-refusals cfg i act params))] (apply refuse w) (f i)))))
            {:keys [list create container action exec volume-create network-create network-connect exec-create
                    volume-delete network-delete image-delete image-tag]} decided
            qwhy (query-refusals cfg method (:path req) params)]
        (cond
          (and ci? (not (unasked-routes p)) (not asker))
          (refuse "the CI gate answers only a container of its clutch working in a worktree on its CI network")

          ;; a build fetches what its Dockerfile names from the runtime host's own network, which
          ;; reaches this gate too: it comes from no container
          (and (not ci?) (seq (:clutch cfg)) (not (unasked-routes p))
               (not= (:clutch cfg) (get-in caller ["Config" "Labels" "nido.clutch"])))
          (refuse "the clutch's gate answers only a container of its clutch on its API network")

          ;; which names are the clutch's own turns on which longer clutches there are (`own-name?`)
          (and (not ci?) (seq (:clutch cfg)) (not (unasked-routes p)) (nil? (:others cfg)))
          (refuse "the runtime did not say which clutches it holds, so whose a name is cannot be told: ask again")

          (seq qwhy) (apply refuse qwhy)

          ;; an anchor goes only on the image whose id it names, and on it by that id
          (and image-tag (anchor-ref? (get params "repo")))
          (let [id (str (get (upstream-json socket (str "/images/" image-tag "/json")) "Id"))]
            (if-let [w (seq (anchor-refusal params id))]
              (apply refuse w)
              (pass :path (str "/images/" id "/tag"))))

          create
          (let [m (json-body)
                typed? (empty? (api/body-refusals :container-create m))
                params (cond-> params
                         ;; `docker run` without --name sends none, and CI's are all named ci-*
                         (and ci? (not (seq (get params "name"))))
                         (assoc "name" (str "ci-" (subs (str/replace (str (random-uuid)) "-" "") 0 12))))
                nm (when typed? (str (get-in m ["HostConfig" "NetworkMode"])))
                peer (when (and ci? typed? (re-matches #"container:[a-zA-Z0-9][a-zA-Z0-9_.-]*" nm))
                       (let [i (inspect-of (subs nm 10))] (when (own-container? cfg i) (get i "Id"))))
                ;; the peer by the id it was judged under
                m (cond-> m peer (assoc-in ["HostConfig" "NetworkMode"] (str "container:" peer)))
                cfg (if (and ci? typed?)
                      (let [[vols nets] (create-names m)]
                        (hold false vols nets)
                        (assoc cfg :joinable (when peer [peer])
                               :dashboards (when (seq (get-in m ["HostConfig" "PortBindings"])) (dashboard-ports socket))
                               :owners (merge (owners-of socket "volumes" vols) (owners-of socket "networks" nets))))
                      cfg)
                refusals (seq (create-refusals cfg m params))
                image-labels (when-not refusals (image-labels-of socket (get m "Image")))
                cfg (assoc cfg :image-labels image-labels)
                ;; a volume that is not there the runtime would make, as its asker's image has it
                socket-volume (:socket (vcs-guard/signer-volumes (str (:clutch cfg))))
                signer (when (and (not ci?) (not refusals) (some #{socket-volume} (first (create-names m))))
                         (looked (str "/volumes/" (enc socket-volume))))]
            (if-let [w (or refusals
                           (when (or (::absent signer) (::unread signer))
                             [(str "the volume of the clutch's signer " socket-volume " "
                                   (if (::absent signer) "is not there: the runtime's host makes it" "could not be read: ask again"))])
                           (when-not image-labels
                             ["the runtime did not say what labels the image carries, which are its container's too: ask again"]))]
              (apply refuse w)
              (if-not ci?
                (send (without-raw-sockets (without-image-roles cfg m)) :params params)
                ;; a volume a create names that does not exist yet the runtime would make
                ;; unlabelled: the gate makes it the asker's first, and reads whose it then is
                (let [new (for [[n r] (get-in cfg [:owners "volumes"]) :when (not (:exists? r))] n)
                      taken (vec (for [n new
                                       :let [r (upstream! socket "POST" "/volumes/create" (labelled {"Name" n} cfg))]
                                       :when (not= (:owner cfg) (get-in r [:body "Labels" owner-label]))]
                                   n))
                      unmade (when (empty? taken) (make-missing! cfg caller (made-where-missing (get m "HostConfig"))))]
                  (cond
                    (seq taken) (refuse (str "volume " (str/join "," taken) " is not one of the CI's"))
                    unmade      (refuse unmade)
                    :else (send (without-raw-sockets (ci-rewrite cfg (without-image-roles cfg (labelled m cfg)))) :params params))))))

          (or volume-create network-create)
          (let [m (json-body)
                [kind why-of] (if volume-create ["volumes" volume-create-refusals] ["networks" network-create-refusals])
                _ (when ci? (if volume-create (hold true [(get m "Name")] nil) (hold true nil [(get m "Name")])))
                cfg (cond-> cfg ci? (assoc :owners (owners-of socket kind [(get m "Name")])))]
            (if-let [w (seq (why-of cfg m))]
              (apply refuse w)
              (send (cond-> m ci? (labelled cfg)))))

          network-connect
          (let [net (looked (str "/networks/" network-connect))
                nname (get net "Name")
                cfg (cond-> cfg ci? (assoc :owners (owners-of socket "networks" [nname])))
                m (json-body)
                why (cond-> (api/body-refusals body m)
                      (not (and nname (seq (get net "Id")) (not (#{"bridge" "none" "host" "default"} nname)) (own-network? cfg nname)))
                      (conj (str "network " (or nname network-connect) " is not one the gate connects to"))
                      (and (not ci?) (= nname (str "nido-" (:clutch cfg) "-api")))
                      (conj "nothing is connected to the API network")
                      (not (re-matches #"[a-zA-Z0-9][a-zA-Z0-9_.-]*" (str (get m "Container"))))
                      (conj "it names no container"))]
            (cond
              (::unread net) (unread (str "network " network-connect) (::unread net))
              (and (::absent net) (not ci?) (own-network? cfg (str network-connect))) {:status 404 :body (::absent net)}
              (seq why) (apply refuse why)
              :else
              ;; connecting or disconnecting one of the clutch's own containers is an act on it
              (on-own (get m "Container") "network"
                      (fn [i] (send (assoc m "Container" (get i "Id"))
                                    :path (str "/networks/" (get net "Id") (subs p (str/last-index-of p "/"))))))))

          image-delete
          (if-let [w (seq (image-delete-refusals cfg (str image-delete) params))] (apply refuse w) (pass))

          ;; a removal: the asker's own ci-* in :ci mode; in :clutch mode one named the clutch's,
          ;; never a machine-wide volume it shares (`:volumes`) or its signer's, or for the core
          ;; what the clutch's CI made (`clears-ci?`)
          volume-delete
          (let [v (str volume-delete)
                _ (hold true [v] nil)
                ;; one named CI's is judged by whose the runtime says it is
                vol (when (re-matches #"ci-[a-zA-Z0-9_.-]+" v) (looked (str "/volumes/" (enc v))))
                owner (get-in vol ["Labels" owner-label])
                cfg (cond-> cfg ci? (assoc :owners (when (and vol (not (::unread vol)))
                                                     {"volumes" {v {:exists? (not (::absent vol)) :owner owner}}})))]
            (cond
              (::unread vol) (unread (str "volume " v) (::unread vol))
              ;; gone, to the one that clears what CI left
              (and (::absent vol) (not ci?) (:privileged? cfg)) {:status 404 :body (::absent vol)}
              (if ci?
                (own-volume? cfg v)
                (or
                 (clears-ci? cfg v owner)
                 (and (own-name? (:clutch cfg) (:others cfg) v) (not (some #{v} (:volumes cfg)))
                      (not (signers-volume? cfg v)))))
              (pass)
              :else (refuse (str "volume " v " is not one the gate removes"))))

          network-delete
          (let [there #(looked (str "/networks/" network-delete))
                n (or (get (there) "Name") (str network-delete))
                _ (hold true nil [n])
                ;; read again now that its name is held: who has it may have changed until then
                net (there)
                cfg (cond-> cfg ci? (assoc :owners (owners-of socket "networks" [n])))]
            (cond
              (::unread net) (unread (str "network " n) (::unread net))
              (and (::absent net) (not ci?) (or (:privileged? cfg) (own-network? cfg n))) {:status 404 :body (::absent net)}
              (and (not (#{"" "default" "bridge" "none" "host"} n))
                   (or (own-network? cfg n) (clears-ci? cfg n (get-in net ["Labels" owner-label]))))
              (pass :path (str "/networks/" (or (get net "Id") n)))
              :else (refuse (str "network " n " is not one the gate removes"))))

          exec-create
          (on-own exec-create "exec"
                  (fn [i] (let [m (json-body)]
                            (if-let [w (seq (exec-refusals cfg m))]
                              (apply refuse w)
                              (send m :path (str "/containers/" (get i "Id") "/exec"))))))

          ;; on the network its name was read as: a build looks it up by what it is given at each step
          (= "/build" p)
          (let [id (when ci? (:id (get-in cfg [:owners "networks" (str (get params "networkmode"))])))]
            (pass :params (build-capped (:memory cfg) (cond-> params (seq (str id)) (assoc "networkmode" id)))))

          list (if ci? (pass :params (ci-list-params params (:owner cfg))) (pass))

          container
          (on-own container action
                  (fn [i]
                    (let [go (fn [] (pass :path (str "/containers/" (get i "Id") (when (not= "delete" action) (str "/" action)))
                                          :params (wait-capped action i params)))
                          ;; the runtime looks a network up by its name as the container starts, however
                          ;; long after the create it was judged at
                          nets (when (and ci? (#{"start" "restart"} action))
                                 (filter #(str/starts-with? (str %) "ci-") (joined-networks i)))]
                      (if (empty? nets)
                        (go)
                        (do (hold false nil nets)
                            (let [cfg (assoc cfg :owners (owners-of socket "networks" nets))]
                              (if-let [n (first (remove #(own-network? cfg %) nets))]
                                (refuse (str "network " n " is not one the gate lets a container join"))
                                (go))))))))

          exec
          (let [e (looked (str "/exec/" exec "/json"))
                c (get e "ContainerID")]
            (cond
              (::unread e) (unread (str "exec " exec) (::unread e))
              (and (::absent e) (not ci?)) {:status 404 :body (::absent e)}
              (not (seq c)) (refuse (str "exec " exec " is in no container the gate acts on"))
              :else
              (on-own c "exec"
                      (fn [_] (if body
                                (let [m (json-body)]
                                  (if-let [w (seq (api/body-refusals body m))] (apply refuse w) (send m)))
                                (pass))))))

          :else (pass))))))

(defn- left?
  "Whether throwable `t` is a client that closed its connection before it was done with: an ordinary
   end of one, which leaves no one to answer."
  [t]
  (and (instance? java.io.IOException t)
       (boolean (re-find #"(?i)broken pipe|connection reset|socket closed" (str (ex-message t))))))

(defn- serve-one!
  "Read the one request `client` is served, judge it under `cfg` (`judge`) and answer or relay it. In
   :ci mode it is read as its asker's, and refused where the gate cannot name one; in :clutch mode
   as the clutch's core's or upgrader's, or as any other caller's (`clutch-privileged?`) — each from
   the container at the address the connection comes from."
  [cfg ^Socket client]
  (with-open [client client]
    (.setSoTimeout client head-ms)
    (.setTcpNoDelay client true)
    (let [in  (BufferedInputStream. (.getInputStream client))
          out (.getOutputStream client)
          {:keys [head refused]} (try (http/read-head in) (catch java.net.SocketTimeoutException _ nil))
          req (when head (http/parse-head head))]
      (when (or head refused)
        (if-let [w (or refused (:refused req))]
          (say! out 403 w)
          (let [;; a client that waits to be told to send its body is told so when it is first read
                told (atom (nil? (http/header req "expect")))
                ;; the names this request is acted on by, held until it is answered
                holds (atom #{})
                serving (atom {})
                ;; from the first name held until the answer is out
                deadline (atom nil)
                req (assoc req :holds holds
                           :held! #(when (and (seq @holds) (nil? @deadline)) (reset! deadline (ended-after serving client held-ms)))
                           :before-body! #(when (compare-and-set! told false true)
                                                (.write out (ascii "HTTP/1.1 100 Continue\r\n\r\n"))
                                                (.flush out)))
                judged
                #(try (judge cfg req in (address-of client))
                      (catch clojure.lang.ExceptionInfo e
                        (cond
                          (:refused (ex-data e)) {:status 403 :body {"message" (str "nido gate: " (:refused (ex-data e)))}}
                          ;; the client left before its body was whole: there is no one to answer
                          (:cut (ex-data e)) nil
                          :else (throw e)))
                      (catch java.io.IOException e
                        (if (:over @serving)
                          {:status 502 :body {"message" "nido gate: the runtime did not answer in time"}}
                          (throw e))))]
            (binding [*serving* serving]
              (try
                (let [{:keys [pass status body]} (judged)]
                  (cond
                    pass (relay! cfg client in out req pass)
                    ;; nothing more is done by the names
                    status (do (let-go! cfg holds) (respond! out status body))))
                (finally (let-go! cfg holds)
                         (some-> ^java.io.Closeable @deadline .close))))))
        (linger! client in)))))

(defn ^{:malli/schema [:=> [:cat :int [:maybe :string]] :keyword]}
  entitlement-of
  "What a probe build on the host's network says of the runtime's builder, from its exit `code`
   and `output`: :refused where the build failed in the builder's own words for the network.host
   entitlement not being allowed, :allowed where the build got as far as running its step (or ended
   0), else :unknown — a client with no BuildKit, a runtime that answers nothing. Pure."
  [code output]
  (let [o (str/lower-case (str output))]
    (cond
      (zero? code) :allowed
      (re-find #"entitlement network\.host is not allowed" o) :refused
      (str/includes? o "/bin/sh") :allowed
      :else :unknown)))

(def ^:private probe-ms
  "How long the client is given to answer."
  30000)

(defn- probe-argv
  "The client's argv that asks for a build on the host's network over `socket`. It names buildx: a
   bare `docker build` whose client finds no buildx falls back to the classic builder, which knows
   no entitlements and so reads as one that allows it."
  [socket]
  ["docker" "-H" (str "unix://" socket) "buildx" "build" "--network" "host" "--no-cache" "-"])

(defn ^{:malli/schema [:=> [:cat fn? :string] [:map [:says :keyword] [:line [:maybe :string]]]]}
  builder-entitlement
  "Whether the runtime's builder (dockerd's BuildKit) refuses the host's network to a build
   (`entitlement-of`), as `:says`, with the client's last line as `:line`: a build of `FROM scratch`
   + `RUN true` on the host's network, asked for through the runtime's own client over `socket`
   (`probe-argv`), its Dockerfile on the client's input, by the bounded call `call`
   (`nido.platform.launch/call!`). BuildKit decides the entitlement before it runs the step, and the
   step cannot run in scratch, so the build makes nothing either way. Asked through the client
   because the daemon answers nothing at all to such a build sent as a plain /build request while it
   refuses the entitlement. :unknown where the client cannot be run or has not ended within
   `probe-ms`, when it is ended with all it started."
  [call socket]
  (try
    (let [{:keys [exit out timed-out] :as r}
          (call (probe-argv socket)
                {:timeout-ms probe-ms :in "FROM scratch\nRUN true\n" :err :out
                 ;; nothing of this process's environment chooses another daemon or builder
                 :env {"DOCKER_HOST" nil "DOCKER_CONTEXT" nil "BUILDX_BUILDER" nil "BUILDKIT_HOST" nil}})]
      (cond
        timed-out {:says :unknown :line (str "the client did not end within " (quot probe-ms 1000) " s")}
        (nil? exit) {:says :unknown :line (str (:message r))}
        :else {:says (entitlement-of exit out)
               :line (last (remove str/blank? (str/split-lines (str out))))}))
    (catch Exception e {:says :unknown :line (ex-message e)})))

(defn- builder-words
  "What the gate logs of `verdict`, the builder's answer: refused, allowed or not known, each its own
   sentence. Pure."
  [{:keys [says line]}]
  (str "nido gate: builder network-host " (name says)
       (case says
         :refused " (BuildKit passed to CI)"
         :allowed (str " — BuildKit is refused to CI until the daemon refuses it: daemon.json {\"builder\": {\"entitlements\": "
                       "{\"network-host\": false, \"security-insecure\": false, \"device\": false}}}")
         " — the builder could not be asked, so BuildKit is refused to CI until it can; asked again in a minute")
       (when-not (= :refused says) (str " · the client said: " (or line "nothing")))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  serve!
  "Serve the gate on TCP `:port` (on `:bind`, default 0.0.0.0) in front of the Docker socket at
   `:socket`, under `cfg` — {:mode :clutch|:ci, :clutch, :binds [path …], :volumes, :code-volume,
   :code-root, :memory, :cgroup-parent}, the last two a CI create's cap and cgroup parent
   (`ci-capped`) — each connection on a thread of its own, with no deadline. It reads the runtime's
   builder entitlement (`builder-entitlement`) as it starts and every ten minutes — every minute
   while it could not be read — through the bounded call `:call`, and logs the first answer and each
   that differs from the last; without a `:call` it asks nothing, and the builder stays unknown. Answers {:server :port :builder}, :builder the atom it
   reads; closing :server stops it. Throws where `cfg` names no clutch."
  [{:keys [port bind call clutch] :as cfg}]
  (when-not (seq clutch) (throw (ex-info "a gate names the clutch it answers for" {})))
  (let [ss (doto (ServerSocket.) (.setReuseAddress true)
             (.bind (InetSocketAddress. (str (or bind "0.0.0.0")) (int port))))
        builder (atom :unknown)
        cfg (assoc cfg :builder-state builder :others-cache (atom nil) :held (atom {}))
        room (Semaphore. max-connections)
        ;; address → how many of its connections are open
        held (atom {})]
    (when call
      (doto (Thread. ^Runnable
                     (fn []
                       ;; the first verdict is printed whatever it is, later ones where they differ
                       (loop [said nil]
                         (let [{:keys [says] :as verdict} (builder-entitlement call (:socket cfg))]
                           (reset! builder says)
                           (when (not= says said) (println (builder-words verdict)) (flush))
                           (when-not (.isClosed ss)
                             (Thread/sleep (if (= :unknown says) 60000 600000))
                             (recur says)))))
                     "nido-gate-builder-probe")
        (.setDaemon true) (.start)))
    (doto (Thread. ^Runnable
                   (fn []
                     (loop []
                       (when-let [c (try (.accept ss) (catch Exception _ nil))]
                         (let [ip (address-of c)
                               within? (<= (get (swap! held update ip (fnil inc 0)) ip) max-connections-each)
                               roomy? (and within? (.tryAcquire room))
                               done! #(do (when roomy? (.release room))
                                          (swap! held (fn [m] (if (< 1 (get m ip 0)) (update m ip dec) (dissoc m ip)))))]
                           (if roomy?
                             (doto (Thread. ^Runnable #(try (serve-one! cfg c)
                                                            (catch Throwable t
                                                              (binding [*out* *err*]
                                                                (when-not (left? t) (println "nido gate:" (or (ex-message t) (str t))))))
                                                            (finally (done!))))
                               (.setDaemon true) (.start))
                             (do (done!) (try (.close ^Socket c) (catch Exception _ nil)))))
                         (recur))))
                   "nido-docker-gate")
      (.start))
    {:server ss :port (.getLocalPort ss) :builder builder}))
