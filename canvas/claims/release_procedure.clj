(ns canvas.claims.release-procedure
  "The claims the release-procedure design (ws-20261215-1eb547) commits nido to: a full
   verification of a commit of nido's main, recorded per commit, which the nightly scheduled job
   and a release both read; a release, cut by a person, as a tag on origin naming a green commit;
   and every clutch but the mothership upgrading only onto releases.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.release :as release]
            [canvas.coordinator.control.release :as control-release]
            [canvas.platform.verdict :as verdict]
            [canvas.tasks.nido-core :as nido-core]
            [canvas.tasks.nido-release :as nido-release]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.tasks.nido-verify :as nido-verify]))

;; ── the full suite and its report ────────────────────────────────────────────

(Claim own-suite-runs-everything
  "`bb nido:test :suite :own`, given no option that asks for part of the suite — :skip-fukan, :only, :namespaces and :tests are those — runs every test namespace under test/ and the whole JVM suite under test-jvm/, narrowed by nothing."
  {:evidence "round" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

(Claim report-always-written
  "Every full-suite run of `bb nido:test :report <file>` writes its SuiteReport to that file whenever the file is writable; when the write still fails after its retries, the run says so on stderr and exits 2, so it is red and never passes silently."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/run nido-test/SuiteReport] :kind "guarantee" :source "judged"})

(Claim report-names-every-failure
  "A SuiteReport's :failing holds every deftest any child of the run reported failing or erroring, with its namespace."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/run nido-test/SuiteReport] :kind "guarantee" :source "judged"})

(Claim report-marks-unnamed-failures
  "A SuiteReport marks as an unnamed failure every child that exited non-zero while reporting no failing or erroring test."
  {:evidence "round" :owner nido-test/nido-test :reads [nido-test/run nido-test/SuiteReport] :kind "guarantee" :source "judged"})

(Claim report-marks-a-child-cut-short
  "A SuiteReport marks as an unnamed failure every child that exited before it ran all the test namespaces it was given, whether the run itself finished or was ended early."
  {:evidence "test" :owner nido-test/nido-test :reads [nido-test/run nido-test/SuiteReport] :kind "guarantee" :source "judged"})

(Claim child-cut-short-fails-the-run
  "A run of nido's own suite one of whose children exited before it ran all the test namespaces it was given exits non-zero, whatever that child exited with."
  {:evidence "test" :owner nido-test/run :reads [nido-test/run] :kind "guarantee" :source "judged"})

;; ── the verification ─────────────────────────────────────────────────────────

(Claim verify-only-main
  "bb nido:verify verifies only a commit that is main@origin or an ancestor of it, as the nido project's registered checkout knows origin once it has fetched; any other revision, or one it cannot resolve, is refused with exit 2 and no verdict recorded."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-runs-the-own-suite
  "bb nido:verify runs `bb nido:test :suite :own`, unnarrowed, at the commit it verifies."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-runs-the-design-check
  "bb nido:verify runs `bb nido:design:check` at the commit it verifies."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-green-only-when-both-pass
  "bb nido:verify records a commit green only when both the suite and the design check it ran there exited 0."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-in-a-workspace-of-its-own
  "Every test and check bb nido:verify runs, runs in a jj workspace it made for that run, at the commit under test, in a directory it made — never in a session's worktree, the root checkout or any other directory."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-cleans-its-workspaces
  "A bb nido:verify run that no signal ends tries, a bounded number of times, to clean up every jj workspace it made, forgetting it and removing its directory, before the run ends."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-retries-leftover-workspaces
  "Every bb nido:verify run granted the test slot first tries again to clean up each verification workspace an earlier run left in the checkout it verifies from."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-names-uncleaned-workspaces
  "bb nido:verify names on stderr, with the reason, every workspace and workspace directory whose cleanup it gave up on."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-verdict-ignores-cleanup
  "No failure to clean up a workspace changes the verdict bb nido:verify records."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-records-at-most-one-verdict
  "A bb nido:verify run records at most one Verdict."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-records-a-verdict
  "Every bb nido:verify run that does not refuse records a Verdict for the commit it verifies whenever the verdict store can be written."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-red-when
  "bb nido:verify records a commit red when the suite ran to an exit and exited non-zero, or the design check exited 1."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-undecided-when
  "When the suite did not run to an exit or the design check did not exit 0 or 1, bb nido:verify records the commit undecided unless what it ran found the commit red."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-undecided-says-why
  "An undecided Verdict bb nido:verify records says in :why why the verification could not answer."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-exit-codes
  "bb nido:verify exits 0 when it recorded green, 1 when it recorded red, and 2 when it recorded undecided or refused."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-lists-failing-tests
  "A red verdict's :failing holds every test the suite's report names failing, by namespace and deftest."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-says-when-unnamed
  "A red verdict whose suite exited non-zero with a report naming no failing test says so in :why."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-holds-the-slot
  "bb nido:verify holds the machine's test slot from before it starts the suite until it has recorded its verdict with every bisection."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim verify-runs-under-its-hold
  "Every test run bb nido:verify starts runs under its hold of the test slot, never queueing behind it."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

;; ── bisecting a red verdict ──────────────────────────────────────────────────

(Claim green-base-is-newest-green
  "A red verdict's :green-base is the newest ancestor of its commit holding a green verdict, or nil when none does."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-range
  "bb nido:verify bisects a failing test only over the commits of green-base..commit on the first-parent line, green-base excluded and the red commit included."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-runs-the-namespace
  "Each bisection run of bb nido:verify runs only the failing test's namespace."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-reads-the-report
  "bb nido:verify judges whether a test fails at a bisected commit from the suite report of that commit's run alone."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-finds-a-transition
  "A failing test's :first-failing is a commit of its bisection range at which that test is reported failing — or, for a namespace failing as a whole, that namespace fails — while at the commit before it in the range, or at green-base for the first, it is not."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-says-why-not
  "A failing test of a red verdict for which bb nido:verify found no first failing commit carries :unbisected, saying why."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim bisect-inconclusive-is-no-pass
  "A bisection run that does not report the failing test failing, and that failed, itself or in any child, naming no failing test, leaves that test :unbisected."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "guarantee" :source "judged"})

