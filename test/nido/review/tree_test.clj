(ns nido.review.tree-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.test.claims :as claims]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.session.lifecycle :as lifecycle]
   [nido.design.check :as design]
   [nido.platform.core :as core]
   [nido.review.layers :as layers]
   [nido.review.settled :as settled]
   [nido.review.tree :as tree]
   [nido.platform.jj :as jj]
   [nido.test.repos :as repos]))

(defn- build-repo!
  "In `root`: a real repo `repo` whose `main` holds src/a.clj and canvas/d.clj, and a
   session-like workspace `work` on top of it that has written nothing yet."
  [root]
  (let [home (str (fs/path root "repo"))
        work (str (fs/path root "work"))]
    (jj/jj! (str root) "git" "init" "repo")
    (fs/create-dirs (fs/path home "src"))
    (fs/create-dirs (fs/path home "canvas"))
    (spit (str (fs/path home "src" "a.clj")) "base code\n")
    (spit (str (fs/path home "canvas" "d.clj")) "base declaration\n")
    (jj/jj! home "commit" "-m" "base")
    (jj/jj! home "bookmark" "create" "main" "-r" "@-")
    (jj/jj! home "workspace" "add" "--name" "work" work)))

(defn- repo!
  "A copy of the namespace's starting repo (`build-repo!`): a real repo whose `main` holds
   src/a.clj and canvas/d.clj, and a session-like workspace `work` on top of it that has written
   nothing yet. Answers {:root :home :work :base}, `:base` being main's commit; the caller
   removes `:root`."
  []
  (let [root (repos/copy! ::repo build-repo!)
        home (str (fs/path root "repo"))
        work (str (fs/path root "work"))]
    {:root root :home home :work work
     :base (:out (jj/jj! home "log" "--no-graph" "-r" "main" "-T" "commit_id"))}))

