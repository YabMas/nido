(ns canvas.platform.core
  "Self-spec: `nido.platform.core` — paths under the current clutch's home, and the seam tests
   redirect.

   The home itself is platform-clutch's to resolve; this module builds paths under it."
  (:require [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]
            [canvas.platform.clutch :as clutch]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-core
  "Where nido lives on disk, and the single redirect seam for pointing a test run elsewhere."
  (Operation nido-home
    "The current clutch's home directory, as platform-clutch resolves it."
    {:signature [:=> [:catn] :string]
     :delegates [clutch/current]})
  (Operation mark-source!
    "Record, in a copy of the nido checkout, the checkout it was copied from — the record
     nido-source-dir reads in that copy."
    {:signature [:=> [:catn [:copy-dir :string] [:from-dir :string]] :nil]})
  (Operation loaded-root
    "The real directory this namespace was loaded from, read as it loads — in a process that runs a
     release, that release's copy, wherever the link it was started by points since. What a reading
     of the code a process runs takes."
    {:signature [:=> [:catn] :string]})
  (Operation nido-source-dir
    "The nido checkout: loaded-root, or, when that is a copy mark-source! marked, the checkout it
     records. What the verbs, hooks and skills a process hands an agent take."
    {:signature [:=> [:catn] :string]
     :delegates [loaded-root]})
  (Operation lasting-source-dir
    "The nido tree a process meant to outlive its caller runs from: the release the caller runs,
     else the release the clutch has installed, else the source checkout of the jj workspace nido
     was loaded from, else that tree. Given a tree, it answers as for a caller loaded from it."
    {:signature [:=> [:catn [:dir [:? :string]]] :string]
     :delegates [loaded-root nido-home]}
    (Claim lasting-tree-is-the-callers-release
      "Called in a process that runs a core release, lasting-source-dir answers that release's own directory, never the checkout the release was copied from."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim lasting-tree-is-the-installed-release
      "Called in a process that runs no release, lasting-source-dir answers the release the current clutch has installed, where it has one."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim lasting-tree-is-no-link
      "The installed release's directory lasting-source-dir answers is the one core/current points at, never the core/current link itself."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation nido-root
    "The nido home as the single redirect seam. Deliberately distinct from nido-home: the
     session band addresses nido-home directly and is NOT redirected by it, so a test that
     redefines only this still sees nido-home's sessions — under `bb nido:test`, those of the
     run's own test home."
    {:signature [:=> [:catn] :string]
     :delegates [nido-home]})
  (Operation project-file
    "Path to a per-project definition file under the home's projects/<project>/."
    {:signature [:=> [:catn [:project [:or :string :keyword]] [:filename :string]] :string]
     :delegates [nido-root]})
  (Operation log-step
    "Print one nido status line, synchronised so concurrent futures cannot interleave."
    {:signature [:=> [:catn [:message :string]] :nil]})
  (Operation now-iso
    "The current instant as an ISO-8601 string."
    {:signature [:=> [:catn] :string]})
  (Operation ensure-nido-home!
    "Create the current clutch's home skeleton, returning the home path."
    {:signature [:=> [:catn] :string]
     :delegates [nido-home log-step]}))
