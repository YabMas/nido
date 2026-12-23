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
  "At most `capacity` starts hold the test slot at once — capacity one declared constant, 1 — across every nido home and clutch on the machine: each start is a record under one directory (/tmp/nido-test-slot unless NIDO_TEST_SLOT_ROOT names another), and every admission is decided under that directory's one gate lock."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim queue-demonstrated
  "The change lands with tests, each run against a slot directory of its own and never the machine's, showing two held runs started together run one after the other — the second admitted only once the first released — and a holder killed mid-run with SIGKILL, so that no cleanup of its own runs, freeing the slot and the next waiter being admitted."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-apart-from-admission
  "platform-test-slot shares no record, directory, lock, environment variable or code path with platform-admission: a suite waiting for the slot appears in neither admission's leases nor its waiters, and no admission start waits on the slot."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot test-slot/with-slot test-slot/SlotHold] :kind "guarantee" :source "judged"})

(Claim slot-ends-with-its-process
  "A hold or a wait lasts exactly as long as its process holds the OS file lock on its record: any reader that can take that lock removes the record, so a holder killed mid-run — SIGKILL included — frees the slot for the next waiter with no timeout, sweep or cleanup step."
  {:evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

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
  "`bb nido:test` decides what it runs from its arguments and where it stands, in this order: in a suite child, that child's shard; given `--`, the argv after it, holding the slot, with hold-env's environment added to its own, answering its exit code; given :only or :namespaces, that narrowed selection of nido's own suite, without the slot; given :suite :own, nido's own full suite, holding the slot; from a session worktree or session home of any project, nido's own included, that session's project's :test-command for that session, holding the slot, with hold-env's environment handed to it; otherwise, outside every session, nido's own full suite, holding the slot. nido's own suite is the suite of the checkout nido-source-dir answers: the tree the verb was loaded from, or, loaded from a release, the checkout that release was copied from. What it cannot run it refuses, with exit 2 and running nothing: a `--` with no command, a :suite it does not know, a project that declares no :test-command or one test-command answers an error for, and a run that would take the slot where full-run-waits-for-the-design says. Whether a hold is live decides only whether the run waits, never which of these it does."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim full-run-waits-for-the-design
  "A `bb nido:test` started in a session that would take the slot is refused with exit 2, before it queues and running nothing, while the workstream of that session holds a governing design whose standing is not buildable, or has nido's recipe activated and holds no design; the refusal names which, and that a narrowed run is not held. A workstream whose recipe is deactivated, a plain one with no design, and a worktree no workstream owns are not held."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim land-checks-before-slot
  "gate! runs the landing check over a copy of the arc on origin's main before it queues for the slot, so a landing the check refuses neither waits for the slot nor runs a suite; holding the slot it runs the check again, before the suite, only when origin's main is no longer the commit the first was run on, and before its push it asks the workstream's ledger again whether the design stands and a slice may land, and runs the check again when, since it was last read, a review of the change ended or any review recorded, in a fabric ledger the check reads, an objection to anything but a claim or an argument which that check read and nothing it checked rests on, or which neither the tree it read nor main names; a judgement that a finding does not hold dismisses that finding and is no objection."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/nido-land nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim land-holds-slot
  "gate! takes the slot once its landing check has passed and before the fetch its push is built on, prints `land · queued for the test slot …` while it waits, and holds it until origin has answered its push or it refuses, releasing it before the landing is recorded and the services are put onto it; its inner bb nido:test runs with hold-env's environment, so it runs under that hold and never waits on it. No other bb nido:land on the machine pushes main between that fetch and the landing's push."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/nido-land nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim briefing-names-the-verb
  "Every session's briefing, as render-context writes it, carries one line telling its agent to run a full test suite through nido's test verb — `nido test`, or `nido test -- <command>` — so it waits its turn for the machine's test slot."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})