(defmacro ^:private with-spec-dirs
  "The spec dirs nido's registry would give, without the registry."
  [& body]
  `(with-redefs [design/spec-dirs (fn [_#] ["canvas"])]
     ~@body))

(defn- workspaces [home]
  (:out (jj/jj! home "workspace" "list")))

(deftest a-design-whose-worktree-wrote-nothing-is-read-in-place
  (let [{:keys [root work]} (repo!)]
    (try
      (with-spec-dirs
        (is (= {:dir work :unrecorded true} (tree/reading :design :nido work nil)))
        (is (nil? (tree/line {:dir work})) "nothing to say about the tree it would read anyway"))
      (finally (fs/delete-tree root)))))

(deftest a-baseline-reads-its-fork-point-even-where-the-worktree-holds-it
  ;; A baseline run started while the reviewed session's worktree still held main's tree; the
  ;; session then wrote its fix there, and every round the judge read was unbanked as a moved tree
  ;; although the revision the baseline is about never moved.
  (let [{:keys [root work base]} (repo!)
        dir (str (fs/path root "produced"))]
    (try
      (let [reading (tree/reading :baseline :nido work nil)
            at-start (settled/code-identity work)]
        (is (= {:rev base :overlay [] :ahead 0 :unrecorded true} reading)
            "a worktree matching the fork point now can stop matching it while the round reads")
        (tree/with-reading!
          work reading "round-1" dir
          (fn [d]
            (let [before (settled/code-identity d)]
              (spit (str (fs/path work "src" "a.clj")) "the fix, written mid-round\n")
              (is (= before (settled/code-identity d))
                  "an edit to the live worktree does not move the tree the round's identity is over")
              (is (= at-start before)
                  "and that identity is the tree's, so judgements already banked at it still match")))))
      (finally (fs/delete-tree root)))))

(deftest a-worktree-carrying-the-change-is-not-what-a-baseline-reads
  (let [{:keys [root work base]} (repo!)]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the change\n")
      (spit (str (fs/path work "canvas" "d.clj")) "the design's declaration\n")
      (with-spec-dirs
        (is (= {:rev base :overlay [] :ahead 2 :unrecorded true} (tree/reading :baseline :nido work nil)))
        (testing "a design reads the base under the worktree's declaration"
          (is (= {:rev base :overlay ["canvas"] :ahead 1 :unrecorded true} (tree/reading :design :nido work nil)))))
      (let [line (tree/line (tree/reading :baseline nil work nil))]
        (is (str/includes? line (subs base 0 12)) "the round names the commit it judges")
        (is (str/includes? line ":code-cwd") "and how to judge another"))
      (finally (fs/delete-tree root)))))

(deftest a-design-that-only-declared-reads-the-worktree
  ;; The usual state at design time: the canvas edit is written, no code is.
  (let [{:keys [root work base]} (repo!)]
    (try
      (spit (str (fs/path work "canvas" "d.clj")) "the design's declaration\n")
      (with-spec-dirs
        (is (= {:dir work :unrecorded true} (tree/reading :design :nido work nil)))
        (is (= {:rev base :overlay [] :ahead 1 :unrecorded true} (tree/reading :baseline :nido work nil))
            "while a baseline still must not read the declaration"))
      (finally (fs/delete-tree root)))))

(deftest a-tree-with-no-fork-point-is-refused-not-read-as-it-stands
  ;; A plain directory — a plain git checkout among them — has no fork point jj can read and no
  ;; revision jj can produce, so no tree stands in for the one the record describes.
  (let [dir (str (fs/create-temp-dir {:prefix "nido-tree-plain"}))]
    (try
      (let [r (tree/reading :baseline nil dir nil)]
        (is (nil? (:dir r)) "the directory as it stands is not read in its place")
        (is (string? (:refused r)))
        (is (str/includes? (:refused r) ":code-cwd") "the refusal names the way to judge a directory")
        (is (str/starts-with? (tree/line r) "refused:"))
        (let [called (atom false)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused"
                                (tree/with-reading! dir r "round-x" (str (fs/path dir "t"))
                                                    (fn [_] (reset! called true)))))
          (is (false? @called) "no round runs over a refused reading")))
      (finally (fs/delete-tree dir)))))

;; ── The revision a record names ─────────────────────────────────────────────

(defmacro ^:private in-session
  "`body` with `work` resolving as the worktree of session \"s\" of nido, a unit of `ws-id`."
  [work ws-id & body]
  `(with-redefs [lifecycle/worktree-from-cwd (fn [c#] (when (str/starts-with? (str c#) ~work) ~work))
                 lifecycle/session-from-cwd (fn [c#] (when (= c# ~work) {:project "nido" :session "s"}))
                 ws/of-session (fn [_# _#] ~ws-id)]
     ~@body))

(deftest a-baseline-appended-from-its-session-names-the-revision-it-surveys
  (let [{:keys [root work]} (repo!)]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the build\n")
      (in-session work "ws-1"
        (let [stamped (read-string (tree/stamp-survey :nido "ws-1" work (pr-str {:format :baseline :area "a"})))]
          (is (= (tree/surveyed-at work) (:surveyed-at stamped)) "the working copy's commit, edits included"))
        (is (= {:format :baseline :surveyed-at "abc1234"}
               (read-string (tree/stamp-survey :nido "ws-1" work (pr-str {:format :baseline :surveyed-at "abc1234"}))))
            "a revision its author wrote is kept")
        (is (= {:format :baseline :supersedes {:seq 9}}
               (read-string (tree/stamp-survey :nido "ws-1" work (pr-str {:format :baseline :supersedes {:seq 9}}))))
            "a baseline carried from another names its source's revision through :supersedes, not the worktree's @")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"worktree of no session of ws-2"
                              (tree/stamp-survey :nido "ws-2" work (pr-str {:format :baseline})))
            "a worktree of another workstream's session names nothing for this one")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"in no session's worktree"
                              (tree/stamp-survey :nido "ws-1" root (pr-str {:format :baseline})))
            "nor does a directory outside every session"))
      (finally (fs/delete-tree root)))))


(deftest a-baseline-surveyed-at-its-build-is-read-at-its-build-not-main
  ;; brian's case: a survey written of the workstream's own build, judged against main.
  (let [{:keys [root work base]} (repo!)
        dir (str (fs/path root "produced"))]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the build\n")
      (let [build (tree/surveyed-at work)
            r     (tree/reading :baseline :nido work build)]
        (is (not= base build) "the build is past main")
        (is (= build (:rev r)) "the round reads the revision the survey names, not the fork point")
        (is (nil? (:unrecorded r)))
        (is (str/includes? (tree/line r) "surveyed at"))
        (tree/with-reading! work r "round-b" dir
                            (fn [d] (is (= "the build\n" (slurp (str (fs/path d "src" "a.clj"))))
                                        "the judge's tree holds the build"))))
      (finally (fs/delete-tree root)))))

(deftest a-design-reads-its-baselines-revision-under-the-worktrees-declaration
  (let [{:keys [root work base]} (repo!)]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the build\n")
      (let [build (tree/surveyed-at work)]
        (jj/jj! work "new")
        (spit (str (fs/path work "canvas" "d.clj")) "the design's declaration\n")
        (with-spec-dirs
          (is (= {:dir work} (tree/reading :design :nido work build))
              "only the declaration differs from the surveyed build, so the worktree is read in place")
          (spit (str (fs/path work "src" "a.clj")) "more code\n")
          (is (= {:rev build :overlay ["canvas"] :ahead 1} (tree/reading :design :nido work build))
              "code past the build is not what the design is judged against")
          (is (not= base build))))
      (finally (fs/delete-tree root)))))

