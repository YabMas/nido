(ns canvas.claims.spend
  "The claims the spend design (ws-20261203-cddd6b) commits nido to, as the factory design
   (ws-20261205-0d3cbd) restates them: token spend measured from the providers' own conversation
   logs into Metrology's store, metered onto the core's AccountingRows, and one read model over
   those rows, read by the Spend page and by bb nido:spend:show alike.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.store :as store]
            [canvas.coordinator.daemon.collector :as collector]
            [canvas.platform.launch :as launch]
            [canvas.coordinator.record.turns :as rturns]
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
  {:evidence "round" :owner sample/metrology-sample :reads [sample/agent-points sample/sample!] :kind "guarantee" :source "judged"})

(Claim conversation-is-a-unit
  "An agent conversation's points are under a unit name that says its provider and conversation id, and for a subagent its parent conversation, agent type and agent id. It never names a workstream, turn or session. agent-unit reads such a name back and answers nil for every other unit."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metrology-sample sample/agent-unit] :kind "guarantee" :source "judged"})

(Claim agent-points-stamped-at-the-pass
  "The collector's :agents pass stamps its points with the pass's own time and appends them through metrology-store's holding-open like every other pass, so its points reach every tier."
  {:evidence "round" :owner collector/daemon-collector :reads [collector/collect! collector/daemon-collector] :kind "guarantee" :source "judged"})

(Claim agent-points-stamped-at-the-pass-first-reading
  "Every conversation agent-points reads answers its full-life figures stamped at that pass, with its first message's time beside them, so a reader can tell a conversation begun since the store's first :agents pass, whose first reading is all spend of the store's time, from one begun before it, whose spend before its first reading is in its lifetime total alone."
  {:evidence "round" :owner sample/agent-points :reads [sample/agent-points] :kind "guarantee" :source "judged"})

(Claim agent-points-stamped-at-the-pass-read-span
  "read-span answers each series' last point before a span, so a conversation's tokens over a span are read from the store alone."
  {:evidence "round" :owner store/metrology-store :reads [store/read-span store/metrology-store] :kind "guarantee" :source "judged"})

(Claim agents-pass-once-per-machine
  "The collector runs the :agents pass every 60 seconds, and only in the first clutch the machine's clutch registry lists, or the legacy home where there is no registry; no other clutch's store holds agent series."
  {:evidence "round" :owner collector/daemon-collector :reads [collector/daemon-collector] :kind "guarantee" :source "judged"})

(Claim tokens-only-from-the-store
  "Every token figure in a SpendModel is summed from the AccountingRows gather reads, each conversation's tokens in one row's figures alone. A row's tokens are metered from its conversation's transcript, by the count the store's agent series is sampled with, where the host holds one and what the Attempt spent can be read from it; else, a read that failed among them, they are what the executor reported of the call [every-attempt-is-metered] [session-row] [operator-day-row]."
  {:evidence "round" :owner vs/view-spend :reads [vs/gather vs/model vs/SpendModel] :kind "guarantee" :source "judged"})

(Claim turns-name-their-conversation
  "turns answers every Job the core executes, each naming the stream it belongs to — a workstream's Job its workstream, a Job of a trigger's UnitOfWork with no workstream that UnitOfWork and its trigger, and never both — and its UnitOfWork (nil for a Dispose Job), status or outcome, the conversation its executor ran it in, and each Attempt's launch time, last write and whether it ended asking, reading the core's state through core-client and what was kept of each Attempt through platform-launch's kept-record."
  {:evidence "round" :owner rturns/turns :reads [rturns/turns] :kind "guarantee" :source "judged"})

(Claim loop-launches-recorded
  "launch! opens each attempt it is handed as a Job of its own, whose AccountingRow names the loop, round, review role and attempt (first, retry, relaunch or stand-in) it was handed and the conversation its provider started; a launch handed no loop launch names no loop."
  {:evidence "round" :owner cagent/launch! :reads [cagent/launch!] :kind "guarantee" :source "judged"})

