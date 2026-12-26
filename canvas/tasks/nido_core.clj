(ns canvas.tasks.nido-core
  "Self-spec: `tasks.nido-core` — the bb task entry points for the core's supervised services.

   A COMPOSITION ROOT for the `nido:core:*` verbs: it says what each supervised service runs, and
   where from, and asks the supervisor to install, start, stop or restart it. The core and the
   intake host run the release the current clutch's home's `core/current` points at — the core
   under clojure, the intake host under bb against that release's bb.edn — and the dashboard runs
   under bb against the bb.edn of the release its own link `core/dashboard` points at: the same
   one, but after a Surface-only landing, which moves the dashboard alone [services-run-a-release]."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.code-key :as code-key]
            [canvas.design.footprint :as footprint]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.release :as release]
            [canvas.coordinator.control.release :as control-release]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.core :as core]
            [canvas.platform.jj :as jj]
            [canvas.platform.launch :as launch]
            [canvas.platform.process :as proc]
            [canvas.platform.enclosure :as enclosure]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [fukan.common.typing.malli]))

(Module nido-core
  "Bb task entry points for the core's, the intake host's and the dashboard's supervised services."
  (Operation release-name
    "The name a release of a checkout is installed under: the time, the commit it is made of,
     the working copy's where none is given, and, when the checkout knows main@origin, the newest
     commit of that main it contains."
    {:signature [:=> [:catn [:dir :string] [:commit [:? [:maybe :string]]]] :string]})
  (Operation service-spec
    "The core's supervised service: run a release under the nido home's `core/current`, given as
     its run argument the checkout the install ran in — the nido-dir whose verbs and skills it
     hands its turns, and as its environment the current clutch's child-env. An upgrade installs it
     anew from this spec before it starts the core."
    {:signature [:=> [:catn [:dir :string]] :map]
     :delegates [release/paths clutch/child-env]})
  (Operation service-path
    "The PATH every service is installed with: the caller's own, then every directory the PATH of a
     definition installed before names that the caller's does not, so what a service can run never
     depends on which shell ran the install or upgrade."
    {:signature [:=> [:catn [:caller [:maybe :string]] [:before [:map-of :keyword [:maybe :string]]]] :string]
     :delegates [lifecycle/path-env-of]})
  (Operation bb-service-spec
    "The intake host's or the dashboard's supervised service: bb run in the release under the
     clutch's home's `core/current` — for the dashboard, under its own link `core/dashboard`, made
     pointing where current points when it is absent — against that release's bb.edn, with the
     current clutch's child-env as its environment. The definition names the link, not its target,
     so a move of the link and a restart move the service. Refuses a release that carries no bb.edn: no service is ever
     defined to run the checkout."
    {:signature [:=> [:catn [:k :keyword]] :map]
     :delegates [release/paths clutch/child-env]})
  (Operation install
    "`bb nido:core:install`: install this checkout as a release, point current and the dashboard's
     link at it, then install the three services, each
     run from that release with service-path's PATH, failing unless each serves; nothing is
     installed when the gate's probes do not answer under that PATH."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [release/install-release! release/serving? release/gate release/gate-probes
                 lifecycle/install! lifecycle/definition lifecycle/with-service service-path]})
  (Operation upgrade
    "`bb nido:core:upgrade`: one gated restart of all three services onto a release of this
     checkout as it stood when the verb was called, or of the commit the verb that runs it names,
     through release/upgrade!, the release recording its base and the release
     tag origin's tags name that base by, when one does, adopting the live sessions the previous release ran so
     they outlive the restart. Before anything changes it reads the intake host's and the
     dashboard's installed definitions, and the core's. Every service is installed with
     service-path's PATH, and before anything is stopped the gate's probes are asked under that
     PATH: one that does not answer refuses the upgrade.
     Its :start-others! installs both anew from bb-service-spec
     and waits, bounded, for the first sign each serves: the intake host's heartbeat written since,
     from a live process, and the dashboard answering on its port. Its :start-previous! and
     :restore-others!, run on the previous release after a refused upgrade, put back the
     definitions it read — the core's, the intake host's and the dashboard's, removing a service
     that had none — never rendered anew, and wait for them as well. The release is kept only once
     the core and both others serve;
     otherwise the verb exits 1. It prints one verdict line: `core
     upgraded: release <rev> is live…` for {:live}, `core upgrade REFUSED — <why> — restored
     <previous>` for {:restored}, and `core upgrade FAILED — <why> — previous <previous> not
     restored` for {:unrestored}; a failure before the core is stopped prints that last one, or, while
     the release current names serves, `core upgrade REFUSED — <why> — <running> goes on`.
     `:only dashboard` moves the dashboard alone instead, under the same lock, through
     release/move-dashboard!: a release of that same tree installed, the dashboard's link pointed at
     it and the dashboard alone reinstalled from bb-service-spec, kept once it answers on its port
     within the bounded wait, else put back on the release it ran; the core, the intake host,
     current and previous are left as they are. It prints one `dashboard moved: …`, `dashboard move
     REFUSED — …` or `dashboard move FAILED — …` line and exits 0 only for the first."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [code-key/sources code-key/pins footprint/surface-prefixes prepare-readings-of! release/make-readings! release/readings-stand? release/upgrade! release/move-dashboard! release/with-upgrade-lock release/gate release/gate-probes
                 lifecycle/install! lifecycle/definition lifecycle/put-definition! lifecycle/with-service
                 service-path]}
    (Claim an-upgrade-goes-on-from-a-store-it-saw-stand
      "Holding the clutch's upgrade lock, an upgrade looks whether the store made for its release, or found standing, before the lock was taken stands still, and goes on from it under that same hold. Where it stands no longer it stops nothing, lets the lock go and begins again with the making, once, and is then refused."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim dashboard-moved-by-hand-only-onto-the-cores-own
      "The dashboard is moved alone only onto a release of a tree that, outside the Surface band, holds the source of every namespace and the pins the release current names holds. Any other is refused before anything is installed or moved, naming a namespace that differs, or saying that a pinned dependency does."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation prepare-readings-of!
    "Make what the readings of a release of a commit go on from, out of the tree a checkout holds at that
     commit, whatever the checkout itself is at: the store's name, or why it could not be made."
    {:signature [:=> [:catn [:checkout :string] [:commit :string] [:say! fn?]] :map]
     :delegates [jj/materialize-files! release/make-readings!]})
  (Operation upgrade-ms
    "How long upgrade may take that is told what its readings go on from, every step of it to its own
     bound: what whoever runs it as a child gives it."
    {:signature [:=> [:catn] :int]})
  (Operation update
    "`bb nido:core:update`: bring the current clutch's own nido checkout — the source its running
     release records — onto what the clutch follows (control-release's target: origin's main on the
     mothership, the newest release tag elsewhere) and upgrade the clutch from it: fetch origin there,
     refuse while no target resolves or the checkout's own changes above origin's main touch a part a
     release copies, make what the target's release goes on from, then, under the upgrade lock, refuse
     for such changes made since, rebase its working copy onto the target and run nido:core:upgrade in it, for a release of the target alone;
     when that upgrade exits non-zero, revert the rebase's own operation, so the checkout holds
     again what it held before. Prints one `update · ` line per
     step, whether the checkout was put back among them, and exits non-zero on any refusal or a
     restored upgrade."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [upgrade-ms prepare-readings-of! release/readings-stand? release/current-release release/with-upgrade-lock jj/rebase-onto-main! jj/fetch-origin! jj/jj! release/release-source
                 control-release/target]})
  (Operation adopt-live-sessions!
    "Move every process a live session claims, with its descendants, out of the clutch's services
     an upgrade restarts into a :session Enclosure of its own through the Enclosure port's adopt!,
     owned as the record claiming it names it, so the restart does not end it. Answers, per service
     tried, the pids it moved and those it could not, each with why; one it could not move stays
     where it was."
    {:signature [:=> [:catn [:ps :map]] [:sequential :map]]
     :delegates [release/session-claims enclosure/adopt! clutch/service-name]})
  (Operation memory-floor-line
    "What the core's memory floor buys on this host now, for the core running in the given cgroup,
     as the kernel derives it down its ancestors: nil where it runs in none."
    {:signature [:=> [:catn [:cgroup [:maybe :string]]] [:maybe :string]]
     :delegates [proc/memory-floor-blocker]})
  (Operation status
    "`bb nido:core:status`: which release runs — and the release tag it records, or that it is
     untagged — whether it answers on its socket, and the release each of the three services runs:
     the core's and the intake host's (current) and the dashboard's (its own link), saying plainly
     when the dashboard runs another release than the core."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [release/paths release/current-release release/dashboard-release release/release-tag release/serving? lifecycle/status]})
  (Operation start
    "`bb nido:core:start`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [lifecycle/start!]})
  (Operation stop
    "`bb nido:core:stop`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [lifecycle/stop!]}))
