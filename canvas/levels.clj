(ns canvas.levels
  "nido's ladder of three levels, as the fabric reads it (fukan.fabric.level; W5 of the fabric
   rollout). nido decides nothing by it yet: it is read in shadow.

   - `intent`, the top: what an area and a workstream are for. An area's STANDING requirements —
     with the world elements they are about and the assumptions about what is given — live in the
     canvas, as members here (the admission area's, in `canvas.requirements.admission`); a
     workstream's intent is per workstream and stays out of the canvas — a producer puts it on the
     \"intent\" plane from each workstream's intent record.
   - `design`: the declared elements. Its members are the modules, listed; the fabric places every
     element a module contains at the module's level by containment (F5), so an Operation made a
     claim's owner, or an element a generic's selector binds, needs no line of its own here — only a
     new module does.
   - `implementation`: the code, produced on the \"code\" plane."
  (:require [fukan.fabric.level :refer [Level]]
            [canvas.boot.attention :as boot-attention]
            [canvas.boot.intake :as boot-intake]
            [canvas.coordinator.agent :as coordinator-agent]
            [canvas.coordinator.control :as coordinator-control]
            [canvas.coordinator.control.release :as coordinator-control-release]
            [canvas.coordinator.daemon.brakes :as coordinator-daemon-brakes]
            [canvas.coordinator.daemon.collector :as coordinator-daemon-collector]
            [canvas.coordinator.lane.drain :as coordinator-lane-drain]
            [canvas.coordinator.lane.drive :as coordinator-lane-drive]
            [canvas.coordinator.lane.establish :as coordinator-lane-establish]
            [canvas.coordinator.lane.github :as coordinator-lane-github]
            [canvas.coordinator.lane.github-issue-intake :as coordinator-lane-github-issue-intake]
            [canvas.coordinator.lane.landing :as coordinator-lane-landing]
            [canvas.coordinator.lane.notion-sync :as coordinator-lane-notion-sync]
            [canvas.coordinator.lane.rebase :as coordinator-lane-rebase]
            [canvas.coordinator.lane.reentry :as coordinator-lane-reentry]
            [canvas.coordinator.lane.restore :as coordinator-lane-restore]
            [canvas.coordinator.lane.session-members :as coordinator-lane-session-members]
            [canvas.coordinator.lane.start :as coordinator-lane-start]
            [canvas.coordinator.lane.work :as coordinator-lane-work]
            [canvas.coordinator.reading.activity :as coordinator-reading-activity]
            [canvas.coordinator.reading.board :as coordinator-reading-board]
            [canvas.coordinator.reading.card :as coordinator-reading-card]
            [canvas.coordinator.reading.drain :as coordinator-reading-drain]
            [canvas.coordinator.reading.entry :as coordinator-reading-entry]
            [canvas.coordinator.reading.establish :as coordinator-reading-establish]
            [canvas.coordinator.reading.goals :as coordinator-reading-goals]
            [canvas.coordinator.reading.ledger :as coordinator-reading-ledger]
            [canvas.coordinator.reading.naming :as coordinator-reading-naming]
            [canvas.coordinator.reading.phase :as coordinator-reading-phase]
            [canvas.coordinator.reading.pipeline :as coordinator-reading-pipeline]
            [canvas.coordinator.reading.recovery :as coordinator-reading-recovery]
            [canvas.coordinator.reading.reentry :as coordinator-reading-reentry]
            [canvas.coordinator.reading.relation.board :as coordinator-reading-relation-board]
            [canvas.coordinator.reading.relation.drain :as coordinator-reading-relation-drain]
            [canvas.coordinator.reading.relation.gate :as coordinator-reading-relation-gate]
            [canvas.coordinator.reading.relation.recovery :as coordinator-reading-relation-recovery]
            [canvas.coordinator.reading.relation.standing :as coordinator-reading-relation-standing]
            [canvas.coordinator.reading.relation.workstream :as coordinator-reading-relation-workstream]
            [canvas.coordinator.reading.schedule :as coordinator-reading-schedule]
            [canvas.coordinator.reading.standing :as coordinator-reading-standing]
            [canvas.coordinator.record.accounting :as coordinator-record-accounting]
            [canvas.coordinator.record.drain :as coordinator-record-drain]
            [canvas.coordinator.record.entry :as coordinator-record-entry]
            [canvas.coordinator.record.establish :as coordinator-record-establish]
            [canvas.coordinator.record.fork :as coordinator-record-fork]
            [canvas.coordinator.record.generation :as coordinator-record-generation]
            [canvas.coordinator.record.phase :as coordinator-record-phase]
            [canvas.coordinator.record.rebases :as coordinator-record-rebases]
            [canvas.coordinator.record.records :as coordinator-record-records]
            [canvas.coordinator.record.seats :as coordinator-record-seats]
            [canvas.coordinator.record.session :as coordinator-record-session]
            [canvas.coordinator.record.standing :as coordinator-record-standing]
            [canvas.coordinator.record.tickets :as coordinator-record-tickets]
            [canvas.coordinator.record.trend :as coordinator-record-trend]
            [canvas.coordinator.record.workstream :as coordinator-record-workstream]
            [canvas.coordinator.report :as coordinator-report]
            [canvas.coordinator.report.ask :as coordinator-report-ask]
            [canvas.coordinator.report.ask-guidance :as coordinator-report-ask-guidance]
            [canvas.coordinator.report.model :as coordinator-report-model]
            [canvas.coordinator.source.core :as coordinator-source-core]
            [canvas.coordinator.source.drain :as coordinator-source-drain]
            [canvas.coordinator.source.github :as coordinator-source-github]
            [canvas.coordinator.source.main :as coordinator-source-main]
            [canvas.coordinator.source.notion :as coordinator-source-notion]
            [canvas.coordinator.source.notion-pages :as coordinator-source-notion-pages]
            [canvas.coordinator.source.phonehome :as coordinator-source-phonehome]
            [canvas.coordinator.source.review-queue-nightly :as coordinator-source-review-queue-nightly]
            [canvas.coordinator.source.schedule :as coordinator-source-schedule]
            [canvas.coordinator.record.triggers :as coordinator-record-triggers]
            [canvas.coordinator.view.schedules :as coordinator-view-schedules]
            [canvas.core.executor-command :as core-executor-command]
            [canvas.coordinator.source.slack :as coordinator-source-slack]
            [canvas.coordinator.source.slack-events :as coordinator-source-slack-events]
            [canvas.coordinator.source.start-failures :as coordinator-source-start-failures]
            [canvas.coordinator.view.activity :as coordinator-view-activity]
            [canvas.coordinator.view.drains :as coordinator-view-drains]
            [canvas.coordinator.view.establish :as coordinator-view-establish]
            [canvas.coordinator.view.host :as coordinator-view-host]
            [canvas.coordinator.view.landings :as coordinator-view-landings]
            [canvas.coordinator.view.machine :as coordinator-view-machine]
            [canvas.coordinator.view.rebases :as coordinator-view-rebases]
            [canvas.coordinator.view.recoveries :as coordinator-view-recoveries]
            [canvas.coordinator.view.spend :as coordinator-view-spend]
            [canvas.coordinator.view.workstreams :as coordinator-view-workstreams]
            [canvas.coordinator.work :as coordinator-work]
            [canvas.core.answers :as core-answers]
            [canvas.core.aspects :as core-aspects]
            [canvas.core.api :as core-api]
            [canvas.core.ask-tool :as core-ask-tool]
            [canvas.core.buffer :as core-buffer]
            [canvas.core.client :as core-client]
            [canvas.core.derivation :as core-derivation]
            [canvas.core.derived :as core-derived]
            [canvas.core.domain :as core-domain]
            [canvas.core.mains :as core-mains]
            [canvas.core.executor-claude :as core-executor-claude]
            [canvas.core.executor-codex :as core-executor-codex]
            [canvas.core.executor-registry :as core-executor-registry]
            [canvas.core.feed :as core-feed]
            [canvas.core.images :as core-images]
            [canvas.core.job :as core-job]
            [canvas.core.facts :as core-facts]
            [canvas.core.fold :as core-fold]
            [canvas.core.follower :as core-follower]
            [canvas.core.landing :as core-landing]
            [canvas.core.latency :as core-latency]
            [canvas.core.path :as core-path]
            [canvas.core.vocab :as core-vocab]
            [canvas.domain.model :as domain-model]
            [canvas.core.provision :as core-provision]
            [canvas.core.rebase :as core-rebase]
            [canvas.core.reconcile :as core-reconcile]
            [canvas.core.code-key :as core-code-key]
            [canvas.core.readings :as core-readings]
            [canvas.core.release :as core-release]
            [canvas.core.sqlite :as core-sqlite]
            [canvas.core.store :as core-store]
            [canvas.core.streams :as core-streams]
            [canvas.core.turn :as core-turn]
            [canvas.core.writer :as core-writer]
            [canvas.design.check :as design-check]
            [canvas.design.explorer :as design-explorer]
            [canvas.design.footprint :as design-footprint]
            [canvas.integration.acp :as integration-acp]
            [canvas.integration.github :as integration-github]
            [canvas.integration.notion :as integration-notion]
            [canvas.integration.slack :as integration-slack]
            [canvas.libraries.dock :as libraries-dock]
            [canvas.libraries.murmur :as libraries-murmur]
            [canvas.libraries.ui :as libraries-ui]
            [canvas.metrology.sample :as metrology-sample]
            [canvas.metrology.series :as metrology-series]
            [canvas.metrology.store :as metrology-store]
            [canvas.metrology.throughput :as metrology-throughput]
            [canvas.platform.admission :as platform-admission]
            [canvas.platform.chat :as platform-chat]
            [canvas.platform.claude-accounts :as platform-claude-accounts]
            [canvas.platform.clutch :as platform-clutch]
            [canvas.platform.core :as platform-core]
            [canvas.platform.desk :as platform-desk]
            [canvas.platform.docker-api :as platform-docker-api]
            [canvas.platform.docker-gate :as platform-docker-gate]
            [canvas.platform.heartbeat :as platform-heartbeat]
            [canvas.platform.occupancy :as platform-occupancy]
            [canvas.platform.plain-http :as platform-plain-http]
            [canvas.platform.desktop :as platform-desktop]
            [canvas.platform.enclosure :as platform-enclosure]
            [canvas.platform.host :as platform-host]
            [canvas.platform.io :as platform-io]
            [canvas.platform.jj :as platform-jj]
            [canvas.platform.runtime :as platform-runtime]
            [canvas.platform.kept-run :as platform-kept-run]
            [canvas.platform.launch :as platform-launch]
            [canvas.platform.phonehome :as platform-phonehome]
            [canvas.platform.process :as platform-process]
            [canvas.platform.project :as platform-project]
            [canvas.platform.sealed :as platform-sealed]
            [canvas.platform.secrets :as platform-secrets]
            [canvas.platform.shared-tmp :as platform-shared-tmp]
            [canvas.platform.test-slot :as platform-test-slot]
            [canvas.platform.vcs-guard :as platform-vcs-guard]
            [canvas.platform.verdict :as platform-verdict]
            [canvas.requirements.admission :as requirements-admission]
            [canvas.review.implementation :as review-implementation]
            [canvas.review.merge :as review-merge]
            [canvas.review.own-state :as review-own-state]
            [canvas.review.passes :as review-passes]
            [canvas.review.tree :as review-tree]
            [canvas.session.briefing :as session-briefing]
            [canvas.session.casualties :as session-casualties]
            [canvas.session.chat :as session-chat]
            [canvas.session.preview :as preview]
            [canvas.session.commit-gate :as session-commit-gate]
            [canvas.session.container :as session-container]
            [canvas.session.declared :as session-declared]
            [canvas.session.failure :as session-failure]
            [canvas.session.fleet :as session-fleet]
            [canvas.session.lifecycle :as session-lifecycle]
            [canvas.session.misc :as session-misc]
            [canvas.session.provisioning :as session-provisioning]
            [canvas.session.revive :as session-revive]
            [canvas.session.snapshot :as session-snapshot]
            [canvas.session.state :as session-state]
            [canvas.session.support :as session-support]
            [canvas.strata :as strata]
            [canvas.tasks.nido-attach :as tasks-nido-attach]
            [canvas.tasks.nido-bench :as tasks-nido-bench]
            [canvas.tasks.nido-clutch :as tasks-nido-clutch]
            [canvas.tasks.nido-retire :as tasks-nido-retire]
            [canvas.tasks.nido-commit-gate :as tasks-nido-commit-gate]
            [canvas.tasks.nido-coordinator :as tasks-nido-coordinator]
            [canvas.tasks.nido-core :as tasks-nido-core]
            [canvas.tasks.nido-container :as tasks-nido-container]
            [canvas.tasks.nido-design :as tasks-nido-design]
            [canvas.tasks.nido-envision :as tasks-nido-envision]
            [canvas.tasks.nido-land :as tasks-nido-land]
            [canvas.tasks.nido-machine-cmd :as tasks-nido-machine-cmd]
            [canvas.tasks.nido-metrology-cmd :as tasks-nido-metrology-cmd]
            [canvas.tasks.nido-owed :as tasks-nido-owed]
            [canvas.tasks.nido-rebase :as tasks-nido-rebase]
            [canvas.tasks.nido-release :as tasks-nido-release]
            [canvas.tasks.nido-session :as tasks-nido-session]
            [canvas.tasks.nido-session-hook :as tasks-nido-session-hook]
            [canvas.tasks.nido-spend-cmd :as tasks-nido-spend-cmd]
            [canvas.tasks.nido-test :as tasks-nido-test]
            [canvas.tasks.nido-trigger :as tasks-nido-trigger]
            [canvas.tasks.nido-verify :as tasks-nido-verify]
            [canvas.tasks.nido-workstream :as tasks-nido-workstream]
            [canvas.ui.catalog-chat :as ui-catalog-chat]
            [canvas.ui.chat-change :as ui-chat-change]
            [canvas.ui.chat-host :as ui-chat-host]
            [canvas.ui.held :as ui-held]
            [canvas.ui.place :as ui-place]
            [canvas.ui.presentation :as ui-presentation]
            [canvas.ui.person-key :as ui-person-key]
            [canvas.ui.session-route :as ui-session-route]
            [canvas.ui.side-chat :as ui-side-chat]
            [canvas.ui.surface :as ui-surface]))

