(ns canvas.claims.machine-view
  "The claims the machine-view design (ws-20261201-5560c0) commits nido to: one machine read model,
   joining Metrology's unit-named series to nido's work, read by the Machine page and by
   bb nido:machine:show alike; every figure measured, partial or unavailable with why.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.machine :as vm]
            [canvas.metrology.store :as store]
            [canvas.metrology.series :as series]
            [canvas.ui.surface :as surface]
            [canvas.tasks.nido-machine-cmd :as cmd]
            [canvas.session.fleet :as fleet]))

(Claim one-model-two-readers
  "The dashboard's Machine page and bb nido:machine:show each render the MachineModel that model returns for what gather read, and compute no figure of their own; the task prints every section the page shows."
  {:about [vm/model vm/gather surface/machine-page cmd/show-cmd] :evidence "round" :reads [vm/model vm/gather surface/machine-page cmd/show-cmd] :kind "guarantee" :source "judged"})

(Claim machine-reads-and-derives
  "view-machine writes nothing. gather reads the Metrology store only through read-span and events, and nido's records only through Record; the fleet's snapshot rows, which View may not read, and the admission gate's status are handed to it. model is a pure function of what gather read."
  {:about [vm/view-machine vm/gather vm/model] :evidence "round" :reads [vm/view-machine vm/gather vm/model] :kind "guarantee" :source "judged"})

(Claim owner-from-the-name
  "owner-of answers a unit's owner from the Enclosure the core records under the unit's name: the Job, with its JobType as its lane, the Session, or the clutch operator the core records that Enclosure for, with the owner chain it recorded. Nothing is decoded from a unit's name. A unit no recorded Enclosure is, or whose Enclosures could not be read, is :unattributed, saying why, and is counted with its figures in the model's unattributed total, never dropped."
  {:about [vm/owner-of] :evidence "round" :owner vm/owner-of :reads [vm/owner-of] :kind "guarantee" :source "judged"})

(Claim figures-say-what-they-lack
  "Every figure in a MachineModel — what the model gives as a unit's, a group's or the host's memory, CPU, I/O, space, pressure, load, wait or cost — is a Figure: a number where its source measured it whole; a number marked partial, with why, where its source missed part — unit I/O whose points are partial, a lifetime figure whose series ends long before its unit vanished, a cost whose span the store covered only in part; or unavailable, with why and no number, where no source exists. No missing source is written as 0. The model's other numbers are not figures, and none stands for a missing source: times; the values a trend plots and a spike carries, each read or derived from points its series holds; counts of what the model holds — the units in a group, the live run and agent scopes at a fast pass the store recorded; and the gate's status as the gate answered it, naming each reading it could not take."
  {:about [vm/Figure vm/model] :evidence "round" :reads [vm/Figure vm/model] :kind "guarantee" :source "judged"})

