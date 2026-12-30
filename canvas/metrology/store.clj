(ns canvas.metrology.store
  "Self-spec: `nido.metrology.store` — the local, append-only series store."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.metrology.sample :refer [Point]]
            [fukan.common.typing.malli]))

(Module metrology-store
  "Keep points and unit lifecycle events on local disk, at a raw resolution and at coarser tiers.

   HIDES the on-disk layout, the segment files and their rotation, how a tier's buckets are
   aggregated (min, max, sum, count, last, and the first reading with the time of the point it was
   read from, per series — unit, metric and label — marked partial where what it folds is), when an expired segment is removed, and which clutch's store on a machine keeps the agent conversations' series. Nothing is rewritten: a point is appended once, and a tier bucket is appended once it
   closes — never while a pass that began in it is still being read.

   Outside, the collector reads each pass through holding-open and then calls downsample!, and
   asks agents-clutch? whether to run the :agents pass and keeps what each :agents pass could not
   read with keep-agents-unread!; the show task reads read-window and latest; the throughput
   reading reads events and read-series; the machine read model reads read-span, events and
   tiers — each tier's bucket width and retention; the spend read model reads read-span and
   agents-unread from the store agent-store-root names. units has no caller outside it, and
   append! is holding-open's internal step."
  (Operation append!
    "Append one pass: its kind, its time, what it covered and the points it read. Unit lifecycle
     events are derived here, from :fast passes alone — what a :fast pass covered compared with
     the newest :fast pass the store holds."
    {:signature [:=> [:catn [:root :string]
                      [:pass [:map [:kind [:enum :fast :jvm :dirs :agents]] [:at :int]
                              [:covered [:set :string]] [:points [:vector Point]]]]]
                 :any]})
  (Operation holding-open
    "Read one pass and append what it answers, the minute it began in held open meanwhile: no
     downsample closes a bucket its points can still land in. A pass still being read past the
     hold's deadline loses the hold, appends nothing and is answered failed."
    {:signature [:=> [:catn [:root :string] [:at :int] [:read-pass fn?]] :map]
     :delegates [append!]})
  (Operation downsample!
    "Append every tier bucket that has closed since the last run — its minute two minutes past and
     no pass that began in it still being read within the hold's deadline — and remove expired
     segments, each only once the next tier has aggregated it."
    {:signature [:=> [:catn [:root :string] [:now :int]] :any]})
  (Operation left-by-a-move
    "The files of the store a move to another machine leaves behind: every segment finer than an
     hour whose buckets the next tier already holds, and the records of :fast passes but the
     newest's. The hour tier, the lifecycle events and what no coarser tier holds yet go with it."
    {:signature [:=> [:catn [:root :string]] [:vector :string]]})
  (Operation read-window
    "One series — a unit's metric with a label, or none — over a window, from the finest tier that
     holds its beginning, by what is on disk and not by retention alone, saying which."
    {:signature [:=> [:catn [:root :string] [:unit :string] [:metric :keyword] [:from :int] [:to :int]
                      [:label [:? [:maybe :string]]]] :map]})
  (Operation read-series
    "Every series of a set of metrics over a window, whatever its unit and label, read in one pass
     of the finest tier that holds its beginning, saying which."
    {:signature [:=> [:catn [:root :string] [:metrics [:set :keyword]] [:from :int] [:to :int]] :map]})
  (Operation read-span
    "Every series over a window from one tier — the finest that holds its beginning, unless a coarser
     one is asked for — each segment of it read once for all series: the points or bucket
     aggregates of each series keyed by unit, metric and label, saying which tier — and, for each
     series it holds a point of before the window, its last point or bucket before it, from
     whichever tier still holds it."
    {:signature [:=> [:catn [:root :string] [:from :int] [:to :int]
                      [:opts [:? [:maybe [:map [:tier {:optional true} [:enum :raw :1m :1h]]]]]]]
                 [:map [:tier [:enum :raw :1m :1h]] [:series :map] [:before :map]]]})
  (Operation agents-clutch?
    "Whether the clutch a process acts for is the one that reads the machine's agent
     conversations: the first its machine's clutch registry lists, or the legacy home where there
     is no registry. The conversation logs are the machine's, so exactly one store holds them."
    {:signature [:=> [:catn [:clutches [:sequential :map]] [:current [:tuple :keyword :any]]] :boolean]})
  (Operation agent-store-root
    "The root of the store that holds the agent conversations' series, whichever clutch asks."
    {:signature [:function [:=> [:catn] :string]
                 [:=> [:catn [:clutches [:sequential :map]] [:home :string]] :string]]})
  (Operation keep-agents-unread!
    "Keep what the :agents passes could not read, whole or not at all: the log files whose read had
     failed as of the newest pass, and, while the passes fail outright, since when and why."
    {:signature [:=> [:catn [:root :string] [:record [:map [:paths [:set :string]] [:failed {:optional true} [:maybe [:map [:at :int] [:why :string]]]]]]] :any]})
  (Operation agents-unread
    "What the :agents passes could not read, or nil where no such record is kept; a record that
     does not read throws, never reads as none."
    {:signature [:=> [:catn [:root :string]] [:maybe [:map [:paths [:set :string]] [:failed {:optional true} [:maybe [:map [:at :int] [:why :string]]]]]]]})
  (Operation events
    "Unit lifecycle events in a window: each unit's appearance and vanishing."
    {:signature [:=> [:catn [:root :string] [:from :int] [:to :int]] [:vector :map]]})
  (Operation units
    "The units the store holds points of in a window."
    {:signature [:=> [:catn [:root :string] [:from :int] [:to :int]] [:vector :string]]})
  (Operation newest-values
    "Each unit's newest raw value of an unlabelled metric within a window before now, as
     {unit v}; a unit with no point in the window is not in it."
    {:signature [:=> [:catn [:root :string] [:metric :keyword] [:now :int] [:window-ms :int]]
                 [:map-of :string number?]]})
  (Operation latest
    "The newest value the store retains of each series — by unit, metric and label — from
     whichever tier still holds it, saying which: every unit any tier retains, whatever pass kind
     wrote it."
    {:signature [:=> [:catn [:root :string] [:now :int]]
                 [:map-of :string [:map-of :keyword [:map-of [:maybe :string] :map]]]]}))
