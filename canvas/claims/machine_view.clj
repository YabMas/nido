(ns canvas.claims.machine-view
  "The claims the machine-view design (ws-20261201-5560c0) commits nido to: one machine read model,
   joining Metrology's unit-named series to nido's work, read by the Machine page and by
   bb nido:machine:show alike; every figure measured, partial or unavailable with why.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.machine :as vm]
            [canvas.metrology.store :as store]
            [canvas.metrology.series :as series]
            [canvas.ui.surface :as surface]
            [canvas.tasks.nido-machine-cmd :as cmd]
            [canvas.session.fleet :as fleet]))

(Claim one-model-two-readers
  "The dashboard's Machine page renders the MachineModel that view-machine's model returns for what gather read, and computes no Figure of its own: beside the model's figures it says only counts of what the model holds."
  {:evidence "round" :owner surface/ui-views :reads [surface/machine-page surface/ui-views] :kind "guarantee" :source "judged"})

(Claim one-model-two-readers-task
  "bb nido:machine:show renders the MachineModel that view-machine's model returns for what gather read, computes no Figure of its own — beside the model's figures it says only counts of what the model holds: a trend's spikes and how many of them it leaves out, the units its owners list and how many of those it shows — and prints every section the Machine page shows."
  {:evidence "round" :owner cmd/nido-machine-cmd :reads [cmd/show-cmd cmd/nido-machine-cmd] :kind "guarantee" :source "judged"})

(Claim machine-reads-and-derives
  "view-machine writes nothing. gather reads the Metrology store only through read-span and events, and nido's records only through Record; the fleet's snapshot rows, which View may not read, and the admission gate's status are handed to it. model is a pure function of what gather read."
  {:evidence "round" :owner vm/view-machine :reads [vm/view-machine vm/gather vm/model] :kind "guarantee" :source "judged"})

(Claim owner-from-the-name
  "owner-of answers a unit's owner from the Enclosure the core records under the unit's name: the Job, with its JobType as its lane, or the Session, each with the owner chain the core recorded; or the clutch's operator, named by its clutch alone. Nothing is decoded from a unit's name. A unit no recorded Enclosure is, or whose Enclosures could not be read, is :unattributed, saying why."
  {:evidence "round" :owner vm/owner-of :reads [vm/owner-of] :kind "guarantee" :source "judged"})

(Claim owner-from-the-name-unattributed-counted
  "A unit owner-of answers :unattributed is counted with its figures in the model's unattributed total, never dropped. The slices that hold every Enclosure of a class are no units of work and are counted nowhere: their figures are their Enclosures' again."
  {:evidence "round" :owner vm/view-machine :reads [vm/owner-of vm/view-machine] :kind "guarantee" :source "judged"})

(Claim figures-say-what-they-lack
  "Every figure in a MachineModel — what the model gives as a unit's, a group's or the host's memory, CPU, I/O, space, pressure, load, wait or cost — is a Figure: a number where its source measured it whole; a number marked partial, with why, where its source missed part — unit I/O whose points are partial, a lifetime figure whose series ends long before its unit vanished, a cost whose span the store covered only in part; or unavailable, with why and no number, where no source exists. No missing source is written as 0. The model's other numbers are not figures, and none stands for a missing source: times; the values a trend plots and a spike carries, each read or derived from points its series holds; counts of what the model holds — the units in a group, the live run and agent scopes at a fast pass the store recorded; and the gate's status as the gate answered it, naming each reading it could not take."
  {:evidence "round" :owner vm/view-machine :reads [vm/Figure vm/model] :kind "guarantee" :source "judged"})

