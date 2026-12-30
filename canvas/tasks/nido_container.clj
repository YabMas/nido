(ns canvas.tasks.nido-container
  "Self-spec: `tasks.nido-container` — a bb task entry point.

   A COMPOSITION ROOT for the runtime verbs: its images, its Docker gate, a clutch brought up and
   down as containers and upgraded by image, the runtime commands a process that reaches no
   runtime asks the core for, the clutch's credentials carried in from the host, and the Claude
   accounts a Job container's agent runs under. It parses the arguments, calls the domain,
   prints, exits."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.client :as client]
            [canvas.core.code-key :as code-key]
            [canvas.design.footprint :as footprint]
            [canvas.core.release :as release]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.chat :as chat]
            [canvas.platform.runtime :as runtime]
            [fukan.common.typing.malli]))

(Module nido-container
  "Bb task entry points for nido's runtime: its images, its Docker gate, and the Claude accounts a
   Job container's agent runs under."
  (Operation token-add
    "bb nido:container:token:add <account> — read a setup-token from stdin, check it answers —
     claude run under a private throwaway HOME, never the claude volume every Job writes — and keep
     it as that account's."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation token-list
    "bb nido:container:token:list — every account, the person's choice, the one in use, and which
     are spent."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation token-use
    "bb nido:container:token:use <account> — make that account the person's choice."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation token-remove
    "bb nido:container:token:remove <account> — forget that account and its token."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation image-build
    "bb nido:runtime:image:build — build the runtime image with BuildKit, its external bases pulled
     by the digests its FROMs pin and checked against what the build resolved, and this checkout's
     release image FROM the runtime image's content id with the classic builder — never on a tag a
     CI build can move — the release recording in its own source every namespace's code key and,
     when given, the release tag naming its commit, and refused where its declared readings reach
     I/O (`release/record-release-facts!`) — through this machine's container runtime (in the runtime,
     nido's gate)."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation base-pins
    "What the runtime image's Dockerfile builds on: each external FROM's pinned digest, and every
     FROM naming an external image by a tag alone. Pure."
    {:signature [:=> [:catn [:text :string]] [:map [:pins [:set :string]] [:unpinned [:vector :string]]]]})
  (Operation materials-refusal
    "Why a base build did not build on exactly the pinned digests — a material nothing pins, a pin
     not resolved, or no provenance at all — nil where it did. Pure."
    {:signature [:=> [:catn [:pins [:set :string]] [:meta [:maybe :map]]] [:maybe :string]]})
  (Operation cozo-refusal
    "Why a runtime image is not built for the pinned fukan — it carries another version of Cozo's
     native library than that fukan asks for — nil where the two agree or no pin is read. Pure."
    {:signature [:=> [:catn [:dockerfile :string] [:pinned [:maybe :map]]] [:maybe :string]]})
  (Operation gate
    "bb nido:runtime:gate — serve nido's Docker gate in the foreground."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation chat-relay
    "bb nido:chat:relay — a chat's container's one process: serve its relay until it is over."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [chat/serve! chat/agent!]})
  (Operation signer-key
    "bb nido:runtime:signer:key — print the public half of a clutch's signing key, making the key
     inside its signer's volume where there is none; run from the runtime's host."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/ensure-signer! runtime/pin-image]})
  (Operation up
    "bb nido:runtime:up — bring a clutch up on the runtime, idempotently, signer and gates included: run with
     the runtime's own socket mounted."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/up!]})
  (Operation down
    "bb nido:runtime:down — remove every container of a clutch, its Jobs', its gates' and its signer; its
     networks, its signing key, its home and its volumes, its declared services' data among them, too where asked."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/down!]})
  (Operation job
    "bb nido:runtime:job <verb> <edn> — ask the core to make a Job container's runtime command for
     this process, which reaches no runtime, passing the values of the variables a start names on
     the socket; print the answer."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [client/runtime!]})
  (Operation landing-result
    "What an upgrade a landing asked for came to, as the landing reads it back. Pure."
    {:signature [:=> [:catn [:landed :string] [:r :map] [:dashboard-only? :boolean]] :map]})
  (Operation record-outside-dashboard!
    "Record in a release's own source, as its image is built, what of it the dashboard shares with the
     core: every namespace outside the Surface band and the pinned dependencies."
    {:signature [:=> [:catn [:dir :string]] :string]
     :delegates [code-key/sources code-key/pins footprint/surface-prefixes]})
  (Operation making-lost?
    "Whether an upgrade was being made and its maker is gone without a word."
    {:signature [:=> [:catn [:id :string] [:since :int]] :boolean]
     :delegates [runtime/maker-running client/runtime!]})
  (Operation record-verdict!
    "Write an upgrade's verdict: what a landing reads back, then the exit that says it is decided."
    {:signature [:=> [:catn [:id :string] [:result [:maybe :map]] [:live? :boolean]] :any]})
  (Operation upgrade-run
    "bb nido:runtime:upgrade:run — the upgrade itself, in containers of its own. As the maker: where no
     image is named, fetch nido's main and its release tags from the URL the release's image carries
     into the store on the control volume — never a checkout, its configuration or the projects
     registry — export a commit main holds — for a landing the one it goes onto
     (`runtime/landing-onto`); else the named commit, or what the clutch follows
     (`runtime/release-target`) — and build the release image from it, pinned to its content id, every
     layer afresh, recording the release tag naming the commit; then have a container of that image
     make what its readings go on from, its memory asked of the machine's gate, and start the
     upgrader, or, told only to prepare, say of the landing that it is made. As the upgrader: move the
     clutch onto that image, gated on the core and its read socket serving and its going on from that
     data, then intake's heartbeat and the dashboard answering — or, with :only dashboard, move the
     dashboard alone onto it (`runtime/upgrade-dashboard!`), gated on the dashboard answering an HTTP
     read. Data deleted between the two is made once more for an upgrade asked for by hand, then
     refused; a landing's is the core's to have made again. Only the mothership lands. Never the
     gates; its log and verdict on the home volume, and for a landing what became of it."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/upgrade! runtime/upgrade-dashboard! runtime/pin-image release/serving?
                 runtime/fetch-origin! runtime/origin-commit runtime/origin-reading runtime/export-origin! runtime/landing-onto runtime/landing-unread
                 runtime/landing-served? runtime/core-image runtime/dashboard-image runtime/run-release! runtime/start-maker! runtime/start-upgrader!
                 runtime/release-target runtime/follows-releases? runtime/tag-naming clutch/current
                 release/make-readings! release/readings-stand? release/readings-prepared! release/readings-refusal
                 release/forget-readings! release/while-swapping]})
  (Operation gates-replace
    "bb nido:runtime:gates:replace — run by the person from the runtime's host: build the release of
     a checkout they name, its runtime image with it and never on a tag (or take an image by its
     content id), pin it on their side, and replace a clutch's CI gate,
     gate and signer onto it through the runtime's own socket — the one way their code changes after
     the bootstrap. Refused inside a clutch."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/replace-gates! runtime/pin-image]})
  (Operation follow-upgrade
    "Begin the upgrade of the clutch this process runs in — through the core where it reaches no
     runtime — onto an image named by its content id (a tag is refused: it is resolved on the
     person's side) or nido's main, and print what it says until its verdict: the exit code."
    {:signature [:=> [:catn [:opts :map]] :int]
     :delegates [runtime/start-upgrade! making-lost? client/runtime!]})
  (Operation secret-put
    "bb nido:runtime:secret:put <service> — keep the value on stdin as one of the clutch's carried
     credentials, on its secrets volume: how the host hands one in from its Keychain, by value on stdin."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
