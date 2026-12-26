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
  (Operation loaded-root
    "The real directory this namespace was loaded from, read as it loads — in a process that runs a
     release, that release's copy, wherever the link it was started by points since. What a reading
     of the code a process runs takes."
    {:signature [:=> [:catn] :string]})
  (Operation nido-source-dir
    "The nido checkout: loaded-root. What the verbs, hooks and skills a process hands an agent take."
    {:signature [:=> [:catn] :string]
     :delegates [loaded-root]})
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
  (Operation keyed-id
    "`<project>--<key>`, with `/` written `~` so the id is one path segment, and a `%` or `~`
     already in the key escaped first so distinct keys keep distinct ids — the one spelling of a
     key-derived id: a runtime's instance id, and a session's own key."
    {:signature [:=> [:catn [:project-name [:or :string :keyword]] [:key :string]] :string]})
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
