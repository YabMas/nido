# Fabric cutover — simulated end to end (2026-12-10)

10 fabric-native workstreams (scenarios/), each a canvas + code + intent facts + a ledger written
step by step, liveness read after every step from fukan 59624555, the fabric DECIDING every gate.
`./runall.sh protocol` → 36/36 steps as expected. `./runall.sh naive` → 6 of 10 scenarios go wrong.

## What the cutover must do (each found by a scenario)
1. Answer every open finding when its claim is re-judged (S2, S5). A rebuttal clears only by
   failing evidence on it or a person's acceptance; a newer :holds on the claim never clears it,
   and a rebuttal carries no trace, so amending the claim does not stale it. Without this an
   amended claim stays down forever.
2. Route by cause, not by status (S4, S6, S9, S7):
   judge    root-cause due guarantees (truth), unformed claims (form), stale justifications
   person   unaccepted / rebutted assumptions — a judge's :holds never meets an assumption
   designer compound claims, computed claims a rule fails or no rule answers
   nobody   claims waiting on a premise, moot claims
3. Judge a justified guarantee through its justification, never directly (S5). met = holds OR
   justified, so direct evidence shadows the justification: naive left owed-right settled after
   its premise was refuted — a silent wrong answer.
4. A guarantee cannot be accepted (S8). nido's accepted-unchecked becomes: restate as an
   assumption; the person accepts it and its finding. Editing it voids the acceptance.

## Cost (judge questions over the 10 scenarios)
protocol: 20 truth + 22 form + 2 justification + 2 findings answered
naive:    27 truth + 27 form, and S2/S5 never converge

## Open decision
Clearance ignores an unaccepted assumption (as nido does today). Under the cutover it could
require acceptance — S4/S8 show the person queue it would gate on.

## Not simulated
formal Realizes obligations, demand disputes, several workstreams on one canvas, liveness time
