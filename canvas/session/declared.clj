(ns canvas.session.declared
  "Self-spec: `nido.session.declared` — a project's services as its session.edn declares them, and
   their interpreter on nido's runtime (the runtime design, §4)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module session-declared
  "A project declares every service its sessions use: nido knows none by name — not Postgres, not
   a document converter. A :project service is one container per project per clutch, reachable as
   <name>.<project> on the clutch's network, from a pinned image or a build at a pinned commit,
   with its data on a volume of its own; what a session gets of it — a copy made once, released
   when the session is destroyed — and what it exports are the declaration's. A :session service
   is a process in the session's own container. `:config` renders the exports into the project's
   own files. A container on another image than its declaration names is refused, naming the verb
   that advances it. A build's steps — the pinned commit exported and each step run in it — are one
   :service-build Job opened through the job port, a capped container of the release image; only
   the image build itself is made through the bounded call its caller hands it, as every other
   runtime command is.

   HIDES the template language, the container names, labels, mounts and argv, how an image is built
   from a pinned commit and how health is read."
  (Claim test-db-per-session
    "An up gives its session a copy of its own of each project service that declares a provision — its databases, a test database apart from the dev one where the declaration makes it — made once, by that provision, before the up makes or starts the session's container. The provision is rendered with the session's identifier: its name folded to what a database accepts and cut to forty characters, then eight hex digits of the whole name's SHA-256. Two sessions of a project whose names differ share an identifier only where both parts agree, so where the declaration names the copy by it, none is given another's."
    {:evidence "test" :reads [session-declared provision! session-id] :kind "guarantee" :source "judged"})
  (Claim test-run-uses-only-its-own-db
    "Everything a session is given of its project's services — the config files rendered into its worktree and every export its services and briefing read — is rendered with that session's identifier and no other's, so an export that names a copy by it, the test database's included, names the session's own; which exports do so is the project's declaration's to say."
    {:evidence "test" :reads [session-declared session-exports write-config!] :kind "guarantee" :source "judged"})
  (Claim test-db-ends-with-its-session
    "Destroying a session, or resetting it, releases its copy of every project service that gives a release, declared or recorded, and where the release recorded when the copy was made and the one declared now differ, by both, the recorded first; stopping one keeps them. Each release is tried whatever the others did, save while an earlier command may still run on that copy."
    {:evidence "test" :reads [session-declared release!] :kind "guarantee" :source "judged"})
  (Claim a-release-not-made-stays-owed
    "A release that cannot be made when a session is destroyed or reset — the service does not run, could not be read, its container is another's, an earlier command may still run on that copy, or the release fails — is recorded as owed, and tried again at that service's bring-ups, as far as their time for it goes, and at the session's next provision of it, until it is made; of several, only one that failed or was not tried stays owed, but where nido was stopped before it recorded what was left, each of them does. It is said with the file that records it, to be removed where it never can be made. A record of what is owed that does not read is kept, and said by a release and by a bring-up; what a release could not make beside it is said, and not recorded."
    {:evidence "test" :reads [session-declared release! services-up! provision!] :kind "guarantee" :source "judged"})
  (Claim no-new-copy-while-a-release-is-owed
    "While a release of a session's earlier copy of a service stays owed, or its record does not read, the session is given no new copy of it, unless the release declared now was made and is not the one that fails: the copy is then made, and no bring-up makes what is owed until that copy was given up: by the session's destroy or reset, by the undoing of a provision that failed, or by the next provision's trying to undo one that did not finish, made or not. So it never takes the copy made since."
    {:evidence "test" :reads [session-declared provision! services-up! release!] :kind "guarantee" :source "judged"})
  (Claim a-command-not-seen-to-end-holds-its-copy
    "A command of a release or a provision not seen to end — its deadline ran out, its client was ended or lost the runtime, or nido was stopped meanwhile — is taken to be still running until the service's container was started again, made anew or is gone, or the runtime no longer lists any of the commands that were under way in it: until then no other command is run on that copy, what was to be released stays owed, and the session is given no new copy, the refusal naming the restart that ends it. A daemon restarted under live-restore no longer lists what runs on, and is not told from one whose commands ended; nor is a command told from one that ended well where its client lost the connection and was still answered with an exit of 0."
    {:evidence "test" :reads [session-declared release! services-up! provision!] :kind "guarantee" :source "judged"})
  (Claim owed-releases-hold-a-bring-up-ten-seconds
    "A bring-up of a service gives the releases sessions are owed of it ten seconds in all, its looks at the container included: it begins none after them, leaves a command still running then as not seen to end, waits for none that another is making, and holds back no other bring-up of the project's services meanwhile. One it had no time left to begin on, or left to another at work on it, stays owed and is not said by that bring-up."
    {:evidence "test" :reads [session-declared services-up!] :kind "guarantee" :source "judged"})
  (Claim a-services-container-is-its-own-by-its-labels
    "A bring-up and an advance of a project service, and what makes, undoes or releases a session's copy of it, replace or remove its container, or run a command of that copy in it, only where its labels, read in that same act, say it is that service of that project and clutch, and by the id read with them. Where they say another's, bringing the service up, advancing it and making a copy are refused naming both, and a release is owed; where they could not be read, the same, naming why."
    {:evidence "test" :reads [session-declared own-container services-up! advance! provision! release!] :kind "guarantee" :source "judged"})
  (Operation built-in-kinds
    "The services a declaration gives in a built-in host kind rather than with a scope. Pure."
    {:signature [:=> [:catn [:decl [:maybe :map]]] [:vector :string]]})
  (Operation of-scope
    "The services declared with a scope, in their order. Pure."
    {:signature [:=> [:catn [:decl [:maybe :map]] [:scope :keyword]] [:vector :map]]})
  (Operation session-id
    "A session's name as an identifier a database accepts unquoted. Pure."
    {:signature [:=> [:catn [:session :string]] :string]})
  (Operation render
    "A template with every {{name}} bound, or a refusal naming the unbound one. Pure."
    {:signature [:=> [:catn [:s :string] [:vars [:map-of :string :any]]] :string]})
  (Operation render-all
    "Every string in a value rendered. Pure."
    {:signature [:=> [:catn [:x :any] [:vars [:map-of :string :any]]] :any]})
  (Operation container-name
    "The name of a project service's container in a clutch."
    {:signature [:=> [:catn [:clutch :string] [:project :string] [:svc :string]] :string]})
  (Operation own-container
    "The id of the container of a name where its labels say it is the session or service asked for,
     nil where the runtime holds none; throws, naming both, where it is another's, and where it
     could not be read."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:n :string] [:role [:enum "session" "service"]] [:of :string]]
                 [:maybe :string]]})
  (Operation host-of
    "The name a project service answers to on its clutch's network."
    {:signature [:=> [:catn [:project :string] [:svc :string]] :string]})
  (Operation image-of
    "The image a project service runs. Pure."
    {:signature [:=> [:catn [:project :string] [:s :map]] :string]})
  (Operation ref-record
    "The tag that records which content an image reference resolved to when nido first used it:
     nido-ref:<12 hex of its SHA-256>, a name of nido's no CI build may tag. Pure."
    {:signature [:=> [:catn [:image :string]] :string]})
  (Operation resolve-image!
    "The content id an image reference is run by: the one recorded for it, else — made where
     missing — the one it names now, recorded; anew where asked, as a person's advance does. So a
     later tag of the reference never changes what runs."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:ensure! fn?] [:image :string] [:again? :boolean]] :string]
     :delegates [ref-record]})
  (Operation service-argv
    "The runtime argv that starts a project service on its image's content id. Pure."
    {:signature [:=> [:catn [:where :map] [:s :map] [:image :string]] [:vector :string]]})
  (Operation session-exports
    "What a session reads of every declared service, as template variables. Pure."
    {:signature [:=> [:catn [:decl :map] [:project :string] [:session :string] [:session-host :string]]
                 [:map-of :string :string]]})
  (Operation config-text
    "The text a config file renders to. Pure."
    {:signature [:=> [:catn [:data :any] [:vars [:map-of :string :any]]] :string]})
  (Operation write-config!
    "Render the declaration's config files into a worktree, recording each rendering under the
     session's state directory where one is given, so nido's own earlier rendering of a file that
     carries no marker is never kept aside as a person's."
    {:signature [:=> [:catn [:decl [:maybe :map]] [:vars [:map-of :string :any]] [:worktree :string]
                      [:record-dir [:? [:maybe :string]]]]
                 [:vector :string]]})
  (Operation healthy?
    "Whether a service is healthy by its declared health."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:n :string] [:host :string] [:health [:maybe :map]]
                      [:port [:maybe :int]]]
                 :boolean]})
  (Operation run-lines
    "What a session service printed in the run that says why it is not healthy: the last that ended in
     this bring-up, else the one under way. Pure."
    {:signature [:=> [:catn [:svc :string] [:text :string] [:since :int]] [:vector :string]]})
  (Operation await-healthy!
    "Wait for a service to be healthy, or throw naming the service and quoting the end of its log."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:svc :map] [:ms :int]] :any]})
  (Operation services-up!
    "Bring every project service up, idempotently, each run by the content id its image first
     resolved to, refusing one on another image than that."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map]] [:sequential :map]]
     :delegates [resolve-image! service-argv]})
  (Operation advance!
    "Replace a project service's container with one on its declared image, resolved anew to the
     content it names, keeping its data."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map] [:svc :string]] :map]})
  (Operation provision!
    "Make a session its copy of each project service, once and resumably: a provision that failed
     partway is undone by its recorded release, here or at the next up, so no half-made copy stays;
     a release still owed of an earlier copy is made first, and refuses the provision while it may
     still be running, or while it fails, unless the release declared now is another and was made. A step
     not seen to end is undone only once it is over."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map] [:session :string] [:state-dir :string]]
                 [:vector :string]]})
  (Operation release!
    "Release a session's copy of each project service declared or recorded, every time, by both
     releases where the two differ — each
     release idempotent, and each tried whatever the others did; one whose service does not run, or
     that fails, is owed to that service's next bring-up and to the session's next provision, never thrown."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map] [:session :string] [:state-dir :string]]
                 [:vector :string]]}))