(Claim loop-launches-recorded-loop-hands-it
  "Every agent launch an implementation review's loop makes — its judges' through run-reviewer!, its fixer's directly — is handed to coordinator-agent's launch! as the loop launch it is: its loop, round and review role from the loop that makes it, and which attempt it is from the launcher that makes that attempt, run-reviewer! for each it makes. A launch no such loop makes is handed none — a design review's judge's among them — so its Job's row names no loop, round or review role."
  {:evidence "round" :owner passes/review-launch :reads [passes/run-reviewer! passes/review-launch] :kind "guarantee" :source "judged"})

(Claim loop-launches-recorded-role-off-row
  "owner-of reads a loop launch's role off its AccountingRow alone."
  {:evidence "round" :owner vs/owner-of :reads [vs/owner-of] :kind "guarantee" :source "judged"})

(Claim codex-report-names-conversation
  "executor-codex's read-call names, as the report's :session-id, the conversation codex started, read from the `session id:` line its stream prints in the part of the log read-call reads — the id that also names that conversation's rollout — and names none when that part holds no such line. So a Codex launch's report names its conversation as a Claude launch's does, and the AccountingRow of its Job names it too."
  {:evidence "round" :owner exec-codex/executor-codex :reads [exec-codex/executor-codex exec-codex/read-call] :kind "guarantee" :source "judged"})

(Claim owner-by-recorded-conversation
  "owner-of answers a SpendOwner from a row alone: a Dispose Job's row as :conductor and a UnitOfWork Job's as :seat, each of a workstream; a Job's row naming a review loop as the review role it names; a Session's row whose owner chain names a workstream as :person; a Job's row of a UnitOfWork with no workstream, naming the trigger whose fire opened it, as :run, carrying its project, UnitOfWork and trigger; an operator day's row as :operator, carrying its clutch and no project or workstream. Every other row is :unattributed, saying why — a Session no workstream owns, a review loop's Job outside any workstream, a JobType none of a workstream's roles — and its tokens are counted in the model's unattributed total alone, never dropped and never also in a workstream's. An operator row's tokens are counted in the model's clutch-wide operator total and in no workstream's breakdown by role. A run's rows' tokens are counted in a row of their own per run, under its project, and in that project's daily totals; in no workstream's figures, and not in the unattributed total."
  {:evidence "round" :owner vs/view-spend :reads [vs/owner-of vs/model] :kind "guarantee" :source "judged"})

(Claim stage-read-off-the-ledger
  "A row's spend belongs to the Recipe stage its row names; a row naming none is counted under no stage — :unattributed in a workstream's breakdown, :unstaged in the Jobs' sums. No stage is read off a ledger."
  {:evidence "round" :owner vs/view-spend :reads [vs/model vs/Stage] :kind "guarantee" :source "judged"})

(Claim wall-clock-split-sums-to-the-span
  "A workstream's wall clock is what its rows that ended in the window carry: their running, held and queue milliseconds, and the starved milliseconds within the queue wait, each summed over every row record-accounting reads as that workstream's, an unattributed one's among them. Each is unavailable, saying why, when the rows could not be read."
  {:evidence "round" :owner vs/model :reads [vs/model] :kind "guarantee" :source "judged"})

(Claim waste-is-named
  "A workstream's repeated or wasted spend lists, each with its tokens and running time and under the first reason that holds, the rows of stand-in and relaunch attempts, of Jobs of loops that ended timed-out, of every round after a loop's first, and of Jobs that failed, were aborted (listed as failed) or were cancelled."
  {:evidence "round" :owner vs/model :reads [vs/model] :kind "guarantee" :source "judged"})

(Claim trends-and-comparisons
  "The model gives each project's daily tokens — its workstreams' and its trigger runs' — by kind and model, and its running time, each day's from the rows that ended that UTC day. Asked for two workstreams or two date ranges, it gives both side by side with the same figures."
  {:evidence "round" :owner vs/model :reads [vs/model] :kind "guarantee" :source "judged"})

