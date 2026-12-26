(ns canvas.platform.shared-tmp
  "Self-spec: `nido.platform.shared-tmp` — temporary paths a Job is handed."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-shared-tmp
  "The one place that makes a temporary file or directory another process of nido's reads or
   writes. In the runtime every Job is a container whose /tmp is its own, so these are made in the
   clutch's home, on a volume every container mounts; outside it they are the system's.

   HIDES where they are kept, how one process's are told from another's, and the kernel lock that
   says whether their maker lives."
  {}
  (Claim what-a-live-process-or-job-uses-is-never-swept
    "What a process made here is deleted by its maker, or by a sweep only once its maker is gone — as a lock the kernel keeps for the maker's life says, seen twice at least the asked time apart — and no live Job's directory, arguments or environment names it; a sweep that cannot read the live Jobs, or test a maker's lock, deletes nothing of it."
    {:evidence "test" :reads [platform-shared-tmp sweep!] :kind "guarantee" :source "judged"})
  (Operation create-dir!
    "A fresh directory a Job can be handed; the caller deletes it."
    {:signature [:=> [:catn [:prefix :string]] :string]})
  (Operation create-file!
    "A fresh empty file a Job can be handed; the caller deletes it."
    {:signature [:=> [:catn [:prefix :string] [:suffix :string]] :string]})
  (Operation sweep!
    "Delete what makers that are gone left, once seen gone an age ago and named by no live Job; answers how many makers' directories went. Nothing goes where the live Jobs cannot be read."
    {:signature [:=> [:catn [:named [:=> [:cat] [:maybe :string]]] [:min-ms :int] [:now-ms :int]] :int]}))
