(ns canvas.tasks.nido-bench
  "Self-spec: `tasks.nido-bench` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module nido-bench
  "Bb task entry points for bench runs."
  (Claim a-census-of-pages-that-did-not-load-fails
    "The census exits non-zero, naming them, when a page it loaded failed or timed out, and when none of the pages it was asked for loaded."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Operation costs
    "Measure the admission cost table. See nido.bench.memory/measure-costs!."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation census
    "bb nido:census [:host h] [:port n] [:loads n] — every page the dashboard there lists, each its
     median browser load (navigation timing, through agent-browser) over at least three loads,
     printed as one overview with its samples. Every load has a deadline and the census a budget
     under ten minutes; a page whose loads missed them is reported with what it has. In nido's
     runtime, whose release carries no browser, it runs as a Job in the census's image, which the
     core builds FROM the release on demand."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation census-job-argv
    "What the census runs as its Job in the census's image: the same verb, against the clutch's
     dashboard by name on the clutch's network and the port it serves inside it, unless the
     arguments name them."
    {:signature [:=> [:catn [:args [:sequential :string]] [:clutch [:maybe :string]]] [:vector :string]]})
  (Operation shared-out
    "The census's arguments with :out made absolute from the caller's directory, refused unless it
     lies on a volume every container of the runtime mounts."
    {:signature [:=> [:catn [:args [:sequential :string]] [:cwd :string]] [:vector :string]]})
  (Operation census*
    "The census over a load function: one row per listed page — samples, median, status — never
     dropping one."
    {:signature [:=> [:catn [:opts :map] [:load! :any]] [:vector :map]]})
  (Operation census-failure
    "Why a census failed, from its rows: the pages that did not load, or that none did; nil where it
     did not."
    {:signature [:=> [:catn [:rows [:sequential :map]]] [:maybe :string]]})
  (Operation median "The median of some numbers, or nil when there are none."
    {:signature [:=> [:catn [:xs [:sequential number?]]] [:maybe number?]]}))