(Claim lifetime-from-final-counters
  "A unit's lifetime CPU-seconds, peak memory and I/O bytes are the newest values its cpu-usec, memory.peak and I/O series hold in gather's history, because a scope's counters count from its creation. Each is partial, saying why, where the newest point or bucket holding that series ends — a point at its time, a bucket at its start plus its width — more than two fast intervals before the unit's vanished event, and lifetime I/O is partial wherever its newest point is; a unit never sampled has no figures."
  {:about [vm/model] :evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim window-figures-by-increase
  "A figure over a window — a unit's CPU-seconds or I/O bytes — is metrology-series increase over that unit's counter in the window; the 1h window is read from raw points and the 24h and 7d windows from 1-hour buckets, and the model names the tier it read. A figure over the 24h or 7d window is partial where the window ends after its newest hour bucket does, saying the rest is not yet aggregated."
  {:about [vm/model vm/gather series/increase store/read-span] :evidence "round" :reads [vm/model vm/gather series/increase store/read-span] :kind "guarantee" :source "judged"})

(Claim rollups-by-owner
  "A workstream's figures sum the units whose owner chain, as owner-of answers it, names that workstream; a rollup's peak memory is its largest unit's peak, labelled so, never a sum of peaks. Every owner carries a Lane, and figures roll up per lane and per the workstream's current stage."
  {:about [vm/model vm/owner-of vm/Lane] :evidence "round" :reads [vm/model vm/owner-of vm/Lane] :kind "guarantee" :source "judged"})

(Claim landed-change-cost
  "Every :merged ledger entry in the records gather read is listed, named by its pull request or its commit, with a cost over the span from its workstream's previous :merged entry — or, for its first, from the workstream's first ledger entry — to the merge: the increase of each of the workstream's units' CPU and I/O counters in gather's history over that span, the most memory any one of them held in it, and their mean memory. It is read at the grain of the history's tier, so use in the bucket each end of the span falls in is counted whole for that bucket, and the cost says so. The cost is unavailable, saying when the store began, where the span ends before the store's earliest fast pass or the store holds none, and partial, saying when the store began, where the span begins before that pass and ends after it; disk space per change is unavailable, because directories are measured whole and not by owner."
  {:about [vm/model] :evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim spikes-with-their-events
  "Each host trend — CPU busy fraction, load, PSI some and full, memory available, swap used, disk I/O — marks as spikes the points metrology-series spikes returns over a trailing window of 20 points, and each spike lists every appeared or vanished event within the spike point's own span — after the previous point up to it, for a raw point; from its start through its width, for a bucket — with the event's owner."
  {:about [vm/model series/spikes store/events] :evidence "round" :reads [vm/model series/spikes store/events] :kind "guarantee" :source "judged"})

(Claim waste-named
  "The idle-resident list is the fleet's candidates, each with the current memory of the service scopes of the runtime its row names by instance id, beside the repl RSS the fleet judged it by. Spend on work that failed or was redone is the CPU-seconds the AccountingRows carry of Jobs that ended failed, aborted or cancelled, and of relaunch and stand-in attempts."
  {:about [vm/model fleet/candidates] :evidence "round" :reads [vm/model fleet/candidates] :kind "guarantee" :source "judged"})

(Claim saturation-use-and-waits
  "Saturation reads the host by USE — CPU busy fraction from its CPU counters, load per core, PSI some and full as fractions of time — and the work by its concurrency: the live :job Enclosures at each fast pass; and, from the AccountingRows that ended in the window, Jobs' queue wait and the Starved wait within it, per trigger among them. Slot occupancy is unavailable, saying that nido declares no host-wide Job cap."
  {:about [vm/model] :evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim machine-page-served
  "The dashboard lists /operations/machine as the Machine page and serves it, its window — 1h, 24h or 7d — chosen by tabs and kept in the URL, showing the model's current host state, its trends with their spikes marked, its top consumers by owner, the cost of each landed change and the idle-resident list; /operations/host is no longer a page."
  {:about [surface/ui-server surface/machine-page] :evidence "round" :reads [surface/ui-server surface/machine-page] :kind "guarantee" :source "judged"})

(Claim model-off-request-path
  "The dashboard computes a window's model at most once per 60 seconds, off the request path, and answers every request for the page or its fragment from the newest model computed, showing when it was computed; the task computes one model per call."
  {:about [surface/ui-server vm/gather] :evidence "round" :reads [surface/ui-server vm/gather] :kind "guarantee" :source "judged"})

(Claim history-across-retention
  "Besides the selected window, gather reads every series' history over the store's whole retention, stitched from three tiers — raw points for the last ten minutes, 1-minute buckets for the two hours before, and 1-hour buckets for the rest — choosing the coarser tier where a finer one also holds the span, for what a read costs, and the lifecycle events over the whole retention. Lifetime figures, rollups and landed-change costs are read from that history, whatever window is selected."
  {:about [vm/gather vm/MachineInput store/read-span store/events] :evidence "round" :reads [vm/gather vm/MachineInput store/read-span store/events] :kind "guarantee" :source "judged"})

(Claim unreadable-says-so
  "When nido's records cannot be read, gather answers the store's facts with the records marked unreadable and why, and model then gives each section that needs a record — the workstream and stage rollups, landed-change costs, the failed-or-redone spend and trigger waits — as unreadable with that reason, while the host section, every unit's figures, the lane rollups and the idle-resident list keep theirs; when the store cannot be read, the model is unreadable, saying why, and holds no figure."
  {:about [vm/gather vm/model vm/MachineInput] :evidence "round" :reads [vm/gather vm/model vm/MachineInput] :kind "guarantee" :source "judged"})

(Claim host-now-and-window
  "The model's host section gives the newest value of CPU busy fraction, load per core (1, 5 and 15 minute), PSI some for cpu, memory and io and full for memory and io as fractions of time, memory available and total, swap used, free space per mount and disk read and write rates, and window-stats' p50, p95 and max of each over the selected window, each partial, saying the rest is not yet aggregated, where the window is read from hour buckets and ends after its newest one; over hour buckets the max of a rate taken over a counter — CPU busy, PSI and disk read and write — is unavailable, saying the per-reading maximum is not retained."
  {:about [vm/model series/window-stats] :evidence "round" :reads [vm/model series/window-stats] :kind "guarantee" :source "judged"})

(Claim tested-on-fixtures
  "view-machine's tests, run by bb nido:test, feed model a MachineInput written in the test — points, events and records — and assert a stated expected value for: each host metric's newest value and its window p50, p95 and max; a spike with the appeared or vanished event beside it; memory now and peak, CPU-seconds and I/O for a runtime service, a core run and a review-loop agent; for a JVM and a database the same four figures, each unavailable with its reason ([jvms-and-databases-by-label]); a workstream rollup and a stage rollup; the memory now, largest unit peak, CPU-seconds and I/O read and write of each of those rollups; a landed change's CPU-seconds and largest unit peak; an idle-resident session; the failed-or-redone CPU; a trigger run's wait; and the unattributed total — including a landing whose span begins before the store's first point, asserted partial with its reason, and a figure with no source, asserted unavailable with its reason, and test gather against a store directory and records written in the test; the Machine page is rendered by nido.ui.server-pages-test and its markup passes nido.ui.controls-test."
  {:about [vm/model vm/gather surface/machine-page] :evidence "round" :reads [vm/model vm/gather surface/machine-page] :kind "guarantee" :source "judged"})

(Claim design-check-holds
  "view-machine requires, among nido's namespaces, only Platform, Record and Metrology ones, so with View's declared edge to Metrology bb nido:design:check exits 0 on the landed tree."
  {:about [vm/view-machine] :evidence "round" :owner vm/view-machine :reads [vm/view-machine] :kind "guarantee" :source "judged"})

(Claim show-names-units
  "bb nido:machine:show prints, for every live session, each of its service scopes' unit name beside its current memory, so a person can read the same unit with systemctl --user status."
  {:about [cmd/show-cmd vm/model] :evidence "round" :reads [cmd/show-cmd vm/model] :kind "guarantee" :source "judged"})

(Claim gather-parses
  "gather is where untrusted shape becomes trusted: it parses the store's points and buckets, nido's records and the fleet's handed rows into MachineInput's shapes, and a record or fleet row that does not parse is left out and listed, with its source and why, in the malformed list beside the facts it came with, which the model carries; model reads nothing that did not pass that parse."
  {:about [vm/gather vm/MachineInput vm/WorkFacts] :evidence "round" :reads [vm/gather vm/MachineInput vm/WorkFacts] :kind "guarantee" :source "judged"})

(Claim jvms-and-databases-by-label
  "Each JVM is a member of its unit by pid and each database by name, and the model gives each its own row under its unit's owner: a JVM's heap used and capacity, GC seconds, threads and metaspace, and a database's size, from its own labelled series. A JVM's or a database's memory now and peak, CPU-seconds and I/O are unavailable on its row, with the reason that Metrology samples them per unit, and its unit's row carries them; a cluster's connections appear once, on the cluster unit's row, the grain they are sampled at. A metric a member's series does not hold is unavailable on its row, never dropped with the owner."
  {:about [vm/model vm/Labelled] :evidence "round" :reads [vm/model vm/Labelled] :kind "guarantee" :source "judged"})

(Claim reconciled-live
  "After bb nido:core:upgrade on this host, for at least one live session the current memory bb nido:machine:show prints for one of its service scopes agrees within 10% with the Memory line systemctl --user status prints for that unit, read within 15 s of it; the implementation record quotes both readings and names every figure the data gathered so far could not support, and why."
  {:about [cmd/show-cmd] :evidence "round" :owner cmd/show-cmd :reads [cmd/show-cmd] :kind "guarantee" :source "judged"})

(Claim read-span-one-pass
  "read-span reads each segment of one tier overlapping a window once, for every series together, and answers each series' points or bucket aggregates keyed by unit, metric and label, with the tier it read; like every store read it names no owner."
  {:about [store/read-span store/metrology-store] :evidence "round" :reads [store/read-span store/metrology-store] :kind "guarantee" :source "judged"})

(Claim increase-handles-resets
  "increase is a counter's growth over a series of points or buckets: the sum of each step's rise, a fall read as a reset from 0 as rates reads it, partial where any point is; window-stats also answers the mean, exact over bucket sums and counts."
  {:about [series/increase series/window-stats] :evidence "round" :reads [series/increase series/window-stats] :kind "guarantee" :source "judged"})
