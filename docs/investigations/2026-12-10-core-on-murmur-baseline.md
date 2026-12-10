# Baseline before the core moves onto Murmur (2026-12-10)

What the core costs today, measured once before the cutover, so the look-back two weeks after it
compares like with like. Two clutches: the **mothership** (this Mac, holding nido) and **brian**
(the devbox). Figures from copies of each `core.db` taken on 2026-12-10, and from Metrology.

## The store

| | mothership | brian |
|---|---|---|
| events | 210,015 (1,446 MB of EDN) | 135,818 (484 MB) |
| commands kept | 195,877 (1,449 MB of outcomes) | 276,667 (498 MB) |
| streams | 6,759 | 1,440 |
| events per command that wrote any | 1.10 | 1.11 |

Size on disk by table (MB, `dbstat`):

| table | mothership | brian |
|---|---|---|
| events | 1,502 | 517 |
| commands | 1,499 | 541 |
| records | 1,123 | 195 |
| legacy_entries | 329 | — |
| entries | 279 | 246 |
| workstreams (state blobs) | 59 | 48 |
| summaries | 8.5 | 1.6 |
| file | 5.1 GB | 1.66 GB |

Events per day (mothership; only events that carry `:at` can be dated): 9,698 on Dec 10, 1,394 on
Dec 9, 4,239 on Dec 8, 813 on Dec 7. brian commits tens a day.

What the events are (mothership): 47% the provisioning loop (`provision-attempted` and
`provision-recorded`, 98,119 events, 46,251 of them a repeat of the outcome before), 10.7%
review-claim renewals (22,453), and 77% of the bytes record bodies (`record-appended`).

## The services

Mothership, Metrology over the ~49 minutes the macOS collector had run (p50 / p95 / max):

| | CPU % | RSS | JVM heap |
|---|---|---|---|
| core | 6.6 / 138 / 307 | 1.1 / 1.6 / 1.9 GB | 0.50–0.71 / 0.88–1.1 / 1.2 GB |
| dashboard | — / 11.4 / 47 | | |
| intake | 36.8 / 68.7 / 268 | | |

brian on the devbox, Metrology over 7 days:

| | RSS p50 / p95 / max | heap (per JVM, p50 / p95 / max) |
|---|---|---|
| core | 2.0 / 7.7 / 9.7 GB | 0.27–0.46 / 0.63–0.75 / 0.8–1.1 GB |
| intake | 3.0 / 6.5 / 16.4 GB | |
| host load1 | 1.2 / 9.6 / 94.3 | |

The devbox records the core's CPU as a counter (`:unit/cpu-usec`); its rate is not summarized
by `metrology:show`, so the look-back reads it over the same window instead.

## After the translation

Both copies translated with `bb nido:core:migrate` (M2), from scratch:

| | mothership | brian |
|---|---|---|
| commands that wrote events | 191,768 | 122,510 |
| transactions written | 73,961 | 29,063 |
| commands that wrote no kept fact | 117,807 | 93,447 |
| fact rows | 89,081 (0.42 per event) | 41,979 (0.31 per event) |
| log (`murmur.db`) | 81 MB (35 MB of rows) | 34 MB (18.5 MB) |
| blobs | 55,602, 1.48 GB | 29,844, 0.48 GB |
| translation time | 90 s | 41 s |

What was not written (mothership): 95,305 provisioning events (49,064 attempts; 46,241 outcomes
that repeated the one before for the same want), 22,453 renewals (the 4 claims still taken go to
control with their last lease), 2,788 AccountingRows and 33 amendments, 68 rebase events (kept as
their entries), 45 owner-ended cancellations, 15 same-command admissions, 34 waiting marks, 15
running-source sets, 9 Session accountings (folded into their downs).

## What the look-back compares

Core CPU and heap (p50, p95, max), commit latency and bytes per commit, store size, dashboard cold
start, and board and pane read latency — on both clutches, two weeks after the cutover.
