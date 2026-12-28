(ns canvas.platform.docker-gate
  "Self-spec: `nido.platform.docker-gate` — nido's own gate in front of the runtime's Docker socket
   (the runtime design, §7): what the core and intake reach Docker through, and what a CI Job
   reaches its own containers through."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.platform.docker-api :as docker-api]
            [canvas.platform.plain-http :as plain-http]
            [canvas.platform.vcs-guard :as vcs-guard]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-docker-gate
  "An HTTP proxy from a TCP port to the runtime's Docker socket that reads each request before it
   passes it on, and the only container that holds the socket. The boundary it holds is the
   runtime's host and daemon: nothing that passes through it gets root on the host, a host path,
   the raw socket, or code into the gate. An endpoint passes only where its allowlist names it; a
   container create is refused where it asks for privilege, added capabilities or a capability set
   of its own, a namespace of the host's, devices or device rules, a security option other than
   no-new-privileges, masked or read-only paths of its own, a runtime other than runc, a port
   published beyond 127.0.0.1, another container's volumes or a bind mount outside the allowed
   paths, or lacks the clutch's labels; and an act on a container passes only where the container
   is the gate's own — its clutch's, or in CI mode one of its asker's ci-* containers — or, in the
   clutch's gate, where the runtime holds no record of it. A clutch's names are never a longer
   clutch's. A volume is created only with the local driver and no options, named as its own; a
   container mounts only its own named volumes, with no driver configuration, and joins only its
   own networks, and removes only its own volumes and networks; an exec is never privileged, and in the clutch's gate names no root user; nothing
   is connected to the API network; a build runs on the default bridge, none, or in CI mode a
   network of its asker's, and takes no remote context the daemon would fetch itself. In CI mode the gate
   answers only an asker it can name — the container of its clutch on its CI network the request
   comes from, working in a worktree — labels what it creates as that asker's, binds only under
   that worktree and its temporary directory, carries no nido.* label, builds, tags, pulls or
   imports no image of nido's by name, renames only to ci-* names, is capped as a Job is (memory,
   processes, out-of-memory score, the Jobs' cgroup parent), and passes BuildKit's session only
   where the runtime's builder refuses the host's network — a name a BuildKit build gives inside it
   goes unread, which holds because nothing nido runs resolves an image by a tag and nothing it
   builds is built on one. A create carries no
   negative out-of-memory score, no disabled out-of-memory kill, no cgroup parent but nido's own
   slices (none in CI mode), the clutch's core aside. A gate's code never comes from inside its
   clutch: no route replaces one and no caller takes a gate's name; the person replaces the gates
   from the runtime's host. In the clutch's gate only the core and the upgrader — read from the
   container on the API network a request comes from — create, rename to or act on (but to read or
   put back) the clutch's own containers (a network connect or disconnect of one included), join the
   API network, build, tag, pull or remove an image of nido's, or create a container mounting the
   clutch's secrets volume, its control volume (a verb's images/ subpath aside) or a cutover's
   history — each history root bound exactly, never a path below it, whose symlinks would lead
   the bind to host paths outside it. One request a connection:
   nothing a client writes behind it reaches the runtime until the runtime's own answer takes the
   connection over. A connection has no deadline, so builds, logs and attaches stream through.

   HIDES the socket, how a request is relayed, and the rules of who may do what."
  (Claim the-runtime-reads-only-what-the-gate-judged
    "What a gate passes on of a request — its head, its query and any JSON body — is written by the gate from what it read and judged, and after it no byte of the client's reaches the runtime unless the runtime's answer to that request took the connection over."
    {:evidence "round" :reads [platform-docker-gate serve! hijack? decide] :kind "guarantee" :source "judged"})
  (Claim a-volumes-path-does-not-climb
    "A container created through either gate mounts a part of a volume only by a path with no .. segment, whoever asks and whichever volume it is, so that it stays inside that volume does not rest on the runtime's own check. A link lying inside the volume is the runtime's to refuse, not the gate's."
    {:evidence "test" :reads [platform-docker-gate create-refusals] :kind "guarantee" :source "judged"})
  (Claim a-name-gives-no-right
    "What a gate lets a caller do, or lets be done to a container, is never won by a container's name alone; a name the clutch keeps for its own only costs a right. It is read from labels, a CI asker's from the directory it works in too, and no label changes once a container is made, nor counts where only its image says it. The label of one of the clutch's own roles, of its upgrader, of what that one makes or of a chat is given through a gate only by the core, the upgrader and the upgrader's maker, and through the CI gate no label of nido's is given at all. Intake and a verb's container, which bring sessions up, do label a container of their clutch a session, a service, a verb or a Job: it is then given the signer's socket where such a one is, which its maker holds too, and by its label neither the secrets, the control volume beyond its images, the API network nor an act on the clutch's own containers. A caller names a container, at its create or by a rename, only as one of its clutch's or, in CI mode, ci-*."
    {:evidence "round" :reads [platform-docker-gate clutch-privileged? act-refusals role-refusals oom-refusals own-container? without-image-roles] :kind "guarantee" :source "judged"})
  (Claim whose-a-name-is-holds-until-it-is-acted-on
    "In CI mode, whose a ci-* volume or network is, read by its kind and its name — a volume and a network of one name may be two askers' — still holds when the runtime acts on what was judged by it: a gate passes no other create, removal, container create or container start naming it between that reading and the runtime's answer where one of them makes or removes it; a container starts only while every ci-* network it joins that exists is its asker's; and a build joins such a network by the id that was read. A removal of a ci-* volume through a clutch's gate is held the same way. No caller puts that answer off without end: a stop's or a restart's wait is capped, and past a deadline longer than that the gate gives up on the runtime, and seconds later on a client that takes no answer, and holds the name no more. It covers what passes through one gate, not two gates at once: a removal through the clutch's gate can meet a name of CI's temporary data that the CI gate gave to another in the same instant."
    {:evidence "round" :reads [platform-docker-gate serve! own-volume? own-network?] :kind "guarantee" :source "judged"})
  (Claim the-signer-is-given-only-to-what-commits
    "No container created through either of a clutch's gates mounts the volume of the clutch's signing key, whoever asks; and only one that commits for the clutch — a role, a verb's container, a session, a Job off the CI network — mounts its signer's socket, read-only. A container made through the CI gate, a CI Job and a declared service are refused it, and no caller of a gate creates, renames to, acts on or removes the signer or its volumes."
    {:evidence "round" :reads [platform-docker-gate signer-refusals create-refusals act-refusals] :kind "guarantee" :source "judged"})
  (Operation decide
    "What the gate does with a request of a method on a path: pass it, read it as a listing or a
     create, check the container or exec it names is its own first, or refuse it and why. Pure."
    {:signature [:=> [:catn [:method :string] [:path :string]] :map]
     :delegates [docker-api/split-version docker-api/endpoint]})
  (Operation hijack?
    "Whether a request of a method on a path is one whose connection the runtime may take over — an
     attach, an exec's start, a build session — and so the only kind passed with its Upgrade. Pure."
    {:signature [:=> [:catn [:method :string] [:path :string]] :boolean]
     :delegates [docker-api/split-version docker-api/endpoint]})
  (Operation own-name?
    "Whether a name is a clutch's own and not one of a longer clutch on the runtime. Pure."
    {:signature [:=> [:catn [:clutch [:maybe :string]] [:others [:maybe [:sequential :string]]] [:n [:maybe :string]]] :boolean]})
  (Operation own-volume?
    "Whether a named volume is one a container the gate creates may mount. Pure."
    {:signature [:=> [:catn [:cfg :map] [:v [:maybe :string]]] :boolean]})
  (Operation own-network?
    "Whether a network is one the gate lets a container join. Pure."
    {:signature [:=> [:catn [:cfg :map] [:n [:maybe :string]]] :boolean]})
  (Operation ci-tmpdir
    "The temporary directory on the code volume a CI asker working in a worktree is given. Pure."
    {:signature [:=> [:catn [:code-root [:maybe :string]] [:root :string]] :string]})
  (Operation asker-scope
    "Who a CI gate's caller is, from its container as the runtime reads it: its worktree, the
     owner its CI's resources are labelled with and, where the core labelled it with one, the most
     memory a container it creates may take; or none. Pure."
    {:signature [:=> [:catn [:cfg :map] [:inspect [:maybe :map]]] [:maybe :map]]})
  (Operation volume-create-refusals
    "Why a volume create is refused, or none. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] [:vector :string]]
     :delegates [docker-api/body-refusals]})
  (Operation network-create-refusals
    "Why a network create is refused, or none. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] [:vector :string]]
     :delegates [docker-api/body-refusals]})
  (Operation exec-refusals
    "Why an exec create is refused — privileged, or in the clutch's gate naming root — or none.
     Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] [:vector :string]]
     :delegates [docker-api/body-refusals]})
  (Operation nido-ref?
    "Whether an image reference names one of nido's images, however it is spelled. Pure."
    {:signature [:=> [:catn [:r :any]] :boolean]})
  (Operation turn-label
    "The label a Job's container carries one of its turn's variables under. Pure."
    {:signature [:=> [:catn [:k :string]] :string]})
  (Operation fits-name?
    "Whether a name is the one nido gives the container of a clutch its labels say it is: labels
     alone make a container nothing, since a build's step has its Dockerfile's. Pure."
    {:signature [:=> [:catn [:clutch [:maybe :string]] [:n [:maybe :string]] [:labels [:maybe [:map-of :string :string]]]] :boolean]})
  (Operation names-its-own?
    "Whether a name is one only nido and the callers of a clutch's gate give a container: the
     clutch's own or a Job's. Pure."
    {:signature [:=> [:catn [:clutch :string] [:n [:maybe :string]]] :boolean]})
  (Operation without-image-roles
    "A create's body with every label nido reads, and any other of nido's or the runtime's its image
     carries, set to nothing where the caller gives none, so its image's cannot say it. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] :map]})
  (Operation query-refusals
    "Why a passed request is refused by its query — a build on the host's network, or in CI mode a
     build, tag or pull of an image of nido's, or BuildKit where the builder allows the host's
     network — or none. Pure."
    {:signature [:=> [:catn [:cfg :map] [:method :string] [:path :string] [:query :map]] [:vector :string]]})
  (Operation create-refusals
    "Why a container create is refused under the gate's settings, or none where it passes. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map] [:query :map]] [:vector :string]]
     :delegates [docker-api/body-refusals]})
  (Operation without-raw-sockets
    "A create's body with NET_RAW dropped, so the container cannot answer for another's address, which
     is how a gate knows its caller. Pure."
    {:signature [:=> [:catn [:body :map]] :map]})
  (Operation build-capped
    "A classic build's parameters with each step's memory capped, no swap beyond it. Pure."
    {:signature [:=> [:catn [:cap [:maybe :int]] [:params :map]] :map]})
  (Operation ci-rewrite
    "A CI create with every bind under the code root made a volume-subpath mount of the code
     volume at the same path, and capped as a Job is: memory (its project's declared cap in place
     of a Job's), out-of-memory score, the Jobs' cgroup parent. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] :map]})
  (Operation own-container?
    "Whether a container, as inspect reads it, is one the gate acts on. Pure."
    {:signature [:=> [:catn [:cfg :map] [:inspect [:maybe :map]]] :boolean]})
  (Operation clears-ci?
    "Whether the caller may remove a CI's container, volume or network: the clutch's core or its
     upgrader, what a CI of that clutch made. Pure."
    {:signature [:=> [:catn [:cfg :map] [:n [:maybe :string]] [:owner [:maybe :string]]] :boolean]})
  (Operation ci-list-params
    "A listing's parameters narrowed to the asker's ci-* containers. Pure."
    {:signature [:=> [:catn [:m :map] [:owner :string]] :map]
     :delegates [docker-api/read-json]})
  (Operation image-delete-refusals
    "Why an image removal is refused: only the clutch's gate removes an image, for its core alone,
     one named by a nido repository, never by a bare id, never forced. Pure."
    {:signature [:=> [:catn [:cfg :map] [:name :string] [:q :map]] [:vector :string]]})
  (Operation reserved-name
    "What a container name is of a clutch's: a gate's, a role's or its upgrader's (with -prev,
     -setup or -import), or nil. Pure."
    {:signature [:=> [:catn [:clutch [:maybe :string]] [:n :any]] [:maybe :keyword]]})
  (Operation clutch-privileged?
    "Whether the clutch gate's caller, its container as the runtime answers it, is the clutch's core
     or its upgrader, by labels no other caller can give a container. Pure."
    {:signature [:=> [:catn [:clutch [:maybe :string]] [:inspect [:maybe :map]]] :boolean]})
  (Operation signer-refusals
    "Why a clutch-gate create is refused for what it mounts of the clutch's signer: the key's volume
     always; the socket's but read-only in a container that commits. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map]] [:vector :string]]
     :delegates [vcs-guard/signer-volumes]})
  (Operation role-refusals
    "Why a clutch-gate create is refused by who asks it: a gate's name for every caller; a role's
     name, a role's label or the API network for any caller but the core and the upgrader. Pure."
    {:signature [:=> [:catn [:cfg :map] [:body :map] [:query :map]] [:vector :string]]})
  (Operation act-refusals
    "Why an act on a container is refused by who asks it: in :ci mode a rename off ci-*; in :clutch
     mode a rename to a gate's name, and for any caller but the core and the upgrader a rename to a
     role's name or any act on the clutch's own containers but a read or putting one back. Pure."
    {:signature [:=> [:catn [:cfg :map] [:inspect [:maybe :map]] [:action :string] [:query :map]] [:vector :string]]})
  (Operation privileged-mount-refusals
    "Why a clutch-gate create's mounts are refused by who asks it: the secrets volume, the control
     volume but its images/ subpath, and a history root for any caller but the core and the
     upgrader; a path below a history root for every caller. Pure."
    {:signature [:=> [:catn [:cfg :map] [:hc :map]] [:vector :string]]})
  (Operation oom-refusals
    "Why a create's out-of-memory and cgroup settings are refused: a negative score, a disabled
     out-of-memory kill, a cgroup parent but nido's own slices (none in :ci mode); the clutch's core
     exempt. Pure."
    {:signature [:=> [:catn [:cfg :map] [:hc :map] [:body :map]] [:vector :string]]})
  (Operation release-ref?
    "Whether an image reference names an image the clutch's own containers are built or run from —
     a release, the runtime image, the census's — which only the core and the upgrader build, tag
     or pull. Pure."
    {:signature [:=> [:catn [:r :any]] :boolean]})
  (Operation anchor-ref?
    "Whether an image reference names one of nido's anchors, nido-pin:<id>. Pure."
    {:signature [:=> [:catn [:r :any]] :boolean]})
  (Operation anchor-refusal
    "Why a tag naming an anchor is refused for an image: an anchor goes only on the image whose
     content id it names, from any caller. Pure."
    {:signature [:=> [:catn [:q :map] [:id :string]] [:vector :string]]})
  (Operation entitlement-of
    "What a probe build on the host's network says of the runtime's builder. Pure."
    {:signature [:=> [:catn [:code :int] [:output [:maybe :string]]] :keyword]})
  (Operation builder-entitlement
    "Whether the runtime's builder refuses the host's network to a build, by a probe build that
     changes nothing, asked for through the runtime's own client over the socket and bounded in
     time: what it says, and the client's last line."
    {:signature [:=> [:catn [:call fn?] [:socket :string]] [:map [:says :keyword] [:line [:maybe :string]]]]})
  (Operation serve!
    "Serve the gate on a TCP port in front of the socket, each connection on a thread of its own,
     with no deadline, reading the builder's entitlement as it starts and logging the first answer whatever it is; answers the server, its port
     and the entitlement it reads."
    {:signature [:=> [:catn [:cfg :map]] :map]
     :delegates [plain-http/read-head plain-http/parse-head plain-http/read-body plain-http/each-part!
                 plain-http/body-writer plain-http/read-answer plain-http/query-string plain-http/header
                 docker-api/read-json docker-api/json-bytes docker-api/body-refusals docker-api/param-refusals
                 docker-api/split-version docker-api/endpoint]}))
