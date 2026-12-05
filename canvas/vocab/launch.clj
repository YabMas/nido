(ns canvas.vocab.launch
  "nido's own grammar for the factory design's (ws-20261205-0d3cbd) one rule about processes: only
   a declared SPAWN SEAM starts an operating-system process. Everything else that needs one has it
   started by the seam — a Job's Attempt, an owned process in an Enclosure, or a bounded call.

   The law reads fukan's extracted effects: a function that performs `:spawn` — a babashka.process
   call, clojure.java.shell, a ProcessBuilder or Runtime.exec — in any namespace a seam does not
   name exactly is an offender. It bites only because fukan's effect classifier attributes
   `:spawn` to those four kinds of call — the factory design's spawn-classified claim, landed with
   it."
  (:require [fukan.canvas.core.structure :refer [defstructure]]
            [fukan.common.vocab.code.region :refer [NsPrefix]]))

(defstructure SpawnSeam
  "The namespaces allowed to start an operating-system process, each by its exact name: a seam
   naming `nido.platform.launch` admits that namespace alone, never one whose name merely begins
   with it. (Each name is carried as an NsPrefix value node, fukan's string leaf for a namespace
   name; the law compares it for equality, not as a prefix.)"
  {:names [:+ NsPrefix]}
  (law "only a spawn seam's namespaces start an operating-system process"
    {:scope :global
     :key :launch/spawn-outside-seam
     :offenders [?ns ?fn]
     :where [(is ?f :fukan.common.extraction.clojure.operation/Fn)
             (performs ?f ?e) [?e :val/name "spawn"]
             (is ?nse :fukan.common.extraction.clojure.module/Ns) (contains ?nse ?f)
             (named ?nse ?ns) (named ?f ?fn)
             (not-join [?nse]
               (is ?nse :fukan.common.extraction.clojure.module/Ns) (named ?nse ?n)
               (is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px)
               [?px :val/value ?n])]}))