(deftest a-record-naming-a-revision-jj-cannot-produce-is-refused
  (let [{:keys [root work]} (repo!)]
    (try
      (let [r (tree/reading :baseline :nido work "0123456789abcdef0123456789abcdef01234567")]
        (is (string? (:refused r)))
        (is (nil? (:rev r)) "no fork point stands in for it")
        (is (str/includes? (:refused r) "0123456789abcdef"))
        (is (str/includes? (:refused r) ":code-cwd")))
      (finally (fs/delete-tree root)))))

(deftest an-unrecorded-baseline-is-judged-at-the-fork-point-with-a-warning
  (let [{:keys [root work]} (repo!)]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the change\n")
      (let [line (tree/line (tree/reading :baseline :nido work nil))]
        (is (str/includes? line "warning"))
        (is (str/includes? line "names no surveyed revision")))
      (finally (fs/delete-tree root)))))

(deftest a-produced-tree-holds-the-base-under-the-overlay-and-is-removed
  (let [{:keys [root home work base]} (repo!)
        dir (str (fs/path root "produced"))]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the change\n")
      (spit (str (fs/path work "canvas" "d.clj")) "the design's declaration\n")
      (spit (str (fs/path work "canvas" "e.clj")) "a new declaration\n")
      (let [seen (tree/with-reading!
                   work {:rev base :overlay ["canvas"]} "round-1" dir
                   (fn [d]
                     {:dir  d
                      :code (slurp (str (fs/path d "src" "a.clj")))
                      :decl (slurp (str (fs/path d "canvas" "d.clj")))
                      :new  (fs/exists? (fs/path d "canvas" "e.clj"))
                      :ws   (workspaces home)})
                   {:remove? true})]
        (is (= dir (:dir seen)))
        (is (= "base code\n" (:code seen)) "the code is the fork point's")
        (is (= "the design's declaration\n" (:decl seen)) "the declaration is the worktree's")
        (is (:new seen))
        (is (str/includes? (:ws seen) "round-1")))
      (is (not (fs/exists? dir)))
      (is (not (str/includes? (workspaces home) "round-1")))
      (is (= "" (:out (jj/jj! home "log" "--no-graph" "-r" "heads(all()) ~ ::(main | work@ | default@)"
                              "-T" "commit_id")))
          "the overlay's working-copy commit is not left behind as a head")
      (finally (fs/delete-tree root)))))

(deftest a-produced-tree-is-removed-when-the-round-throws
  (let [{:keys [root home work base]} (repo!)
        dir (str (fs/path root "produced"))]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the change\n")
      (is (thrown-with-msg? Exception #"boom"
                            (tree/with-reading! work {:rev base :overlay []} "round-2" dir
                              (fn [_] (throw (ex-info "boom" {})))
                              {:remove? true})))
      (is (not (fs/exists? dir)))
      (is (not (str/includes? (workspaces home) "round-2")))
      (finally (fs/delete-tree root)))))