(Claim failures-persist
  "Over the commits of main after a green commit up to a red one, a test of nido's that fails at one of them fails at every later one of them."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "assumption" :source "judged"})

(Claim failures-deterministic
  "A test of nido's passes or fails the same way on every run at one commit; a flaky test breaks this, and its :first-failing may then name an innocent commit."
  {:evidence "round" :owner nido-verify/verify :reads [nido-verify/verify] :kind "assumption" :source "judged"})

;; ── where a verdict is kept ──────────────────────────────────────────────────

(Claim verdict-replaces
  "record! keeps a verdict as its commit's only verdict in the clutch's home, replacing any earlier one."
  {:evidence "round" :owner verdict/record! :reads [verdict/record!] :kind "guarantee" :source "judged"})

(Claim verdict-of-answers-the-kept
  "verdict-of answers the verdict kept for a full commit id, or nil when none is kept or what is kept does not read as a Verdict."
  {:evidence "round" :owner verdict/verdict-of :reads [verdict/verdict-of] :kind "guarantee" :source "judged"})

(Claim verdict-never-partial
  "A reader of platform-verdict never reads a partly written verdict."
  {:evidence "round" :owner verdict/platform-verdict :reads [verdict/record! verdict/verdict-of] :kind "guarantee" :source "judged"})

(Claim verify-is-the-only-writer
  "platform-verdict's record! is called by bb nido:verify alone."
  {:evidence "round" :owner verdict/record! :reads [verdict/record!] :kind "guarantee" :source "judged"})

;; ── the release ──────────────────────────────────────────────────────────────

(Claim release-only-from-the-mothership
  "bb nido:release refuses, with exit 2 and no tag made, unless the process acts for the mothership or the legacy home."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-only-main
  "bb nido:release tags only a commit that is main@origin or an ancestor of it."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-reads-the-verdict
  "bb nido:release reads the commit's verdict through platform-verdict's verdict-of."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-verifies-when-none
  "For a commit with no verdict, bb nido:release runs bb nido:verify on it before it reads the verdict again."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-only-green
  "bb nido:release tags a commit only when the verdict it last read for it is green."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-refusal-names-the-verdict
  "A release bb nido:release refuses for its verdict names that verdict and its failing tests or why."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-tags-a-green-commit
  "When the registered checkout's release lock is free, origin can be fetched and pushed to, and no other release publishes at the same time, bb nido:release, acting for the mothership on a commit of main whose verdict is green and that no release tag names, leaves origin holding the tag next-tag names on that commit."
  {:evidence "round" :owner nido-release/nido-release :reads [nido-release/release nido-release/next-tag] :kind "guarantee" :source "judged"})

(Claim release-says-why
  "A run of bb nido:release that exits non-zero says on stderr why."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-says-no-free-name
  "A run of bb nido:release that found ten names in a row taken by other releases says on stderr that it could not find a free release tag name."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-pushes-the-tag
  "bb nido:release exits 0 only once origin holds, on the released commit, the tag next-tag names."
  {:evidence "round" :owner nido-release/nido-release :reads [nido-release/release nido-release/next-tag] :kind "guarantee" :source "judged"})

