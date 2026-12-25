(ns canvas.claims.test-home
  "The claims the test-home design commits nido to: a `bb nido:test` run sees a nido home made
   for it, never the machine's, so no test can reach a live session's pids, ports or registry.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-test :refer [nido-test run home-refusal]]
            [canvas.platform.core :refer [platform-core nido-home nido-root]]))

(Claim suite-runs-in-own-home
  "Every `bb nido:test` that runs nido's own suite runs its tests only in child processes — its bb shards and its JVM suite — and each child's NIDO_MACHINE is a machine directory made for that child under /tmp, or under the directory NIDO_TEST_MACHINE_ROOT names, which a test that runs the runner sets, whose clutches.edn registers one clutch, and whose NIDO_HOME is that clutch's home, <machine directory>/homes/<name>, short enough under /tmp that a Unix socket bound in a temp directory nested inside it stays under the platform's path cap — under a directory named instead, its length is for whoever names it to keep short — and whose CODEX_HOME and temp directory (TMPDIR and java.io.tmpdir) lie inside it, and whose fukan extraction store (FUKAN_CACHE_DIR) is the suite's own, kept apart from the host's so no test's tree evicts what a reading of the project remembered, so every nido-home read, every legacy-registry read and every temp home a test makes for itself resolves inside that child's home, as does each process the child starts that inherits its environment; no two children share a home or a port band, each home and machine directory is removed once every child has exited, and the parent exits 0 only when every child exited 0, otherwise with the largest positive code among them, or 1 where none exited with one — and 2 when the report it was asked to write cannot be written, so a run whose report is missing never reads green. A run of another command — `bb nido:test -- <command>`, or a project's declared suite — is only queued through the machine's test slot and runs as the caller's environment gives it, in no home of its own."
  {:evidence "test" :owner nido-test :reads [run nido-test] :kind "guarantee" :source "judged"})

(Claim foreign-home-refused
  "The test process — a bb shard, or the JVM suite through deps.edn's :core-test entry point — runs no test unless its home is the one NIDO_TEST_HOME names, carries the marker the run wrote into it, and is not ~/.nido; otherwise it exits 2 with a message naming why, before any test namespace loads."
  {:evidence "test" :owner nido-test :reads [run home-refusal] :kind "guarantee" :source "judged"})

(Claim test-home-holds-only-fixtures
  "A test home starts holding only the run's marker and a registry of the fixture projects brian and nido, each with its checkout directory inside the home; nothing in it names a real checkout, session, pid or port."
  {:evidence "test" :owner nido-test :reads [run nido-test] :kind "guarantee" :source "judged"})

(Claim two-redirect-seams
  "Redefining nido-root moves no session runtime state: the per-instance state directory and the canonical registry are built from nido-home, the legacy registries from $CODEX_HOME, and locks from locks-dir, which asks platform-clutch for the home as nido-home does, so a test redirecting only nido-root reads and acts on the sessions of the home its environment names — under `bb nido:test`, the run's own test home. nido-root's docstring and canvas Operation say so, and no longer say that this keeps a redirected test looking at real session state."
  {:evidence "round" :owner platform-core :reads [nido-root nido-home] :kind "guarantee" :source "judged"})

(Claim stop-trace-named
  "The landing commit's brief names the test and code path that stopped blob-hash-dedup's REPL: nido.coordinator.e2e-test/manual-trigger-end-to-end → boot.core/tick! → maybe-adopt! → work/adopt-orphans! → (on rwqolrys) lane.scratch/settle-runtimes! → lifecycle/restart! → lifecycle/down! → engine/stop-session!."
  {:evidence "round" :owner nido-test :reads [run nido-test] :kind "guarantee" :source "judged"})
