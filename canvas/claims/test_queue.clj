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
            [canvas.platform.test-slot :as test-slot]
            [canvas.session.briefing :as briefing]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-test :as nido-test]))


(Claim one-test-slot
  "At most `capacity` starts hold the test slot at once — capacity one declared constant, 1 — across every nido home and clutch on the machine: each start is a record under one directory (/tmp/nido-test-slot unless NIDO_TEST_SLOT_ROOT names another), and every admission is decided under that directory's one gate lock."
  {:about [test-slot/platform-test-slot] :evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim queue-demonstrated
  "The change lands with tests, each run against a slot directory of its own and never the machine's, showing two held runs started together run one after the other — the second admitted only once the first released — and a holder killed mid-run with SIGKILL, so that no cleanup of its own runs, freeing the slot and the next waiter being admitted."
  {:about [test-slot/platform-test-slot] :evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-apart-from-admission
  "platform-test-slot and platform-admission share no record, directory, lock, environment variable or code path, and neither requires the other: a suite waiting for the slot appears in neither admission's leases nor its waiters, and no admission start waits on the slot."
  {:about [test-slot/platform-test-slot admission/platform-admission] :evidence "round" :reads [test-slot/platform-test-slot admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim slot-ends-with-its-process
  "A hold or a wait lasts exactly as long as its process holds the OS file lock on its record: any reader that can take that lock removes the record, so a holder killed mid-run — SIGKILL included — frees the slot for the next waiter with no timeout, sweep or cleanup step."
  {:about [test-slot/platform-test-slot] :evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-fifo
  "Waiters are admitted strictly in arrival order: a waiter is admitted only when no earlier-arrived live waiter remains and fewer than capacity hold; no priority, kind, project or nesting reorders the line."
  {:about [test-slot/platform-test-slot] :evidence "round" :owner test-slot/platform-test-slot :reads [test-slot/platform-test-slot] :kind "guarantee" :source "judged"})

(Claim slot-reentrant-for-holder
  "with-slot runs its function at once, without a record of its own, when the environment's NIDO_TEST_SLOT_LEASE names a live holding record in the same slot directory; hold-env is the one place that variable is set, and a name that is not a live hold there is ignored, the start queueing like any other."
  {:about [test-slot/with-slot test-slot/hold-env] :evidence "round" :reads [test-slot/with-slot test-slot/hold-env] :kind "guarantee" :source "judged"})

(Claim waiter-says-whom
  "A waiting start prints, when it first waits, whenever whom it waits behind changes, and at least once a minute until admitted, the holder's workstream, worktree, command and since, its own place in line and how long it has waited; it never waits silently, and it sets no bound of its own on the wait."
  {:about [test-slot/with-slot test-slot/SlotHold] :evidence "round" :reads [test-slot/with-slot test-slot/SlotHold] :kind "guarantee" :source "judged"})

(Claim test-command-declared
  "A project's :test-command is read only through platform-project's test-command, which answers an argv vector, {:project-command <ref>}, nil when the entry declares none, and any other value as {:error :undeclared-test-command :value v}."
  {:about [project/test-command project/TestCommand] :evidence "round" :reads [project/test-command project/TestCommand] :kind "guarantee" :source "judged"})

(Claim full-run-sized-for-machine
  "Unless :shards says otherwise, a full nido suite run, which holds the slot, splits its bb suite across processors − 1 shards (one processor left to the JVM suite), and a narrowed run, which does not, across min(10, processors − 2); neither ever more shards than namespaces nor fewer than one."
  {:about [nido-test/run] :evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim suite-children-isolated-from-slot
  "Every child a nido suite run starts runs in the whole environment isolated-env answers for it — the environment it would otherwise start with, less NIDO_TEST_SLOT_LEASE and with NIDO_TEST_SLOT_ROOT naming a slot directory inside its own machine directory — so nothing a test runs — a suite, a hold, a wait — reaches the machine's slot or the run's own hold."
  {:about [nido-test/nido-test test-slot/isolated-env] :evidence "round" :reads [nido-test/nido-test test-slot/isolated-env] :kind "guarantee" :source "judged"})

(Claim test-gate-env-unchanged
  "This change leaves test-gate-env — the admission gate directory and declared reading the runner gives each suite child — as it is; the slot reaches each child through isolated-env beside it, never through test-gate-env."
  {:about [nido-test/run] :evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim test-verb-dispatch
  "`bb nido:test` does exactly one of six things, in order: in a suite child, run its shard; given `--`, run the argv after it holding the slot, with hold-env's environment added to its own, and exit with its exit code; given :only or :namespaces, run that narrowed selection of nido's own suite of the loaded tree without the slot; given :suite :own, run nido's own full suite of the loaded tree holding the slot; run from a session worktree or session home of any project, nido's own included, run that session's project's :test-command for that session holding the slot, with hold-env's environment added to its own — an argv as a process in the session's worktree, a project-command by run-command-in-session! for that session, with its declared :checkout and with hold-env's environment handed to it to add — refusing by name, with exit 2 and running nothing, when the project declares none or test-command answers an error; otherwise, outside every session, run nido's own full suite of the loaded tree holding the slot. Whether a hold is live decides only whether the run waits, never which of these it does."
  {:about [nido-test/nido-test nido-test/run] :evidence "round" :reads [nido-test/nido-test nido-test/run] :kind "guarantee" :source "judged"})

(Claim land-holds-slot
  "gate! takes the slot after its mothership check and before it fetches, prints `land · queued for the test slot …` while it waits, and holds it until origin has answered its push or it refuses, releasing it before the landing is recorded and the services are put onto it; its inner bb nido:test runs with hold-env's environment, so it runs under that hold and never waits on it. No other bb nido:land on the machine pushes main between a landing's fetch and its push."
  {:about [nido-land/nido-land nido-land/gate!] :evidence "round" :reads [nido-land/nido-land nido-land/gate!] :kind "guarantee" :source "judged"})

(Claim local-ci-through-test-verb
  "The /local-ci skill, which lives in nido's tree at .claude/skills/local-ci/SKILL.md, starts brian's full CI from the session home with `nido test` instead of `bb nido:run … ci`, so the slot is held for the whole Docker CI run; brian's registry entry declares :test-command {:project-command :ci}, its existing :ci project-command; the skill edit lands with this change through `bb nido:land`; and the change edits nothing in brian's main checkout."
  {:about [nido-test/nido-test project/test-command] :evidence "round" :reads [nido-test/nido-test project/test-command] :kind "guarantee" :source "judged"})

(Claim briefing-names-the-verb
  "Every session's briefing, as render-context writes it, carries one line telling its agent to run a full test suite through nido's test verb — `nido test`, or `nido test -- <command>` — so it waits its turn for the machine's test slot."
  {:about [briefing/session-launcher] :evidence "round" :owner briefing/session-launcher :reads [briefing/session-launcher] :kind "guarantee" :source "judged"})

(Claim machinery-declared-and-landed
  "canvas/ declares platform-test-slot under canvas/platform/, in the Platform band its nido.platform. prefix claims, and declares nido-test's and nido-land's dependencies on it as their operations' delegates; `bb nido:design:check` passes over the change; and the change reaches main through `bb nido:land`."
  {:about [test-slot/platform-test-slot nido-test/run nido-land/gate!] :evidence "round" :reads [test-slot/platform-test-slot nido-test/run nido-land/gate!] :kind "guarantee" :source "judged"})
