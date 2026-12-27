(ns canvas.vocab.launch
  "nido's own grammar for the factory design's (ws-20261205-0d3cbd) one rule about processes: only
   a declared SPAWN SEAM starts an operating-system process. Everything else that needs one has it
   started by the seam — a Job's Attempt, an owned process in an Enclosure, or a bounded call.

   The laws read fukan's extracted effects: a function, a method or a namespace's own form — a value,
   a top-level call — that performs `:spawn` — a babashka.process call, clojure.java.shell, a
   ProcessBuilder or Runtime.exec — in any namespace a seam does not name exactly is an offender. It bites only because fukan's effect classifier attributes
   `:spawn` to those four kinds of call — the factory design's spawn-classified claim, landed with
   it.

   Inside a seam, every public function that reaches the spawn — itself, or through the seam's
   private functions — is an ENTRY, and the seam declares each entry a launcher or a tool call. A
   function outside the seam reaches the spawn only through an entry, since spawning anywhere else
   is refused, so the entry it calls is what classifies it; a new entry the seam declares neither
   fails the check until it is declared.

   A function reaches the spawn as much through a value it reads as through a call: one that looks a
   private function up in a table and calls what it finds is an entry like any other. What the seam's
   own forms and methods do no function classifies: a table of the seam's, or a registration it makes
   as it loads, hands the private function itself to whoever reads it, and a method runs for whoever
   calls its multimethod. So neither may start a process itself, nor hold or call a private function
   that reaches the spawn. They use an entry instead, which is declared. The same holds of everything
   outside the seam: a private function is within reach there too, through its var, and whoever calls
   one starts a process past every entry. What a form of another namespace that is no function's
   names there is not extracted, so no law sees it: a test reads the sources for that."
  (:require [fukan.canvas.core.structure :refer [defstructure defrelation]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.region :refer [NsPrefix]]))

(defrelation :spawn-seam-fn
  "Function ?f is in namespace ?nse, which a SpawnSeam names exactly."
  [?f ?nse]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?n] (is ?px NsPrefix)
   (is ?nse :fukan.common.extraction.clojure.module/Ns) (named ?nse ?n)
   (contains ?nse ?f) (is ?f :fukan.common.extraction.clojure.operation/Fn)])

;; Each step leads with the recursive call: the spawning functions are few, and walking the seam's
;; calls and uses backward from them touches only what reaches them. It steps only through the seam's interior:
;; a function that reaches the spawn by calling a public one reaches it through that entry, which
;; is what classifies it, as it classifies a caller outside the seam.
(defrelation :spawn-seam-reaches
  "Function ?f, in a spawn seam, starts an operating-system process itself, or calls, or reaches
   through a value it reads — at any depth, through private functions of its own namespace — one that
   does."
  [?f]
  [(spawn-seam-fn ?f ?_nse) (performs ?f ?e) [?e :val/name "spawn"]
   (is ?e :fukan.common.vocab.code.effect/Effect)]
  [(spawn-seam-reaches ?g) [?g :val/private true] (is ?g :fukan.common.extraction.clojure.operation/Fn)
   (calls ?f ?g)
   (spawn-seam-fn ?g ?nse) (spawn-seam-fn ?f ?nse)]
  [(spawn-seam-reaches ?g) [?g :val/private true] (is ?g :fukan.common.extraction.clojure.operation/Fn)
   (uses ?f ?g)
   (spawn-seam-fn ?g ?nse) (spawn-seam-fn ?f ?nse)])

