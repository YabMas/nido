(ns canvas.claims.test-queue
  "The claims the test-queue design (ws-20261204-ae93ed) commits nido to: every full test suite on
   a machine runs holding one machine-wide test slot, first come first served, apart from the
   memory admission gate; `bb nido:test` is the verb every suite starts through, and `bb nido:land`
   holds the slot from its fetch until its push is answered.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.admission :as admission]
            [canvas.platform.project :as project]
            [canvas.platform.test-slot :as test-slot]))


(Claim one-test-slot
  "At most `capacity` starts hold the test slot at once — capacity one declared constant, 1 — across every nido home and clutch on the machine: each start is a record under one directory (/tmp/nido-test-slot unless NIDO_TEST_SLOT_ROOT names another), and every admission is decided under that directory's one gate lock."
  {:about [test-slot/platform-test-slot] :evidence "round"})

(Claim queue-demonstrated
  "The change lands with tests, each run against a slot directory of its own and never the machine's, showing two full runs started together run one after the other — the second admitted only once the first released — and a holder killed mid-run with SIGKILL, so that no cleanup of its own runs, freeing the slot and the next waiter being admitted."
  {:about [test-slot/platform-test-slot] :evidence "round"})

(Claim slot-apart-from-admission
  "platform-test-slot and platform-admission share no record, directory, lock, environment variable or code path, and neither requires the other: a suite waiting for the slot appears in neither admission's leases nor its waiters, and no admission start waits on the slot."
  {:about [test-slot/platform-test-slot admission/platform-admission] :evidence "round"})

(Claim slot-ends-with-its-process
  "A hold or a wait lasts exactly as long as its process holds the OS file lock on its record: any reader that can take that lock removes the record, so a holder killed mid-run — SIGKILL included — frees the slot for the next waiter with no timeout, sweep or cleanup step."
  {:about [test-slot/platform-test-slot] :evidence "round"})

(Claim slot-fifo
  "Waiters are admitted strictly in arrival order: a waiter is admitted only when no earlier-arrived live waiter remains and fewer than capacity hold; no priority, kind, project or nesting reorders the line."
  {:about [test-slot/platform-test-slot] :evidence "round"})

(Claim slot-reentrant-for-holder
  "with-slot runs its function at once, without a record of its own, when the environment's NIDO_TEST_SLOT_LEASE names a live holding record in the same slot directory; hold-env is the one place that variable is set, and a name that is not a live hold there is ignored, the start queueing like any other."
  {:about [test-slot/with-slot test-slot/hold-env] :evidence "round"})

(Claim waiter-says-whom
  "A waiting start prints, when it first waits, whenever whom it waits behind changes, and at least once a minute until admitted, the holder's workstream, worktree, command and since, its own place in line and how long it has waited; it never waits silently, and it sets no bound of its own on the wait."
  {:about [test-slot/with-slot test-slot/SlotHold] :evidence "round"})

(Claim test-command-declared
  "A project's :test-command is read only through platform-project's test-command, which answers an argv vector, {:project-command <ref>}, nil when the entry declares none, and any other value as {:error :undeclared-test-command :value v}."
  {:about [project/test-command project/TestCommand] :evidence "round"})