(Level intent
  "What the work is for: an area's standing requirements and the world they are about, declared
   here, and a workstream's Done-when, as claims produced per workstream."
  {:produced-on "intent"
   :member      [requirements-admission/HeavyStart requirements-admission/Host requirements-admission/Person]})

(Level design
  "The declared design: the elements the canvas names."
  {:above  intent
   :member [boot-attention/boot-attention
            boot-intake/boot-intake
            coordinator-agent/coordinator-agent
            coordinator-control/coordinator-control
            coordinator-control-release/control-release
            coordinator-daemon-brakes/daemon-held-fires
            coordinator-daemon-collector/daemon-collector
            coordinator-lane-drain/lane-drain
            coordinator-lane-drive/lane-pipeline
            coordinator-lane-establish/lane-establish
            coordinator-lane-github/lane-github-merge
            coordinator-lane-github-issue-intake/lane-github-issue-intake
            coordinator-lane-landing/lane-landing
            coordinator-lane-notion-sync/lane-notion-sync
            coordinator-lane-rebase/lane-rebase
            coordinator-lane-reentry/lane-reentry
            coordinator-lane-restore/lane-restore
            coordinator-lane-session-members/lane-session-members
            coordinator-lane-start/lane-start
            coordinator-lane-work/lane-findings coordinator-lane-work/lane-phase
            coordinator-reading-activity/reading-activity
            coordinator-reading-board/reading-board
            coordinator-reading-card/reading-card
            coordinator-reading-drain/reading-drain
            coordinator-reading-entry/reading-entry
            coordinator-reading-establish/reading-establish
            coordinator-reading-goals/reading-goals
            coordinator-reading-ledger/reading-ledger
            coordinator-reading-naming/reading-naming
            coordinator-reading-phase/reading-phase
            coordinator-reading-pipeline/reading-pipeline
            coordinator-reading-recovery/reading-recovery
            coordinator-reading-reentry/reading-reentry
            coordinator-reading-relation-board/reading-relation-board
            coordinator-reading-relation-drain/reading-relation-drain
            coordinator-reading-relation-gate/reading-relation-gate
            coordinator-reading-relation-recovery/reading-relation-recovery
            coordinator-reading-relation-standing/reading-relation-standing
            coordinator-reading-relation-workstream/reading-relation-workstream
            coordinator-reading-schedule/reading-schedule
            coordinator-reading-standing/reading-standing
            coordinator-record-accounting/record-accounting
            coordinator-record-drain/record-drain
            coordinator-record-entry/record-entry
            coordinator-record-establish/record-establish
            coordinator-record-fork/record-fork
            coordinator-record-generation/record-generation
            coordinator-record-phase/record-phase
            coordinator-record-rebases/record-rebases
            coordinator-record-records/record-records
            coordinator-record-seats/record-seats
            coordinator-record-session/record-session
            coordinator-record-standing/record-standing
            coordinator-record-tickets/record-tickets
            coordinator-record-trend/record-trend
            coordinator-record-workstream/record-workstream
            coordinator-report/coordinator-report
            coordinator-report-ask/report-ask
            coordinator-report-ask-guidance/report-ask-guidance
            coordinator-report-model/report-model
            coordinator-source-core/source-events coordinator-source-core/source-queue coordinator-source-core/source-registry
            coordinator-source-drain/source-drain
            coordinator-source-github/source-github
            coordinator-source-main/source-main
            coordinator-source-notion/source-notion
            coordinator-source-notion-pages/source-notion-pages
            coordinator-source-phonehome/source-phonehome
            coordinator-source-review-queue-nightly/source-review-queue-nightly
            coordinator-source-schedule/source-schedule
            coordinator-record-triggers/record-triggers
            coordinator-view-schedules/view-schedules
            core-executor-command/executor-command
            coordinator-source-slack/source-slack
            coordinator-source-slack-events/source-slack-events
            coordinator-source-start-failures/source-start-failures
            coordinator-view-activity/view-activity
            coordinator-view-drains/view-drains
            coordinator-view-establish/view-establish
            coordinator-view-host/view-host
            coordinator-view-landings/view-landings
            coordinator-view-machine/view-machine
            coordinator-view-rebases/view-rebases
            coordinator-view-recoveries/view-recoveries
            coordinator-view-spend/view-spend
            coordinator-view-workstreams/view-workstreams
            coordinator-work/coordinator-work
            core-answers/core-answers
            core-aspects/core-aspects
            core-api/core-api
            core-ask-tool/core-ask-tool
            core-buffer/core-buffer
            core-client/core-client
            core-code-key/core-code-key
            core-readings/core-readings
            core-derivation/core-derivation
            core-follower/core-follower
            core-derived/core-derived
            core-domain/core-domain
            core-mains/core-mains
            core-executor-claude/executor-claude
            core-executor-codex/executor-codex
            core-executor-registry/executor-registry
            core-feed/core-feed
            core-images/core-images
            core-job/core-job
            core-facts/core-facts
            core-fold/core-fold
            core-landing/core-landing
            core-latency/core-latency
            core-path/core-path
            core-vocab/core-vocab
            domain-model/domain-model
            core-provision/core-provision
            core-rebase/core-rebase
            core-reconcile/core-reconcile
            core-release/core-release
            core-sqlite/core-sqlite
            core-store/core-store
            core-streams/core-streams
            core-turn/core-turn
            core-writer/core-writer
            design-check/design-check
            design-explorer/design-explorer
            design-footprint/design-footprint
            integration-acp/acp-client integration-acp/acp-transcript
            integration-github/github-client
            integration-notion/notion-client
            integration-slack/slack-client integration-slack/slack-socket
            libraries-dock/libraries-dock-frame
            libraries-murmur/murmur-client libraries-murmur/murmur-engine libraries-murmur/murmur-groups libraries-murmur/murmur-guard libraries-murmur/murmur-log libraries-murmur/murmur-parse libraries-murmur/murmur-replay libraries-murmur/murmur-serve libraries-murmur/murmur-store libraries-murmur/murmur-trace libraries-murmur/murmur-vocab
            libraries-ui/libraries-ui-action libraries-ui/libraries-ui-block libraries-ui/libraries-ui-catalog-page libraries-ui/libraries-ui-names libraries-ui/libraries-ui-style libraries-ui/libraries-ui-wire
            metrology-sample/metrology-sample
            metrology-series/metrology-series
            metrology-store/metrology-store
            metrology-throughput/metrology-throughput
            platform-admission/platform-admission
            platform-chat/platform-chat platform-chat/platform-chat-relay platform-occupancy/platform-occupancy
            platform-heartbeat/platform-heartbeat
            platform-claude-accounts/platform-claude-accounts
            platform-clutch/platform-clutch
            platform-core/platform-core
            platform-desk/platform-desk
            platform-docker-api/platform-docker-api
            platform-docker-gate/platform-docker-gate
            platform-plain-http/platform-plain-http
            platform-desktop/platform-desktop
            platform-enclosure/enclosure-container platform-enclosure/platform-enclosure
            platform-host/platform-host
            platform-io/platform-io
            platform-jj/platform-jj
            platform-runtime/platform-runtime
            platform-kept-run/platform-kept-run
            platform-launch/platform-launch
            platform-phonehome/platform-phonehome
            platform-process/platform-process
            platform-project/platform-project
            platform-sealed/platform-sealed
            platform-secrets/platform-secrets
            platform-shared-tmp/platform-shared-tmp
            platform-test-slot/platform-test-slot
            platform-vcs-guard/platform-vcs-guard
            platform-verdict/platform-verdict
            review-implementation/review-implementation
            review-merge/review-merge
            review-own-state/review-own-state
            review-passes/review-launch
            review-tree/review-tree
            session-briefing/session-launcher
            session-casualties/session-casualties
            session-chat/session-change session-chat/session-chat preview/session-preview
            session-commit-gate/session-commit-gate
            session-container/session-container
            session-declared/session-declared
            session-failure/session-failure
            session-fleet/session-fleet
            session-lifecycle/session-lifecycle
            session-misc/bench-memory session-misc/session-reclaim session-misc/session-run
            session-provisioning/session-engine
            session-revive/session-revive
            session-snapshot/session-snapshot
            session-state/session-state
            session-support/session-commands
            strata/record-status strata/record-vocabulary strata/ui-blocks strata/ui-visual-language
            tasks-nido-attach/nido-attach
            tasks-nido-bench/nido-bench
            tasks-nido-clutch/nido-clutch
            tasks-nido-retire/nido-retire
            tasks-nido-commit-gate/nido-commit-gate
            tasks-nido-coordinator/nido-coordinator
            tasks-nido-core/nido-core
            tasks-nido-container/nido-container
            tasks-nido-design/nido-design
            tasks-nido-envision/nido-envision
            tasks-nido-land/nido-land
            tasks-nido-machine-cmd/nido-machine-cmd
            tasks-nido-metrology-cmd/nido-metrology-cmd
            tasks-nido-owed/nido-owed
            tasks-nido-rebase/nido-rebase
            tasks-nido-release/nido-release
            tasks-nido-session/nido-session
            tasks-nido-session-hook/nido-session-hook
            tasks-nido-spend-cmd/nido-spend-cmd
            tasks-nido-test/nido-test
            tasks-nido-trigger/nido-trigger
            tasks-nido-verify/nido-verify
            tasks-nido-workstream/nido-workstream
            ui-catalog-chat/ui-catalog-chat
            ui-chat-change/ui-chat-change
            ui-chat-host/ui-chat-host
            ui-held/ui-held
            ui-place/ui-place
            ui-presentation/ui-presentation
            ui-person-key/ui-person-key
            ui-session-route/ui-session-route
            ui-side-chat/ui-side-chat
            ui-surface/ui-catalog ui-surface/ui-catalog-scenes ui-surface/ui-components-ask ui-surface/ui-components-chat ui-surface/ui-components-control ui-surface/ui-components-dialog ui-surface/ui-components-row ui-surface/ui-components-state ui-surface/ui-dev ui-surface/ui-registry ui-surface/ui-server ui-surface/ui-stylesheet ui-surface/ui-tui ui-surface/ui-view-state ui-surface/ui-views]})

(Level implementation
  "The code the design is realized in."
  {:above design :produced-on "code"})
