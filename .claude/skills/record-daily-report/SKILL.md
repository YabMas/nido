---
name: record-daily-report
description: Record one clutch's daily report in the mothership — every review-loop analysis it carries becomes a :review-analysis record of this run, so the improvement sweep plans over it as one of the nido project's proposals. Fired by the mothership's built-in :phonehome-daily-report trigger. Records only; never edits code.
---

# record-daily-report skill

> **Harness-side skill, owned by nido.** Fired in the mothership by the nido project's built-in `:phonehome-daily-report` trigger, once per daily report another clutch phoned home. It is a run: no workstream, nobody to ask.

The event carries `{{event/origin}}` (the clutch that sent it) and `{{event/body}}`: an EDN vector of
`{:project :holder :at :analysis}`, oldest first, where `:analysis` is the `:review-analysis` body
that clutch's analyze-review-loop run recorded.

## 1. Read the report

```bash
echo '{:phase :investigating :note "Reading the daily report"}' > _run-status.edn
```

Write the body to `artifacts/report.edn` exactly as it arrived and read it with `bb -e`. An empty
vector, or a body that is not one, records nothing: say so with
`bb nido:run:record :project nido :outcome dropped :note "<why>"` and stop.

## 2. Record each analysis

For every element, write its `:analysis` to `artifacts/analysis-<n>.edn`, adding
`:reviewed` as `"<origin>:<project>/…"` when the analysis's own `:reviewed` lacks the clutch, and
record it as this run's:

```bash
bb nido:run:record :project nido :kind review-analysis :file artifacts/analysis-<n>.edn
```

Record them in the report's order. Never rewrite an analysis's verdict, observations or proposals —
the improvement sweep reads them as the analysing run wrote them. A refused body prints why: fix
the shape and retry; one that still refuses is skipped and named in the closing note.

## 3. Close

```bash
echo '{:phase :complete :note "Recorded <k> of <n> analyses from <origin>"}' > _run-status.edn
```
