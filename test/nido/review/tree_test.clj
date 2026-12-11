(ns nido.review.tree-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.test.claims :as claims]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.core :as core]
   [nido.review.layers :as layers]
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

(defn- workspaces [home]
  (:out (jj/jj! home "workspace" "list")))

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

(deftest reaping-a-runs-dir-that-does-not-exist-reaps-nothing
  (is (= {:reaped [] :failed []} (tree/reap-ended! "/nonexistent/nido/runs"))))
