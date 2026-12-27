(ns canvas.platform.test-slot
  "Self-spec: `nido.platform.test-slot` — the machine-wide test slot every full test suite on the
   machine runs holding: one at a time, first come first served, whatever project, clutch or
   nido home it runs for.

   In Platform so that every band that runs a suite may reach it, and so that it can stand beside
   the memory admission gate without being part of it. The two answer different questions — the
   gate asks whether a start FITS in memory, the slot asks whether another suite is RUNNING — and
   a suite inside the gate would either block agent starts or wait behind them. They share no
   record, directory, lock or code path."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind SlotHold
  "One start of a suite at the slot: who it is for — the workstream when one is known, the
   worktree it runs in, the command it runs — the process that waits or holds, its arrival, and
   whether it holds the slot or waits for it.

   HIDES nothing — a value."
  [:map {:closed true}
   [:id :string] [:pid :int] [:arrival :int]
   [:workstream [:maybe :string]] [:worktree :string] [:command :string]
   [:state [:enum :waiting :holding]] [:since :int]])

(Module platform-test-slot
  "The one place that decides whether a full test suite may start now. At most `capacity` holders
   at once — one declared constant, 1 — machine-wide; waiters admitted strictly in arrival order;
   a waiter ends with its process, a holder with its process and the Jobs in containers of their
   own started under it, so a killed holder frees the slot without a timeout and never beside the
   suite it started.
   A start whose environment names a live hold of the same slot runs under that hold rather than
   queueing behind it, which is how a landing's inner suite runs inside the landing's hold.

   HIDES how a hold and a waiter describe themselves across processes (a record per start under
   one directory, kept live by an OS file lock its process holds, decided under one more lock),
   the slot's directory and the environment seam that names another (`NIDO_TEST_SLOT_ROOT`), the
   environment variable a holder hands its children (`NIDO_TEST_SLOT_LEASE`), how often a waiter
   reads the line again and says whom it waits behind, and the append-only log of holds kept
   under the machine directory."
  {:child [SlotHold]}
  (Operation with-slot
    "Run `f` holding the slot for a start described by `who` (workstream, worktree, command):
     under the live hold this process's environment names, when it names one, else after waiting
     in arrival order for the slot, saying whom it waits behind as it waits — through `:on-wait`
     when given — and releasing it however `f` ends. `f` is called with the hold. `:may-run?`
     answers whether a Job may still run in the Enclosure of an id; unsaid, each may."
    {:signature [:=> [:catn [:who :map] [:opts :map] [:f fn?]] :any]})
  (Operation own?
    "Whether a hold `with-slot` handed this process is one it took, rather than the one its
     environment names, which the process that started it holds."
    {:signature [:=> [:catn [:hold SlotHold]] :boolean]})
  (Operation hold-env
    "The environment a holder gives a child so that a start the child makes runs under the
     holder's hold instead of waiting behind it."
    {:signature [:=> [:catn [:hold SlotHold]] [:map-of :string :string]]})
  (Operation note-job!
    "Note, where an environment names a hold, that a Job is about to start under it in an
     Enclosure, so the hold stands while that Job may run."
    {:signature [:=> [:catn [:env [:maybe :map]] [:enclosure :string]] :any]})
  (Operation isolated-env
    "`env`, a whole environment, answered whole with a slot of its own in `dir` and no hold named
     in it: what a suite runs each child's environment through, so no test reaches the machine's
     slot or the suite's own hold."
    {:signature [:=> [:catn [:env [:map-of :string :string]] [:dir :string]]
                 [:map-of :string :string]]}))