(deftest a-produced-tree-whose-run-directory-does-not-exist-yet-is-produced
  ;; A round produces its tree at <run-dir>/tree before anything else has written the run's
  ;; directory, and jj will not add a workspace under a parent that does not exist.
  (let [{:keys [root work base]} (repo!)
        dir (str (fs/path root "runs" "design-loop-x" "tree"))]
    (try
      (spit (str (fs/path work "src" "a.clj")) "the change\n")
      (is (= "base code\n"
             (tree/with-reading! work {:rev base :overlay []} "round-4" dir
               (fn [d] (slurp (str (fs/path d "src" "a.clj")))))))
      (finally (fs/delete-tree root)))))

(deftest a-loop-s-tree-is-left-for-the-reaper
  ;; A loop's tree is read for its run, and goes only once that run's stream has ended and no
  ;; claim names it (`reap-ended!`) — not when the function reading it returns or throws.
  (let [{:keys [root home work base]} (repo!)
        dir   (str (fs/path root "runs" "design-loop-y" "tree"))
        dir-2 (str (fs/path root "runs" "design-loop-z" "tree"))]
    (try
      (tree/with-reading! work {:rev base :overlay []} "design-loop-y" dir (fn [_] :done))
      (is (fs/exists? dir) "kept after the function returns")
      (is (str/includes? (workspaces home) "design-loop-y"))
      (is (thrown-with-msg? Exception #"boom"
                            (tree/with-reading! work {:rev base :overlay []} "design-loop-z" dir-2
                              (fn [_] (throw (ex-info "boom" {}))))))
      (is (fs/exists? dir-2) "and after it throws")
      (finally (fs/delete-tree root)))))

(deftest a-tree-that-cannot-be-produced-throws-before-the-round
  (let [{:keys [root work]} (repo!)
        called (atom false)]
    (try
      (is (thrown-with-msg? Exception #"could not check out"
                            (tree/with-reading! work {:rev "no-such-revision" :overlay []} "round-3"
                              (str (fs/path root "produced"))
                              (fn [_] (reset! called true)))))
      (is (false? @called))
      (finally (fs/delete-tree root)))))

(deftest a-reading-naming-a-directory-is-handed-through
  (is (= "/some/where" (tree/with-reading! "/w" {:dir "/some/where"} "x" "/unused" identity))))

(deftest a-round-stamps-the-revision-it-judges
  (let [{:keys [root work base]} (repo!)]
    (try
      (testing "a produced tree is the fork point, however far the worktree is ahead of it"
        (is (= {:rev base :overlay ["canvas"] :ahead 1}
               (tree/stamp {:rev base :overlay ["canvas"] :ahead 1} "/runs/r/tree"))))
      (testing "a worktree read in place is named by its working-copy commit, not left anonymous"
        (let [at (:out (jj/jj! work "log" "--no-graph" "-r" "@" "-T" "commit_id"))
              st (tree/stamp {:dir work} work)]
          (is (= {:rev (str/trim at)} st))
          (is (not= base (:rev st)) "the working copy is not the fork point, and a reader must not take it for one")))
      (finally (fs/delete-tree root))))
  (let [dir (str (fs/create-temp-dir {:prefix "nido-tree-plain"}))]
    (try
      (is (= {:unresolved "no fork point"} (tree/stamp {:dir dir :unresolved "no fork point"} dir))
          "a tree nothing names a revision for says why, and guesses none")
      (finally (fs/delete-tree dir)))))

;; ── A stale working copy ────────────────────────────────────────────────────

(defn- stale!
  "`work` made stale from the default workspace: its commit's tree rewritten to drop src/a.clj, its
   files on disk left as they were."
  [{:keys [home]}]
  (jj/jj! home "restore" "--from" "root()" "--into" "work@" "src/a.clj"))

(deftest a-copy-that-is-not-stale-is-left-alone
  (let [{:keys [root work]} (repo!)]
    (try (is (nil? (tree/heal-stale! work)))
         (finally (fs/delete-tree root)))))

(deftest a-stale-copy-whose-heal-would-move-the-reviewed-tree-is-left-and-named
  ;; Healing checks the rewritten commit out over the files a judge is reading. A round may not do
  ;; that to a tree it reviews, so it says what a person has to run instead — the one sentence the
  ;; runs that banked nothing for ten rounds never carried.
  (let [{:keys [root work] :as r} (repo!)]
    (try
      (stale! r)
      (let [h (tree/heal-stale! work)]
        (is (false? (:healed h)))
        (is (str/includes? (:line h) "would rewrite 1 file(s)") "it says how much the heal would move")
        (is (str/includes? (:line h) (str "run `jj workspace update-stale` in " work))
            "and names the command and where, so nobody has to work it out")
        (is (fs/exists? (fs/path work "src" "a.clj")) "and the reviewed file is where it was"))
      (finally (fs/delete-tree root)))))

