(ns tasks.nido-land-gate-test
  "The landing gate lands one named revision from a workspace of its own, refuses before it pushes
   anything it cannot show, and leaves every other workspace's commits where they were."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.record.fabric :as rf]
            [nido.platform.jj :as jj]
            [nido.review.cwd :as rcwd]
            [nido.review.implementation :as impl]
            [nido.platform.launch]
            [nido.test.repos :as repos]
            [nido.platform.test-slot :as test-slot]
            [tasks.nido-land :as land]))

;; ── a real repository with a real origin ─────────────────────────────────────

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) ": " err) {})))
    (str/trim out)))

(defn- jj [dir & args] (apply sh! dir "jj" args))

(defn- rev [dir r] (jj dir "log" "--no-graph" "-r" r "-T" "commit_id"))

(defn- build-repo!
  "In `root`: a jj repository `wt` whose origin is the bare git repository `origin.git` holding
   main = one commit, and `wt` holding change `A` (adds a.txt) with an empty working copy on top."
  [root]
  (let [bare (str (fs/path root "origin.git"))
        wt   (str (fs/path root "wt"))]
    (sh! root "git" "init" "--bare" "-q" bare)
    (sh! root "jj" "git" "init" wt)
    (spit (str (fs/path wt "base.txt")) "base\n")
    (jj wt "describe" "-m" "base")
    (jj wt "bookmark" "create" "main" "-r" "@")
    (jj wt "new")
    (jj wt "git" "remote" "add" "origin" bare)
    (jj wt "git" "push" "-b" "main")
    (spit (str (fs/path wt "a.txt")) "a\n")
    (jj wt "describe" "-m" "A")
    (jj wt "new")))

(def ^:private made
  "The copies handed out during the running test, removed after it."
  (atom []))

(use-fixtures :each
  (fn [t]
    (try (t)
         (finally
           (doseq [d @made] (fs/delete-tree d))
           (reset! made [])))))

(defn- copy-of!
  "A copy of the template `k` (built by `build!`), removed after the test; answers its `wt`."
  [k build!]
  (let [root (repos/copy! k build!)]
    (swap! made conj root)
    (str (fs/path root "wt"))))

(defn- repo!
  "A copy of the namespace's starting repository (`build-repo!`), removed after the test.
   Returns its worktree dir."
  []
  (copy-of! ::repo build-repo!))

(defn- main-moves!
  "Another landing reaches origin while `wt` is not looking: a commit writing `path` with `text`."
  [wt path text]
  (let [other (str (fs/path (fs/parent wt) (str "other-" (random-uuid))))]
    (jj wt "workspace" "add" "--name" (str (fs/file-name other)) "-r" "main@origin" other)
    (spit (str (fs/path other path)) text)
    (jj other "describe" "-m" (str "main writes " path))
    (jj other "bookmark" "set" "main" "-r" "@")
    (jj other "git" "push" "-b" "main")
    (jj wt "workspace" "forget" (str (fs/file-name other)))
    (jj wt "git" "fetch")))

(defn- run-gate
  "Run the gate over `wt`, `r` the revision named (nil for none). `on-test` runs in place of
   bb nido:test with the landing's directory and returns its exit code."
  [wt r & {:keys [on-test on-check check-exit tests ledger review]
           :or {on-test (constantly 0) on-check (constantly nil) check-exit 0 ledger (constantly 0)
                review (constantly nil)}}]
  (let [checked (atom nil)
        result  (atom nil)
        out     (with-redefs [land/run-tests (fn [dir ts] (when tests (reset! tests ts)) (on-test dir))
                              land/run-check (fn [dir ws-cwd] (reset! checked [dir ws-cwd]) (on-check dir)
                                               (if (fn? check-exit) (check-exit) check-exit))
                              land/ledger-check ledger
                              land/review-seen review]
                  (with-out-str (reset! result (if r (land/gate! wt r) (land/gate! wt)))))]
    {:result @result :out out :checked @checked}))

(defn- workspaces [wt] (set (str/split-lines (jj wt "workspace" "list" "-T" "name ++ \"\\n\""))))

;; ── the gate ─────────────────────────────────────────────────────────────────

