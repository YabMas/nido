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
    "Every session has its own copy of each project service that declares one — its databases, a test database apart from the dev one where the declaration makes it — made by the declaration's provision under the session's identifier before the session's container starts, and no two sessions of a project are ever given one identifier, so none is given another's copy."
    {:evidence "test" :reads [session-declared provision! session-id] :kind "guarantee" :source "judged"})
  (Claim test-run-uses-only-its-own-db
    "Everything a session is given of its project's services — the config files rendered into its worktree and every export its services and briefing read — is rendered with that session's identifier and no other's, so an export that names a copy by it, the test database's included, names the session's own; which exports do so is the project's declaration's to say."
    {:evidence "test" :reads [session-declared session-exports write-config!] :kind "guarantee" :source "judged"})
  (Claim test-db-ends-with-its-session
    "Destroying a session releases its copy of every project service, declared or recorded; stopping one keeps them. A release that cannot be made then — the service does not run, or the release fails — is recorded as owed and made at that service's next bring-up or the session's next provision, whichever comes first, never dropped."
    {:evidence "test" :reads [session-declared release! services-up! provision!] :kind "guarantee" :source "judged"})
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
     a release still owed of an earlier copy is made first, and refuses the provision while it fails."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map] [:session :string] [:state-dir :string]]
                 [:vector :string]]})
  (Operation release!
    "Release a session's copy of each project service declared or recorded, every time — each
     release idempotent; one whose service does not run, or that fails, is owed to that service's
     next bring-up and to the session's next provision, never thrown."
    {:signature [:=> [:catn [:call fn?] [:where :map] [:decl :map] [:session :string] [:state-dir :string]]
                 [:vector :string]]}))
