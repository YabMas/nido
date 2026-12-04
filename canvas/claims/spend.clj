(ns canvas.claims.spend
  "The claims the spend design (ws-20261203-cddd6b) commits nido to: token and wall-clock spend
   measured from the providers' own conversation logs into Metrology's store, and one read model
   joining it to nido's work, read by the Spend page and by bb nido:spend:show alike.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.store :as store]
            [canvas.coordinator.daemon.collector :as collector]
            [canvas.core.turn :as turn]
            [canvas.coordinator.record.turns :as rturns]
            [canvas.coordinator.record.records :as records]
            [canvas.review.passes :as passes]
            [canvas.coordinator.agent :as cagent]
            [canvas.coordinator.view.spend :as vs]
            [canvas.tasks.nido-spend-cmd :as cmd]
            [canvas.ui.surface :as surface]
            [canvas.core.executor-claude :as exec-claude]
            [canvas.core.executor-codex :as exec-codex]
            [canvas.session.fleet :as fleet]))

(Claim agents-pass-counts-each-message-once
  "The :agents pass reads Claude Code's transcripts, its subagents' included, and Codex's rollouts, and answers for each conversation its cumulative input, output, cache-read and cache-write tokens, each labelled with the model that spent them, and its cumulative busy milliseconds. A message is counted once, by its id, across all of the conversation's files; Codex's cached input is counted as cache-read and not again as input; busy time is the sum of the gaps between consecutive distinct messages that are shorter than five minutes, each message counted once, by its id, as its tokens are."
  {:about [sample/agent-points sample/sample!] :evidence "round"})

(Claim conversation-is-a-unit
  "An agent conversation's points are under a unit name that says its provider and conversation id, and for a subagent its parent conversation, agent type and agent id. It never names a workstream, turn or session. agent-unit reads such a name back and answers nil for every other unit."
  {:about [sample/metrology-sample sample/agent-unit] :evidence "round"})

(Claim agent-points-stamped-at-the-pass
  "The :agents pass stamps its points with the pass's own time and is appended through holding-open like every other pass, so its points reach every tier. Spend between two passes is placed at the later pass. A conversation the pass reads for the first time is placed whole at that pass when its first message is later than the store's first :agents pass, so its spend before that reading is in every window that holds that pass. Only a conversation whose first message is at or before the store's first :agents pass keeps its spend before its first reading in its lifetime total and in no window. The pass answers, beside each conversation's counters, the time of its first message, labelled with the directory the conversation's log records it ran in, and a point marking the pass itself, and read-span answers each series' last point before the window, so gather reads each conversation's first message and directory, the passes' times and the counters' values before the window from the store alone."
  {:about [sample/sample! sample/agent-points store/metrology-store store/read-span collector/daemon-collector vs/gather] :evidence "round"})

(Claim agents-pass-once-per-machine
  "The collector runs the :agents pass every 60 seconds, and only in the first clutch the machine's clutch registry lists, or the legacy home where there is no registry; no other clutch's store holds agent series. gather reads agent series from that clutch's store, resolved through the clutch registry, whichever clutch it runs in, and nido's records from its own."
  {:about [collector/daemon-collector vs/gather] :evidence "round"})

(Claim tokens-only-from-the-store
  "Every token figure in a SpendModel is read from the store's agent series. view-spend never reads the usage a launch hands back to its caller, so a call's tokens are counted once."
  {:about [vs/gather vs/model passes/run-reviewer!] :evidence "round"})

(Claim turns-name-their-conversation
  "record-turns answers every core turn, each naming the stream it belongs to — a workstream's turn its workstream, a trigger run's turn its run id and trigger, and never both — and its unit (nil for the conductor's), status or outcome, the conversation its executor ran it in, and each run's launch time, last write and whether it ended asking. It reads the core's state through core-client and the turn's directory through run-facts."
  {:about [rturns/turns turn/run-facts] :evidence "round"})

(Claim loop-launches-recorded
  "Every agent launch a review loop makes — a reviewer's through run-reviewer!, and every one-shot launch the loop's stages make directly, an amender's, a warden's, a fixer's and a verdict's among them — is handed to coordinator-agent's launch! as the loop launch it is: its loop, stage, round and review role, from the loop that makes it, and which attempt it is, from the launcher that makes that attempt — run-reviewer! for its first launch, its transient retries, its relaunches after a stall and its stand-ins, which it alone decides, and a stage for each launch it makes directly. launch! appends one :agent-launch record to that loop's stream, taken from that launch's own report as it ends and before any later attempt starts, so a transient retry over the same log, a relaunch after a stall and a stand-in each get a record of their own. The record names the conversation its provider started, the stage and round that launched it, the review role it ran as, whether it was a retry, a relaunch or a stand-in, when it started and ended, and how it ended. owner-of joins a loop launch's conversation by that record, never by reading the launch's log. run-reviewer! keeps no record itself: it hands launch! the loop launch its caller handed it together with which attempt that launch is, and a launch no loop makes, the review probe's among them, is handed none and keeps none."
  {:about [passes/review-launch passes/run-reviewer! records/record-records cagent/coordinator-agent cagent/launch! vs/owner-of] :evidence "round"})