(deftest a-stale-copy-holding-unrecorded-edits-is-not-healed
  ;; The disk matches the rewritten commit but not the one it was checked out from, so jj would
  ;; record the difference as an edit beside the rewritten change — a divergent change in a
  ;; repository a review only reads.
  (let [{:keys [root work] :as r} (repo!)]
    (try
      (stale! r)
      (fs/delete (fs/path work "src" "a.clj"))
      (let [h (tree/heal-stale! work)]
        (is (false? (:healed h)))
        (is (str/includes? (:line h) "1 file(s) on disk hold edits jj has not recorded")))
      (finally (fs/delete-tree root)))))

(deftest a-stale-copy-whose-heal-changes-nothing-is-healed
  ;; Both trees read as the disk, so the heal writes and records nothing, and every round after it
  ;; can bank what it confirms.
  (let [{:keys [root work] :as r} (repo!)]
    (try
      (stale! r)
      (with-redefs [layers/working-copy-patch (fn [_ _] "")]
        (is (:healed (tree/heal-stale! work))))
      (is (not (layers/stale? work)) "the copy is no longer refused")
      (finally (fs/delete-tree root)))))

(defn- run-with-tree!
  "A run directory under `runs` named `run-id`, whose loop stream in the core is ended with
   `status` — opened and not ended when `running`, never opened when nil —
   holding a tree produced at `rev` and registered as `run-id`, as `with-reading!` leaves one
   whose round never returned to remove it. The tree carries a file so its working-copy commit
   is not empty."
  [home runs run-id status rev]
  (let [run (fs/path runs run-id)
        dir (str (fs/path run "tree"))]
    (fs/create-dirs run)
    (jj/jj! home "workspace" "add" "--name" run-id "--revision" rev dir)
    (spit (str (fs/path dir "overlay.txt")) "laid over the revision\n")
    (jj/jj! dir "status")
    (when status
      (let [k (records/open-loop! :p run-id {:ws "p/ws-1" :kind :design-round})]
        (when-not (= "running" status)
          (records/end-loop! k (keyword status) "2026-01-01T00:00:00Z"))))
    dir))

(deftest an-ended-run-s-tree-is-reaped-and-a-live-one-is-left
  ;; A stopped round seals its report from the shutdown hook while still inside with-reading!'s
  ;; function, and the process exits before the removal runs: the tree stays, registered.
  (let [{:keys [root home base]} (repo!)
        runs (str (fs/path root "runs"))]
    (try
      (let [interrupted (run-with-tree! home runs "design-loop-stopped" "interrupted" base)
            finished    (run-with-tree! home runs "baseline-loop-done" "converged" base)
            running     (run-with-tree! home runs "design-loop-live" "running" base)
            unreported  (run-with-tree! home runs "design-loop-new" nil base)
            {:keys [reaped failed]} (tree/reap-ended! runs)]
        (is (= ["baseline-loop-done" "design-loop-stopped"] reaped))
        (is (empty? failed))
        (is (not (fs/exists? interrupted)))
        (is (not (fs/exists? finished)))
        (is (fs/exists? running) "a running report may be a round still reading its tree")
        (is (fs/exists? unreported) "with no report nothing says the run has ended")
        (let [ws (workspaces home)]
          (is (not (str/includes? ws "design-loop-stopped")))
          (is (not (str/includes? ws "baseline-loop-done")))
          (is (str/includes? ws "design-loop-live"))
          (is (str/includes? ws "design-loop-new")))
        (is (= "" (:out (jj/jj! home "log" "--no-graph" "-r"
                                "heads(all()) ~ ::(main | work@ | default@ | design-loop-live@ | design-loop-new@)"
                                "-T" "commit_id")))
            "a reaped tree's working-copy commit is abandoned, not left as a head"))
      (finally (fs/delete-tree root)))))

