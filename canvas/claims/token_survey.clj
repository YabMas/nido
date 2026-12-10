(ns canvas.claims.token-survey
  "The claims the token-survey design commits nido to: a read-only investigation that counts
   every model response the launchers' stores already record once, attributes it to a workstream
   and a lifecycle role by keys those stores carry, and reports it in tokens.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [coordinator-agent launch!]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.executor-codex :refer [executor-codex]]))

(Claim each-response-counted-once
  "Every model response the stores record individually counts exactly once in every total. Its dedupe key is the response's message id, which launch!'s stream log and the transcript Claude saves for the same session share. Where both hold a response, the copy in the run directory is kept, because its path carries the run's attribution. An aggregate observation (codex-from-rollouts) is not a response and is keyed by the path of the log it was read from, so each one is counted once."
  {:about [launch!] :evidence "round" :owner launch! :reads [launch!] :kind "guarantee" :source "judged"})

(Claim turn-attributed-by-session-id
  "A core turn's responses are those in the transcript whose session id equals the claude-session-id in that turn's directory under ~/.nido/core/turns/<key>/<turn>/. When the key is <project>%2F<ws>, the turn's workstream is that workstream. A key of the form run:<project>/<run-id> names no workstream, so such a turn's role comes from its run's trigger and skill. A turn whose id begins 'conductor-' has the role conductor. Every other workstream turn is a unit turn, and its role is read off the ledger at the turn's start: baseline authoring before the baseline stands, design authoring before the design is cleared, and implementation after that. Within any turn, a Skill event or a prompt event that begins '/<skill>' starts that skill's role for the responses that follow, until the next prompt event. /triage-* and /recover-session give intake/triage, /local-ci gives local CI/fix, and /land and /drive-home give landing. A transcript no core turn holds, whose session id is the :claude-session-id of a run.edn under ~/.nido/runs, belongs to that run.edn's :workstream-id, with its role from the run's :skill. A transcript in a unit's worktree directory that neither claims is operator chat on that unit's workstream."
  {:about [executor-claude] :evidence "round" :owner executor-claude :reads [executor-claude] :kind "guarantee" :source "judged"})

(Claim review-rounds-attributed-by-run
  "A review-loop response is attributed by the run directory its log sits in. The run kind comes from the directory name (baseline-loop, design-loop, review). The role comes from the log's file name — baseline-review-round, decision and judge logs are judge; amend and fixer logs are amend or fix — except in a review run's agent.log, which holds several launches, each given the role its run's prompt files name in the order they were written. A -reask-N file, or any launch after the first in one log, is a retry of that role, recorded with its attempt number, or with its attempt unknown where codex launches of one log share a rollout with nothing separating them. The run's workstream is the one whose ledger holds an entry stamped with the run's id. When no entry carries it, the fallback is the workstream whose unit was provisioned at the target's cwd within the run's started-at window. A run matching neither is unattributed."
  {:about [executor-claude launch!] :evidence "round" :reads [executor-claude launch!] :kind "guarantee" :source "judged"})

(Claim codex-from-rollouts
  "A codex reviewer's per-call counts come from the rollout under ~/.codex/sessions that its log header's session id names. When no rollout survives, the log's rounded 'tokens used' total is kept as one aggregate row, labelled as an estimate, with every token category it does not carry recorded as unknown. Aggregate rows count in the overall, per-role and per-workstream totals, in a column of their own, and in no per-category figure. The report states the share of tokens that came only from such rows. A log with neither a rollout nor a readable total is kept as a parse-failure row, which the report counts among its caveats."
  {:about [executor-codex] :evidence "round" :owner executor-codex :reads [executor-codex] :kind "guarantee" :source "judged"})

(Claim unattributed-is-a-number
  "The report states, as numbers, the share of tokens that no attribution rule claimed, both overall and per source store."
  {:about [executor-claude executor-codex coordinator-agent] :evidence "round" :reads [executor-claude executor-codex coordinator-agent] :kind "guarantee" :source "judged"})

(Claim figures-reproducible
  "Every table in the report is printed by a script beside it from the stores. Re-running the scripts over the same stores reproduces the tables exactly."
  {:about [coordinator-agent] :evidence "round" :owner coordinator-agent :reads [coordinator-agent] :kind "guarantee" :source "judged"})

(Claim report-answers-intent
  "The report has a table for each section the intent's done-when names, all in tokens and with no cost figure. These are: totals by role and per model, split into input, cache-read, cache-write and output, with a row for each lifecycle phase the intent lists plus title sweep and unattributed; totals by work type; each driver of token use the intent names, with a figure computed from the event and response rows; the ten workstreams and runs that used the most tokens, each with its reason, which is the driver by which it most exceeds the median; and candidate levers ranked by the tokens each would save, per category, computed from the driver it targets. Each lever has a confidence given by a printed rule over the share of its tokens that is attributed and measured per response. The system-prompt-size figure is read only from launches whose own record shows they started fresh: a core turn's run-1 directory (later runs resume its session), a review round whose launch is the first for its session in that run (later fixer rounds resume it), or a transcript file whose first record has no parent message. A fresh launch's starting context is measured as its first response's input, cache-write and cache-read tokens together, and holds the system prompt, the tool definitions and the first user prompt. The first prompt's share is estimated from its recorded text, which for a review round is the round's prompt file, at a printed characters-per-token rate. The remainder is reported, labelled as an estimate, as the harness's system prompt and tools, with the measured total beside it. A launch with a resume shown in its record is reported as carried conversation, and one whose record shows neither is reported as freshness unknown. Neither kind is ever counted as harness overhead, and the report states the share of launches in each."
  {:about [coordinator-agent] :evidence "round" :owner coordinator-agent :reads [coordinator-agent] :kind "guarantee" :source "judged"})
