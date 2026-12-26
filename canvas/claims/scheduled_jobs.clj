(ns canvas.claims.scheduled-jobs
  "The claims the scheduled-jobs design (ws-20261215-23dccf) commits nido to: a :schedule intake
   source that turns a cadence into one event per instant, a :command trigger whose fire runs a
   declared command as a core Job with no agent, what each scheduled trigger shows the person, and
   the nightly suite as the first trigger to use them.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]
            [canvas.coordinator.agent :as agent]
            [canvas.coordinator.record.triggers :as triggers]
            [canvas.coordinator.source.core :as coordinator-source-core]
            [canvas.coordinator.source.schedule :as schedule]
            [canvas.coordinator.reading.schedule :as reading-schedule]
            [canvas.coordinator.view.schedules :as schedules]
            [canvas.coordinator.work :as work]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.core.executor-command :as command]
            [canvas.core.executor-registry :as registry]
            [canvas.core.job :as job]
            [canvas.core.turn :as turn]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.ui.surface :as surface]))

;; ── the :schedule source ────────────────────────────────────────────────────

(Claim schedule-instant-is-the-event
  "Every event the :schedule source delivers is identified by the instant it fires, as an ISO-8601 UTC string, which is also its payload's :id and :instant."
  {:evidence "round" :owner schedule/poll-once! :reads [schedule/poll-once!] :kind "guarantee" :source "judged"})

(Claim schedule-cursor-after-delivery
  "A poll moves the :schedule source's persisted cursor past an instant it fires only once deliver! answered other than :failed for that instant."
  {:evidence "round" :owner schedule/poll-once! :reads [schedule/poll-once!] :kind "guarantee" :source "judged"})

(Claim schedule-cursor-past-the-missed
  "A poll that fires no instant advances the :schedule source's persisted cursor to the newest instant it records as missed, and leaves it where it was when it records none."
  {:evidence "round" :owner schedule/poll-once! :reads [schedule/poll-once!] :kind "guarantee" :source "judged"})

(Claim schedule-never-before-cursor
  "settle considers only the instants after the cursor and at or before the poll's own time."
  {:evidence "round" :owner schedule/settle :reads [schedule/settle] :kind "guarantee" :source "judged"})

(Claim missed-default-catch-up
  "A :schedule source-config that declares no missed-fire policy is settled under :catch-up."
  {:evidence "round" :owner schedule/settle :reads [schedule/settle] :kind "guarantee" :source "judged"})

(Claim catch-up-fires-latest-once
  "Under :catch-up, settle fires only the latest of the instants that passed since the cursor, and only when the poll is no later than the source's :max-late after it; every other passed instant, and that one when the poll is later, it records as missed."
  {:evidence "round" :owner schedule/settle :reads [schedule/settle] :kind "guarantee" :source "judged"})

(Claim skip-fires-only-on-time
  "Under :skip, settle fires a passed instant only when the poll is no later than one poll interval after it, and records every other passed instant as missed."
  {:evidence "round" :owner schedule/settle :reads [schedule/settle] :kind "guarantee" :source "judged"})

(Claim cadence-instants
  "instants-between names, for a daily cadence, the configured local time on each day; for a weekly one, that time on each configured weekday; and for an interval, every multiple of the interval after the Unix epoch — each local time read in the configured zone, else the daemon's system zone."
  {:evidence "round" :owner schedule/instants-between :reads [schedule/instants-between] :kind "guarantee" :source "judged"})

(Claim schedule-knows-no-work
  "source-schedule reads no part of a trigger beyond its :source config."
  {:evidence "round" :owner schedule/source-schedule :reads [schedule/source-schedule] :kind "guarantee" :source "judged"})

;; ── how a :schedule trigger is declared and observed ────────────────────────

(Claim schedule-source-registered
  "register! registers the :schedule source plugin with the source registry under :schedule."
  {:evidence "round" :owner schedule/register! :reads [schedule/register!] :kind "guarantee" :source "judged"})

