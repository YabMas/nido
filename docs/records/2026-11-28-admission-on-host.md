# Memory admission on this host — 2026-11-28

`bb nido:admission:demo :out docs/records/2026-11-28-admission-on-host.edn`, on devbox
(89 GiB RAM, 7.6 GiB swap already full from earlier work).

Two real heavy jobs — `fukan check` over nido's canvas, measured cost 3.39 GiB each
(`resources/nido/admission/costs.edn`) — were started 1.5 s apart, each through
`platform-admission/wrap-command :fukan`.

The host had 49.6 GiB MemAvailable, more than both together, and this record does not
exhaust it to show the gate waiting. Instead it raises the gate's headroom for these two
processes only (`NIDO_ADMISSION_HEADROOM_BYTES` = 44.6 GiB). What the gate could admit
against was then 5.1 GiB: room for one job (3.39 GiB), not for two (6.78 GiB).

| | launched | started | ended |
|---|---|---|---|
| job 1 | +0.0 s | +0.0 s | +112.1 s |
| job 2 | +1.5 s | +191.7 s | +298.6 s |

- Job 2 waited in its own process ("needs 49105 MiB, 47137 MiB free of what leases owe") and
  started 79.6 s after job 1 ended. It started once MemAvailable, back after job 1's exit,
  covered its cost plus the raised headroom again.
- OOM kills during the run: 0 (`/proc/vmstat oom_kill` before and after).
- Swap growth: 0 bytes. Peak swap used equalled swap used before (8.55 GB).
