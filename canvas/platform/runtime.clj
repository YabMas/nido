(ns canvas.platform.runtime
  "Self-spec: `nido.platform.runtime` — a clutch as containers on nido's runtime: what runs, how it
   is brought up, and how it moves onto another release (the runtime design, §3 and §8)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.occupancy :as occupancy]
            [canvas.platform.secrets :as secrets]
            [canvas.platform.vcs-guard :as vcs-guard]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-runtime
  "A clutch is its named volumes, a network of its own and an API network, and five long-lived
   containers from one release image, run by its content id and never by a tag — the gate, the core, intake, the dashboard and a cli a
   person's verbs run in — beside a CI gate on a network of its own, which a CI Job's runtime is, and
   a signer on none, which alone mounts the clutch's signing key;
   the core, intake, the dashboard and the cli alone mount its control socket's and its secrets'
   volumes — each named and hostnamed nido-<c>-<role>, restarted unless stopped,
   labelled with the settings it was brought up with, running as the clutch's user with its
   volumes at fixed paths. The gate answers only the core, intake, the upgrader and verb containers,
   and of them only the core and the upgrader act on the clutch's own containers. The dashboard is published on
   the host's loopback alone. Bringing a clutch up is idempotent per container. Its upgrade runs
   in a container of its own, whose name is its lock: the new release's core starts under the same
   name and hostname on the same home volume and is kept only once it serves; then intake and the
   dashboard, kept only once they serve; then the cli. The gates are never an upgrade's: their code
   never comes from inside the clutch, and only the person replaces them, from the runtime's host,
   onto a release built from a checkout they name. On any failure every container is put back
   as it was, but for a core that does not serve once put back: it gives way, once, to the new
   release's, which may have written what it cannot read; each container is recorded set aside before it is stopped, so an upgrade cut off is
   put back by whoever finds it — the next bring-up, a recovery in the upgrader's container the
   core starts, or, where no core runs, the core put back or started again by intake; a decided upgrade settles its
   record before it removes what it kept. Job containers are never touched: the core that serves afterwards takes them back.
   A person's session verbs in the cli are run by the core, which reaches the gate; on the core's
   socket a container is answered session verbs of its own session and its workstream's alone
   (any session's bring-up excepted). A landing of nido is upgraded onto by the core — a
   Surface-only one by moving the dashboard alone onto it, the core, intake and the cli left
   running (`upgrade-dashboard!`) — asked for by commit alone, from a clean export of nido's main as a store on the control
   volume fetched it from the URL the release's image carries — never a checkout, its configuration
   or the projects registry, which Jobs can write; the clutch's own containers load jars from their
   image alone, never the cache volume Jobs and sessions write. The core prunes
   release images but the current, the previous and any a container holds, and sweeps what verbs,
   builds and upgrades left behind. Every runtime command is made through the bounded call its
   caller hands it.

   HIDES the container names, networks, labels, mounts and argv, and the order of the upgrade."
  (Claim the-signing-key-stays-with-the-signer
    "A clutch's signing key is made inside a volume that only its signer and the container that makes the key mount, in that container, on no network, and only its public half is ever printed; a key that is there is never replaced, and one that is lost while its public half still lies on the signer's socket volume only where the person asks for a new one. The volume leaves with the clutch only where its volumes are removed on purpose, which says that the key went with it unless the runtime said there was none."
    {:evidence "round" :reads [platform-runtime ensure-signer! signer-argv signer-key-argv down!] :kind "guarantee" :source "judged"})
  (Claim the-signer-signs-before-anything-commits
    "Bringing a clutch up, and importing one, has its signer sign before any container that commits starts, and stops, naming the signer, where it does not; an upgrade leaves it running, and only the person replaces it, with the gates, from the runtime's host."
    {:evidence "round" :reads [platform-runtime up! ensure-signer! replace-gates! upgrade!] :kind "guarantee" :source "judged"})
  (Operation signer-argv
    "The runtime argv that starts a clutch's signer: alone with its signing key's volume, on no
     network, unlabelled, an ssh-agent's socket on a volume of its own. Pure."
    {:signature [:=> [:catn [:settings :map]] [:vector :string]]
     :delegates [vcs-guard/signer-volumes]})
  (Operation signer-key-argv
    "The runtime argv that makes a clutch's signing key where there is none and prints its public
     half alone. Pure."
    {:signature [:=> [:catn [:settings :map] [:new? :boolean]] [:vector :string]]
     :delegates [vcs-guard/signer-volumes]})
  (Operation ensure-signer!
    "Have a clutch's signer sign: its volumes and its key made where missing, its container started
     or started again; answers what was done and the key's public half, or throws naming the signer —
     or, before anything is made, a clutch on the runtime whose name and this one's extend each other."
    {:signature [:=> [:catn [:call fn?] [:settings :map] [:opts [:? [:maybe :map]]]] :map]
     :delegates [signer-argv signer-key-argv inspect names clutch/name-refusal]})
  (Operation names
    "The names of a clutch's containers and networks."
    {:signature [:=> [:catn [:clutch :string]] [:map-of :keyword :string]]})
  (Operation typed-nido
    "What a command of a clutch's nido begins with, typed on the machine the clutch runs on."
    {:signature [:=> [:catn [:clutch :string] [:flags [:? :string]]] :string]})
  (Operation tag-of
    "The release name an image runs as: its tag."
    {:signature [:=> [:catn [:image :string]] :string]})
  (Operation pinned?
    "Whether an image names its content id (sha256:<id>), so no retag changes it. Pure."
    {:signature [:=> [:catn [:image :string]] :boolean]})
  (Operation anchor-of
    "The content-named tag (nido-pin:<id>) a pinned image is kept named under, nil for another. Pure."
    {:signature [:=> [:catn [:id :string]] [:maybe :string]]})
  (Operation pin-image
    "An image pinned to the content it names now — its id, read once from the runtime, the image
     anchored under it; nil where the runtime holds no such image."
    {:signature [:=> [:catn [:call fn?] [:image :string]] [:maybe :string]]})
  (Operation bootstrap-image
    "The content id a bootstrap verb starts a clutch from: the one its caller named, else the image of
     the container it runs in; never what a tag names."
    {:signature [:=> [:catn [:call fn?] [:named [:maybe :string]] [:host [:maybe :string]]] :string]})
  (Operation pinned-settings
    "A clutch's settings with its image pinned and its release named: what every way to bring a clutch
     up starts it from. An image the runtime does not hold is refused by name."
    {:signature [:=> [:catn [:call fn?] [:settings :map]] :map]
     :delegates [pin-image tag-of]})
  (Operation unfoldable
    "What one release's core may write that another's cannot read, named, or nil. Pure."
    {:signature [:=> [:catn [:old [:maybe :map]] [:new [:maybe :map]]] [:maybe :string]]})
  (Operation mixed-line
    "The verdict of an upgrade whose core stays on one release and the rest on another. Pure."
    {:signature [:=> [:catn [:upgrade :map]] :string]})
  (Operation missing-history
    "What to say where the runtime refuses a start because a bind's source is gone: a clutch's
     history, bound from the host at every start; nil for any other error. Pure."
    {:signature [:=> [:catn [:err :string]] [:maybe :string]]})
  (Operation recorded-image
    "The content id recorded on the control volume for an image key, where the runtime still holds
     that image; nil for none."
    {:signature [:=> [:catn [:call fn?] [:k :string]] [:maybe :string]]})
  (Operation record-image!
    "Record the content id an image key resolved or built to, on the control volume, where no Job,
     session or CI writes."
    {:signature [:=> [:catn [:k :string] [:id :string]] :any]})
  (Operation platform-args
    "The build arguments naming BuildKit's automatic platform arguments for an image of a given
     platform, which the classic builder does not set. Pure."
    {:signature [:=> [:catn [:s [:maybe :string]]] [:vector :string]]})
  (Operation keep-build-log!
    "Keep everything a failed image build printed on the clutch's volume, and answer where; nothing
     outside the runtime."
    {:signature [:=> [:catn [:dockerfile :string] [:r :map]] [:maybe :string]]})
  (Operation classic-build!
    "Build a Dockerfile FROM a base image's content id by the runtime's classic builder, which
     resolves a local id and is one request the gate reads whole, told the base image's platform
     as TARGETARCH and its kin, answering the id the build reported."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :string]})
  (Operation ui-key
    "The clutch's dashboard key, made once by a bring-up and kept with its credentials; nil where this
     process reaches none; throws where it could not be read."
    {:signature [:=> [:catn] [:maybe :string]]
     :delegates [secrets/read-secret]})
  (Operation releases-file
    "Where the clutch records the release it runs, the one before it and the one a dashboard-only
     upgrade moved the dashboard onto, which pruning keeps."
    {:signature [:=> [:catn] :string]})
  (Operation prune-images!
    "Remove the runtime's release images, their anchors and the runtime images they were built on, a
     day old, but those any clutch of the machine records and any a container was created from, never
     forced; where what is kept cannot be told, none, saying why."
    {:signature [:=> [:catn [:call fn?] [:opts [:? :map]]] :map]})
  (Operation sweep!
    "Remove what the clutch's runs left behind: ended verb containers a day old (whether or not
     they wrote their exit), verb directories a week old no container holds, build contexts a day
     old, upgrade files a month old."
    {:signature [:=> [:catn [:call fn?] [:home :string]] :map]})
  (Operation watch-housekeeping!
    "Prune and sweep ten minutes from now and hourly after, on a daemon thread."
    {:signature [:=> [:catn [:call fn?]] :any]})
  (Operation watch-cut-off-upgrades!
    "Look for a cut-off upgrade after a first wait and every five minutes after, on a daemon thread:
     the core recovers it whole; intake only puts back, or starts, a core one left set aside or stopped."
    {:signature [:=> [:catn [:call fn?] [:first-ms :int] [:opts [:? :map]]] :any]})
  (Operation restore-cut-off-core!
    "Where a cut-off upgrade recorded the core set aside and none runs, rename it back, where it was
     renamed, and start it: what intake, which starts no upgrader, does. Where the new release's core was
     made and cannot start, the one kept is started under its -prev name. Its record stays, for the core to
     settle once it serves."
    {:signature [:=> [:catn [:call fn?] [:clutch [:? [:maybe :string]]]] [:maybe :keyword]]})
  (Operation image-id
    "The content id an image reference names now, tagging nothing — what a caller that may tag no
     image of nido's pins a project's image by."
    {:signature [:=> [:catn [:call fn?] [:image :string]] [:maybe :string]]})
  (Operation origin-url
    "Where nido's main is fetched from: the URL the release's image carries, never one a checkout,
     its configuration or the projects registry names."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation origin-fetched
    "When a fetch of nido's main into the origin store last started and last succeeded."
    {:signature [:=> [:catn] [:map [:started [:maybe :int]] [:succeeded [:maybe :int]]]]})
  (Operation fetch-origin!
    "Fetch nido's main and its release tags (pruned of any origin no longer holds) from the image's
     origin URL into the store on the control volume, which no Job or session mounts: nil, or why
     not."
    {:signature [:=> [:catn [:call fn?]] [:maybe :string]]})
  (Operation follows-releases?
    "Whether the clutch platform-clutch's current names follows nido's release tags rather than its
     main: every clutch but the mothership and the legacy home, one that did not resolve included.
     Pure."
    {:signature [:=> [:catn [:current :any]] :boolean]})
  (Operation release-tags
    "The release tags the origin store holds, as last fetched, oldest first by date, then n."
    {:signature [:=> [:catn [:call fn?]] [:vector :string]]})
  (Operation release-target
    "What a clutch's release follows, read in the origin store: nido's main for the mothership; for
     every other clutch the newest release tag origin holds that names a commit main holds and is
     dated no later than today — a pushed tag off main or from the future passed over — and the
     commit it names; never main there, and a refusal where there is none."
    {:signature [:=> [:catn [:call fn?] [:releases? :boolean] [:today [:? :string]]]
                 [:or [:map [:target :string] [:commit :string]] [:map [:refused :string]]]]
     :delegates [release-tags origin-commit]})
  (Operation changed-paths
    "Every path one commit changes against another, as the origin store holds both — a rename's
     source and target alike — or nil when git cannot say: what a landing's footprint is read over by
     the upgrader itself."
    {:signature [:=> [:catn [:call fn?] [:from :string] [:to :string]] [:maybe [:vector :string]]]})
  (Operation tag-naming
    "The newest release tag in the origin store naming a commit, or nil: what a release built from
     that commit records."
    {:signature [:=> [:catn [:call fn?] [:commit :string]] [:maybe :string]]})
  (Operation origin-commit
    "The full commit a revision names in the origin store where nido's main holds it, else nil."
    {:signature [:=> [:catn [:call fn?] [:rev [:maybe :string]]] [:maybe :string]]
     :delegates [origin-reading]})
  (Operation origin-reading
    "What a revision names in the origin store where nido's main holds it, that main does not hold it, or
     why git did not say."
    {:signature [:=> [:catn [:call fn?] [:rev [:maybe :string]]]
                 [:or [:map [:commit :string]] [:map [:none [:= true]]] [:map [:unread :string]]]]})
  (Operation export-origin!
    "Write a commit's tree, as committed in the origin store, into a directory: what a release is
     built from."
    {:signature [:=> [:catn [:call fn?] [:commit :string] [:dest :string]] [:maybe :string]]})
  (Operation session-scope-refusal
    "Why a container, by its labels, may not ask a session verb of a session on the core's socket —
     neither its own nor its workstream's, and not a bring-up — or nil. Unread labels or state
     leave the scope empty."
    {:signature [:=> [:catn [:labels [:maybe [:map-of :string :string]]] [:ws-sessions fn?] [:req :map]] [:maybe :string]]})
  (Operation container-rows
    "The containers a runtime listing holds, with their nido labels, narrowed to a project's sessions
     and services, and to one session's container, its project's services and the verb containers
     working on it. Pure."
    {:signature [:=> [:catn [:out :string] [:project [:maybe :string]] [:session [:maybe :string]]] [:vector :map]]})
  (Operation containers
    "The clutch's containers, read-only and narrowed as `container-rows` narrows them, or why the
     runtime did not list them: what any container of the clutch may ask on the core's socket."
    {:signature [:=> [:catn [:call fn?] [:req :map]] :map]})
  (Operation landing-refusal
    "Why a request to put the clutch onto a landing is not one the core starts — a commit that is
     no commit id, a Surface-only flag that is no boolean — or nil. Pure."
    {:signature [:=> [:catn [:arg :map]] [:maybe :string]]})
  (Operation start-landing!
    "Start the upgrader with the landed commit alone: it holds the origin store against that commit
     and moves the clutch onto the image the landing's data was made by, or the dashboard alone where
     that is all that is owed; told to prepare, the maker of both instead. A landing the services hold
     already starts nothing, and neither does one whose data does not stand. Only the mothership lands: on a clutch that follows release tags it refuses,
     starting nothing."
    {:signature [:=> [:catn [:call fn?] [:arg :map] [:current [:? :any]] [:prepared [:? fn?]]] :map]
     :delegates [landing-refusal follows-releases? landing-served? landing-unread landing-onto start-maker! start-upgrader!]})
  (Operation landing-onto
    "The commit an upgrade a landing is owed goes onto: its own, or that of the furthest on of the
     releases the services it is for run past that; nil where that cannot be read."
    {:signature [:=> [:catn [:call fn?] [:commit :string] [:dashboard-only? [:? :boolean]] [:release [:? [:maybe :string]]]] [:maybe :string]]
     :delegates [dashboard-release origin-commit]})
  (Operation landing-unread
    "Why it is not known whether what serves holds a landed commit, or nil where it is."
    {:signature [:=> [:catn [:call fn?] [:commit :string] [:dashboard-only? :boolean]
                       [:release [:? [:maybe :string]]]] [:maybe :string]]
     :delegates [dashboard-release]})
  (Operation maker-running
    "Whether an upgrade's maker runs, as the runtime answers now, or why that is not known."
    {:signature [:=> [:catn [:call fn?] [:id :any]] [:or [:map [:running :boolean]] [:map [:refused :string]]]]
     :delegates [inspect]})
  (Operation upgrading?
    "Whether the clutch's upgrader runs, read from the runtime and never from a record."
    {:signature [:=> [:catn [:call fn?]] :boolean]})
  (Operation landing-served?
    "Whether the release that serves already holds a landed commit, whoever put it there."
    {:signature [:=> [:catn [:call fn?] [:commit :string] [:dashboard-only? :boolean]
                       [:release [:? [:maybe :string]]]] :boolean]
     :delegates [dashboard-release]})
  (Operation dashboard-release
    "The release a dashboard-only upgrade moved the dashboard alone onto, as the releases record
     names it — its image by content id and its release tag — or nil where the dashboard runs the
     core's: what a bring-up starts a missing dashboard on."
    {:signature [:=> [:catn [:call fn?]] [:maybe [:map [:image :string] [:release [:maybe :string]]]]]})
  (Operation upgrade-dashboard!
    "Move the clutch's dashboard alone onto a release image — a Surface-only landing, or
     nido core:upgrade :only dashboard — the core, intake and the cli never stopped: the dashboard
     is recorded set aside before it is stopped, as an upgrade records any role, so a move cut off is
     put back by the same recovery; started on the new release from the running core's settings by
     its content id; kept only once it serves, and otherwise the one set aside is put back and must
     serve again. A decided move records the dashboard's release; the next upgrade of the whole
     clutch drops it. Refused, nothing stopped, while an earlier upgrade is cut off."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :map]
     :delegates [pin-image role-argv settings-of recover! outside-difference]})
  (Operation role-argv
    "The runtime argv that starts one role of a clutch from its settings. Pure."
    {:signature [:=> [:catn [:settings :map] [:role :keyword]] [:vector :string]]})
  (Operation gate-argv
    "The runtime argv that starts a clutch's gate, the runtime's socket mounted. Pure."
    {:signature [:=> [:catn [:settings :map]] [:vector :string]]})
  (Operation upgrader-argv
    "The runtime argv that starts a clutch's upgrade in a container of its own. Pure."
    {:signature [:=> [:catn [:settings :map] [:opts :map]] [:vector :string]]})
  (Operation settings-of
    "The settings a clutch's container was brought up with, read back off its inspection."
    {:signature [:=> [:catn [:inspect [:maybe :map]]] [:maybe :map]]})
  (Operation own-settings
    "The settings of the clutch this container belongs to, from its environment."
    {:signature [:=> [:catn] [:maybe :map]]})
  (Operation inspect
    "What the runtime answers for a container, or nil where it holds none."
    {:signature [:=> [:catn [:call fn?] [:name :string]] [:maybe :map]]})
  (Operation settled-zone
    "A clutch's settings with the zone it runs in: the one its containers carry, else the one the
     settings name; refused, before anything is made, where that is none or no zone the image knows, and
     where the clutch's name and that of one on the runtime extend each other."
    {:signature [:=> [:catn [:call fn?] [:settings :map]] :map] :delegates [inspect settings-of names clutch/name-refusal]})
  (Operation up!
    "Bring a clutch up, idempotently, its signer first, and say what was done to each container: a missing dashboard
     is started on the release a dashboard-only upgrade moved it onto, where one is recorded."
    {:signature [:=> [:catn [:call fn?] [:settings :map]] [:sequential :map]]})
  (Operation drop-history!
    "Stop a cut-over clutch reading the history it left on the host: its gate and each role
     container removed and brought up again (up!) with the rest of its history, so nothing of
     nido's reads the dropped host directories again."
    {:signature [:=> [:catn [:call fn?] [:settings :map] [:drop [:maybe [:sequential :string]]]] [:sequential :map]]
     :delegates [up! inspect settings-of]})
  (Operation service-volume
    "The name of the volume a project service of a clutch keeps its data on. Pure."
    {:signature [:=> [:catn [:clutch :string] [:project :string] [:svc :string]] :string]})
  (Operation data-volumes
    "The data volumes a clutch's projects declare, each by its exact name. Pure."
    {:signature [:=> [:catn [:clutch :string] [:declarations [:map-of :string :any]]] [:vector :string]]
     :delegates [service-volume]})
  (Operation short-name
    "A name of its own for a container of a clutch that is removed once it ends."
    {:signature [:=> [:catn [:clutch :string] [:what :string]] :string]})
  (Operation down!
    "Take a clutch down: every container labelled for it and named as nido names its own — one with
     the label alone, as a step of another clutch's build may be, is kept and said — its gates and its signer, what its CIs made
     of containers, and where asked of networks and volumes too, its networks, its signing key, its declared services' data volumes, its home and its own volumes — never one the runtime's
     clutches share. The home stays while a data volume it names is left, so a run again finishes."
    {:signature [:=> [:catn [:call fn?] [:settings :map] [:volumes? :boolean]] [:sequential :map]]
     :delegates [data-volumes inspect]})
  (Operation upgrade!
    "Move the clutch this container belongs to onto another release image — the core, intake and
     the dashboard, then the cli; never the gates: live, refused before anything stopped,
     restored, or not restored."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :map]})
  (Operation replace-gates!
    "Replace a clutch's CI gate, gate and signer with ones on a pinned release, through the runtime's own
     socket — what the person runs from the runtime's host, the one place their code comes from:
     each renamed aside while it serves, the new one run under its name and kept once it says it
     serves, else removed and the old one renamed back; no Job or session touched."
    {:signature [:=> [:catn [:call fn?] [:clutch :string] [:image :string]] :map]})
  (Operation start-upgrader!
    "Start the clutch's upgrade in its own container; one already running is a refusal, one
     that ended is removed by its id, never by the name another may have taken."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :map]})
  (Operation core-image
    "The content id of the image the clutch's core runs, or nil where it is not read."
    {:signature [:=> [:catn [:call fn?]] [:maybe :string]]})
  (Operation dashboard-image
    "The image the clutch's dashboard runs, or the one a bring-up would start it on where there is none
     or it is not read."
    {:signature [:=> [:catn [:call fn?] [:clutch :string] [:core [:maybe :string]]] [:maybe :string]]})
  (Operation start-maker!
    "Start the making of what an upgrade goes onto, the release's image and the data its readings go
     on from, in a container of its own that stops nothing and counts as no upgrade under way, once what
     a maker that was killed left running is ended."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :map]
     :delegates [upgrader-argv maker-running]})
  (Operation start-upgrade!
    "Start an upgrade as it is asked for: its maker, which starts the upgrader after it, or the
     upgrader at once where there is nothing to make."
    {:signature [:=> [:catn [:call fn?] [:arg :map]] :map]
     :delegates [start-maker! start-upgrader!]})
  (Operation data-argv
    "The runtime argv that runs a release's own command over the clutch's home, at the path the core
     sees it, on no network and with no credential, capped, in its own container. Pure."
    {:signature [:=> [:catn [:settings :map] [:id :string] [:argv [:sequential :string]] [:timeout-ms :int]] [:vector :string]]})
  (Operation run-release!
    "Run a command of a release's own code in a container of its image, bounded, answering as a
     bounded call does and leaving no container behind."
    {:signature [:=> [:catn [:call fn?] [:image :map] [:id :string] [:argv [:sequential :string]] [:opts :map]] :map]
     :delegates [run-data!]})
  (Operation run-data!
    "The same with the settings given, as an import has them: one an earlier run of the name left is out
     of the way first, and one past its time is removed."
    {:signature [:=> [:catn [:call fn?] [:settings :map] [:id :string] [:argv [:sequential :string]] [:opts :map]] :map]
     :delegates [data-argv]})
  (Operation outside-difference
    "What two releases differ in outside the dashboard, by what each says of itself, or nil. Pure."
    {:signature [:=> [:catn [:old [:maybe :map]] [:new [:maybe :map]]] [:maybe :string]]})
  (Operation store-format-refusal
    "Why one release may not follow another: its core writes a store format the other does not read. Pure."
    {:signature [:=> [:catn [:old [:maybe :map]] [:new [:maybe :map]]] [:maybe :string]]})
  (Operation ci-gate-argv
    "The runtime argv that starts a clutch's CI gate: the runtime's socket mounted, on the clutch's
     CI network alone, in :ci mode over the code volume. Pure."
    {:signature [:=> [:catn [:settings :map]] [:vector :string]]})
  (Operation aside-file
    "Where an upgrade records what it has set aside, before it stops it, so whoever finds it cut
     off puts it back."
    {:signature [:=> [:catn] :string]})
  (Operation recover!
    "Put back every container an upgrade recorded as set aside and never settled: recovered, with
     what does not serve again where something does not and the new release where its core serves in
     place of one put back that does not, failed (the record kept), or none."
    {:signature [:=> [:catn [:call fn?] [:opts :map]] :map]})
  (Operation recover-if-cut-off!
    "Where an upgrade of this clutch was cut off, start a recovery in the upgrader's container —
     what the core runs; nil where nothing was, or an upgrade runs. A bounded number of one upgrade,
     minutes apart however often the core starts; then it says why it gives up, once."
    {:signature [:=> [:catn [:call fn?]] [:maybe :map]]
     :delegates [upgrading? start-upgrader!]})
  (Operation recovery-given-up
    "The cut-off upgrade the core gave up putting back, with what stayed set aside and why, or nil."
    {:signature [:=> [:catn] [:maybe [:map [:id :string] [:words :string]]]]})
  (Operation upgrade-refusal
    "Why an upgrade request is not one the core starts — an id that is no plain name, an image not
     named by its content id (a tag is resolved on the person's side, never here), a commit that is
     no plain name — or nil. Pure."
    {:signature [:=> [:catn [:arg :map]] [:maybe :string]]})
  (Operation verb-dir
    "Where a verb container keeps its output, heartbeat and exit, on the clutch's home."
    {:signature [:=> [:catn [:id :string]] :string]})
  (Operation verb-refusal
    "Why a session verb request is not one a verb container runs, or nil."
    {:signature [:=> [:catn [:req :map]] [:maybe :string]]})
  (Operation verb-argv
    "The runtime argv that runs a session verb in a detached verb container of its own. Pure."
    {:signature [:=> [:catn [:settings :map] [:id :string] [:req :map]] [:vector :string]]})
  (Operation start-session-verb!
    "Start a session verb in a verb container of its own, handing it the session's credentials by
     name: started, or refused."
    {:signature [:=> [:catn [:call fn?] [:req :map]] :map]})
  (Operation start-landing-upgrade!
    "Start, for the core alone, the verb that puts the clutch's services onto the commit its
     landings owe, or that only reads main for a push nobody answered for, in a verb container,
     which outlives the core that upgrade replaces: started, or refused."
    {:signature [:=> [:catn [:call fn?] [:req :map]] :map]})
  (Operation session-verb-state
    "Where a verb container is: its exit once written, else whether it still runs."
    {:signature [:=> [:catn [:call fn?] [:id :string]] :map]})
  (Operation end-verb!
    "End a verb container its starter gave up on, and remove it: ended, or why the runtime did not
     say so."
    {:signature [:=> [:catn [:call fn?] [:id :string]] :map]})
  (Operation verb-running?
    "Whether this process runs in a verb container."
    {:signature [:=> [:catn [:id [:maybe :string]]] :boolean]})
  (Operation verb-exit
    "What a verb container that ended exited with; nil while it runs, or where it could not say."
    {:signature [:=> [:catn [:id [:maybe :string]]] [:maybe :int]]})
  (Operation await-verb!
    "Follow a started verb container to its exit through a reading of where it is, handing on
     each line of its output; given up on when not read for a while."
    {:signature [:=> [:catn [:started :map] [:state-of fn?] [:opts [:? :map]]] :map]})
  (Operation home-path
    "A clutch's home inside every container of the runtime: its directory on the machine volume,
     which every clutch of the runtime shares. Pure."
    {:signature [:=> [:catn [:clutch :string]] :string]})
  (Operation history-spec
    "A clutch's history — what a cutover left on the host ({name host-path}), bound read-only in its
     own role containers alone, never a Job's, a verb's or a session's — as the label that carries it
     across every bring-up and upgrade. Pure."
    {:signature [:=> [:catn [:history [:maybe :map]]] :string]})
  (Operation history-of-spec
    "The history a label names: absolute paths only, each under a plain name. Pure."
    {:signature [:=> [:catn [:spec [:maybe :string]]] [:maybe [:map-of :string :string]]]})
  (Operation band-of
    "The band bring-up registers a clutch whose dashboard is published on a port with: that port and
     the ports above it its processes take inside its containers. Pure."
    {:signature [:=> [:catn [:port :int]] [:tuple :int :int]]})
  (Operation census-image-tag
    "The tag of the census's image built from a Dockerfile's text FROM a release image: versioned
     by both. Pure."
    {:signature [:=> [:catn [:dockerfile :string] [:release :string]] :string]})
  (Operation census-image!
    "The census's image of the release the core runs, made ready: its tag, named for the release's
     id, once built (a Job's start pins it); else its build
     FROM the release, never into it, started once in the background and answered as building; a
     failed build answered refused once, and started again on the next ask."
    {:signature [:=> [:catn [:call fn?]] :map]})
  (Operation prepare!
    "Make a clutch's networks and volumes where missing and its volumes ready for its user, its
     home an empty directory on the machine volume, and nothing more."
    {:signature [:=> [:catn [:call fn?] [:settings :map]] :any]})
  (Operation import-argv
    "The argv that runs an import of an exported clutch in a container of that clutch, the export
     mounted. Pure."
    {:signature [:=> [:catn [:settings :map] [:from :string] [:args [:vector :string]]] [:vector :string]]})
  (Operation copy-in-argv
    "The argv that copies a directory the runtime's daemon can bind onto the clutch's code volume
     under a name. Pure."
    {:signature [:=> [:catn [:settings :map] [:from :string] [:to :string]] [:vector :string]]})
  (Operation read-copied-argv
    "The argv that reads every repository a cutover copied onto the code volume, naming each that does
     not read. Pure."
    {:signature [:=> [:catn [:settings :map] [:names [:sequential :string]]] [:vector :string]]})
  (Operation await-core
    "Wait, bounded, until a clutch's core answers that it serves; else the last lines it logged."
    {:signature [:=> [:catn [:call fn?] [:settings :map]
                      [:bounds [:map [:wait-ms :int] [:poll-ms {:optional true} :int]]]] :map]})
  (Operation answer
    "The core's answer to a runtime command a process that reaches no runtime asked of it, on the
     socket it asked on: on the control socket, which only the clutch's own containers mount,
     anything — an upgrade started once `upgrade-refusal` passes it, a session verb, a Job
     container's command; on the core's socket, which every container mounts, only for a container
     whose token the core handed it, never an upgrade but onto a landing, session verbs only within
     `session-scope-refusal` — on any session for the operator's chat — never a chat's agent, and only
     of the Jobs it opened. Whether somebody is in a session is read-only, and answered on either, as is whether an upgrade's maker runs."
    {:signature [:function [:=> [:catn [:call fn?] [:req :map]] :map]
                 [:=> [:catn [:call fn?] [:req :map] [:opts :map]] :map]]
     :delegates [occupancy/occupancy maker-running]}))
