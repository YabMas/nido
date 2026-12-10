(ns canvas.levels
  "nido's ladder of three levels, as the fabric reads it (fukan.fabric.level; W5 of the fabric
   rollout). nido decides nothing by it yet: it is read in shadow.

   - `intent`, the top: what a workstream is for. Its claims are per workstream and never in the
     canvas — a producer puts them on the \"intent\" plane from each workstream's intent record.
   - `design`: the declared elements. Its members are listed, because the fabric places an element
     by membership alone. Every element that owns a claim must be here — the fabric's law that an
     owner is at some level refuses one that is not — so a claim given a new owner adds it.
   - `implementation`: the code, produced on the \"code\" plane."
  (:require [fukan.fabric.level :refer [Level]]
[canvas.boot.attention :as boot-attention]
            [canvas.boot.intake :as boot-intake]
            [canvas.coordinator.agent :as coordinator-agent]
            [canvas.coordinator.control.release :as coordinator-control-release]
            [canvas.coordinator.control :as coordinator-control]
            [canvas.coordinator.daemon.collector :as coordinator-daemon-collector]
            [canvas.coordinator.lane.drain :as coordinator-lane-drain]
            [canvas.coordinator.lane.drive :as coordinator-lane-drive]
            [canvas.coordinator.lane.establish :as coordinator-lane-establish]
            [canvas.coordinator.lane.reentry :as coordinator-lane-reentry]
            [canvas.coordinator.lane.restore :as coordinator-lane-restore]
            [canvas.coordinator.lane.start :as coordinator-lane-start]
            [canvas.coordinator.record.drain :as coordinator-record-drain]
            [canvas.coordinator.record.generation :as coordinator-record-generation]
            [canvas.coordinator.record.phase :as coordinator-record-phase]
            [canvas.coordinator.record.seats :as coordinator-record-seats]
            [canvas.coordinator.record.session :as coordinator-record-session]
            [canvas.coordinator.record.standing :as coordinator-record-standing]
            [canvas.coordinator.record.tickets :as coordinator-record-tickets]
            [canvas.coordinator.record.workstream :as coordinator-record-workstream]
            [canvas.coordinator.report.ask :as coordinator-report-ask]
            [canvas.coordinator.report.model :as coordinator-report-model]
            [canvas.coordinator.report :as coordinator-report]
            [canvas.coordinator.source.drain :as coordinator-source-drain]
            [canvas.coordinator.source.main :as coordinator-source-main]
            [canvas.coordinator.source.slack-events :as coordinator-source-slack-events]
            [canvas.coordinator.source.start-failures :as coordinator-source-start-failures]
            [canvas.coordinator.source.sweep :as coordinator-source-sweep]
            [canvas.coordinator.view.activity :as coordinator-view-activity]
            [canvas.coordinator.view.drains :as coordinator-view-drains]
            [canvas.coordinator.view.host :as coordinator-view-host]
            [canvas.coordinator.view.machine :as coordinator-view-machine]
            [canvas.coordinator.view.recoveries :as coordinator-view-recoveries]
            [canvas.coordinator.view.spend :as coordinator-view-spend]
            [canvas.coordinator.view.workstreams :as coordinator-view-workstreams]
            [canvas.coordinator.work :as coordinator-work]
            [canvas.core.ask-tool :as core-ask-tool]
            [canvas.core.buffer :as core-buffer]
            [canvas.core.domain :as core-domain]
            [canvas.core.executor-claude :as core-executor-claude]
            [canvas.core.executor-codex :as core-executor-codex]
            [canvas.core.job :as core-job]
            [canvas.core.provision :as core-provision]
            [canvas.core.reconcile :as core-reconcile]
            [canvas.core.release :as core-release]
            [canvas.core.store :as core-store]
            [canvas.core.turn :as core-turn]
            [canvas.design.check :as design-check]
            [canvas.integration.acp :as integration-acp]
            [canvas.integration.github :as integration-github]
            [canvas.integration.notion :as integration-notion]
            [canvas.metrology.sample :as metrology-sample]
            [canvas.metrology.series :as metrology-series]
            [canvas.platform.admission :as platform-admission]
            [canvas.platform.core :as platform-core]
            [canvas.platform.desk :as platform-desk]
            [canvas.platform.desktop :as platform-desktop]
            [canvas.platform.enclosure :as platform-enclosure]
            [canvas.platform.host :as platform-host]
            [canvas.platform.io :as platform-io]
            [canvas.platform.jj :as platform-jj]
            [canvas.platform.launch :as platform-launch]
            [canvas.platform.process :as platform-process]
            [canvas.platform.project :as platform-project]
            [canvas.platform.secrets :as platform-secrets]
            [canvas.platform.test-slot :as platform-test-slot]
            [canvas.review.core :as review-core]
            [canvas.review.passes :as review-passes]
            [canvas.review.record :as review-record]
            [canvas.review.tree :as review-tree]
            [canvas.session.briefing :as session-briefing]
            [canvas.session.chat :as session-chat]
            [canvas.session.commit-gate :as session-commit-gate]
            [canvas.session.failure :as session-failure]
            [canvas.session.lifecycle :as session-lifecycle]
            [canvas.session.misc :as session-misc]
            [canvas.session.postgres :as session-postgres]
            [canvas.session.provisioning :as session-provisioning]
            [canvas.session.service :as session-service]
            [canvas.session.support :as session-support]
            [canvas.session.test-pg :as session-test-pg]
            [canvas.strata :as strata]
            [canvas.tasks.nido-bench :as tasks-nido-bench]
            [canvas.tasks.nido-clutch :as tasks-nido-clutch]
            [canvas.tasks.nido-design :as tasks-nido-design]
            [canvas.tasks.nido-land :as tasks-nido-land]
            [canvas.tasks.nido-machine-cmd :as tasks-nido-machine-cmd]
            [canvas.tasks.nido-review :as tasks-nido-review]
            [canvas.tasks.nido-session :as tasks-nido-session]
            [canvas.tasks.nido-spend-cmd :as tasks-nido-spend-cmd]
            [canvas.tasks.nido-test :as tasks-nido-test]
            [canvas.tasks.nido-workstream :as tasks-nido-workstream]
            [canvas.ui.catalog-chat :as ui-catalog-chat]
            [canvas.ui.chat-change :as ui-chat-change]
            [canvas.ui.chat-host :as ui-chat-host]
            [canvas.ui.place :as ui-place]
            [canvas.ui.reload :as ui-reload]
            [canvas.ui.side-chat :as ui-side-chat]
            [canvas.ui.surface :as ui-surface]))