(Claim release-keeps-published-tags
  "bb nido:release never moves or deletes a release tag origin already holds, whatever other release publishes at the same time."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-refuses-a-lost-race
  "A run of bb nido:release that, once it has pushed its tag, finds another release tag naming the commit exits 2."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-names-the-other-tag
  "A run of bb nido:release refused because another release tag names the commit names that tag on stderr."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-one-at-a-time
  "No two runs of bb nido:release on the nido project's registered checkout overlap."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-refuses-while-another-runs
  "A run of bb nido:release that finds another run holding the registered checkout's release lock exits 2."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-locked-out-leaves-origin-alone
  "A run of bb nido:release refused because another run holds the registered checkout's release lock makes no request of origin."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-names-the-running-release
  "A run of bb nido:release refused because another run holds the registered checkout's release lock names that run."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-prints-the-tag
  "bb nido:release prints the tag it pushed."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-not-twice
  "bb nido:release refuses a commit a release tag already names."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim release-tags-only-by-release
  "No code of nido's makes or pushes a tag named release/… except bb nido:release."
  {:evidence "round" :owner nido-release/release :reads [nido-release/release] :kind "guarantee" :source "judged"})

(Claim next-tag-counts-per-day
  "next-tag answers release/<date>-<n>, where n is one more than the largest n among the existing tags of that date, and 1 when there are none, so it never answers an existing tag."
  {:evidence "round" :owner nido-release/next-tag :reads [nido-release/next-tag] :kind "guarantee" :source "judged"})

;; ── a release, installed ─────────────────────────────────────────────────────

(Claim release-records-its-tag
  "A core release installed with a tag records it at install, and release-tag answers that tag; it answers nil for a release installed with none."
  {:evidence "round" :owner release/core-release :reads [release/install-release! release/release-tag] :kind "guarantee" :source "judged"})

(Claim upgrade-names-the-tag
  "bb nido:core:upgrade and bb nido:core:install install a release with the release tag that names the release's base, read from the tags the checkout knows, when one names it, and with no tag otherwise."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/upgrade nido-core/install] :kind "guarantee" :source "judged"})

(Claim upgrade-fetches-before-the-tag
  "bb nido:core:upgrade and bb nido:core:install fetch origin in the checkout before they read the release tag naming the release's base."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/upgrade nido-core/install] :kind "guarantee" :source "judged"})

(Claim status-prints-the-tag
  "bb nido:core:status prints the release tag the running release records, or that it records none."
  {:evidence "round" :owner nido-core/status :reads [nido-core/status] :kind "guarantee" :source "judged"})

;; ── what a clutch follows ────────────────────────────────────────────────────

(Claim follows-main-or-releases
  "control-release's target answers main@origin for the mothership and the legacy home, and for every other clutch the greatest release/<yyyy-mm-dd>-<n> tag the checkout knows from origin — by date, then n — or nil when it knows none; it never answers main for a clutch that is not the mothership."
  {:evidence "round" :owner control-release/target :reads [control-release/target] :kind "guarantee" :source "judged"})

(Claim update-fetches-first
  "bb nido:core:update fetches origin in its checkout before it reads the target or rebases."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-refuses-unchanged
  "bb nido:core:update refuses, changing nothing, when its checkout is not a jj repository."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-refuses-without-a-target
  "bb nido:core:update refuses, changing nothing, when control-release's target resolves to nothing in its checkout."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-refuses-its-own-release-changes
  "bb nido:core:update refuses, changing nothing, when its checkout's commits above main@origin change a path install-release! copies into a release."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-rebases-onto-target
  "bb nido:core:update rebases its checkout's working copy onto control-release's target, and onto nothing else, through platform-jj's rebase-onto-main!."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-then-upgrades
  "bb nido:core:update runs bb nido:core:upgrade in its checkout, as a child, only once its rebase holds the target."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim standing-reads-in-order
  "standing reads the release, the base it records, the checkout it records as its source and the clutch's target there, in that order, and at the first it cannot read answers unreadable naming that part and why, never a count."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})

(Claim standing-counts-to-target
  "A read standing's :behind is the number of commits in base..<target>, counted by jj in the source checkout, and its :target names that target."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})

(Claim standing-fresh-within-ten-minutes
  "A read standing is :fresh only when its checkout last fetched origin successfully within ten minutes."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})

(Claim standing-refetches-in-background
  "When no fetch of origin in its checkout was started within ten minutes, standing starts one in the background and answers without waiting for it."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})