(deftest a-named-revision-lands-without-what-the-worktree-gained-since
  (let [wt     (repo!)
        sealed (rev wt "@-")
        tested (atom nil)
        {:keys [result out checked]}
        (run-gate wt sealed
                  :on-test (fn [dir]
                             ;; the agent keeps editing while the landing tests
                             (spit (str (fs/path wt "late.txt")) "late\n")
                             (reset! tested (set (map str (fs/list-dir dir))))
                             0))
        landed (:landed result)]
    (is landed out)
    (is (= landed (rev wt "main@origin")) "origin's main is the copy the gate pushed")
    (is (re-find (re-pattern (str "(?m)^land pushed · " landed "$")) out))
    (is (some #(str/ends-with? % "a.txt") @tested) "the tested tree holds the sealed change")
    (is (not-any? #(str/ends-with? % "late.txt") @tested) "and not the edit made after the start")
    (is (= "" (jj wt "diff" "--summary" "-r" (str sealed "..main@origin") "--" "late.txt"))
        "the pushed commit does not hold the late edit")
    (is (= wt (second checked)) "the check is held to the landing's cwd")
    (is (not= wt (first checked)) "and reads the landing's own tree")
    (is (= sealed (rev wt "@-")) "a named revision leaves the worktree's commits where they were")
    (is (fs/exists? (fs/path wt "late.txt")) "the late edit is still in the worktree")
    (is (= #{"default"} (workspaces wt)) "the landing's workspace is forgotten")))

(deftest the-landings-copy-keeps-the-review-of-the-change-it-copies
  ;; main edits another part of the file the change touches: the copy's tree is no tree a review
  ;; read, and the review still stands for it — as review-seen, asked of the same copy, says too
  (let [wt     (repo!)
        fabric (str (fs/path (fs/parent wt) "fabric"))
        lines  (mapv #(str "line " %) (range 12))
        text   #(str (str/join "\n" %) "\n")
        asked  (atom nil)
        seen   land/review-seen]
    (main-moves! wt "shared.txt" (text lines))
    (jj wt "rebase" "-b" "@" "-d" "main@origin")
    (spit (str (fs/path wt "shared.txt")) (text (assoc lines 10 "the change")))
    (jj wt "commit" "-m" "B")
    (with-redefs [rf/project-fabric-dir    (constantly fabric)
                  rf/read-project-records  (constantly [])
                  rcwd/project+ws-from-cwd (constantly nil)
                  land/coords              (fn [files _] ["p" files])
                  impl/read-change!        (fn [_] {:tip {:status :read :nodes [] :digests {} :flags {}}
                                                    :change (impl/change wt)
                                                    :agenda {:claims [] :unaccounted []}})]
      (impl/review! {:project "p" :worktree wt :run "r1" :lens (fn [& _] [])})
      (main-moves! wt "shared.txt" (text (assoc lines 1 "main's")))
      (let [{:keys [result out]}
            (run-gate wt nil :on-check (fn [dir] (reset! asked [dir (impl/outcome-of "p" dir (impl/change dir))
                                                                (seen dir wt)])))
            [dir outcome by-seen] @asked]
        (is (:landed result) (pr-str result out))
        (is (not= wt dir) "asked of the landing's own copy")
        (is (= ["r1" :answered] [(:run outcome) (:lens outcome)]))
        (is (= outcome (:outcome by-seen)))))))

(deftest a-landing-the-check-refuses-takes-no-slot-and-runs-no-suite
  (let [wt     (repo!)
        before (rev wt "main@origin")
        tested (atom 0)
        {:keys [result out]} (run-gate wt nil :check-exit 1 :on-test (fn [_] (swap! tested inc) 0))]
    (is (= "bb nido:land:check refused the tip" (:refused result)))
    (is (= 0 @tested))
    (is (not (str/includes? out "test slot")))
    (is (= before (rev wt "main@origin")))
    (is (= #{"default"} (workspaces wt)) "the landing's workspace is forgotten")))

(deftest a-landing-is-checked-once-unless-main-moved-before-it-held-the-slot
  (doseq [[moves? checks] [[false 1] [true 2]]]
    (testing (if moves? "main moved" "main stood still")
      (let [wt     (repo!)
            events (atom [])
            hold   @#'land/holding-slot
            {:keys [result out]}
            (with-redefs [land/holding-slot (fn [cwd f]
                                              (swap! events conj :slot)
                                              (when moves? (main-moves! wt "m.txt" "m\n"))
                                              (hold cwd f))]
              (run-gate wt nil
                        :on-check (fn [_] (swap! events conj :check))
                        :on-test  (fn [dir]
                                    (when moves? (is (fs/exists? (fs/path dir "m.txt")) "the suite runs on main as it is now"))
                                    (swap! events conj :test) 0)))]
        (is (:landed result) out)
        (is (= (if moves? [:check :slot :check :test] [:check :slot :test]) @events))
        (is (= checks (count (filter #{:check} @events))))))))

(deftest a-design-that-stopped-standing-during-the-suite-is-not-pushed
  (let [wt     (repo!)
        before (rev wt "main@origin")
        {:keys [result]} (run-gate wt nil :ledger (constantly 1))]
    (is (= "bb nido:land:check refused the tip" (:refused result)))
    (is (= before (rev wt "main@origin")))))

(deftest a-review-recorded-during-the-suite-is-read-before-the-push
  (doseq [[refuses? code] [[true 1] [false 0]]]
    (testing (if refuses? "it found something" "it found nothing")
      (let [wt     (repo!)
            before (rev wt "main@origin")
            newest (atom {:run "r1"})
            events (atom [])
            {:keys [result]}
            (run-gate wt nil
                      :review     (fn [_ _] @newest)
                      :on-check   (fn [_] (swap! events conj :check))
                      :check-exit #(if (= "r2" (:run @newest)) code 0)
                      :on-test    (fn [_] (swap! events conj :test) (reset! newest {:run "r2"}) 0))]
        (is (= [:check :test :check] @events))
        (if refuses?
          (do (is (= "bb nido:land:check refused the tip" (:refused result)))
              (is (= before (rev wt "main@origin"))))
          (is (:landed result)))))))

(deftest an-objection-has-the-check-run-again-unless-nothing-checked-rests-on-its-claim
  (doseq [[about again?] [["a/theirs" false] ["a/ours" true] ["a/its-old-id" true] ["b/only-theirs" false]
                          ["b/part⊗unit" true] ["design:x" true]]]
    (testing about
      (let [wt     (repo!)
            newest (atom {:outcome nil :objections {"f0" "ours"}})
            events (atom [])
            {:keys [result out]}
            (run-gate wt nil
                      :review   (fn [_ _] @newest)
                      :on-check (fn [dir] (swap! events conj :check)
                                  (spit (#'land/elsewhere-file dir) (pr-str {:elsewhere #{"a/theirs"} :known #{"a/theirs" "a/ours" "a/its-old-id"}})))
                      :on-test  (fn [_] (swap! events conj :test)
                                  (swap! newest assoc-in [:objections "f1"] about) 0))]
        (is (:landed result) out)
        (is (= (cond-> [:check :test] again? (conj :check)) @events))))))

(deftest an-objection-that-arrives-while-the-check-runs-has-it-run-again
  ;; the check may have read the ledger before the objection was written, so it is new to it
  (doseq [[about again?] [["a/ours" true] ["a/theirs" false] ["b/only-theirs" false]]]
    (testing about
      (let [wt     (repo!)
            newest (atom {:outcome nil :objections {}})
            events (atom [])
            {:keys [result out]}
            (run-gate wt nil
                      :review   (fn [_ _] @newest)
                      :on-check (fn [dir] (swap! events conj :check)
                                  (swap! newest assoc-in [:objections "f1"] about)
                                  (spit (#'land/elsewhere-file dir) (pr-str {:elsewhere #{"a/theirs"} :known #{"a/theirs" "a/ours" "a/its-old-id"}})))
                      :on-test  (fn [_] (swap! events conj :test) 0))]
        (is (:landed result) out)
        (is (= (cond-> [:check :test] again? (conj :check)) @events))))))

(deftest what-a-check-leaves-unread-or-unwritten-excuses-no-objection
  (let [dir (str (fs/create-temp-dir))]
    (is (nil? (#'land/take-elsewhere! dir)) "nothing written")
    (spit (#'land/elsewhere-file dir) "{:elsewhere #{\"a\"}")
    (is (nil? (#'land/take-elsewhere! dir)) "cut short")
    (spit (#'land/elsewhere-file dir) "#{\"a\"}")
    (is (nil? (#'land/take-elsewhere! dir)) "of another shape")
    (doseq [about ["a/b" "a"]]
      (is (#'land/spoken-since? {:objections {}} {:objections {"r" about}} nil) "so any objection counts"))
    (is (#'land/spoken-since? {:objections {}} {:objections {"r" "a/b"}} {:elsewhere #{} :known nil})
        "nor does an id nobody named excuse one where main was not read")
    (spit (#'land/elsewhere-file dir) (pr-str {:elsewhere #{"a"} :known #{"a" "b"}}))
    (is (= {:elsewhere #{"a"} :known #{"a" "b"}} (#'land/take-elsewhere! dir)))
    (is (not (fs/exists? (#'land/elsewhere-file dir))) "taken once")
    (is (#'land/spoken-since? {:objections {}} (Object.) nil) "a reading that could not be made")
    (is (#'land/spoken-since? {:outcome 1 :objections {}} {:outcome 2 :objections {}} nil) "a review ended")))

(deftest a-claim-rests-on-everything-its-arguments-reach
  (let [j       (fn [id target & ps] {:node id :kind :justification :target target :premises (vec ps)})
        c       (fn [id & {:as m}] (merge {:node id :kind :claim :status :live} m))
        reading {:nodes [(c "a") (c "b") (c "deep") (c "lays") (c "inst" :instance-of "gen") (c "other") (c "above")
                         (c "waits" :why [{:because :premise-not-met :justification "jw" :premises ["w"]}]) (c "w")
                         (j "j1" "a" "b") (j "j2" "b" "deep") (j "jo" "link⊗lays" "w") (j "up" "above" "a")]}
        apart   #(#'land/elsewhere reading %)]
    (is (= #{"lays" "inst" "other" "above" "waits" "w" "jo" "up"} (apart ["a"]))
        "through every argument, however deep, and never up to what rests on it")
    (is (not-any? (apart ["lays"]) ["lays" "jo" "w"]) "through an obligation it lays")
    (is (not-any? (apart ["waits"]) ["waits" "w"]) "through what it is said to wait for")
    (is (= (set (map :node (:nodes reading))) (apart [])) "a check of nothing rests on nothing")
    (let [ob      "part⊗unit"
          reading (update reading :nodes conj {:node ob :kind :obligation :status :due})
          apart   (#'land/elsewhere reading ["a"])]
      (is (not (contains? apart ob)) "an obligation is neither a claim nor an argument")
      (is (#'land/spoken-since? {:objections {}} {:objections {"r" ob}} {:elsewhere apart :known #{}})
          "so an objection to one has the check run again")
      (is (not (#'land/spoken-since? {:objections {}} {:objections {"r" "other"}} {:elsewhere apart :known #{}}))))))

(deftest what-reviews-have-said-changes-with-an-objection-and-not-with-an-approval
  (let [records (atom [{:id "e1" :subject "c" :verdict :holds}])
        seen    (fn []
                  (with-redefs [land/coords              (constantly ["p" "/w"])
                                rcwd/project+ws-from-cwd (constantly [:p "ws-1"])
                                impl/change              (constantly {:files []})
                                impl/outcome-of          (constantly nil)
                                rf/read-project-records  (fn [_] @records)
                                rf/read-records          (constantly [])]
                    (#'land/review-seen "/w" "/w")))
        before  (seen)]
    (is (= {:outcome nil :objections {}} before))
    (swap! records conj {:id "e2" :subject "d" :verdict :holds})
    (is (= before (seen)) "an approval refuses no landing")
    (doseq [r [{:id "e3" :subject "c" :verdict :fails} {:id "f1" :aim "c" :against :truth}]]
      (let [was (seen)]
        (swap! records conj r)
        (is (not= was (seen)) (pr-str r))))
    (let [was (seen)]
      (swap! records conj {:id "e4" :subject "f1" :verdict :fails})
      (is (= was (seen)) "a judgement that a finding does not hold dismisses it, and refuses no landing"))
    (testing "what cannot be read has the check run again"
      (with-redefs [land/coords (fn [& _] (throw (ex-info "x" {})))]
        (is (not= (#'land/review-seen "/w" "/w") (#'land/review-seen "/w" "/w"))))
      (with-redefs [rcwd/owner (fn [_] (throw (ex-info "the core daemon does not answer" {})))
                    land/coords (constantly ["p" "/w"])
                    impl/change (constantly {:files []})
                    impl/outcome-of (constantly nil)
                    rf/read-project-records (constantly [])]
        (is (not= (#'land/review-seen "/w" "/w") (#'land/review-seen "/w" "/w"))
            "nor is a workstream whose name cannot be read one with no objections")))))

(deftest a-landing-holds-the-test-slot-from-before-its-fetch-to-its-push
  ;; The slot here is the suite child's own (NIDO_TEST_SLOT_ROOT), never the machine's. Another
  ;; holder has it first: the landing checks, then waits, saying so; main moves meanwhile, and once
  ;; admitted it fetches again, so it lands onto that, and hands its hold to its inner test run.
  (let [wt       (repo!)
        before   (rev wt "main@origin")
        release  (promise)
        held     (promise)
        other    (future (test-slot/with-slot {:worktree "/elsewhere" :command "a suite"} {}
                                              (fn [_] (deliver held true) @release)))
        _        @held
        handed   (atom nil)
        out      (java.io.StringWriter.)
        landing  (future
                   (binding [*out* out]
                     (with-redefs [land/run-tests (fn [_ _] (reset! handed (deref #'land/*hold-env*)) 0)
                                   land/run-check (fn [_ _] 0)]
                       (land/gate! wt))))]
    (try
      (is (loop [n 0]
            (cond (str/includes? (str out) "land · queued for the test slot behind a suite in /elsewhere") true
                  (> n 250) false
                  :else (do (Thread/sleep 20) (recur (inc n)))))
          (str "the landing says whom it waits behind: " out))
      (is (str/includes? (str out) "running bb nido:land:check") "having been checked already")
      (main-moves! wt "m.txt" "m\n")
      (deliver release true) @other
      (let [result (deref landing 120000 nil)]
        (is (:landed result) (str out))
        (is (not= before (rev wt "main@origin")))
        (is (= "m" (jj wt "file" "show" "-r" "main@origin" "m.txt")) "onto the main it fetched holding the slot")
        (is (str/includes? (str out) "land · holding the test slot"))
        (is (seq (get @handed "NIDO_TEST_SLOT_LEASE")) "its inner bb nido:test runs under its hold")
        (is (= [] (#'test-slot/read-records)) "and the slot is released once the push is answered"))
      (finally (deliver release true)))))

(deftest a-landing-named-no-revision-brings-the-worktree-onto-main
  (let [wt (repo!)
        _  (main-moves! wt "m.txt" "m\n")
        {:keys [result out]} (run-gate wt nil)]
    (is (:landed result) out)
    (is (some? (#'land/resolve-rev wt "main@origin & ::@")) "origin's main is an ancestor of the worktree")
    (is (= "" (jj wt "diff" "--summary" "-r" "main@origin..@")) "nothing it landed is carried again")))

(deftest a-change-main-already-holds-is-nothing-to-land
  (let [wt (repo!)
        _  (main-moves! wt "a.txt" "a\n")
        before (rev wt "main@origin")
        {:keys [result]} (run-gate wt (rev wt "@-"))]
    (is (str/includes? (:refused result) "nothing to land"))
    (is (= before (rev wt "main@origin")) "nothing was pushed")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-change-that-conflicts-with-main-is-refused-and-leaves-the-worktree
  (let [wt     (repo!)
        _      (main-moves! wt "a.txt" "different\n")
        sealed (rev wt "@-")
        {:keys [result]} (run-gate wt sealed)]
    (is (str/includes? (:refused result) "conflicts with origin's main: "))
    (is (= sealed (rev wt "@-")) "the worktree's commits are untouched")
    (is (= "" (jj wt "log" "--no-graph" "-r" "conflicts()" "-T" "change_id")) "no copy is left behind")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-red-run-abandons-the-copy-and-pushes-nothing
  (doseq [opts [{:on-test (constantly 1)} {:check-exit 1}]]
    (let [wt     (repo!)
          main   (rev wt "main@origin")
          sealed (rev wt "@-")
          {:keys [result]} (apply run-gate wt sealed (mapcat identity opts))]
      (is (:refused result) (pr-str opts))
      (is (= main (rev wt "main@origin")) (pr-str opts))
      (is (= sealed (rev wt "@-")) (pr-str opts))
      (is (= "" (jj wt "log" "--no-graph" "-r" "(main@origin..) ~ ::@" "-T" "change_id"))
          (str "no copy outlives the refusal " (pr-str opts))))))

(deftest an-unnamed-landing-takes-the-tip-as-it-stood-before-its-first-line
  (let [wt   (repo!)
        tip  (rev wt "@-")
        step @#'land/step
        {:keys [result out]}
        (with-redefs [land/step (fn [& parts]
                                  ;; an edit written as the landing prints its first line
                                  (when-not (fs/exists? (fs/path wt "late.txt"))
                                    (spit (str (fs/path wt "late.txt")) "late\n"))
                                  (apply step parts))]
          (run-gate wt nil))]
    (is (:landed result) out)
    (is (= "" (jj wt "file" "list" "-r" "main@origin" "late.txt")) "the pushed commit does not hold the late edit")
    (is (= (jj wt "log" "--no-graph" "-r" tip "-T" "description")
           (jj wt "log" "--no-graph" "-r" "main@origin" "-T" "description")) "the tip it read is what landed")
    (is (fs/exists? (fs/path wt "late.txt")) "the late edit is still in the worktree")))

(deftest a-merge-with-nothing-of-its-own-lands-both-its-parents
  (let [wt (repo!)
        a  (rev wt "@-")]
    (jj wt "new" "main@origin" "-m" "B")
    (spit (str (fs/path wt "b.txt")) "b\n")
    (let [b (rev wt "@")]
      (jj wt "new" a b "-m" "merge A and B")
      (let [merge (rev wt "@")
            {:keys [result out]} (run-gate wt merge)
            files (set (str/split-lines (jj wt "file" "list" "-r" "main@origin")))]
        (is (:landed result) out)
        (is (= (:landed result) (rev wt "main@origin")))
        (is (contains? files "a.txt") "the first parent's change landed")
        (is (contains? files "b.txt") "the second parent's change landed")))))

(deftest a-merge-whose-parents-conflict-is-refused
  (let [wt   (repo!)
        a    (rev wt "@-")
        main (rev wt "main@origin")]
    (jj wt "new" "main@origin" "-m" "B")
    (spit (str (fs/path wt "a.txt")) "not a\n")
    (let [b (rev wt "@")]
      (jj wt "new" a b "-m" "merge A and B")
      (let [{:keys [result out]} (run-gate wt (rev wt "@"))]
        (is (str/includes? (str (:refused result)) "conflicts with origin's main") out)
        (is (= main (rev wt "main@origin")) "nothing is pushed")))))

(deftest an-undescribed-change-is-refused
  (let [wt (repo!)]
    (jj wt "describe" "-r" "@-" "-m" "")
    (is (str/includes? (:refused (:result (run-gate wt (rev wt "@-")))) "no description"))))

(deftest no-step-of-a-landing-restores-the-repository
  (is (not (re-find #"\"op\"\s+\"restore\"" (slurp "src/tasks/nido_land.clj")))))

;; ── the core's checkout ─────────────────────────────────────────────────────

(defn- restart [{:keys [checkout rebase-exit conflicts? holds? upgrade-exit]
                 :or {checkout "/root" rebase-exit 0 holds? true upgrade-exit 0}}]
  (let [calls    (atom [])
        upgraded (atom nil)]
    (with-redefs [land/mothership-checkout (fn [] checkout)
                  nido.coordinator.daemon.supervisor/with-service (fn [_ _] {:installed? true})
                  jj/jj! (fn [_ & args]
                           (swap! calls conj (vec args))
                           (cond
                             (= "rebase" (first args)) {:exit rebase-exit :out "" :err "boom"}
                             ;; The op log's head is another workspace's operation ("op3"),
                             ;; recorded after the rebase; only a query by the rebase's own mark
                             ;; finds the rebase ("op2"), and only when it made one.
                             (= ["op" "log"] (take 2 args))
                             (let [rb   (some #(when (= "rebase" (first %)) %) @calls)
                                   mark (when rb (last rb))]
                               {:exit 0 :err ""
                                :out (cond (nil? rb) "op1"
                                           (and mark (zero? rebase-exit) (some #(str/includes? % mark) args)) "op2"
                                           (some #{"-n"} args) "op3"
                                           :else "")})
                             (some #{"(main@origin..@) & conflicts()"} args)
                             {:exit 0 :out (if conflicts? "abc" "") :err ""}
                             (some #(str/ends-with? (str %) "& ::@") args)
                             {:exit 0 :out (if holds? "tip" "") :err ""}
                             ;; nothing of origin's main past the destination under the working copy
                             (some #(str/starts-with? (str %) "heads((::@ ~ ::") args)
                             {:exit 0 :out "" :err ""}
                             :else {:exit 0 :out "op1" :err ""}))
                  land/resolve-rev (fn [_ _] (when holds? "tip"))
                  nido.platform.launch/sh! (fn [opts & argv]
                         (reset! upgraded [(:dir opts) (last argv)])
                         {:exit upgrade-exit :out "" :err "refused"})]
      {:result (#'land/restart-daemon! "tip") :calls @calls :upgraded @upgraded})))

(deftest a-landing-rebases-the-checkout-and-upgrades-the-core
  (let [{:keys [result calls upgraded]} (restart {})]
    (is (some #(= ["rebase" "-b" "@" "-d" "main@origin"] (take 5 %)) calls)
        "the services load the root checkout, so it moves onto the landing at once")
    (is (= ["/root" "nido:core:upgrade"] upgraded) "the upgrade runs from that checkout")
    (is (= {:upgraded "tip"} result))))

(deftest the-upgrade-is-the-motherships-alone
  (let [env (atom nil)]
    (with-redefs [land/mothership-checkout (constantly "/root")
                  nido.coordinator.daemon.supervisor/with-service (fn [_ _] {:installed? true})
                  jj/jj! (fn [_ & args] {:exit 0 :err ""
                                          :out (if (some #(or (= "(main@origin..@) & conflicts()" %)
                                                              (str/starts-with? (str %) "heads((::@ ~ ::")) args)
                                                 "" "op1")})
                  land/resolve-rev (fn [_ _] "tip")
                  nido.core.release/with-upgrade-lock (fn [_ f] (f))
                  nido.platform.clutch/current (constantly [:clutch {:name "mothership" :mothership? true
                                                                     :home "/home/me/.nido-mothership"
                                                                     :machine "/home/me/.nido"}])
                  nido.platform.launch/sh! (fn [opts & _] (reset! env (:env opts)) {:exit 0 :out "" :err ""})]
      (#'land/restart-daemon! "tip"))
    (is (= {"NIDO_HOME" "/home/me/.nido-mothership" "NIDO_MACHINE" "/home/me/.nido"} @env)
        "the upgrade child acts for the mothership, with the machine directory registering it,
         whatever this process's environment holds")))

;; What follows a push refuses for another clutch itself, whatever the gate before it answered.
(deftest no-other-clutch-s-services-are-upgraded-by-a-landing
  (let [calls (atom [])]
    (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "brian" :mothership? false
                                                                     :home "/m/homes/brian" :machine "/m"}])
                  land/mothership-checkout (constantly "/root")
                  nido.coordinator.daemon.supervisor/with-service (fn [_ _] {:installed? true})
                  nido.core.release/with-upgrade-lock (fn [_ f] (f))
                  jj/jj! (fn [_ & args] (swap! calls conj (vec args)) {:exit 0 :out "" :err ""})
                  nido.platform.launch/sh! (fn [& _] (swap! calls conj :upgrade) {:exit 0 :out "" :err ""})]
      (doseq [step [#'land/restart-daemon! #'land/move-dashboard!]]
        (let [r (step "tip")]
          (is (re-find #"this is clutch brian" (str (:skipped r))))
          (is (:way-out r))))
      (is (empty? @calls) "nothing is rebased and nothing upgraded"))))

(deftest gate-refuses-outside-the-mothership
  (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "brian" :mothership? false}])]
    (let [r (land/gate! "/nowhere")]
      (is (re-find #"only from the mothership" (:refused r)))
      (is (:way-out r)))))

(deftest no-nido-checkout-upgrades-nothing
  (let [{:keys [result upgraded calls]} (restart {:checkout nil})]
    (is (:skipped result))
    (is (nil? upgraded))
    (is (empty? calls))))

(deftest a-conflicting-checkout-rebase-is-undone-and-upgrades-nothing
  (doseq [opts [{:conflicts? true} {:rebase-exit 1} {:holds? false}]]
    (let [{:keys [result calls upgraded]} (restart opts)]
      (is (:failed result) (pr-str opts))
      (if (zero? (:rebase-exit opts 0))
        (is (some #(= ["op" "revert" "op2"] %) calls) (str "only the rebase's own operation is reverted " (pr-str opts)))
        (is (not-any? #(= "revert" (second %)) calls) (str "a rebase that made no operation reverts nothing " (pr-str opts))))
      (is (not-any? #(= ["op" "restore"] (take 2 %)) calls) (pr-str opts))
      (is (nil? upgraded) (pr-str opts)))))

(deftest a-refused-upgrade-fails-and-keeps-the-rebase
  (let [{:keys [result calls]} (restart {:upgrade-exit 3})]
    (is (str/includes? (:failed result) "refused"))
    (is (:way-out result))
    (is (not-any? #(#{"restore" "revert"} (second %)) calls))))

(deftest the-landing-prints-one-core-line
  (doseq [[outcome code] [[{:upgraded "abcdef"} 0]
                          [{:skipped "not installed" :way-out "w"} 0]
                          [{:failed "boom" :way-out "w"} 1]]]
    (let [ret (atom nil)
          out (with-out-str (reset! ret (#'land/report-restart! outcome)))]
      (is (= code @ret) (pr-str outcome))
      (is (= 1 (count (re-seq #"(?m)^land · core " out))) out))))

;; ── the classification, and what follows a Surface-only push ─────────────────

(deftest a-rename-names-both-of-its-paths
  (is (= ["src/a/one.clj" "src/a/two.clj"] (#'land/summary-paths "R src/a/{one.clj => two.clj}")))
  (is (= ["a/c" "a/b/c"] (#'land/summary-paths "R a/{ => b}/c")))
  (is (= ["keep"] (#'land/summary-paths "M keep"))))

(defn- build-surface-repo!
  "In `root`: `build-repo!`'s repository whose main has since gained a commit declaring a Surface
   band (app.ui.) and holding a Surface namespace, a core one and a test reaching Surface; its
   change `A` abandoned and its empty working copy on that main."
  [root]
  (build-repo! root)
  (let [wt (str (fs/path root "wt"))
        files {"canvas/bands.clj" "(ns canvas.bands)\n(Band Surface \"ui\" {:prefix [\"app.ui.\"]})\n(Band Tasks \"t\" {:prefix [\"tasks.\"]})\n"
               "src/app/ui/page.clj" "(ns app.ui.page)\n(def v 1)\n"
               "src/app/core/model.clj" "(ns app.core.model)\n"
               "test/app/ui/page_test.clj" "(ns app.ui.page-test (:require [app.ui.page]))\n"
               "test/app/core/model_test.clj" "(ns app.core.model-test (:require [app.core.model]))\n"}]
    (main-moves! wt "base2.txt" "x\n")
    (let [other (str (fs/path (fs/parent wt) (str "seed-" (random-uuid))))]
      (jj wt "workspace" "add" "--name" (str (fs/file-name other)) "-r" "main@origin" other)
      (doseq [[rel t] files]
        (fs/create-dirs (fs/parent (fs/path other rel)))
        (spit (str (fs/path other rel)) t))
      (jj other "describe" "-m" "declare the bands")
      (jj other "bookmark" "set" "main" "-r" "@")
      (jj other "git" "push" "-b" "main")
      (jj wt "workspace" "forget" (str (fs/file-name other)))
      (jj wt "git" "fetch"))
    ;; `build-repo!`'s own change writes a.txt, which is in no band: start A afresh on the new main.
    (jj wt "abandon" "@-")
    (jj wt "rebase" "-b" "@" "-d" "main@origin")))

(defn- surface-repo!
  "A repository like `repo!` whose main declares a Surface band (app.ui.) and holds a Surface
   namespace, a core one and a test reaching Surface (`build-surface-repo!`, copied); its
   worktree's change `A` writes `path`."
  [path text]
  (let [wt (copy-of! ::surface-repo build-surface-repo!)]
    (fs/create-dirs (fs/parent (fs/path wt path)))
    (spit (str (fs/path wt path)) text)
    (jj wt "describe" "-m" "A")
    (jj wt "new")
    wt))

(deftest a-surface-only-arc-runs-the-tests-that-reach-surface
  (let [wt    (surface-repo! "src/app/ui/page.clj" "(ns app.ui.page)\n(def v 2)\n")
        tests (atom ::unset)
        {:keys [result]} (run-gate wt nil :tests tests)]
    (is (:landed result))
    (is (true? (get-in result [:footprint :surface-only?])))
    (is (= '[app.ui.page-test] @tests) "the gate runs exactly the tests whose requires reach Surface")))

(deftest an-arc-touching-anything-else-runs-the-whole-suite
  (let [wt    (surface-repo! "src/app/core/model.clj" "(ns app.core.model)\n(def m 1)\n")
        tests (atom ::unset)
        {:keys [result]} (run-gate wt nil :tests tests)]
    (is (:landed result))
    (is (false? (get-in result [:footprint :surface-only?])))
    (is (= :skip-fukan @tests) "all of it but the tests that start a real fukan")))

(deftest an-arc-touching-what-the-fukan-tests-exercise-runs-them
  (doseq [[path text] [["src/nido/review/x.clj" "(ns nido.review.x)\n"]
                       ["src/nido/design/x.clj" "(ns nido.design.x)\n"]
                       ["src/nido/coordinator/record/fabric.clj" "(ns nido.coordinator.record.fabric)\n"]
                       ["test/nido/review/x_test.clj" "(ns nido.review.x-test)\n"]
                       ["bb.edn" "{}\n"]]]
    (testing path
      (let [tests (atom ::unset)]
        (is (:landed (:result (run-gate (surface-repo! path text) nil :tests tests))))
        (is (nil? @tests) "the whole suite"))))
  (testing "paths that cannot be listed"
    (with-redefs [land/arc-paths (constantly nil)]
      (is (true? (#'land/needs-fukan? "/x" "tip"))))))

(deftest what-the-gate-asks-of-the-suite
  (let [argv (fn [tests] (with-redefs [land/run-job! (fn [_ _ _ argv] argv)] (#'land/run-tests "/x" tests)))]
    (is (= ["bb" "nido:test"] (argv nil)))
    (is (= ["bb" "nido:test" ":suite" ":own" ":skip-fukan" "true"] (argv :skip-fukan)))
    (is (= ["bb" "nido:test" ":namespaces" "[a b]"] (argv '[a b])))))

(defn- move [{:keys [checkout rebase exit] :or {checkout "/root" exit 0}}]
  (let [events (atom [])]
    (with-redefs [land/mothership-checkout (fn [] checkout)
                  land/not-upgradable (constantly nil)
                  land/rebase-checkout! (fn [_ _] (swap! events conj :rebase) rebase)
                  nido.platform.launch/sh! (fn [opts & argv] (swap! events conj [:run (:dir opts) (vec argv)])
                                             {:exit exit :out (if (zero? exit) "" "dashboard move REFUSED — x") :err ""})
                  land/restart-daemon! (fn [l] (swap! events conj [:upgrade l]) {:upgraded l})]
      {:result (#'land/move-dashboard! "tip") :events @events})))

(deftest a-surface-only-landing-moves-the-dashboard-alone
  (let [{:keys [result events]} (move {})]
    (is (= {:dashboard-moved "tip"} result))
    (is (= [:rebase [:run "/root" ["bb" "--config" "/root/bb.edn" "nido:core:upgrade" ":only" "dashboard"]]] events)
        "the checkout is rebased, then the dashboard alone is moved from it; no core upgrade runs")))

(deftest a-dashboard-move-that-fails-is-the-landings-failure-with-no-core-upgrade
  (let [{:keys [result events]} (move {:exit 1})]
    (is (re-find #"dashboard was not moved" (:failed result)))
    (is (:way-out result))
    (is (not-any? #(and (vector? %) (= :upgrade (first %))) events) "the core is not upgraded in its place")))

(deftest a-failed-rebase-moves-no-dashboard
  (let [{:keys [result events]} (move {:rebase {:failed "conflicts" :way-out "w"}})]
    (is (:failed result))
    (is (= [:rebase] events))))

(deftest the-step-after-the-push-follows-the-footprint
  (let [asked (atom nil)]
    (with-redefs [land/move-dashboard! (fn [l] (reset! asked [:move l]) {:dashboard-moved l})
                  land/restart-daemon! (fn [l] (reset! asked [:upgrade l]) {:upgraded l})]
      (#'land/after-push! "tip" {:surface-only? true :tests '[a]})
      (is (= [:move "tip"] @asked))
      (#'land/after-push! "tip" {:surface-only? false :why "x"})
      (is (= [:upgrade "tip"] @asked))
      (#'land/after-push! "tip" nil)
      (is (= [:upgrade "tip"] @asked) "no classification is not Surface-only"))))

(deftest the-landing-says-what-followed-the-push
  (let [line (fn [o] (with-out-str (#'land/report-restart! o)))]
    (is (re-find #"(?m)^land · dashboard moved onto 0123456789ab · core not upgraded$"
                 (line {:dashboard-moved "0123456789abcdef"})))
    (is (re-find #"(?m)^land · core upgraded onto tip$" (line {:upgraded "tip"})))
    (is (= 1 (#'land/report-restart! {:failed "x" :way-out "w"})))))

(deftest a-hex-commit-id-reaches-the-gate-as-written
  ;; EDN reads 59e79580 as a number — Infinity — and the landing refused "could not be read".
  (doseq [rev ["59e79580" "c6573047" "qkrxzlww"]]
    (let [seen (atom nil)]
      (with-redefs [land/gate! (fn [& args] (reset! seen (vec args)) {:refused "stop here" :way-out "w"})]
        (with-out-str (land/land ":cwd" "/nowhere" ":rev" rev)))
      (is (= rev (second @seen)) rev))))

(deftest a-landing-rebases-nothing-while-another-upgrade-holds-the-lock
  (let [calls (atom [])]
    (with-redefs [land/mothership-checkout (constantly "/root")
                  nido.coordinator.daemon.supervisor/with-service (fn [_ _] {:installed? true})
                  nido.core.release/with-upgrade-lock (fn [_ _] {:refused "another upgrade of this clutch runs (pid 42)" :held-by 42})
                  jj/jj! (fn [_ & args] (swap! calls conj (vec args)) {:exit 0 :out "" :err ""})
                  nido.platform.launch/sh! (fn [& _] (swap! calls conj :upgrade) {:exit 0 :out "" :err ""})]
      (let [r (#'land/restart-daemon! "tip")]
        (is (re-find #"pid 42" (:failed r)) "it says which process holds the lock")
        (is (:way-out r))
        (is (empty? @calls) "and rebases and upgrades nothing")))))
