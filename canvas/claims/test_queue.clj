(ns canvas.claims.test-queue
  "The claims the test-queue design (ws-20261204-ae93ed) commits nido to: every full test suite on
   a machine runs holding one machine-wide test slot, first come first served, apart from the
   memory admission gate; `bb nido:test` is the verb every suite starts through, and `bb nido:land`
   holds the slot from the fetch its push is built on until that push is answered.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.admission :as admission]
            [canvas.platform.project :as project]
            [canvas.platform.test-slot :as test-slot]
            [canvas.session.briefing :as briefing]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-test :as nido-test]))


(Claim one-test-slot
  "At most `capacity` starts hold the test slot at once — capacity one declared constant, 1 — across every nido home and clutch of one machine directory, which every clutch of a machine shares: each start is a record under one directory (test-slot/slot in that machine directory unless NIDO_TEST_SLOT_ROOT names another), and every admission is decided under that directory's one gate lock."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim queue-demonstrated
  "The change lands with tests, each run against a slot directory of its own and never the machine's, showing two held runs started together run one after the other — the second admitted only once the first released — and a holder killed mid-run with SIGKILL, so that no cleanup of its own runs, freeing the slot and the next waiter being admitted."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-apart-from-admission
  "platform-test-slot shares no record, directory, lock, environment variable or code path with platform-admission: the slot writes no start of a waiting suite into admission's leases or its waiters, and no admission start waits on the slot. An allocation the waiting process already runs in stays a lease of admission's, and its process has it stand aside while it waits, so that it owes nothing there of what it has not used [no-hold-and-wait]."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot test-slot/with-slot test-slot/SlotHold] :kind "guarantee" :source "judged"})

(Claim slot-ends-with-its-process
  "A wait lasts exactly as long as its process holds the OS file lock on its record. A hold lasts that long, and past it while a Job started under it in a container of its own may still run: that container holds a process, or what it holds could not be read. A lock that cannot be tested reads as held. Each such Job is noted beside the record before its container is started. Any reader that can take the lock and can say that no such Job may still run removes the record, so a holder killed mid-run — SIGKILL included — frees the slot for the next waiter with no timeout, sweep or cleanup step, at the latest some ten seconds after its last such Job is over. Not covered: a holder killed after it noted a Job and before that Job's container ran, whose start goes on without it."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot test-slot/note-job!] :kind "guarantee" :source "judged"})

(Claim slot-fifo
  "Waiters are admitted strictly in arrival order: a waiter is admitted only when no earlier-arrived live waiter remains and fewer than capacity hold; no priority, kind, project or nesting reorders the line."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-reentrant-for-holder
  "with-slot runs its function at once, without a record of its own, when the environment's NIDO_TEST_SLOT_LEASE names a live holding record in the same slot directory; hold-env is the one place that variable is set, and a name that is not a live hold there is ignored, the start queueing like any other."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/with-slot test-slot/hold-env] :kind "guarantee" :source "judged"})

(Claim waiter-says-whom
  "A waiting start prints, when it first waits, whenever whom it waits behind changes, and at least once a minute until admitted, the holder's workstream, worktree, command and since, its own place in line and how long it has waited; it never waits silently, and it sets no bound of its own on the wait."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/with-slot test-slot/SlotHold] :kind "guarantee" :source "judged"})

(Claim test-command-declared
  "A project's :test-command is read only through platform-project's test-command, which answers an argv vector, {:project-command <ref>}, nil when the entry declares none, and any other value as {:error :undeclared-test-command :value v}."
  {:evidence "round" :owner project/platform-project :reads [project/test-command project/TestCommand] :kind "guarantee" :source "judged"})

(Claim full-run-sized-for-machine
  "Unless :shards says otherwise, a full nido suite run, which holds the slot, takes about half the machine: it splits its bb suite across half of the processors that are left once two are set aside, rounded down, each shard requesting one core and the JVM suite beside them two; a narrowed run, which does not hold the slot, takes the same and at most 10 shards. Neither ever runs more shards than bb namespaces, nor fewer than one while it selects any — a run selecting no bb namespace runs no bb shard. The rest is left to the turns, judges and checks that share the machine."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim suite-children-isolated-from-slot
  "Every child a nido suite run starts runs in the whole environment platform-test-slot's isolated-env answers for it, so nothing a test runs — a suite, a hold, a wait — reaches the machine's slot or the run's own hold."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim suite-children-isolated-from-slot-env-shape
  "isolated-env answers, for a child, the environment it would otherwise start with, less NIDO_TEST_SLOT_LEASE and with NIDO_TEST_SLOT_ROOT naming a slot directory inside its own machine directory."
  {:evidence "round" :owner test-slot/isolated-env :reads [test-slot/isolated-env] :kind "guarantee" :source "judged"})

(Claim test-gate-env-unchanged
  "This change leaves test-gate-env — the admission gate directory and declared reading the runner gives each suite child — as it is; the slot reaches each child through isolated-env beside it, never through test-gate-env."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/run nido-test/nido-test] :kind "guarantee" :source "judged"})

(Claim test-verb-dispatch
  "`bb nido:test` decides what it runs from its arguments and where it stands, in this order: in a suite child, that child's shard; given `--`, the argv after it, holding the slot, with hold-env's environment added to its own, answering its exit code; given :only, :namespaces or :tests, that narrowed selection of nido's own suite, without the slot; given :suite :own, nido's own full suite, holding the slot; from a session worktree or session home of any project, nido's own included, that session's project's :test-command for that session, holding the slot, with hold-env's environment handed to it; otherwise, outside every session, nido's own full suite, holding the slot. nido's own suite is the suite of the tree the verb was loaded from, nido-source-dir, which in a container of a release is the release's own: a checkout's suite is run by the verb of that checkout. What it cannot run it refuses, with exit 2 and running nothing: a `--` with no command, a :suite it does not know, a project that declares no :test-command or one test-command answers an error for, and a run that would take the slot where full-run-waits-for-the-design says. Whether a hold is live decides only whether the run waits, never which of these it does."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-run-waits-for-the-design
  "A `bb nido:test` started in a session that would take the slot is refused with exit 2, before it queues and running nothing, while the workstream of that session holds a governing design whose standing is not buildable, or has nido's recipe activated and holds no design; the refusal names which, and that a narrowed run is not held. A workstream whose recipe is deactivated, a plain one with no design, and a worktree no workstream owns are not held."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim land-checks-before-slot
  "A landing waits for the test slot only once prepare! has answered its change ready."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/prepare! nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim land-holds-slot
  "gate! holds the test slot from before the fetch its push is built on until origin has answered that push or the attempt ends."
  {:evidence "round" :owner nido-land/gate! :reads [nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim land-runs-its-tests-under-its-own-hold
  "Every test run gate! starts runs under the slot gate! holds, never waiting on it."
  {:evidence "round" :owner nido-land/gate! :reads [nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim land-says-it-waits-for-the-slot
  "While gate! waits for the test slot it prints that it is queued and behind whom."
  {:evidence "round" :owner nido-land/gate! :reads [nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim briefing-names-the-verb
  "Every session's briefing, as render-context writes it, carries one line telling its agent to run a full test suite through nido's test verb — `nido test`, or `nido test -- <command>` — so it waits its turn for the machine's test slot."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})