(Claim intake-starts-registered-sources
  "tick! starts, for each trigger's :source, an instance of the registered source plugin its :type names."
  {:evidence "round" :owner intake/boot-intake :reads [intake/tick! intake/sources-for] :kind "guarantee" :source "judged"})

(Claim delivered-event-is-durable
  "emit-broadcast! answers other than :failed only for an event the source queue holds durably."
  {:evidence "round" :owner coordinator-source-core/emit-broadcast! :reads [coordinator-source-core/emit-broadcast!] :kind "guarantee" :source "judged"})

(Claim schedule-polls-every-interval
  "start-instance! runs poll-once! once when the instance starts and again every :poll interval while it runs."
  {:evidence "round" :owner schedule/start-instance! :reads [schedule/start-instance!] :kind "guarantee" :source "judged"})

(Claim poll-settles-since-cursor
  "poll-once! settles, under the source-config's missed-fire policy, every instant after its persisted cursor and at or before the poll's own time."
  {:evidence "round" :owner schedule/poll-once! :reads [schedule/poll-once!] :kind "guarantee" :source "judged"})

(Claim schedule-cursor-persisted
  "poll-once! reads its cursor from the source's state persisted by the previous poll, across a restart of the intake host or the core."
  {:evidence "round" :owner schedule/poll-once! :reads [schedule/poll-once!] :kind "guarantee" :source "judged"})

(Claim missed-policy-is-one-of-two
  "load-for-project keeps a trigger with a :schedule source only when the missed-fire policy it declares, if any, is :catch-up or :skip."
  {:evidence "round" :owner triggers/load-for-project :reads [triggers/load-for-project] :kind "guarantee" :source "judged"})

(Claim schedule-cadence-is-one-of-three
  "load-for-project keeps a trigger with a :schedule source only when its source declares a Cadence: daily at a time, weekly on days at a time, or every interval."
  {:evidence "round" :owner triggers/load-for-project :reads [triggers/load-for-project] :kind "guarantee" :source "judged"})

(Claim schedule-names-no-test
  "No namespace under nido.coordinator.source.schedule names a test, a test suite, bb nido:test or the :nightly-suite trigger."
  {:evidence "round" :owner schedule/source-schedule :reads [schedule/source-schedule] :kind "guarantee" :source "judged"})

;; ── the brakes, as every trigger has them ───────────────────────────────────

(Claim halt-is-downtime
  "An event a source instance hands to deliver! while intake is halted is refused; a delivery already under way when the halt is recorded may finish. Once a tick! made while intake is halted returns, no source instance runs — a :schedule instance among them — except one whose pass or delivery did not end within about a minute of its stop, which the host's log says. tick! starts instances again only once intake resumes. A pass already running when the halt is recorded starts nothing further [a-halt-stops-the-dispatch-under-way] [a-halt-stops-the-retries-under-way] [a-halt-stops-the-releases-under-way]."
  {:evidence "round" :owner intake/tick! :reads [intake/tick!] :kind "guarantee" :source "judged"})

(Claim stopping-sources-is-bounded
  "The intake host waits for the source instances it stops for one bounded time in all — about a minute in tick!, five seconds as its process ends — whatever an instance's stop or a delivery of its under way does: no instance's holds back another's stop, tick! writes the heartbeat meanwhile, and each instance still running at the end of that time is named in the host's log."
  {:evidence "round" :owner intake/boot-intake :reads [intake/tick! intake/run!] :kind "guarantee" :source "judged"})

(Claim stop-ends-the-pass
  "A poller's :stop! starts no further pass and returns once the pass under way has ended, or after a minute with it still running, which it says on stderr. An error of a pass its stop cut short counts toward no breaker."
  {:evidence "round" :owner coordinator-source-core/poller :reads [coordinator-source-core/poller] :kind "guarantee" :source "judged"})