(deftest an-ended-run-s-tree-jj-no-longer-lists-is-deleted
  (let [{:keys [root home base]} (repo!)
        runs (str (fs/path root "runs"))]
    (try
      (let [dir (run-with-tree! home runs "design-loop-forgotten" "interrupted" base)]
        (jj/jj! home "workspace" "forget" "design-loop-forgotten")
        (is (not= "" (:out (jj/jj! home "log" "--no-graph" "-r"
                                   "heads(all()) ~ ::(main | work@ | default@)" "-T" "commit_id")))
            "forgetting keeps the tree's non-empty working-copy commit as a head")
        (is (= ["design-loop-forgotten"] (:reaped (tree/reap-ended! runs))))
        (is (not (fs/exists? dir)))
        (is (= "" (:out (jj/jj! home "log" "--no-graph" "-r"
                                "heads(all()) ~ ::(main | work@ | default@)" "-T" "commit_id")))
            "the forgotten tree's working-copy commit is abandoned, not left as a head"))
      (finally (fs/delete-tree root)))))

(deftest an-ended-run-still-holding-its-claim-keeps-its-tree
  ;; The shutdown hook seals the report while the round may still be inside with-reading!'s
  ;; function, and the round holds its workstream's claim until it returns. Stopping the session
  ;; drops its registry entry and not the claim, so the claim is found with no session registered.
  (let [{:keys [root home base]} (repo!)
        runs (str (fs/path root "runs"))]
    (try
      (with-redefs [core/nido-root (constantly (str (fs/path root "nido")))]
        (let [held  (run-with-tree! home runs "design-loop-held" "interrupted" base)
              other (run-with-tree! home runs "design-loop-other" "interrupted" base)]
          (fs/create-dirs (cstate/workstream-dir :p "ws-1"))
          (claims/held-by-core! :p "ws-1")
          (activity/with-claim :p "ws-1" {:kind :design-round :run-id "design-loop-held"}
            (fn []
              (let [{:keys [reaped failed]} (tree/reap-ended! runs)]
                (is (= ["design-loop-other"] reaped)
                    "a claim naming another run does not keep this one's tree")
                (is (empty? failed) "a tree kept for its claim is not a failure")
                (is (fs/exists? held))
                (is (str/includes? (workspaces home) "design-loop-held"))
                (is (not (fs/exists? other))))))
          (is (= ["design-loop-held"] (:reaped (tree/reap-ended! runs)))
              "once the claim is let go the tree is reaped")))
      (finally (fs/delete-tree root)))))

(deftest a-re-survey-s-tree-is-reaped-with-the-design-review-it-ran-inside
  ;; A re-survey opens no stream of its own: its tree is read for the design review's run, and
  ;; goes once that run's stream has ended — never while it is still running.
  (let [{:keys [root home base]} (repo!)
        runs (str (fs/path root "runs"))]
    (try
      (let [nested! (fn [run-id]
                      (let [dir (str (tree/resurvey-tree (fs/path runs run-id) (str run-id "-resurvey-1")))]
                        (fs/create-dirs (fs/parent dir))
                        (jj/jj! home "workspace" "add" "--name" (str run-id "-resurvey-1") "--revision" base dir)
                        (spit (str (fs/path dir "overlay.txt")) "laid over the revision\n")
                        (jj/jj! dir "status")
                        dir))
            ended   (nested! "design-loop-ended")
            live    (nested! "design-loop-live")
            k       (records/open-loop! :p "design-loop-ended" {:ws "p/ws-1" :kind :design-round})
            _       (records/open-loop! :p "design-loop-live" {:ws "p/ws-1" :kind :design-round})
            _       (records/end-loop! k :interrupted "2026-01-01T00:00:00Z")
            {:keys [reaped failed]} (tree/reap-ended! runs)]
        (is (= ["design-loop-ended-resurvey-1"] reaped))
        (is (empty? failed))
        (is (not (fs/exists? ended)) "the ended review's re-survey tree is removed")
        (is (fs/exists? live) "a running review may still be inside its re-survey")
        (let [ws (workspaces home)]
          (is (not (str/includes? ws "design-loop-ended-resurvey-1")))
          (is (str/includes? ws "design-loop-live-resurvey-1"))))
      (finally (fs/delete-tree root)))))

(deftest reaping-a-runs-dir-that-does-not-exist-reaps-nothing
  (is (= {:reaped [] :failed []} (tree/reap-ended! "/nonexistent/nido/runs"))))