(Claim lifetime-from-final-counters
  "A unit's lifetime CPU-seconds, peak memory and I/O bytes are the newest values its cpu-usec, memory.peak and I/O series hold in gather's history, because a scope's counters count from its creation. Each is partial, saying why, where the newest point or bucket holding that series ends — a point at its time, a bucket at its start plus its width — more than two fast intervals before the unit's vanished event, and lifetime I/O is partial, saying why, where its newest reading was itself recorded as partial — read from the unit's live members alone — and is a plain number where it was not; a unit never sampled has no figures."
  {:evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim window-figures-by-increase
  "A figure model gives over a window — a unit's CPU-seconds or I/O bytes — is metrology-series' increase over that unit's counter in the window, gathered from raw points for the 1h window and from 1-hour buckets for the 24h and 7d windows, naming the tier it read; a figure over the 24h or 7d window is partial where the window ends after its newest hour bucket does, saying the rest is not yet aggregated."
  {:evidence "round" :owner vm/view-machine :reads [vm/gather vm/model] :kind "guarantee" :source "judged"})

(Claim rollups-by-owner
  "A workstream's figures sum the units whose owner chain, as owner-of answers it, names that workstream; a rollup's peak memory is its largest unit's peak, labelled so, never a sum of peaks. Every owner carries a Lane, and figures roll up per lane and per the workstream's current stage."
  {:evidence "round" :owner vm/view-machine :reads [vm/model vm/owner-of vm/Lane] :kind "guarantee" :source "judged"})

(Claim landed-change-cost
  "Every :merged ledger entry in the records gather read is listed, named by its pull request or its commit, with a cost over the span from its workstream's previous :merged entry — or, for its first, from the workstream's first ledger entry — to the merge: the increase of each of the workstream's units' CPU and I/O counters in gather's history over that span, the most memory any one of them held in it, and their mean memory. It is read at the grain of the history's tier, so use in the bucket each end of the span falls in is counted whole for that bucket, and the cost says so. The cost is unavailable, saying when the store began, where the span ends before the store's earliest fast pass or the store holds none, and partial, saying when the store began, where the span begins before that pass and ends after it; disk space per change is unavailable, because directories are measured whole and not by owner."
  {:evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim spikes-with-their-events
  "Each host trend — CPU busy fraction, load, PSI some and full, memory available, swap used, disk I/O — marks as spikes the points metrology-series' spikes returns over a trailing window of 20 points, and each spike lists every appeared or vanished event within the spike point's own span — after the previous point up to it, for a raw point; from its start through its width, for a bucket — with the event's owner."
  {:evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim waste-named
  "model's idle-resident list is session-fleet's candidates, each with the current memory of the service scopes of the runtime its row names by instance id, beside the repl RSS the fleet judged it by; its spend on work that failed or was redone is the CPU-seconds the AccountingRows carry of Jobs that ended failed, aborted or cancelled, and of relaunch and stand-in attempts."
  {:evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim saturation-use-and-waits
  "Saturation reads the host by USE — CPU busy fraction from its CPU counters, load per core, PSI some and full as fractions of time — and the work by its concurrency: the live :job Enclosures at each fast pass; and, from the AccountingRows that ended in the window, Jobs' queue wait and the Starved wait within it, per trigger among them. Slot occupancy is unavailable, saying that nido declares no host-wide Job cap."
  {:evidence "round" :owner vm/model :reads [vm/model] :kind "guarantee" :source "judged"})

(Claim machine-page-served
  "The dashboard lists /operations/machine as the Machine page and serves it, its window — 1h, 24h or 7d — chosen by tabs and kept in the URL, showing the model's current host state, its trends with their spikes marked, its top consumers by owner, the cost of each landed change and the idle-resident list; it serves no /operations/host page."
  {:evidence "round" :owner surface/ui-server :reads [surface/page-routes surface/ui-server] :kind "guarantee" :source "judged"})

(Claim model-off-request-path
  "The dashboard computes a window's Machine model at most once per 60 seconds, off the request path, and answers every request for the page or its fragment from the newest model computed, showing when it was computed, whereas the task computes one model per call."
  {:evidence "round" :owner surface/ui-server :reads [surface/ui-server surface/handle-request] :kind "guarantee" :source "judged"})

(Claim history-across-retention
  "Besides the selected window, gather reads every series' history over the store's whole retention, stitched from three tiers — raw points for the last ten minutes, 1-minute buckets for the two hours before, and 1-hour buckets for the rest — choosing the coarser tier where a finer one also holds the span, for what a read costs, and the lifecycle events over the whole retention; lifetime figures, the rollups' totals and landed-change costs are read from that history, whatever window is selected, while a rollup's mean memory is over the selected window."
  {:evidence "round" :owner vm/view-machine :reads [vm/gather vm/MachineInput] :kind "guarantee" :source "judged"})

(Claim unreadable-says-so
  "When nido's records cannot be read, gather answers the store's facts with the records marked unreadable and why, and model then gives each section that needs a record — the workstream and stage rollups and landed-change costs — as unreadable with that reason, while the host section, every unit's figures, the lane rollups and the idle-resident list keep theirs. When the core's AccountingRows cannot be read, the failed-or-redone spend, the trigger waits and the Jobs' sums are the ones that are unreadable or unavailable, with that reason. When the store cannot be read, the model is unreadable, saying why, and holds no figure."
  {:evidence "round" :owner vm/view-machine :reads [vm/gather vm/model vm/MachineInput] :kind "guarantee" :source "judged"})

(Claim host-now-and-window
  "The model's host section gives the newest value of CPU busy fraction, load per core (1, 5 and 15 minute), PSI some for cpu, memory and io and full for memory and io as fractions of time, memory available and total, swap used, free space per mount and disk read and write rates, and metrology-series' window-stats p50, p95 and max of each over the selected window, each partial, saying the rest is not yet aggregated, where the window is read from hour buckets and ends after its newest one; over hour buckets the max of a rate taken over a counter — CPU busy, PSI and disk read and write — is unavailable, saying the per-reading maximum is not retained."
  {:evidence "round" :owner vm/view-machine :reads [vm/model vm/MachineModel] :kind "guarantee" :source "judged"})

(Claim design-check-holds
  "view-machine requires, among nido's namespaces, only Platform, Record and Metrology ones, so with View's declared edge to Metrology bb nido:design:check exits 0 on the landed tree."
  {:evidence "round" :owner vm/view-machine :reads [vm/view-machine] :kind "guarantee" :source "judged"})

(Claim show-names-units
  "bb nido:machine:show prints, for every live session, the unit name of each live Enclosure of its Session the store holds beside its current memory, so a person can read the same container with docker stats. A session with none is printed saying so, and where the sessions could not be read it prints that instead."
  {:evidence "round" :owner cmd/show-cmd :reads [cmd/show-cmd] :kind "guarantee" :source "judged"})

(Claim gather-parses
  "What the model is computed from is parsed before it gets it: gather parses the store's points, buckets and events, nido's records and the fleet's handed rows into MachineInput's shapes, and takes the core's AccountingRows and Enclosures from record-accounting, which parsed them [accounting-answers-only-what-parses]. One that does not parse is left out and listed, with its source and why, in the malformed list beside the facts it came with — what record-accounting listed among them — which the model carries; model reads nothing that did not pass that parse."
  {:evidence "round" :owner vm/view-machine :reads [vm/gather vm/MachineInput vm/WorkFacts] :kind "guarantee" :source "judged"})

(Claim jvms-by-label
  "Each JVM Metrology read is a member of its unit by pid, and the model gives each that still runs — its unit is live and the newest pass that read any JVM of that unit read it — its own row under its unit's owner: its heap used and capacity, GC seconds, threads and metaspace, from its own labelled series. A JVM's memory now and peak, CPU-seconds and I/O are unavailable on its row, with the reason that Metrology samples them per unit, and its unit's row carries them. A metric a member's series does not hold is unavailable on its row, never dropped with the owner."
  {:evidence "round" :owner vm/view-machine :reads [vm/model vm/Labelled] :kind "guarantee" :source "judged"})


(Claim read-span-one-pass
  "read-span reads a window from one tier in one pass that serves every series together, never a pass per series, and answers each series' points or bucket aggregates keyed by unit, metric and label, with the tier it read. Each series' newest point before the window comes from a look-back that likewise serves every series together, and may read the segment the window starts in again; it reads a coarser tier only where it begins before the finer one's oldest segment on disk, since segments leave a tier oldest first and the finer holds all that came after. Like every store read it names no owner."
  {:evidence "round" :owner store/metrology-store :reads [store/read-span store/metrology-store] :kind "guarantee" :source "judged"})

(Claim increase-handles-resets
  "increase is a counter's growth over a series of points or buckets: the sum of each step's rise, a fall read as a reset from 0 as rates reads it, partial where any point is; window-stats also answers the mean, exact over bucket sums and counts."
  {:evidence "round" :owner series/metrology-series :reads [series/increase series/window-stats] :kind "guarantee" :source "judged"})