(Claim codex-report-names-conversation
  "executor-codex's read-call names, as the report's :session-id, the conversation codex started, read from the `session id:` line its stream prints in the part of the log read-call reads — the id that also names that conversation's rollout — and names none when that part holds no such line. So a Codex launch's report names its conversation as a Claude launch's does, and the :agent-launch record taken from it names it too."
  {:about [exec-codex/executor-codex exec-codex/read-call] :evidence "round"})

(Claim owner-by-recorded-conversation
  "owner-of answers a SpendOwner, one alternative per role, joining a conversation in this order of precedence: to the core turn that recorded it, as :conductor for a workstream's turn with no unit, :seat for a workstream's turn with one, and :run for a trigger run's turn, carrying its project, run id, trigger and turn; to the loop launch that recorded it, as the review role its record names; to the workstream whose unit has the session in whose home or worktree it ran, as :person; to the operator of the clutch whose operator directory is the directory its agent series names, as :operator carrying that clutch's name and no project or workstream, since the operator chat runs for the whole clutch; those agent series are the operator chat's records. A subagent whose parent is joined to a workstream takes that workstream, as :specialist with its parent and agent type; a subagent whose parent is the operator's, a run's or unattributed takes its parent's owner as it stands, :operator, :run or :unattributed, so its tokens are counted where its parent's are. Every other conversation is :unattributed, saying why, and its tokens are counted in the model's unattributed total, never dropped. An operator conversation's tokens are counted in the model's clutch-wide operator total and in no workstream's breakdown by role, and each operator conversation keeps a row of its own among the model's conversations, with its tokens by kind and model, when it began and its busy time. A run's conversations' tokens are counted in a row of their own per run, under its project, naming the run and its trigger, and in that project's daily totals; in no workstream's figures, and not in the unattributed total."
  {:about [vs/owner-of vs/model] :evidence "round"})

(Claim stage-read-off-the-ledger
  "A loop launch's spend belongs to its loop's stage: a baseline loop's to :survey, a design loop's to :design, a diff review's to :review. Any other spend belongs to the stage the workstream's ledger was in at the time it was placed, read off the newest entry at or before that time: :intent before any baseline, :survey from a baseline, :design from a design until it is cleared, :build from a clearance or a layer, :review from a diff review, :qa from a QA plan or walk, :landing from a landing or a merge. Spend of a conversation with no workstream is :unattributed. On the hourly tier the time spend was placed is its bucket's last pass's own time, so a stage change inside one hour is approximate to the hour."
  {:about [vs/model vs/Stage] :evidence "round"})

(Claim wall-clock-split-sums-to-the-span
  "A workstream's elapsed span runs from its first ledger entry to its first merge or closing, or to now; a workstream reopened after that is measured to that first end, and its later spans count in no span. Each moment of it counts as exactly one of three things, at the grain of the window's tier. It is working where any of its conversations' busy time rose. Otherwise it is waiting on a person where a blocker of its ledger was unanswered, a turn's run had ended asking and its next run had not launched, or a person's session had stopped and not been prompted again. Otherwise it is neither. The three therefore sum to the span. The admission wait is unavailable, saying that nido keeps no record of when a wait for memory ended."
  {:about [vs/model] :evidence "round"})

(Claim waste-is-named
  "A workstream's repeated or wasted spend lists, each with its tokens and wall clock, both cut to the window — a launch's or turn's wall clock counts only its part inside the window, as its tokens count only the spend placed inside it — the launches of every round after a loop's first, the launches of loops that ended timed-out, relaunches and stand-in launches, and the core turns that failed or were cancelled. A launch's or turn's spend holds what the subagents its conversation started spent within it, placed by the same rule as the conversation's own spend, though those subagents stay specialists in every breakdown by role. Spend is placed at the grain of the window's tier: on the hourly tier a bucket's spend is placed at its last pass's own time, and a launch or turn sharing that bucket with another is given an approximate share, marked so ([spend-figures-say-what-they-lack])."
  {:about [vs/model] :evidence "round"})

(Claim trends-and-comparisons
  "The model gives each project's daily tokens — its workstreams' and its trigger runs' — by kind and model, and its working wall clock, over the window, each day's working wall clock clipped to the lifetimes of the project's workstreams. Asked for two workstreams or two date ranges, it gives both side by side with the same figures. A day's or a side's token figures holding spend of a pass that relabelled counted spend are partial, saying their split by model is approximate ([spend-figures-say-what-they-lack]); its totals are not changed."
  {:about [vs/model] :evidence "round"})