(Claim spend-figures-say-what-they-lack
  "Every token and wall-clock figure in a SpendModel is a SpendFigure. A figure summed from rows that were read is a number; when the rows could not be read every figure is unavailable, saying why, and the model claims no sums of rows (:jobs is absent). No missing source is written as 0."
  {:evidence "round" :owner vs/view-spend :reads [vs/SpendFigure vs/model] :kind "guarantee" :source "judged"})

(Claim one-spend-model-two-readers
  "bb nido:spend:show renders the SpendModel view-spend's model answers and computes no figure of its own."
  {:evidence "round" :owner cmd/nido-spend-cmd :reads [cmd/show-cmd cmd/nido-spend-cmd] :kind "guarantee" :source "judged"})

(Claim one-spend-model-two-readers-page
  "The dashboard's Spend page renders the SpendModel view-spend's model answers, computed at most once a minute off the request path, and computes no figure of its own."
  {:evidence "round" :owner surface/ui-views :reads [surface/spend-page surface/spend-fragment] :kind "guarantee" :source "judged"})

(Claim spend-model-reaches-three-bands
  "view-spend requires, among nido's namespaces, only record-accounting, a Record one: it reads no Metrology series and reaches no Core namespace."
  {:evidence "round" :owner vs/view-spend :reads [vs/view-spend] :kind "guarantee" :source "judged"})

(Claim spend-reconciled-live
  "After the landing, for one Claude Code conversation that ran on this machine as a core turn or a person's session, and for one Claude review judge's conversation a loop launched after the landing, the input, output, cache-read and cache-write totals bb nido:spend:show prints equal the sums of the usage of each transcript's distinct message ids."
  {:evidence "round" :owner cmd/nido-spend-cmd :reads [cmd/show-cmd cmd/nido-spend-cmd] :kind "guarantee" :source "judged"})

(Claim gather-answers-parsed-input
  "gather answers a SpendInput: every row record-accounting answered it that the filter keeps, already parsed [accounting-answers-only-what-parses], and every source it could not read and every row record-accounting listed as not parsing listed in :unreadable with its source and why. model takes a SpendInput and nothing else, and reads no source itself."
  {:evidence "round" :owner vs/view-spend :reads [vs/gather vs/model vs/SpendInput vs/Span] :kind "guarantee" :source "judged"})

(Claim every-claude-call-keeps-its-transcript
  "Every Claude conversation nido launches keeps its transcript: the read-only profile every Claude reviewer and Claude stand-in runs on is launched without --no-session-persistence, as a core turn's run already is, so a judge's conversation is written by Claude Code under the directory of the tree it judged — the worktree for a diff review's judge, the copy of the code made for the run for a baseline or design loop's — named by the conversation id its stream reports and its Job's AccountingRow names. The :agents pass therefore reads review-loop spend from the same provider logs, by the same counting rule, as every other conversation's. A test run by bb nido:test asserts that no profile of call-argv carries --no-session-persistence."
  {:evidence "round" :owner exec-claude/executor-claude :reads [exec-claude/executor-claude exec-claude/call-argv] :kind "guarantee" :source "judged"})

(Claim judge-activity-reads-as-agent-activity
  "Because a review's Claude judge runs in the worktree it judges and its transcript is written under it, session-fleet's agent-last-seen for a worktree under review moves while that review's Claude judges run, and the fleet reads that session as driven. This consequence is accepted as accurate — an agent is at work in that worktree — and session-fleet is not changed by this work. A person's claude --resume picker in that worktree lists those judges' conversations too. A design review's Claude judges run in the worktree too, and count the same. The one exception is a judge an implementation review asks about main's base: it runs in a private checkout of that base, so it moves no session's agent-last-seen and is in no worktree's picker. Revive's newest conversation is unaffected: it is read from the session event hook, which a judge never loads, since a one-shot call loads none of a session's local settings."
  {:evidence "round" :owner fleet/session-fleet :reads [fleet/session-fleet fleet/agent-last-seen] :kind "guarantee" :source "judged"})