(Level intent
  "What a workstream is for: its Done-when, as claims produced per workstream."
  {:produced-on "intent"})

(Level design
  "The declared design: the elements the canvas names."
  {:above  intent
   :member [boot-attention/boot-attention
            boot-intake/boot-intake
            coordinator-agent/coordinator-agent coordinator-agent/launch!
            coordinator-control-release/standing
            coordinator-control/coordinator-control coordinator-control/coordinator-pid
            coordinator-daemon-collector/daemon-collector
            coordinator-lane-drain/coordinator-brief coordinator-lane-drain/land! coordinator-lane-drain/lane-drain coordinator-lane-drain/wakes!
            coordinator-lane-drive/lane-pipeline coordinator-lane-drive/of coordinator-lane-drive/status
            coordinator-lane-establish/lane-establish
            coordinator-lane-reentry/lane-reentry
            coordinator-lane-restore/continuation coordinator-lane-restore/lane-restore
            coordinator-lane-start/lane-start coordinator-lane-start/start-ticket!
            coordinator-record-drain/autonomy coordinator-record-drain/record-drain
            coordinator-record-generation/record-generation
            coordinator-record-phase/progress
            coordinator-record-seats/record-seats
            coordinator-record-session/person-prompt? coordinator-record-session/prompted-sessions coordinator-record-session/work-session?
            coordinator-record-standing/of-design coordinator-record-standing/open-findings coordinator-record-standing/qa* coordinator-record-standing/record-standing
            coordinator-record-tickets/status-of
            coordinator-record-workstream/add-ref! coordinator-record-workstream/append-entry! coordinator-record-workstream/delete! coordinator-record-workstream/record-workstream coordinator-record-workstream/unit-of
            coordinator-report-ask/guidance coordinator-report-ask/report-ask
            coordinator-report-model/report-model
            coordinator-report/accepted-answers coordinator-report/blocker-questions coordinator-report/coordinator-report coordinator-report/validate-event
            coordinator-source-drain/read-counter
            coordinator-source-main/source-main
            coordinator-source-slack-events/source-slack-events
            coordinator-source-start-failures/source-start-failures
            coordinator-source-sweep/poll-once!
            coordinator-view-activity/of
            coordinator-view-drains/view-drains
            coordinator-view-host/host-model coordinator-view-host/process-kind coordinator-view-host/view-host
            coordinator-view-machine/model coordinator-view-machine/owner-of coordinator-view-machine/view-machine
            coordinator-view-recoveries/view-recoveries
            coordinator-view-spend/model coordinator-view-spend/view-spend
            coordinator-view-workstreams/grouped-by-stage
            coordinator-work/activate! coordinator-work/all-gates coordinator-work/apply! coordinator-work/conclude! coordinator-work/coordinator-work coordinator-work/core-ask-card coordinator-work/core-resolve! coordinator-work/deactivate! coordinator-work/decide-review-item! coordinator-work/gate coordinator-work/gates coordinator-work/improvement-holds coordinator-work/list-workstreams coordinator-work/resolve-gate!
            core-ask-tool/core-ask-tool
            core-buffer/brief core-buffer/core-buffer
            core-domain/core-domain core-domain/decide core-domain/evolve core-domain/first-jobs-owed core-domain/sessions-owed
            core-executor-claude/executor-claude
            core-executor-codex/executor-codex
            core-job/core-job
            core-provision/session-name
            core-reconcile/core-reconcile
            core-release/core-release
            core-store/asking
            core-turn/classify-exhaustion
            design-check/design-check design-check/fukan-revision
            integration-acp/acp-client
            integration-github/land-pr!
            integration-notion/notion-client
            metrology-sample/metric-catalog
            metrology-series/spikes
            platform-admission/platform-admission platform-admission/wrap-command
            platform-core/platform-core
            platform-desk/platform-desk
            platform-desktop/platform-desktop
            platform-enclosure/enclosure-container
            platform-host/read-host
            platform-io/update-edn!
            platform-jj/platform-jj
            platform-launch/platform-launch
            platform-process/platform-process
            platform-project/landing platform-project/platform-project
            platform-secrets/platform-secrets
            platform-test-slot/platform-test-slot
            review-core/payload review-core/review-prompts review-core/review-report
            review-passes/build-prompt review-passes/read-stance
            review-record/answered review-record/design-decision! review-record/design-prompt review-record/reconcile-asks review-record/review-record review-record/run-figures
            review-tree/reap-ended! review-tree/with-reading!
            session-briefing/session-launcher
            session-chat/publish! session-chat/reset! session-chat/session-chat
            session-commit-gate/commit-msg-hook session-commit-gate/session-commit-gate
            session-failure/session-failure
            session-lifecycle/destroy! session-lifecycle/session-lifecycle session-lifecycle/up!
            session-misc/forget-dangling-workspaces!
            session-postgres/ready-shared-for-app! session-postgres/services-postgresql session-postgres/session-shared-pg
            session-provisioning/session-engine session-provisioning/stop-session!
            session-service/session-service
            session-support/session-commands
            session-test-pg/session-test-pg
            strata/record-status strata/record-vocabulary strata/ui-visual-language
            tasks-nido-bench/nido-bench
            tasks-nido-clutch/adopt tasks-nido-clutch/phonehome-cmd tasks-nido-clutch/split
            tasks-nido-design/check
            tasks-nido-land/check tasks-nido-land/land tasks-nido-land/nido-land
            tasks-nido-machine-cmd/show-cmd
            tasks-nido-review/analysis-backfill*
            tasks-nido-session/nido-session tasks-nido-session/start
            tasks-nido-spend-cmd/show-cmd
            tasks-nido-test/home-refusal tasks-nido-test/nido-test tasks-nido-test/run tasks-nido-test/shard-plan
            tasks-nido-workstream/layer-complete* tasks-nido-workstream/nido-workstream tasks-nido-workstream/rebase* tasks-nido-workstream/watch*
            ui-catalog-chat/ui-catalog-chat
            ui-chat-change/publish!
            ui-chat-host/changed-events ui-chat-host/ui-chat-host
            ui-place/ui-place
            ui-reload/ui-reload
            ui-side-chat/ui-side-chat
            ui-surface/derive-screen ui-surface/dev-state-for ui-surface/shell ui-surface/ui-catalog ui-surface/ui-catalog-scenes ui-surface/ui-components-ask ui-surface/ui-components-chat ui-surface/ui-components-dialog ui-surface/ui-components-state ui-surface/ui-server ui-surface/ui-stylesheet ui-surface/ui-tui ui-surface/ui-view-state ui-surface/ui-views ui-surface/workstream-page ui-surface/workstream-pane]})

(Level implementation
  "The code the design is realized in."
  {:above design :produced-on "code"})
