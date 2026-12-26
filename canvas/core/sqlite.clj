(ns canvas.core.sqlite
  "Self-spec: `nido.core.sqlite`, which native file of SQLite the core runs on."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-sqlite
  "Which native file of SQLite the core runs on: on Linux x86-64 one nido built itself, which
   forces its log with fdatasync, where nido has one for the version of sqlite-jdbc the core runs;
   anywhere else the packaged one.

   HIDES where nido's file lies, how sqlite-jdbc is told of it, and how a running process is seen
   to have loaded it."
  (Operation own-file
    "nido's file for a version of sqlite-jdbc in a resource folder, or nil where it has none."
    {:signature [:=> [:catn [:resources :string] [:version :string]] :any]})
  (Operation usable-file
    "nido's file for a version, where it is byte for byte the one its build record tells of, or nil."
    {:signature [:=> [:catn [:resources :string] [:version :string]] :any]
     :delegates [own-file]})
  (Operation use-own!
    "Have sqlite-jdbc load nido's file in this process, where there is one for its version and this
     machine. Comes before the process's first connection."
    {:signature [:=> [:catn] :any]
     :delegates [usable-file]})
  (Operation said
    "In words, the SQLite a process running a release loaded, by the lines of its memory map."
    {:signature [:=> [:catn [:dir :string] [:maps [:maybe [:sequential :string]]]] [:maybe :string]]
     :delegates [own-file]})
  (Operation line
    "In words, the SQLite a core running from a release loaded, read off the process itself."
    {:signature [:=> [:catn [:dir :string] [:pid [:maybe :int]]] [:maybe :string]]
     :delegates [said]})
  (Claim own-sqlite-is-of-the-version-it-runs-under
    "The core loads nido's own native file of SQLite only where that file was built from the sources of the very version of sqlite-jdbc the core runs, and a version moved without its file is refused by the tests, naming the script that builds it."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim no-sqlite-file-keeps-the-core-from-starting
    "Where nido has no file for the core's version or machine, or has one that is damaged or does not load, the core starts on the packaged one, whose commits are as durable, and core:status says which of the two the running process loaded and why it is not nido's."
    {:evidence "test" :kind "guarantee" :source "judged"}))
