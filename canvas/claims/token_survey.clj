(ns canvas.claims.token-survey
  "The claims the token-survey design commits nido to: a read-only investigation that counts
   every model response the launchers' stores already record once, attributes it to a workstream
   and a lifecycle role by keys those stores carry, and reports it in tokens.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.agent :refer [coordinator-agent launch!]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.executor-codex :refer [executor-codex]]))

(Claim each-response-counted-once
  "Every model response the stores record individually counts exactly once in every total. Its dedupe key is the response's message id, which launch!'s stream log and the transcript Claude saves for the same session share. Where both hold a response, the copy in the run directory is kept, because its path carries the run's attribution. An aggregate observation (a codex log's per-launch total, or codex-from-rollouts) is not a response and is keyed by the path of the log it was read from — with the launch's ordinal in it, path#n, for every launch after a log's first — so each launch's observation is counted once."
  {:evidence "round" :owner coordinator-agent :reads [launch! coordinator-agent] :kind "guarantee" :source "judged"})

(Claim turn-attributed-by-session-id
  "A core turn's responses are those in the transcript whose session id equals the claude-session-id in that turn's directory under ~/.nido/core/turns/<key>/<turn>/. When the key is <project>%2F<ws>, the turn's workstream is that workstream. A key of the form run:<project>/<run-id> names no workstream, so such a turn's role comes from its run's trigger and skill. A turn whose id begins 'conductor-' has the role conductor. Every other workstream turn is a unit turn, and its role is read off the ledger at the turn's start: baseline authoring before the baseline stands, design authoring before the design is cleared, and implementation after that. Within any turn, a Skill event or a prompt event that begins '/<skill>' starts that skill's role for the responses that follow, until the next prompt event. /triage-* and /recover-session give intake/triage, /local-ci gives local CI/fix, and /land and /drive-home give landing. A transcript no core turn holds, whose session id is the :claude-session-id of a run.edn under ~/.nido/runs, belongs to that run.edn's :workstream-id, with its role from the run's :skill. A transcript in a unit's worktree directory that neither claims is operator chat on that unit's workstream."
  {:evidence "round" :owner executor-claude :reads [executor-claude] :kind "guarantee" :source "judged"})

(Claim codex-from-rollouts
  "A codex reviewer's per-call counts come from the rollout under ~/.codex/sessions that its log header's session id names. When no rollout survives, the log's rounded 'tokens used' total is kept as one aggregate row, labelled as an estimate, with every token category it does not carry recorded as unknown. Aggregate rows count in the overall, per-role and per-workstream totals, in a column of their own, and in no per-category figure. The report states the share of tokens that came only from such rows. A log with neither a rollout nor a readable total is kept as a parse-failure row, which the report counts among its caveats."
  {:evidence "round" :owner executor-codex :reads [executor-codex] :kind "guarantee" :source "judged"})

(Claim figures-reproducible
  "Every table in the report is printed by a script beside it from the stores. Re-running the scripts over the same stores reproduces the tables exactly."
  {:evidence "round" :owner coordinator-agent :reads [coordinator-agent] :kind "guarantee" :source "judged"})

