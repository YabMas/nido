(ns tasks.nido-land-gate-test
  "The landing gate lands one named revision from a workspace of its own, refuses before it pushes
   anything it cannot show, and leaves every other workspace's commits where they were."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.record.fabric :as rf]
            [nido.platform.jj :as jj]
            [nido.review.cwd :as rcwd]
            [nido.review.implementation :as impl]
            [babashka.http-client :as http]
            [nido.platform.process :as proc]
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
    (is (= {:outcome nil :objections #{}} before))
    (swap! records conj {:id "e2" :subject "d" :verdict :holds})
    (is (= before (seen)) "an approval refuses no landing")
    (doseq [r [{:id "e3" :subject "c" :verdict :fails} {:id "f1" :aim "c" :against :truth}]]
      (let [was (seen)]
        (swap! records conj r)
        (is (not= was (seen)) (pr-str r))))
    (testing "what cannot be read has the check run again"
      (with-redefs [land/coords (fn [& _] (throw (ex-info "x" {})))]
        (is (not= (#'land/review-seen "/w" "/w") (#'land/review-seen "/w" "/w")))))))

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
    (is (= '[app.ui.page] (get-in result [:footprint :seeds])))
    (is (= '[app.ui.page-test] @tests) "the gate runs exactly the tests whose requires reach Surface")))

(deftest an-arc-touching-anything-else-runs-the-whole-suite
  (let [wt    (surface-repo! "src/app/core/model.clj" "(ns app.core.model)\n(def m 1)\n")
        tests (atom ::unset)
        {:keys [result]} (run-gate wt nil :tests tests)]
    (is (:landed result))
    (is (false? (get-in result [:footprint :surface-only?])))
    (is (nil? @tests) "no set named: the whole suite")))

(defn- in-place [{:keys [ask checkout rebase seeds] :or {checkout "/root" seeds '[app.ui.page]}}]
  (let [events (atom [])]
    (with-redefs [land/mothership-checkout (fn [] checkout)
                  land/not-upgradable (constantly nil)
                  land/rebase-checkout! (fn [_ _] (swap! events conj :rebase) rebase)
                  land/ask-reload! (fn [s] (swap! events conj [:ask s]) ask)
                  land/end-process! (fn [pid] (swap! events conj [:end pid]))
                  land/restart-daemon! (fn [l] (swap! events conj [:upgrade l]) {:upgraded l})]
      {:result (#'land/reload-in-place! "tip" seeds) :events @events})))

(deftest a-confirmed-reload-restarts-nothing
  (let [{:keys [result events]} (in-place {:ask {:confirmed '[app.ui.page]}})]
    (is (= {:reloaded '[app.ui.page]} result))
    (is (= [:rebase [:ask '[app.ui.page]]] events) "the seeds are asked for, and no upgrade runs")))

(deftest an-unconfirmed-reload-ends-the-dashboard-it-asked-then-upgrades
  (let [{:keys [result events]} (in-place {:ask {:unconfirmed "boom" :pid 4242}})]
    (is (= [:rebase [:ask '[app.ui.page]] [:end 4242] [:upgrade "tip"]] events)
        "the process asked is ended before the upgrade runs")
    (is (= {:upgraded "tip" :unconfirmed "boom" :ended 4242} result)))
  (let [{:keys [events]} (in-place {:ask {:unconfirmed "no pid"}})]
    (is (= [:rebase [:ask '[app.ui.page]] [:upgrade "tip"]] events)
        "nothing was asked of a dashboard whose pid was not read, so nothing is ended")))

(deftest a-failed-rebase-asks-for-no-reload
  (let [{:keys [result events]} (in-place {:rebase {:failed "conflicts" :way-out "w"}})]
    (is (:failed result))
    (is (= [:rebase] events))))

(deftest the-step-after-the-push-follows-the-footprint
  (let [asked (atom nil)]
    (with-redefs [land/reload-in-place! (fn [l s] (reset! asked [:reload l s]) {:reloaded s})
                  land/restart-daemon! (fn [l] (reset! asked [:upgrade l]) {:upgraded l})]
      (#'land/after-push! "tip" {:surface-only? true :seeds '[a]})
      (is (= [:reload "tip" '[a]] @asked))
      (#'land/after-push! "tip" {:surface-only? false :why "x"})
      (is (= [:upgrade "tip"] @asked))
      (#'land/after-push! "tip" nil)
      (is (= [:upgrade "tip"] @asked) "no classification is not Surface-only"))))

(deftest asking-the-dashboard-confirms-only-a-reload-it-reports
  (let [posted (atom nil)
        ask (fn [get-r post-r]
              (with-redefs [http/get (fn [_ _] (if (instance? Exception get-r) (throw get-r) get-r))
                            http/post (fn [_ opts] (reset! posted opts)
                                        (if (instance? Exception post-r) (throw post-r) post-r))]
                (#'land/ask-reload! '[app.ui.page])))
        pid {:status 200 :body "{:pid 77}"}]
    (is (= {:confirmed '[app.ui.page]} (ask pid {:status 200 :body "{:reloaded [app.ui.page]}"})))
    (is (= {:namespaces '[app.ui.page]} (clojure.edn/read-string (:body @posted)))
        "only the names cross")
    (is (= 77 (:pid (ask pid {:status 500 :body "{:failed app.ui.page :why \"boom\" :reloaded []}"}))))
    (is (:unconfirmed (ask pid {:status 500 :body "{:failed app.ui.page :why \"boom\" :reloaded []}"})))
    (let [refused (ask pid {:status 409 :body "{:refused app.ui.page :why \"out of shape\"}"})]
      (is (= 77 (:pid refused)) "a refusal is unconfirmed")
      (is (re-find #"refused the reload at app.ui.page: out of shape" (:unconfirmed refused))))
    (is (:unconfirmed (ask pid {:status 200 :body "{:refused app.ui.page :why \"x\" :reloaded []}"}))
        "a refusal is never read as a confirmation, whatever else it carries")
    (is (= 77 (:pid (ask pid (ex-info "timed out" {})))) "a request never answered is unconfirmed")
    (is (= 77 (:pid (ask pid {:status 200 :body "not edn {"}))))
    (is (= {:unconfirmed "the dashboard did not answer with its pid, so no reload was asked"}
           (ask (ex-info "refused" {}) nil)))))

(deftest ending-the-dashboard-returns-only-once-it-has-exited
  (let [child (p/process ["sleep" "60"])
        pid   (.pid (:proc child))]
    (#'land/end-process! pid)
    (is (not (proc/process-alive? pid)))))

(deftest the-landing-says-what-followed-the-push
  (let [line (fn [o] (with-out-str (#'land/report-restart! o)))]
    (is (re-find #"(?m)^land · dashboard reloaded in place .*core not upgraded$" (line {:reloaded '[a b]})))
    (is (re-find #"(?m)^land · dashboard reload not confirmed · boom · ended dashboard pid 9 · core upgraded onto tip$"
                 (line {:upgraded "tip" :unconfirmed "boom" :ended 9})))))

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