;; A method has no `uses`, and needs none: its `calls` hold every function its body names, called or
;; handed on as a value, so `(identity run-call)` in one is an edge to `run-call`. What it reaches
;; through a value of the seam's, the value holds, and that is the namespace's own `uses`.
(defrelation :spawn-held-by-form
  "In the seam's namespace named ?ns a form that is no function's — a value, a registration — or a
   method reaches the spawn through no entry. ?what names the private function the form names, the
   method that starts a process itself or calls such a private function, or the namespace whose own
   form starts one."
  [?ns ?what]
  [(spawn-seam-reaches ?f) [?f :val/private true] (is ?f :fukan.common.extraction.clojure.operation/Fn)
   (spawn-seam-fn ?f ?nse) (uses ?nse ?f)
   (named ?nse ?ns) (named ?f ?what)]
  [(spawn-seam-reaches ?f) [?f :val/private true] (is ?f :fukan.common.extraction.clojure.operation/Fn)
   (spawn-seam-fn ?f ?nse) (calls ?m ?f)
   (is ?m :fukan.common.extraction.clojure.method/Method) (contains ?nse ?m)
   (named ?nse ?ns) (named ?m ?what)]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?ns] (is ?px NsPrefix)
   (is ?m :fukan.common.extraction.clojure.method/Method) (performs ?m ?e) [?e :val/name "spawn"]
   (is ?e :fukan.common.vocab.code.effect/Effect)
   (is ?nse :fukan.common.extraction.clojure.module/Ns) (contains ?nse ?m)
   (named ?nse ?ns) (named ?m ?what)]
  [(is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?ns] (is ?px NsPrefix)
   (is ?nse :fukan.common.extraction.clojure.module/Ns) (performs ?nse ?e) [?e :val/name "spawn"]
   (is ?e :fukan.common.vocab.code.effect/Effect)
   (named ?nse ?ns) (named ?nse ?what)])

(defrelation :spawn-outside-seam
  "In the namespace named ?ns, which no SpawnSeam names, ?what starts an operating-system process: a
   function or a method of it, by its name, or a form of the namespace that is neither's, by the
   namespace's own name."
  [?ns ?what]
  [(is ?nse :fukan.common.extraction.clojure.module/Ns) (contains ?nse ?x)
   (performs ?x ?e) [?e :val/name "spawn"]
   (is ?e :fukan.common.vocab.code.effect/Effect)
   (named ?nse ?ns) (named ?x ?what)
   (not-join [?ns] (is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?ns] (is ?px NsPrefix))]
  [(is ?nse :fukan.common.extraction.clojure.module/Ns)
   (performs ?nse ?e) [?e :val/name "spawn"]
   (is ?e :fukan.common.vocab.code.effect/Effect)
   (named ?nse ?ns) (named ?nse ?what)
   (not-join [?ns] (is ?s :canvas.vocab.launch/SpawnSeam) (names ?s ?px) [?px :val/value ?ns] (is ?px NsPrefix))])

(defrelation :spawn-past-entries
  "In the namespace named ?ns, outside the seam, the function or method named ?what calls, or names in
   its body, a private function of the seam's that reaches the spawn."
  [?ns ?what]
  [(spawn-seam-reaches ?f) [?f :val/private true] (is ?f :fukan.common.extraction.clojure.operation/Fn)
   (spawn-seam-fn ?f ?seam) (calls ?x ?f)
   (is ?nse :fukan.common.extraction.clojure.module/Ns) (contains ?nse ?x) [(not= ?nse ?seam)]
   (named ?nse ?ns) (named ?x ?what)])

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
  [(spawn-seam-reaches ?f) (is ?f :fukan.common.extraction.clojure.operation/Fn)
   (not [?f :val/private true]) (not (spawn-entry-declared ?f))])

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
     :offenders [?ns ?what]
     :where [(spawn-outside-seam ?ns ?what)]})
  (law "every entry of a spawn seam is declared a launcher or a tool call"
    {:scope :global
     :key :launch/entry-undeclared
     :offenders [?ns ?fn]
     :where [(spawn-entry-undeclared ?f)
             (contains ?nse ?f) (is ?nse :fukan.common.extraction.clojure.module/Ns)
             (named ?nse ?ns) (named ?f ?fn)]})
  (law "no form or method of a spawn seam starts an operating-system process but through an entry"
    {:scope :global
     :key :launch/spawn-held-by-form
     :offenders [?ns ?what]
     :where [(spawn-held-by-form ?ns ?what)]})
  (law "no function or method outside a spawn seam calls a private function of its that reaches the spawn"
    {:scope :global
     :key :launch/spawn-past-entries
     :offenders [?ns ?what]
     :where [(spawn-past-entries ?ns ?what)]})
  (law "no Operation is declared both a launcher and a tool call"
    {:scope :global
     :key :launch/entry-declared-twice
     :offenders [?op]
     :where [(is ?s :canvas.vocab.launch/SpawnSeam) (launchers ?s ?op)
             (is ?t :canvas.vocab.launch/SpawnSeam) (tool-calls ?t ?op)]}))
