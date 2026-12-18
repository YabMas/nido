(ns canvas.vocab.launch
  "nido's own grammar for the factory design's (ws-20261205-0d3cbd) one rule about processes: only
   a declared SPAWN SEAM starts an operating-system process. Everything else that needs one has it
   started by the seam — a Job's Attempt, an owned process in an Enclosure, or a bounded call.

   The laws read fukan's extracted effects: a function that performs `:spawn` — a babashka.process
   call, clojure.java.shell, a ProcessBuilder or Runtime.exec — in any namespace a seam does not
   name exactly is an offender. It bites only because fukan's effect classifier attributes
   `:spawn` to those four kinds of call — the factory design's spawn-classified claim, landed with
   it.

   Inside a seam, every public function that reaches the spawn — itself, or through the seam's
   private functions — is an ENTRY, and the seam declares each entry a launcher or a tool call. A
   function outside the seam reaches the spawn only through an entry, since spawning anywhere else
   is refused, so the entry it calls is what classifies it; a new entry the seam declares neither
   fails the check until it is declared."
  (:require [fukan.canvas.core.structure :refer [defstructure defrelation]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.region :refer [NsPrefix]]))

(defrelation :spawn-seam-fn
  "Function ?f is in namespace ?nse, which a SpawnSeam names exactly."
  [?f ?nse]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?n]
   (is ?nse :fukan.common.extraction.clojure.module/Ns) (named ?nse ?n)
   (contains ?nse ?f) (is ?f :fukan.common.extraction.clojure.operation/Fn)])

;; The step leads with the recursive call: the spawning functions are few, and walking the seam's
;; calls backward from them touches only their callers. It steps only through the seam's interior:
;; a function that reaches the spawn by calling a public one reaches it through that entry, which
;; is what classifies it, as it classifies a caller outside the seam.
(defrelation :spawn-seam-reaches
  "Function ?f, in a spawn seam, starts an operating-system process itself, or calls — at any
   depth, through private functions of its own namespace — one that does."
  [?f]
  [(spawn-seam-fn ?f ?_nse) (performs ?f ?e) [?e :val/name "spawn"]]
  [(spawn-seam-reaches ?g) [?g :val/private true] (calls ?f ?g)
   (spawn-seam-fn ?g ?nse) (spawn-seam-fn ?f ?nse)])

(defrelation :spawn-entry-declared
  "Function ?f realizes an Operation a spawn seam declares a launcher or a tool call."
  [?f]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (launchers ?s ?op) (corresponds ?op ?f)]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (tool-calls ?s ?op) (corresponds ?op ?f)])

(defrelation :spawn-entry-undeclared
  "Function ?f is a spawn seam's entry — not private, and reaching the spawn — that its seam
   declares neither a launcher nor a tool call. Not private, rather than fukan's `public`: a public
   function marked `^:export` or `^:test-support` is outside `public` and still callable from
   anywhere, so it is an entry too."
  [?f]
  [(spawn-seam-reaches ?f) (not [?f :val/private true]) (not (spawn-entry-declared ?f))])

(defstructure SpawnSeam
  "The namespaces allowed to start an operating-system process, each by its exact name: a seam
   naming `nido.platform.launch` admits that namespace alone, never one whose name merely begins
   with it. (Each name is carried as an NsPrefix value node, fukan's string leaf for a namespace
   name; the law compares it for equality, not as a prefix.)

   Its entries, each declared once: `:launchers`, the Operations that start a process something
   other than its caller's deadline ends — a Job's Attempt, a session's service, an owned or
   tethered process, a hand-off that replaces the caller — and `:tool-calls`, the Operations that
   run a short command to its end or its deadline, inside the caller's Enclosure."
  {:names      [:+ NsPrefix]
   :launchers  [:* Operation]
   :tool-calls [:* Operation]}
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
               [?px :val/value ?n])]})
  (law "every entry of a spawn seam is declared a launcher or a tool call"
    {:scope :global
     :key :launch/entry-undeclared
     :offenders [?ns ?fn]
     :where [(spawn-entry-undeclared ?f)
             (contains ?nse ?f) (is ?nse :fukan.common.extraction.clojure.module/Ns)
             (named ?nse ?ns) (named ?f ?fn)]})
  (law "no Operation is declared both a launcher and a tool call"
    {:scope :global
     :key :launch/entry-declared-twice
     :offenders [?op]
     :where [(is ?s :canvas.vocab.launch/SpawnSeam) (launchers ?s ?op)
             (is ?t :canvas.vocab.launch/SpawnSeam) (tool-calls ?t ?op)]}))