(Claim spend-figures-say-what-they-lack
  "Every token and wall-clock figure in a SpendModel is a SpendFigure. A figure over a span before the store's first agent pass is unavailable, saying when the series began, and one that starts before it and ends after it is partial, saying the same. A figure whose records could not be read is unavailable, saying which. No missing source is written as 0. The operator total is unavailable only when the operator chat's records could not be read; another source that could not be read leaves it whole. On the hourly tier, a figure that splits one bucket's spend between two launches, turns or stages is partial, saying it is approximate to the hour. A conversation family's counters are kept per label — a model, and for a subagent its unit — and a label can change between passes: an unknown model is named, a late .meta.json renames a subagent's unit, a subagent claims a message first counted under its parent. A pass in which counted spend moved between labels is such a pass, told by the family's counters at it: any of them fell, or together they rose by more than the family spent, a counter no longer read having handed what it held to another. At such a pass the family's total at it stays as it is, exact, but how its spend divides between models and units is approximate, so every token figure holding that family's spend at that pass, and every conversation's busy time holding it, is partial, saying a relabel made its split by model and unit approximate. Nothing is kept between passes to make that split exact. A window read from a bucketed tier holds no pass the tier has not yet aggregated: where a finer tier holds a pass after the end of that tier's newest pass bucket and before the window's end, a figure over a span reaching past that end is partial, saying from when the tier holds no pass, and one wholly after it is unavailable, saying the same."
  {:about [vs/SpendFigure vs/model] :evidence "round"})

(Claim one-spend-model-two-readers
  "bb nido:spend:show and the dashboard's Spend page each render the SpendModel that model answers, and compute no figure of their own. The page reads a model computed at most once a minute, off the request path."
  {:about [vs/model cmd/show-cmd surface/spend-page] :evidence "round"})

(Claim spend-model-reaches-three-bands
  "view-spend requires, among nido's namespaces, only Platform, Record, Report and Metrology ones. With View's declared edge to Metrology, bb nido:design:check exits 0 on the landed tree."
  {:about [vs/view-spend] :evidence "round"})

(Claim spend-tested-on-fixtures
  "Tests run by bb nido:test feed agent-points fixture transcripts and rollouts, and model a fixture input, and assert stated values for: a message repeated across lines and across a parent and subagent file counted once; Codex cached input as cache-read; busy time across a long gap; owner-of for each kind of conversation; a stage at each ledger boundary; a wall-clock split that sums to its span; and an unavailable figure before the series began."
  {:about [sample/agent-points vs/model vs/owner-of] :evidence "round"})

(Claim spend-reconciled-live
  "After the landing, for one Claude Code conversation that ran on this machine as a core turn or a person's session, and for one Claude review judge's conversation a loop launched after the landing, the input, output, cache-read and cache-write totals bb nido:spend:show prints equal the sums of the usage of each transcript's distinct message ids."
  {:about [cmd/show-cmd] :evidence "round"})

(Claim gather-answers-parsed-input
  "gather answers a SpendInput: every series and record it read, parsed, and every source it could not read or parse listed in :unreadable with its source and why. model takes a SpendInput and nothing else, and reads no source itself."
  {:about [vs/gather vs/model vs/SpendInput vs/AgentSeries vs/TurnFact vs/LoopFact vs/LaunchFact vs/SessionFact vs/LedgerMark vs/Span] :evidence "round"})

(Claim landed-tree-passes
  "On the landed tree the whole of bb nido:test passes, not only the tests this change adds."
  {:about [vs/view-spend] :evidence "round"})

(Claim every-claude-call-keeps-its-transcript
  "Every Claude conversation nido launches keeps its transcript: the read-only profile every Claude reviewer and Claude stand-in runs on is launched without --no-session-persistence, as a core turn's run already is, so a judge's conversation is written by Claude Code under the directory of the tree it judged — the worktree for a diff review's judge, the copy of the code made for the run for a baseline or design loop's — named by the conversation id its stream reports and its :agent-launch record names. The :agents pass therefore reads review-loop spend from the same provider logs, by the same counting rule, as every other conversation's. A test run by bb nido:test asserts that no profile of call-argv carries --no-session-persistence."
  {:about [exec-claude/executor-claude exec-claude/call-argv] :evidence "round"})

(Claim judge-activity-reads-as-agent-activity
  "Because a diff review's Claude judge runs in the worktree it judges and its transcript is written under it, session-fleet's agent-last-seen for a worktree under diff review moves while that loop's Claude judges run, and the fleet reads that session as driven. This consequence is accepted as accurate — an agent is at work in that worktree — and session-fleet is not changed by this work. A person's claude --resume picker in that worktree lists those judges' conversations too. A baseline or design loop's judges read a copy of the code made for the run, outside the worktree, so they move neither and appear in neither. Revive's newest conversation is unaffected: it is read from the session event hook, which a judge never loads, since a one-shot call loads none of a session's local settings."
  {:about [fleet/session-fleet fleet/agent-last-seen] :evidence "round"})