(Claim schedule-owned-by-the-projects-clutch
  "An intake host starts a :schedule instance only for a trigger of a project its own clutch's registry holds."
  {:evidence "round" :owner intake/boot-intake :reads [intake/tick! intake/sources-for] :kind "guarantee" :source "judged"})

(Claim one-clutch-holds-a-project
  "Of all the clutches on every machine, at most one registry holds a given project at a time."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "assumption" :source "judged"})

(Claim disabled-trigger-fires-nothing
  "route matches no broadcast to a trigger declaring :enabled? false."
  {:evidence "round" :owner coordinator-source-core/route :reads [coordinator-source-core/route] :kind "guarantee" :source "judged"})

(Claim open-breaker-starts-nothing
  "dispatch! starts nothing for a first fire whose trigger's breaker is open."
  {:evidence "round" :owner intake/dispatch! :reads [intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim open-breaker-holds-the-fire
  "dispatch! writes a first fire whose trigger's breaker is open to the held-fires store, unless the trigger declares :dry-run? true."
  {:evidence "round" :owner intake/dispatch! :reads [intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim dry-run-starts-nothing
  "dispatch! starts nothing for a fire of a trigger declaring :dry-run? true."
  {:evidence "round" :owner intake/dispatch! :reads [intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim dry-run-says-it-would-fire
  "dispatch! logs, for a fire of a trigger declaring :dry-run? true, that the trigger would fire."
  {:evidence "round" :owner intake/dispatch! :reads [intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim claimed-envelope-dispatched-again
  "dispatch-claims! dispatches again, on its next pass that no halt cuts short, every envelope claimed and not retired; one that a pass a halt cut short did not reach stays claimed until then."
  {:evidence "round" :owner intake/dispatch-claims! :reads [intake/dispatch-claims!] :kind "guarantee" :source "judged"})

;; ── the :command trigger and its Job ────────────────────────────────────────

(Claim trigger-runs-skill-or-command
  "load-for-project keeps a trigger only when it declares exactly one of :skill and :command."
  {:evidence "round" :owner triggers/load-for-project :reads [triggers/load-for-project] :kind "guarantee" :source "judged"})

(Claim command-is-an-argv
  "load-for-project keeps a trigger declaring :command only when its :command is a non-empty vector of strings."
  {:evidence "round" :owner triggers/load-for-project :reads [triggers/load-for-project] :kind "guarantee" :source "judged"})

(Claim command-trigger-never-queued
  "load-for-project keeps no trigger declaring both :command and :intake :queue."
  {:evidence "round" :owner triggers/load-for-project :reads [triggers/load-for-project] :kind "guarantee" :source "judged"})

(Claim command-fire-is-a-run
  "For a trigger declaring :command, start-reaction! starts a run whose first Job's spec names the command executor, the trigger's argv, the project's registered directory and the trigger's :limits :budget."
  {:evidence "round" :owner work/start-reaction! :reads [work/start-reaction!] :kind "guarantee" :source "judged"})

(Claim run-starts-with-its-subject
  "start-reaction! starts a run of a trigger declaring :subject :main only with the commit main@origin names in the project's checkout recorded as its payload's :subject."
  {:evidence "round" :owner work/start-reaction! :reads [work/start-reaction!] :kind "guarantee" :source "judged"})

(Claim run-keyed-by-event
  "start-reaction! admits a fire carrying an event identity under a core command key made of the trigger and that identity, so a second dispatch of the same envelope starts no second run."
  {:evidence "round" :owner work/start-reaction! :reads [work/start-reaction!] :kind "guarantee" :source "judged"})

(Claim unit-keyed-by-event
  "open-reaction! opens a fire carrying an event identity under a key made of the trigger and that identity, so a second dispatch of the same envelope opens no second unit."
  {:evidence "round" :owner work/open-reaction! :reads [work/open-reaction!] :kind "guarantee" :source "judged"})

(Claim command-run-wants-no-session
  "session-want answers nil for a UnitOfWork whose first Job's spec names the command executor."
  {:evidence "round" :owner domain/session-want :reads [domain/session-want] :kind "guarantee" :source "judged"})

(Claim command-job-legal-without-session
  "violations names no Job running on the command executor in a UnitOfWork as outside its unit's session."
  {:evidence "round" :owner domain/violations :reads [domain/violations] :kind "guarantee" :source "judged"})

(Claim run-done-when-its-job-completed
  "unit-of-work-status answers :done for a finished UnitOfWork of one Job exactly when that Job completed."
  {:evidence "round" :owner domain/unit-of-work-status :reads [domain/unit-of-work-status] :kind "guarantee" :source "judged"})

(Claim run-failed-when-its-job-failed
  "unit-of-work-status answers :failed for a finished UnitOfWork of one Job when that Job failed or was Aborted."
  {:evidence "round" :owner domain/unit-of-work-status :reads [domain/unit-of-work-status] :kind "guarantee" :source "judged"})

(Claim command-first-job-owed-without-session
  "first-jobs-owed names the first Job of an open UnitOfWork whose first Job's spec names the command executor whenever no Job of it has started and it owes no rebase, whatever its session's status."
  {:evidence "round" :owner domain/first-jobs-owed :reads [domain/first-jobs-owed] :kind "guarantee" :source "judged"})

(Claim command-executor-installed
  "executors answers the command executor under the keyword :command."
  {:evidence "round" :owner registry/executors :reads [registry/executors] :kind "guarantee" :source "judged"})

(Claim command-outcome-is-exit
  "The command executor reports an Attempt whose process exited 0 as :completed and any other end as :failed."
  {:evidence "round" :owner command/executor :reads [command/executor] :kind "guarantee" :source "judged"})

(Claim command-runs-no-agent
  "The command executor starts only the argv its Job's spec names."
  {:evidence "round" :owner command/executor :reads [command/executor] :kind "guarantee" :source "judged"})

(Claim command-report-is-last-marked-line
  "read-report answers the EDN map on the last line of a stdout that starts `NIDO-REPORT ` and reads as one, or nil when no line does."
  {:evidence "round" :owner command/read-report :reads [command/read-report] :kind "guarantee" :source "judged"})

(Claim command-output-is-its-report
  "The outcome the command executor answers for a finished Attempt carries as its output exactly what read-report answers for the stdout it is handed."
  {:evidence "round" :owner command/executor :reads [command/executor] :kind "guarantee" :source "judged"})

(Claim overrun-attempt-keeps-its-output
  "start's executor submits, for an Attempt a clock ended, the output its executor reads off the stdout the Attempt wrote before that, when it reads one."
  {:evidence "round" :owner turn/start :reads [turn/start] :kind "guarantee" :source "judged"})

(Claim command-env-names-its-job
  "The command executor starts its argv with the environment every core Attempt is given, which names the Attempt's Job."
  {:evidence "round" :owner command/executor :reads [command/executor] :kind "guarantee" :source "judged"})

(Claim command-ended-with-its-job
  "When a command Job is Aborted or cancelled, start's executor ends its Attempt's process and every descendant of that process that is a member of the Attempt's own Enclosure."
  {:evidence "round" :owner turn/start :reads [turn/start] :kind "guarantee" :source "judged"})

(Claim client-job-owned-by-env-job
  "launch!, called with no Owner, opens its Job owned by the Job its process's environment names."
  {:evidence "round" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})

(Claim client-job-ends-with-owner
  "A Job launch! opened owned by another Job is cancelled when that Job ends."
  {:evidence "round" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})

(Claim failed-command-keeps-its-report
  "decide records the output a command Job's Attempt carried on that Attempt's ended report whether the Attempt completed or failed."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim run-report-is-its-job-output
  "view-schedules reads a command trigger's run's report as the output its command Job's newest ended Attempt carried, whether that Attempt completed or failed."
  {:evidence "round" :owner schedules/view-schedules :reads [schedules/schedules schedules/red] :kind "guarantee" :source "judged"})

(Claim opened-job-requests-memory
  "decide gives every Job :open-job opens for an owner other than a Session a memory Request."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim starved-until-requests-fit
  "A Job is admitted from Starved only once every one of its Requests fits."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/queues] :kind "guarantee" :source "judged"})

(Claim unnarrowed-run-is-the-full-suite
  "Run outside every session with no narrowing, bb nido:test runs nido's own full suite of the loaded tree; run from a core release, which is a copy that holds no tests, it runs the suite of the source checkout the release records as its source."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-suite-jobs-owned-by-env-job
  "Every Job bb nido:test opens for nido's own full suite is owned by the Job its environment names, when it names one."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-suite-is-a-job
  "bb nido:test runs nido's own full suite as :test-suite Jobs, one for each bb shard and one for the JVM suite."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-suite-exit-is-every-jobs
  "Running nido's own full suite, bb nido:test exits 0 exactly when every Job it opened for the suite exited 0 having run all the test namespaces it was given and, where a report was asked for (:report), that report was written; a report asked for that it could not write, after its retries, makes it exit 2 whatever the Jobs exited."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-suite-holds-the-slot
  "Run outside every session with no narrowing, bb nido:test runs nido's own full suite holding the machine's test slot."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

;; ── what the person sees ────────────────────────────────────────────────────

(Claim schedules-row-per-trigger
  "schedules answers one row for each trigger with a :schedule source in every project it could read."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim schedules-row-next-fire
  "A row schedules answers carries, as the trigger's next fire, the instant next-instant names after its source's cursor."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim schedules-row-last-run
  "A row schedules answers carries the trigger's newest run."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim schedules-row-last-run-status
  "The newest run a row schedules answers carries is given with its status."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim schedules-row-last-run-subject
  "The newest run a row schedules answers carries is given with its subject, when it has one."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim schedules-unread-is-not-empty
  "schedules names each project it could not read in :unavailable."
  {:evidence "round" :owner schedules/schedules :reads [schedules/schedules] :kind "guarantee" :source "judged"})

(Claim red-is-newest-failed
  "red answers a scheduled trigger exactly when its newest finished run failed."
  {:evidence "round" :owner reading-schedule/red :reads [reading-schedule/red] :kind "guarantee" :source "judged"})

(Claim red-names-the-failed-subject
  "red names, for each trigger it answers, the subject of its failed run."
  {:evidence "round" :owner reading-schedule/red :reads [reading-schedule/red] :kind "guarantee" :source "judged"})

(Claim red-names-the-range
  "red names, for each trigger it answers, the subject of the newest run of the trigger that completed before its failed run, if any."
  {:evidence "round" :owner reading-schedule/red :reads [reading-schedule/red] :kind "guarantee" :source "judged"})

(Claim red-schedule-asks-the-person
  "read-gates answers one :system-error card for each scheduled trigger red answers, carrying what red names for it."
  {:evidence "round" :owner work/read-gates :reads [work/read-gates] :kind "guarantee" :source "judged"})

(Claim run-subject-is-reported-else-started-with
  "view-schedules reads a run's subject as the :subject its report carries, or, where its report carries none, the :subject its payload carries."
  {:evidence "round" :owner schedules/view-schedules :reads [schedules/schedules schedules/red] :kind "guarantee" :source "judged"})

(Claim red-card-without-a-subject
  "The card read-gates answers for a red scheduled trigger whose failed run has no subject names no commit range."
  {:evidence "round" :owner work/read-gates :reads [work/read-gates] :kind "guarantee" :source "judged"})

(Claim schedules-card-on-operations
  "operations-home-cards shows a schedules card whenever schedules answers a row."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim schedules-card-lists-every-trigger
  "The schedules card operations-home-cards shows has one line for each row schedules answers."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim schedules-card-line-next-fire
  "Each line of the schedules card operations-home-cards shows that stands for a scheduled trigger names that trigger's next fire, or that it has none. While the card is shown, each project schedules names in :unavailable has a line there saying its schedules could not be read."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim schedules-card-line-last-outcome
  "Each line of the schedules card operations-home-cards shows that stands for a scheduled trigger names that trigger's newest run's status."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim schedules-card-links-the-page
  "The schedules card operations-home-cards shows links to the schedules page."
  {:evidence "round" :owner surface/operations-home-cards :reads [surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim schedules-page-served
  "handle-request answers the Operations schedules page's route with schedules-page over what schedules answers."
  {:evidence "round" :owner surface/handle-request :reads [surface/handle-request] :kind "guarantee" :source "judged"})

(Claim schedules-page-shows-fragment
  "schedules-page renders schedules-fragment over the schedules it is given."
  {:evidence "round" :owner surface/schedules-page :reads [surface/schedules-page] :kind "guarantee" :source "judged"})

(Claim red-card-derived-each-read
  "read-gates derives its red-schedule cards from red on every read and keeps none between reads."
  {:evidence "round" :owner work/read-gates :reads [work/read-gates] :kind "guarantee" :source "judged"})

(Claim schedules-page-renders-rows
  "schedules-fragment renders every row schedules answers, with its next fire and its newest run's status and subject."
  {:evidence "round" :owner surface/schedules-fragment :reads [surface/schedules-fragment] :kind "guarantee" :source "judged"})

;; ── the nightly suite ───────────────────────────────────────────────────────

(Claim nightly-suite-built-in
  "In a home whose registry holds the nido project, the intake host's built-in triggers include the nido project's :nightly-suite, on a :schedule source due daily at 00:00 under :catch-up."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-declares-its-subject
  "The :nightly-suite trigger declares :subject :main."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-runs-the-full-suite
  "The :nightly-suite trigger's :command runs bb nido:test with no narrowing, outside every session."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-exits-as-the-suite
  "Once it runs bb nido:test, in the workspace it made, the :nightly-suite trigger's :command exits with that run's exit code, unless a signal ends it."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-fetches-origin
  "The :nightly-suite trigger's :command fetches nido's origin before it makes its workspace."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-makes-a-workspace
  "The :nightly-suite trigger's :command runs the suite in a jj workspace of nido it makes for the run."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-workspace-at-origin-main
  "The jj workspace the :nightly-suite trigger's :command makes is created with an empty working-copy commit whose only parent is the commit its NIDO-REPORT line after the fetch names."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-forgets-its-workspace
  "The :nightly-suite trigger's :command forgets the jj workspace it made once the suite ends, whatever its outcome."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-reports-first
  "The first thing the :nightly-suite trigger's :command does is print a NIDO-REPORT line whose :subject is main@origin's tip as the local repository holds it."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-reports-after-the-fetch
  "Once its fetch of origin succeeded, the :nightly-suite trigger's :command prints a NIDO-REPORT line whose :subject is main@origin's tip as fetched, before it makes its workspace."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-reports-nothing-later
  "The :nightly-suite trigger's :command prints no NIDO-REPORT line after the one that follows its fetch."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim budget-carried-by-command-job
  "start-reaction! gives a command trigger's run's Job the trigger's :limits :budget as its :budget Timeout."
  {:evidence "round" :owner work/start-reaction! :reads [work/start-reaction!] :kind "guarantee" :source "judged"})

(Claim budget-expiry-aborts
  "A Job whose :budget Timeout has run out while it was admitted is Aborted."
  {:evidence "round" :owner job/core-job :reads [job/Timeouts job/expired] :kind "guarantee" :source "judged"})

(Claim nightly-has-a-budget
  "The :nightly-suite trigger declares a :limits :budget."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim nightly-keeps-no-verdict
  "The :nightly-suite trigger's :command writes no record of the suite's verdict."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake] :kind "guarantee" :source "judged"})
