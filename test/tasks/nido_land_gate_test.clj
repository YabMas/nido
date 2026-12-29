(ns tasks.nido-land-gate-test
  "The landing gate lands one named revision from a workspace of its own, refuses before it pushes
   anything it cannot show, and leaves every other workspace's commits where they were."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.agent :as agent]
            [nido.coordinator.record.fabric :as rf]
            [nido.core.client]
            [nido.core.domain]
            [nido.core.landing :as core-landing]
            [nido.core.policy :as policy]
            [nido.platform.runtime :as runtime]
            [nido.platform.core :as core]
            [nido.boot.jobs]
            [nido.session.lifecycle :as lifecycle]
            [nido.platform.project :as project]
            [nido.platform.jj :as jj]
            [nido.review.cwd :as rcwd]
            [nido.review.implementation :as impl]
            [nido.review.launch :as review-launch]
            [nido.platform.launch]
            [nido.platform.vcs-guard :as vcs-guard]
            [nido.test.repos :as repos]
            [nido.platform.test-slot :as test-slot]
            [nido.core.release]
            [nido.platform.enclosure.container]
            [nido.test.enclosure-driver]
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

(def ^:private said-of "The real one, which the fixture below replaces." nido.core.release/readings-prepared)

(use-fixtures :each
  (fn [t]
    ;; every landing's data was made, but where a test says otherwise
    (try (with-redefs [nido.core.release/readings-prepared (fn [_ c] {:groups "g" :onto c})] (t))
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

(defn- check-report
  "The landing check's answer as its process leaves it: exit 0, or the claims question refusing."
  [code & {:as found}]
  (if (map? code)
    code
    {:exit code :report {:checks [{:check :standing :code 0} (merge {:check :claims :code code} found)]
                         :words  (if (zero? code) "" "land:check REFUSED · what it names")}}))

(defn- test-report
  "A finished test run's answer: exit 0, or one child failing the tests named."
  [code & failing]
  (if (map? code)
    code
    {:exit code :report {:exit code
                         :children [{:child "bb shard 1/1" :exit code
                                     :unnamed-failure (boolean (and (not= 0 code) (empty? failing)))}]
                         :failing (vec failing)}}))

(defn- run-gate
  "Prepare `wt`'s change, `r` the revision named (nil for none), and run the gate over what that
   answered. `on-test` runs in place of bb nido:test with the landing's directory and returns its
   exit code or whole answer, `check-exit` in place of bb nido:land:check, whose
   report says it left `left`; `gate` is merged into what the gate is handed. :result is how it ended."
  [wt r & {:keys [on-test on-check check-exit tests ledger review admit rejudge gate left asks]
           :or {on-test (constantly 0) on-check (constantly nil) check-exit 0 ledger (constantly nil)
                review (constantly "seen") admit (constantly nil)
                rejudge (fn [& _] (throw (ex-info "no judge was to be asked" {})))}}]
  (let [checked (atom nil)
        result  (atom nil)
        out     (with-redefs [land/run-tests (fn [dir ts] (when tests (swap! tests (fnil conj []) ts)) (test-report (on-test dir)))
                              land/run-check (fn [dir ws-cwd ask?] (reset! checked [dir ws-cwd]) (when asks (swap! asks conj ask?)) (on-check dir)
                                               (cond-> (check-report (if (fn? check-exit) (check-exit) check-exit))
                                                 left (assoc-in [:report :left] left)))
                              land/rejudge-copy! rejudge
                              land/ledger-check ledger
                              land/review-seen review]
                  (with-out-str
                    (let [p (if r (land/prepare! wt r) (land/prepare! wt))]
                      (reset! result (if (:ready p) (land/gate! wt (merge p {:admit! admit} gate)) p)))))]
    {:result @result :landed (:commit @result) :out out :checked @checked}))

(defn- workspaces [wt] (set (str/split-lines (jj wt "workspace" "list" "-T" "name ++ \"\\n\""))))

;; ── the gate ─────────────────────────────────────────────────────────────────

(deftest a-named-revision-lands-without-what-the-worktree-gained-since
  (let [wt     (repo!)
        sealed (rev wt "@-")
        tested (atom nil)
        {:keys [landed out checked]}
        (run-gate wt sealed
                  :on-test (fn [dir]
                             ;; the agent keeps editing while the landing tests
                             (spit (str (fs/path wt "late.txt")) "late\n")
                             (reset! tested (set (map str (fs/list-dir dir))))
                             0))]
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
        (is (= :landed (:outcome result)) (pr-str result out))
        (is (not= wt dir) "asked of the landing's own copy")
        (is (= ["r1" :answered] [(:run outcome) (:lens outcome)]))
        (is (= outcome (edn/read-string (:outcome by-seen))))))))

(deftest pointing-main-for-the-push-is-not-heard-as-a-review-speaking
  ;; the change's base is read off local main, which the push points at the change's own tip: read
  ;; then, the review of the change is another's, and the gate asked again without end
  (let [wt     (repo!)
        fabric (str (fs/path (fs/parent wt) "fabric"))
        seen   land/review-seen
        kept   (atom 0)]
    (with-redefs [rf/project-fabric-dir    (constantly fabric)
                  rf/read-project-records  (constantly [])
                  rcwd/project+ws-from-cwd (constantly nil)
                  land/coords              (fn [files _] ["p" files])
                  impl/read-change!        (fn [_] {:tip {:status :read :nodes [] :digests {} :flags {}}
                                                    :change (impl/change wt)
                                                    :agenda {:claims [] :unaccounted []}})]
      (impl/review! {:project "p" :worktree wt :run "r1" :lens (fn [& _] [])})
      ;; a newer review of another change, whose commits jj no longer holds
      (let [d (fs/path fabric "review" "r2")]
        (fs/create-dirs d)
        (spit (str (fs/path d "outcome.edn"))
              (pr-str {:base (str/join (repeat 40 "a")) :tip (str/join (repeat 40 "b")) :files ["other.txt"]
                       :status :converged :lens :answered :gaps [] :raised [] :run "r2"
                       :at (+ 1000 (System/currentTimeMillis))})))
      (let [{:keys [result out]}
            (run-gate wt nil :review seen
                      :gate {:keep! (fn [_] (when (< 2 (swap! kept inc))
                                              (throw (ex-info "the gate goes round without end" {}))))})]
        (is (= :landed (:outcome result)) (pr-str result out))
        (is (= 1 @kept) "one round: no review spoke")
        (is (= (:commit result) (rev wt "main@origin")))))))

(deftest a-landing-the-check-refuses-takes-no-slot-and-runs-no-suite
  (let [wt     (repo!)
        before (rev wt "main@origin")
        tested (atom 0)
        {:keys [result out]} (run-gate wt nil :check-exit 1 :on-test (fn [_] (swap! tested inc) 0))]
    (is (= [:needs-work :check-refused] ((juxt :outcome :cause) result)))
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
        (is (= :landed (:outcome result)) out)
        (is (= (if moves? [:check :slot :check :test] [:check :slot :test]) @events))
        (is (= checks (count (filter #{:check} @events))))))))

(deftest a-design-that-stopped-standing-during-the-suite-is-not-pushed
  ;; whichever landing it is: the working copy's, or a named revision, as the chat's Publish lands
  (doseq [named? [false true]]
    (let [wt     (repo!)
          before (rev wt "main@origin")
          {:keys [result]} (run-gate wt (when named? (rev wt "@-"))
                                     :ledger (constantly {:outcome :needs-work :cause :check-refused :words "w"}))]
      (is (= :check-refused (:cause result)))
      (is (= before (rev wt "main@origin"))))))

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
          (do (is (= :check-refused (:cause result)))
              (is (= before (rev wt "main@origin"))))
          (is (= :landed (:outcome result))))))))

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
                      :left     {:elsewhere #{"a/theirs"} :known #{"a/theirs" "a/ours" "a/its-old-id"}}
                      :on-check (fn [_] (swap! events conj :check))
                      :on-test  (fn [_] (swap! events conj :test)
                                  (swap! newest assoc-in [:objections "f1"] about) 0))]
        (is (= :landed (:outcome result)) out)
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
                      :left     {:elsewhere #{"a/theirs"} :known #{"a/theirs" "a/ours" "a/its-old-id"}}
                      :on-check (fn [_] (swap! events conj :check)
                                  (swap! newest assoc-in [:objections "f1"] about))
                      :on-test  (fn [_] (swap! events conj :test) 0))]
        (is (= :landed (:outcome result)) out)
        (is (= (cond-> [:check :test] again? (conj :check)) @events))))))

(deftest what-a-check-leaves-unread-or-unwritten-excuses-no-objection
  (let [left (fn [report] (:left (#'land/check-answer {:exit 0 :report (merge {:checks [{:check :claims :code 0}]} report)})))]
    (is (nil? (left {})) "nothing written")
    (is (nil? (left {:left #{"a"}})) "of another shape")
    (is (nil? (left {:left {:elsewhere ["a"]}})) "nor of another shape inside")
    (is (= {:elsewhere #{"a"} :known #{"a" "b"}} (left {:left {:elsewhere #{"a"} :known #{"a" "b"}}})))
    (doseq [about ["a/b" "a"]]
      (is (#'land/spoken-since? {:objections {}} {:objections {"r" about}} nil) "so any objection counts"))
    (is (#'land/spoken-since? {:objections {}} {:objections {"r" "a/b"}} {:elsewhere #{} :known nil})
        "nor does an id nobody named excuse one where main was not read")
    (is (#'land/spoken-since? {:objections {}} (str (random-uuid)) nil) "a reading that could not be made")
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
    (is (= {:outcome "nil" :objections {}} before))
    (is (= before (edn/read-string (pr-str before))) "kept as it is between a landing's two steps")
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
                     (with-redefs [land/run-tests (fn [_ _] (reset! handed (deref #'land/*hold-env*)) (test-report 0))
                                   land/run-check (fn [_ _ _] (check-report 0))]
                       (land/gate! wt (assoc (land/prepare! wt) :admit! (constantly nil))))))]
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
        (is (= :landed (:outcome result)) (str out))
        (is (not= before (rev wt "main@origin")))
        (is (= "m" (jj wt "file" "show" "-r" "main@origin" "m.txt")) "onto the main it fetched holding the slot")
        (is (str/includes? (str out) "land · holding the test slot"))
        (is (seq (get @handed "NIDO_TEST_SLOT_LEASE")) "its inner bb nido:test runs under its hold")
        (is (= [] (#'test-slot/read-records)) "and the slot is released once the push is answered"))
      (finally (deliver release true)))))

(deftest a-landing-started-under-another-process-s-hold-lands-nothing
  ;; That hold may end before origin answers, or cover a sibling landing, so it is not the landing's.
  (let [wt     (repo!)
        before (rev wt "main@origin")
        getenv @#'test-slot/*getenv*
        tested (atom 0)]
    (test-slot/with-slot {:worktree "/elsewhere" :command "a suite"} {}
      (fn [hold]
        ;; its pid is this process's own, as it may be where each runs in a container of its own
        (let [lease (test-slot/hold-env hold)
              {:keys [result out]}
              (with-redefs-fn {#'test-slot/*getenv* (fn [k] (or (get lease k) (getenv k)))}
                #(run-gate wt nil :on-test (fn [_] (swap! tested inc) 0)))]
          (is (= [:interrupted :not-started] ((juxt :outcome :cause) result)) out)
          (is (str/includes? (:words result) "a suite in /elsewhere"))
          (is (zero? @tested))
          (is (not (str/includes? out "holding the test slot"))))))
    (is (= before (rev wt "main@origin")) "nothing was pushed")))

(deftest a-landing-named-no-revision-brings-the-worktree-onto-main
  (let [wt (repo!)
        _  (main-moves! wt "m.txt" "m\n")
        {:keys [result out]} (run-gate wt nil)]
    (is (= :landed (:outcome result)) out)
    (is (some? (#'land/resolve-rev wt "main@origin & ::@")) "origin's main is an ancestor of the worktree")
    (is (= "" (jj wt "diff" "--summary" "-r" "main@origin..@")) "nothing it landed is carried again")))

(deftest a-conflict-in-any-commit-the-worktree-s-rebase-moved-is-named
  ;; [landing-rewrites-only-its-own]
  (testing "one standing above the working copy, and one on a commit the landing emptied"
    (let [wt (repo!)
          on (fn [r path message]
               (jj wt "new" r)
               (spit (str (fs/path wt path)) "ours\n")
               (jj wt "describe" "-m" message))
          at (rev wt "@-")]
      (jj wt "describe" "-m" "here")
      (let [here (jj wt "log" "--no-graph" "-r" "@" "-T" "change_id")]
        (on "@" "m.txt" "above")
        (on at "n.txt" "beside")
        (jj wt "edit" here))
      (main-moves! wt "a.txt" "a\n")
      (main-moves! wt "m.txt" "m\n")
      (main-moves! wt "n.txt" "n\n")
      (let [out (with-out-str (#'land/rejoin-worktree! wt))]
        (is (= #{"m.txt" "n.txt"} (set (re-seq #"[mn]\.txt" out))) out))
      (testing "and what jj cannot list of them is said, beside what it can"
        (let [jj-out @#'land/jj-out
              failing (fn [fails? f]
                        (with-redefs [land/jj-out (fn [dir & args] (when-not (fails? args) (apply jj-out dir args)))] (f)))
              paths  #(#'land/conflicted-paths wt "all()")
              lists? #(= "resolve" (first %))
              one    (let [n (atom 0)] (failing #(and (lists? %) (= 1 (swap! n inc))) paths))
              none   (failing lists? paths)
              blind  (failing (fn [args] (some #(str/includes? (str %) "conflicts()") args))
                              #(with-out-str (#'land/rejoin-worktree! wt)))]
          (is (= 1 (count (set (re-seq #"[mn]\.txt" one)))) one)
          (is (re-find #"could not list the paths conflicted in [0-9a-f]{12}$" one))
          (is (re-find #"could not list the paths conflicted in [0-9a-f]{12}, [0-9a-f]{12}$" none))
          (is (re-find #"not cleanly on main: it was rebased, and whether that left conflicts is not known" blind)))))))

(deftest a-change-main-already-holds-is-nothing-to-land
  (let [wt (repo!)
        _  (main-moves! wt "a.txt" "a\n")
        before (rev wt "main@origin")
        {:keys [result]} (run-gate wt (rev wt "@-"))]
    (is (= [:needs-work :nothing-to-land] ((juxt :outcome :cause) result)))
    (is (= before (rev wt "main@origin")) "nothing was pushed")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-change-main-already-contains-is-nothing-to-land-not-an-interruption
  ;; origin's main already holds the revision itself, so main@origin..rev is empty: there is
  ;; nothing to copy, which is no failure to copy — retrying it would find nothing new.
  (let [wt     (repo!)
        before (rev wt "main@origin")
        {:keys [result]} (run-gate wt before)]
    (is (= [:needs-work :nothing-to-land] ((juxt :outcome :cause) result)))
    (is (= before (rev wt "main@origin")) "nothing was pushed")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-change-that-conflicts-with-main-is-refused-and-leaves-the-worktree
  (let [wt     (repo!)
        _      (main-moves! wt "a.txt" "different\n")
        sealed (rev wt "@-")
        {:keys [result]} (run-gate wt sealed)]
    (is (= :conflict (:cause result)))
    (is (str/includes? (:words result) "conflicts with origin's main: a.txt"))
    (is (= sealed (rev wt "@-")) "the worktree's commits are untouched")
    (is (= "" (jj wt "log" "--no-graph" "-r" "conflicts()" "-T" "change_id")) "no copy is left behind")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-red-run-abandons-the-copy-and-pushes-nothing
  (doseq [opts [{:on-test (constantly 1)} {:check-exit 1}]]
    (let [wt     (repo!)
          main   (rev wt "main@origin")
          sealed (rev wt "@-")
          {:keys [result]} (apply run-gate wt sealed (mapcat identity opts))]
      (is (= :needs-work (:outcome result)) (pr-str opts))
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
    (is (= :landed (:outcome result)) out)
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
        (is (= :landed (:outcome result)) out)
        (is (= (:commit result) (rev wt "main@origin")))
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
        (is (= :conflict (:cause result)) out)
        (is (= main (rev wt "main@origin")) "nothing is pushed")))))

(deftest an-undescribed-change-is-refused
  (let [wt (repo!)]
    (jj wt "describe" "-r" "@-" "-m" "")
    (is (str/includes? (:words (:result (run-gate wt (rev wt "@-")))) "no description"))))

(deftest in-the-runtime-a-landing-whose-signer-does-not-sign-pushes-nothing
  ;; decision 18: no signer answers where the suite runs
  (let [wt (repo!) before (rev wt "main@origin") tested (atom 0)
        {:keys [result]} (with-redefs [vcs-guard/active? (constantly true) vcs-guard/sign-program "/nonexistent/nido-sign"]
                           (run-gate wt nil :on-test (fn [_] (swap! tested inc) 0)))]
    (is (= [:interrupted :unreadable] ((juxt :outcome :cause) result)) "nothing is learnt of the change: it is tried again")
    (is (str/includes? (str (:words result)) "nothing lands unsigned"))
    (is (= [before 0] [(rev wt "main@origin") @tested]))))

(deftest a-commit-left-unsigned-refuses-the-landing-before-its-suite-naming-it
  (let [wt (repo!)
        ;; whatever the host's own configuration signs with
        _ (jj wt "config" "set" "--repo" "signing.behavior" "drop")
        before (rev wt "main@origin") tested (atom 0) signs (atom [])
        jj! jj/jj!
        {:keys [result]} (with-redefs [land/unsignable (constantly nil)
                                       land/sign-refusal (let [f @#'land/sign-refusal]
                                                           (fn [dir set*]
                                                             (with-redefs [vcs-guard/active? (constantly true)
                                                                           jj/jj! (fn [d & args]
                                                                                    (if (= "sign" (first args))
                                                                                      (do (swap! signs conj args) {:exit 1 :out "" :err "the clutch's signer nido-c-signer does not answer"})
                                                                                      (with-redefs [vcs-guard/active? (constantly false)] (apply jj! d args))))]
                                                               (f dir set*))))]
                           (run-gate wt nil :on-test (fn [_] (swap! tested inc) 0)))]
    (is (= 1 (count @signs)) "it is asked to be signed first")
    (is (re-find #"unsigned.*\"A\" \(unsigned\).*nido-c-signer does not answer" (str (:words result))) (pr-str result))
    (is (= [before 0] [(rev wt "main@origin") @tested]))
    (is (= #{"default"} (workspaces wt)))))

(deftest only-a-good-signature-is-one
  (is (= [] (land/unsigned-of "abc good A title\n")))
  (is (= ["b \"B\" (unsigned)" "c \"\" (signature bad)" "d \"x y\" (signature unknown)"]
         (land/unsigned-of "a good A\nb none B\nc bad \nd unknown x y")))
  (is (= [] (land/unsigned-of "")))
  (is (nil? (land/unsigned-of nil)) "what jj could not say is not signed"))

(deftest no-step-of-a-landing-restores-the-repository
  (is (not (re-find #"\"op\"\s+\"restore\"" (slurp "src/tasks/nido_land.clj")))))

;; ── the rerun, and what a run that gave no answer is ────────────────────────

(def ^:private t1 {:ns "app.a-test" :test "one"})
(def ^:private t2 {:ns "app.b-test" :test nil})

(deftest failed-tests-are-run-once-more-and-no-other
  (testing "passing then: landed, named flaky"
    (let [wt (repo!) tests (atom nil) runs (atom [(test-report 1 t1 t2) (test-report 0)])
          {:keys [result]} (run-gate wt nil :tests tests :on-test (fn [_] (let [r (first @runs)] (swap! runs rest) r)))]
      (is (= :landed (:outcome result)))
      (is (= '[:skip-fukan {:tests [app.a-test/one app.b-test]}] @tests))
      (is (= [{:ns "app.a-test" :test "one"} {:ns "app.b-test" :test "(whole namespace)"}] (:flaky result)))
      (is (core-landing/outcome? result) "what the core keeps")))
  (testing "failing again: the change's to fix"
    (let [wt (repo!) tests (atom nil) main (rev wt "main@origin")
          {:keys [result]} (run-gate wt nil :tests tests :on-test (fn [_] (test-report 1 t1)))]
      (is (= [:needs-work :tests-red] ((juxt :outcome :cause) result)))
      (is (str/includes? (:words result) "app.a-test/one"))
      (is (= 2 (count @tests)) "once more, and only once")
      (is (= main (rev wt "main@origin"))))))

(deftest a-run-naming-failures-beside-an-unanswered-child-reruns-them
  (let [killed  {:child "jvm" :exit -1 :unnamed-failure true}
        unnamed {:child "bb shard 2/2" :exit 1 :unnamed-failure true}
        first   (fn [& more] {:exit 1 :report {:exit 1 :failing [t1]
                                               :children (into [{:child "bb shard 1/1" :exit 1 :unnamed-failure false}] more)}})
        gate    (fn [& answers]
                  (let [tests (atom nil) runs (atom answers)
                        {:keys [result]} (run-gate (repo!) nil :tests tests
                                                   :on-test (fn [_] (let [r (clojure.core/first @runs)] (swap! runs rest) r)))]
                    [((juxt :outcome :cause) result) (count @tests)]))]
    (testing "passing on the rerun, with a child that never finished: nothing refused, nothing answered"
      (is (= [[:interrupted :died] 2] (gate (first killed) (test-report 0)))))
    (testing "failing again beside it: refused"
      (is (= [[:needs-work :tests-red] 2] (gate (first killed) (test-report 1 t1)))))
    (testing "failing again beside a child that rerun names nothing of: refused"
      (is (= [[:needs-work :tests-red] 2]
             (gate (test-report 1 t1) {:exit 1 :report {:exit 1 :failing [t1] :children [killed]}}))))
    (testing "a finished child naming no test beside them: red, its named failures still run again"
      (is (= [[:needs-work :tests-red] 2] (gate (first unnamed) (test-report 0)))))
    (testing "the rerun throwing: red where a finished child named no test, else nothing learnt"
      (let [boom #(throw (ex-info "no temporary directory" {}))
            gate (fn [answer]
                   (let [runs (atom 0)]
                     ((juxt :outcome :cause)
                      (:result (run-gate (repo!) nil :on-test (fn [_] (if (= 1 (swap! runs inc)) answer (boom))))))))]
        (is (= [:needs-work :tests-red] (gate (first unnamed))))
        (is (= [:interrupted :unreadable] (gate (test-report 1 t1))))))
    (testing "a finished child naming no test beside one that never finished: red"
      (is (= [[:needs-work :tests-red] 1]
             (gate {:exit 1 :report {:exit 1 :failing [] :children [killed unnamed]}}))))
    (testing "a child that exited above 128 naming no test ran to an exit: red"
      (is (= [[:needs-work :tests-red] 1]
             (gate {:exit 1 :report {:exit 1 :failing [] :children [{:child "jvm" :exit 200 :unnamed-failure true}]}}))))))

(deftest a-run-cut-off-still-reruns-what-it-named-failing
  (doseq [[label cut cause] [["out of its budget" {:timed-out? true} :timed-out]
                             ["with no exit"      {:why "killed"}   :died]]]
    (testing label
      (let [tests (atom nil) runs (atom [(merge cut {:report {:failing [t1] :children [{:child "jvm" :exit -1}]}})
                                         (test-report 0)])
            {:keys [result]} (run-gate (repo!) nil :tests tests
                                       :on-test (fn [_] (let [r (first @runs)] (swap! runs rest) r)))]
        (is (= '[:skip-fukan {:tests [app.a-test/one]}] @tests) "the named failure is run once more")
        (is (= [:interrupted cause] ((juxt :outcome :cause) result)) "what was cut off stays unanswered"))))
  (testing "failing again: refused"
    (let [tests (atom nil) runs (atom [{:timed-out? true :report {:failing [t1] :children []}} (test-report 1 t1)])
          {:keys [result]} (run-gate (repo!) nil :tests tests
                                     :on-test (fn [_] (let [r (first @runs)] (swap! runs rest) r)))]
      (is (= [:needs-work :tests-red] ((juxt :outcome :cause) result)))
      (is (= 2 (count @tests))))))

(deftest a-run-that-names-no-failing-test-is-not-run-again
  (let [tests (atom nil)
        {:keys [result]} (run-gate (repo!) nil :tests tests :on-test (constantly 1))]
    (is (= [:needs-work :tests-red] ((juxt :outcome :cause) result)))
    (is (= 1 (count @tests)))))

(deftest an-attempt-nobody-answered-is-interrupted
  (doseq [[label opts cause]
          [["the suite's Job did not run"  {:on-test (constantly {:why "the core was down"})} :died]
           ["it ran out of its budget"     {:on-test (constantly {:timed-out? true})} :timed-out]
           ["a child was killed"           {:on-test (constantly {:exit 1 :report {:children [{:child "jvm" :exit -1 :unnamed-failure true}] :failing []}})} :died]
           ["it left no report"            {:on-test (constantly {:exit 2})} :unreadable]
           ["the check could not be read"  {:check-exit {:exit 2 :report {:checks [{:check :claims :code 2}] :words "w"}}} :unreadable]
           ["the check's Job died"         {:check-exit {:why "x"}} :unreadable]
           ["something threw"              {:ledger (fn [_] (throw (ex-info "boom" {})))} :unreadable]
           ["the core was not reached"     {:ledger (fn [_] (throw (ex-info "down" {:core :unreachable})))} :core-unreachable]]]
    (testing label
      (let [wt (repo!) main (rev wt "main@origin")
            {:keys [result]} (apply run-gate wt nil (mapcat identity opts))]
        (is (= [:interrupted cause] ((juxt :outcome :cause) result)))
        (is (core-landing/outcome? result))
        (is (= main (rev wt "main@origin")))
        (is (= #{"default"} (workspaces wt)))))))

(deftest claims-are-rejudged-as-the-projects-reviewer
  ;; [preparation-judges-as-the-projects-reviewer]
  (doseq [:let [default (review-launch/reviewer-for nil nil)
                other   (first (disj (set (agent/agents)) default))]
          [configured expected] [[(name other) other] [nil default]]]
    (let [ctx (atom nil)]
      (with-redefs [lifecycle/worktree-from-cwd (fn [d] d)
                    rcwd/project+ws-from-cwd    (constantly [:p nil])
                    land/coords                 (constantly ["p" "/copy"])
                    project/get-project         (fn [n] (when (= "p" n) {:reviewer configured}))
                    impl/rejudge!               (fn [c] (reset! ctx c) {:refuted [] :unanswered [] :ran? true})]
        (#'land/rejudge-copy! "/copy" "/w"))
      (is (= expected (:reviewer @ctx))))))

(deftest a-refusal-beside-an-unanswered-question-is-a-refusal
  (let [answer {:exit 2 :report {:checks [{:check :structure :code 2} {:check :claims :code 1 :refuted ["c"]}] :words "w"}}]
    (is (= [:needs-work :claim-refuted]
           ((juxt :outcome :cause) (:result (run-gate (repo!) nil :check-exit answer)))))))

(deftest a-reported-refusal-outlives-the-check
  (let [report {:checks [{:check :structure :code 1}] :words "w"}]
    (doseq [[label answer] [["it then ran out of its budget" {:timed-out? true :report report}]
                            ["its exit was never observed"   {:why "x" :report report}]]]
      (testing label
        (is (= [:needs-work :check-refused]
               ((juxt :outcome :cause) (:result (run-gate (repo!) nil :check-exit answer)))))))))

;; ── preparing ────────────────────────────────────────────────────────────────

(deftest claims-main-left-unjudged-are-judged-once
  (doseq [[label judged after expected]
          [["they hold" {:refuted [] :unanswered [] :ran? true} (check-report 0) [:landed nil]]
           ["one does not" {:refuted ["c"] :unanswered [] :ran? true} (check-report 1 :refuted ["c"]) [:needs-work :claim-refuted]]
           ["the judge gave no verdict" {:refuted [] :unanswered ["c"] :ran? true} (check-report 1 :unjudged ["c"]) [:interrupted :unreadable]]
           ["its verdicts bring out another nobody was asked about" {:refuted [] :unanswered [] :ran? true} (check-report 1 :unjudged ["d"]) [:interrupted :unreadable]]
           ["the judge could not run" {:refuted [] :unanswered ["c"] :ran? false} (check-report 1 :unjudged ["c"]) [:interrupted :unreadable]]]]
    (testing label
      (let [asked (atom 0)
            answers (atom [(check-report 1 :unjudged ["c"]) after])
            {:keys [result]} (run-gate (repo!) nil
                                       :check-exit #(let [a (first @answers)] (swap! answers rest) a)
                                       :rejudge (fn [& _] (swap! asked inc) judged))]
        (is (= expected ((juxt :outcome :cause) result)))
        (is (= 1 @asked)))))
  (testing "beside another refusal too, which then stands"
    (let [asked (atom 0)
          both  {:exit 1 :report {:checks [{:check :structure :code 1} {:check :claims :code 1 :unjudged ["c"]}] :words "w"}}
          after {:exit 1 :report {:checks [{:check :structure :code 1} {:check :claims :code 0}] :words "w"}}
          answers (atom [both after])
          {:keys [result]} (run-gate (repo!) nil
                                     :check-exit #(let [a (first @answers)] (swap! answers rest) a)
                                     :rejudge (fn [& _] (swap! asked inc) {:refuted [] :unanswered [] :ran? true}))]
      (is (= 1 @asked))
      (is (= [:needs-work :check-refused] ((juxt :outcome :cause) result)))
      (is (core-landing/outcome? result) "and carries nothing the core does not take")))
  (testing "a refusal already reported stands whatever becomes of the judging and the check after it"
    (let [both   {:report {:checks [{:check :structure :code 1} {:check :claims :code 1 :unjudged ["c"]}] :words "w"}}
          fine   (fn [& _] {:refuted [] :unanswered [] :ran? true})
          throws (fn [& _] (throw (ex-info "no judge" {})))]
      (doseq [[label first-answer judge after]
              [["the judging throws" (assoc both :exit 1) throws nil]
               ["it throws after a check that timed out" (assoc both :timed-out? true) throws nil]
               ["the second check gives no answer" (assoc both :why "x") fine {:why "died"}]
               ["the second check clears" (assoc both :exit 1) fine (check-report 0)]]
              :let [answers (atom [first-answer after])
                    {:keys [result]} (run-gate (repo!) nil
                                               :check-exit #(let [a (first @answers)] (swap! answers rest) a)
                                               :rejudge judge)]]
        (testing label
          (is (= [:needs-work :check-refused "w"] ((juxt :outcome :cause :words) result)))
          (is (core-landing/outcome? result)))))))

(deftest a-description-jj-cannot-read-refuses-nothing
  (let [jj-out @#'land/jj-out]
    (with-redefs [land/jj-out (fn [dir & args] (when-not (some #{"description"} args) (apply jj-out dir args)))]
      (is (= [:interrupted :unreadable] ((juxt :outcome :cause) (:result (run-gate (repo!) nil))))))))

(deftest a-revision-jj-cannot-read-refuses-nothing
  (let [wt (repo!) ended #((juxt :outcome :cause) (:result (run-gate wt %)))]
    (is (= [:needs-work :gate-failed] (ended "nosuchrevision")) "jj answers that there is none")
    (is (= [:needs-work :gate-failed] (ended "@- | main@origin")) "or that it names several")
    (with-redefs [nido.session.change/one-commit (constantly nil)
                  jj/jj! (let [jj! jj/jj!]
                           (fn [dir & args] (if (some #{"abc123"} args) {:exit 1 :out "" :err "the store is locked"} (apply jj! dir args))))]
      (is (= [:interrupted :unreadable] (ended "abc123"))))))

(deftest conflicts-jj-cannot-read-refuse-nothing
  (let [jj-out @#'land/jj-out]
    (with-redefs [land/jj-out (fn [dir & args] (when-not (some #(str/includes? (str %) "conflicts()") args) (apply jj-out dir args)))]
      (is (= [:interrupted :unreadable] ((juxt :outcome :cause) (:result (run-gate (repo!) nil))))))))

(deftest a-preparation-pushes-nothing-and-leaves-no-copy
  (let [wt (repo!) main (rev wt "main@origin") sealed (rev wt "@-")]
    (with-redefs [land/run-check (fn [_ _ _] (check-report 0)) land/review-seen (constantly "seen")
                  land/holding-slot (fn [& _] (throw (ex-info "no slot is taken" {})))]
      (let [p (atom nil)]
        (with-out-str (reset! p (land/prepare! wt)))
        (is (= {:ready true :onto main :tip sealed :review "seen"} (dissoc @p :ms)))
        (is (= #{:prepare :fetch :copy :checks} (set (keys (:ms @p)))))))
    (is (= main (rev wt "main@origin")))
    (is (= "" (jj wt "log" "--no-graph" "-r" "(main@origin..) ~ ::@" "-T" "change_id")))
    (is (= #{"default"} (workspaces wt)))))

;; ── inside the lane ──────────────────────────────────────────────────────────

(deftest a-judge-is-asked-while-preparing-and-never-inside-the-lane
  (testing "main moved, and a review spoke: both readings inside the lane ask nothing"
    (let [wt (repo!) hold @#'land/holding-slot asks (atom []) said (atom 0)
          {:keys [result]}
          (with-redefs [land/holding-slot (fn [cwd f] (main-moves! wt "m.txt" "m\n") (hold cwd f))]
            (run-gate wt nil :asks asks
                      :review  (fn [& _] {:objections (zipmap (range @said) (repeat "a/b"))})
                      :on-test (fn [_] (swap! said inc) 0)))]
      (is (= :landed (:outcome result)))
      (is (= [true false false] @asks))))
  (testing "a finding made during the suite is a preparation's to ask about, though main stood still"
    (let [wt (repo!) before (rev wt "main@origin") said (atom 0)
          {:keys [result]} (run-gate wt nil
                                     :review     (fn [& _] {:objections (zipmap (range @said) (repeat "a/b"))})
                                     :on-test    (fn [_] (swap! said inc) 0)
                                     :check-exit #(if (zero? @said) 0 (check-report 1 :unjudged ["a/b"])))]
      (is (string? (:prepare-again result)))
      (is (nil? (:outcome result)))
      (is (= before (rev wt "main@origin"))))))

(deftest what-the-checks-own-judge-recorded-has-no-check-run-again
  (let [asks (atom []) said (atom {})
        {:keys [result]} (run-gate (repo!) nil :asks asks
                                   :review  (fn [& _] {:objections @said})
                                   :left    {:elsewhere #{} :known #{"a/b"} :recorded #{"j1"}}
                                   ;; its judge finds the claim failing here, as it does on main
                                   :on-check (fn [_] (reset! said {"j1" "a/b"})))]
    (is (= :landed (:outcome result)))
    (is (= [true] @asks))))

(deftest a-moved-main-the-check-no-longer-clears-on-prepares-the-change-again
  (let [wt (repo!) hold @#'land/holding-slot answers (atom [0 1]) tested (atom 0)
        {:keys [result]}
        (with-redefs [land/holding-slot (fn [cwd f] (main-moves! wt "m.txt" "m\n") (hold cwd f))]
          (run-gate wt nil :check-exit #(let [a (first @answers)] (swap! answers rest) a)
                    :on-test (fn [_] (swap! tested inc) 0)))]
    (is (str/includes? (:prepare-again result) "REFUSED"))
    (is (int? (get-in result [:ms :checks])))
    (is (= 0 @tested) "no suite is run for it")
    (is (= #{"default"} (workspaces wt)))))

(deftest a-moved-main-the-check-gave-no-answer-on-is-interrupted
  (let [hold @#'land/holding-slot answers (atom [0 {:why "its Job died"}]) wt (repo!)
        {:keys [result]}
        (with-redefs [land/holding-slot (fn [cwd f] (main-moves! wt "m.txt" "m\n") (hold cwd f))]
          (run-gate wt nil :check-exit #(let [a (first @answers)] (swap! answers rest) a)))]
    (is (= [:interrupted :unreadable] ((juxt :outcome :cause) result)))
    (is (nil? (:prepare-again result)))
    (is (str/includes? (:words result) "its Job died"))))

(deftest a-moved-main-the-check-refused-on-before-it-was-cut-off-prepares-again
  ;; a refusal is an answer: on a moved main it sends the change back, and preparing it again asks
  ;; the question outside the lane, where the refusal it finds ends the attempt :needs-work
  (doseq [[label cut] [["it then ran out of its budget" {:timed-out? true}]
                       ["its exit was never observed"   {:why "x"}]]]
    (testing label
      (let [hold @#'land/holding-slot wt (repo!)
            answers (atom [0 (merge cut {:report {:checks [{:check :structure :code 1}] :words "w"}})])
            {:keys [result]}
            (with-redefs [land/holding-slot (fn [cwd f] (main-moves! wt "m.txt" "m\n") (hold cwd f))]
              (run-gate wt nil :check-exit #(let [a (first @answers)] (swap! answers rest) a)))]
        (is (nil? (:outcome result)))
        (is (string? (:prepare-again result)))))))

(deftest a-moved-main-the-check-left-claims-unjudged-on-prepares-again-however-it-ended
  ;; [moved-main-not-clear-prepares-again]
  (doseq [[label cut] [["it ran to its exit" {:exit 1}]
                       ["it ran out of its budget" {:timed-out? true}]
                       ["its exit was never observed" {:why "x"}]]]
    (testing label
      (let [hold @#'land/holding-slot wt (repo!) report {:checks [{:check :claims :code 1 :unjudged ["c"]}] :words "w"}
            answers (atom [0 (merge cut {:report report})])
            {:keys [result]}
            (with-redefs [land/holding-slot (fn [cwd f] (main-moves! wt "m.txt" "m\n") (hold cwd f))]
              (run-gate wt nil :check-exit #(let [a (first @answers)] (swap! answers rest) a)))]
        (is (= [nil "w"] ((juxt :outcome :prepare-again) result)))))))

(deftest nothing-is-pushed-that-the-core-did-not-admit
  (let [wt (repo!) main (rev wt "main@origin") asked (atom nil)
        {:keys [result]} (run-gate wt nil :admit (fn [c] (reset! asked c) {:outcome :interrupted :cause :cancelled :words "withdrawn"}))]
    (is (= [:interrupted :cancelled] ((juxt :outcome :cause) result)))
    (is (string? @asked))
    (is (= main (rev wt "main@origin")))))

(deftest the-push-follows-its-admission-with-nothing-between
  (let [wt (repo!) events (atom []) point @#'tasks.nido-land/point-main! send @#'tasks.nido-land/send-push!]
    (with-redefs [tasks.nido-land/point-main! (fn [dir c] (swap! events conj [:point c]) (point dir c))
                  tasks.nido-land/send-push!  (fn [dir] (swap! events conj :push) (send dir))]
      (let [{:keys [landed]} (run-gate wt nil :ledger (fn [_] (swap! events conj :ledger) nil)
                                       :admit (fn [c] (swap! events conj [:admit c]) nil)
                                       :gate {:keep! (fn [m] (swap! events conj [:keep m]))})]
        (is (= [:ledger [:keep {:pushing landed :flaky [] :surface-only? false}] :ledger
                [:point landed] [:admit landed] :push]
               @events))))))

(deftest a-passing-copy-lands-once-its-gates-clear
  ;; passing-copy-lands: the tests passed on the copy — first time, or a failing test on its rerun —
  ;; the ledger asked again and a landing check read again let it land, the core admits the push
  ;; and origin takes it: gate! answers :landed, the copy's commit on origin's main.
  (doseq [[how runs] [["passing at once"       [(test-report 0)]]
                      ["passing on the rerun"  [(test-report 1 t1) (test-report 0)]]]]
    (testing how
      (let [wt       (repo!)
            before   (rev wt "main@origin")
            runs     (atom runs)
            newest   (atom {:run "r1"})
            events   (atom [])
            {:keys [result]}
            (run-gate wt nil
                      :on-test  (fn [_] (reset! newest {:run "r2"}) (let [r (first @runs)] (swap! runs rest) r))
                      :review   (fn [_ _] @newest)
                      :on-check (fn [_] (swap! events conj :check))
                      :ledger   (fn [_] (swap! events conj :ledger) nil)
                      :admit    (fn [c] (swap! events conj [:admit c]) nil))]
        (is (= :landed (:outcome result)) (pr-str result))
        (is (not= before (:commit result)))
        (is (= (:commit result) (rev wt "main@origin")) "origin's main holds the copy's commit")
        (is (= [:check :ledger :check :ledger :ledger [:admit (:commit result)]] @events)
            "the ledger asked again, the check read again where a review spoke, the push admitted")
        (is (core-landing/outcome? result))))))

(deftest a-push-the-core-did-not-admit-leaves-main-where-it-was
  (let [wt (repo!) local (rev wt "main")
        {:keys [result]} (run-gate wt nil :admit (fn [_] {:outcome :interrupted :cause :cancelled :words "withdrawn"}))]
    (is (= :interrupted (:outcome result)))
    (is (= local (rev wt "main")))))

(deftest a-push-cut-off-before-its-answer-is-read-off-main
  (testing "main holds it: landed, pushing nothing"
    (let [wt (repo!) main (rev wt "main@origin") tested (atom 0) told (atom [])
          {:keys [result out]} (run-gate wt nil :on-test (fn [_] (swap! tested inc) 0)
                                         :gate {:pushing main :flaky [{:ns "a" :test "t"}] :surface-only? true
                                                :unpushed! #(swap! told conj %)})]
      (is (= [:landed main] ((juxt :outcome :commit) result)))
      (is (true? (get-in (meta result) [:footprint :surface-only?])) "its arc's classification survives the cut")
      (is (re-find (re-pattern (str "(?m)^land pushed · " main "$")) out) "said pushed, as a push answered is")
      (is (= [{:ns "a" :test "t"}] (:flaky result)) "what it landed with is still named")
      (is (= [0 []] [@tested @told]))
      (is (= main (rev wt "main@origin")))))
  (testing "main does not: the core hears so, and the change lands as any other"
    (let [wt (repo!) lost "0123456789012345678901234567890123456789" told (atom [])
          {:keys [result]} (run-gate wt nil :gate {:pushing lost :unpushed! #(swap! told conj %)})]
      (is (= :landed (:outcome result)))
      (is (not= lost (:commit result)))
      (is (= [lost] @told)))))

(deftest a-push-origin-did-not-take-is-answered-and-tried-again
  (let [wt (repo!) told (atom [])]
    (with-redefs [tasks.nido-land/send-push! (constantly {:outcome :rejected :detail "no"})]
      (let [{:keys [result]} (run-gate wt nil :gate {:unpushed! #(swap! told conj %)})]
        (is (= [:interrupted :unreadable] ((juxt :outcome :cause) result)))
        (is (= 1 (count @told)))))))

(deftest a-preparation-the-landing-has-lost-has-the-check-read-before-the-push
  (let [checks (atom 0)
        {:keys [result]} (run-gate (repo!) nil :on-check (fn [_] (swap! checks inc)) :gate {:review nil})]
    (is (= :landed (:outcome result)))
    (is (= 2 @checks))))

;; ── the queue's steps ────────────────────────────────────────────────────────

(defn- stepping
  "Run step `which` of unit u's change of nido/ws-q, with `prepare!` answering `prepared` and `gate!`
   `ended` (a fn of what it is handed), over the core state `state`: what the core was sent, what was
   recorded on the work ledger, and what gate! was handed."
  [which state prepared ended]
  (let [sent (atom []) recorded (atom []) checked (atom []) handed (atom nil) tmp (fs/create-temp-dir)]
    (swap! made conj tmp)
    (with-redefs [nido.platform.core/nido-root (constantly (str tmp))
                  nido.session.change/one-commit (constantly "t")
                  land/prepare! (fn [_ _] prepared)
                  land/gate!    (fn [_ p] (reset! handed p) (ended p))
                  land/record-at (fn [_ commit end!] (swap! recorded conj commit) (end! nil :done) 0)
                  nido.coordinator.record.workstream/check-entry (fn [_ id _ content] (swap! checked conj [id (:outcome (edn/read-string content))]))
                  nido.core.client/state (fn [_] {:state state})
                  nido.core.client/command! (fn [_ key c] (swap! sent conj (assoc (dissoc c :job) :key key)) {:events []})]
      (#'land/run-step! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} which))
    {:sent @sent :recorded @recorded :checked @checked :handed @handed}))

(def ^:private ready-prep {:ready true :onto "m" :tip "t" :review "r" :ms {:prepare 4}})

(deftest a-preparation-tells-the-core-how-it-ended
  (let [r (stepping :prepare {} {:ready true :onto "m" :tip "t" :review "r" :ms {:prepare 4}} nil)]
    (is (= [[:record-landing-prepared "u" "m" "t"]] (map (juxt :command :unit :onto :tip) (:sent r)))))
  (let [bad {:outcome :needs-work :cause :conflict :words "w" :ms {}}
        r   (stepping :prepare {} bad nil)]
    (is (= [[:end-landing "u" (dissoc bad :ms)]]
           (map (juxt :command :unit #(dissoc (:outcome %) :ms)) (:sent r))))
    (is (every? core-landing/outcome? (map :outcome (:sent r))) "the review's time beside the preparation's own")
    (is (= [] (:recorded r)))))

(deftest a-queued-change-is-reviewed-before-its-tip-is-read
  (let [did (atom [])
        run (fn [q answer]
              (reset! did [])
              (with-redefs [land/not-the-mothership (constantly nil)
                            land/landing-tip! (fn [& _] (swap! did conj :tip) "t")
                            tasks.nido-envision/review-first! (fn [cwd] (swap! did conj [:review cwd]) answer)]
                (let [{:keys [sent]} (stepping :prepare {:queued-landing (merge {:unit "u"} q)} ready-prep nil)]
                  [@did (map (juxt :command #(get-in % [:outcome :outcome]) #(get-in % [:outcome :cause])) sent)])))]
    (is (= [[[:review "/wt"] :tip] [[:record-landing-prepared nil nil]]] (run {} nil))
        "the review first, whose fixer may add to the change, then the tip")
    (is (= [[[:review "/wt"]] [[:end-landing :needs-work :check-refused]]]
           (run {} {:refused "it did not end clear" :way-out "settle it"})))
    (is (= [[[:review "/wt"]] [[:end-landing :interrupted :unreadable]]]
           (run {} {:refused "it could not be read" :way-out "again" :unanswered? true}))
        "a review that found nothing out is no refusal of the change")
    (is (= [[:tip] [[:record-landing-prepared nil nil]]] (run {:tip "t"} {:refused "never asked" :way-out ""}))
        "a landing whose revision is fixed asks nothing")))

(deftest an-interrupted-first-preparation-is-tried-again-on-the-tip-it-read
  (let [tmp    (fs/create-temp-dir)
        now    (atom "t1")
        given  (atom [])
        ledger (atom [])
        run    (fn [job q]
                 (with-redefs [core/nido-root (constantly (str tmp))
                               nido.session.change/one-commit (fn [& _] @now)
                               land/prepare! (fn [_ r] (swap! given conj r) ready-prep)
                               nido.coordinator.record.workstream/entries-of (fn [& _] @ledger)
                               nido.core.client/state (constantly {:state {:queued-landing (merge {:unit "u"} q)}})
                               nido.core.client/command! (fn [& _] {:events []})]
                   (#'land/run-step! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job job} :prepare)))
        ended  (fn [job] (swap! ledger conj {:kind :landing :unit "u" :job job :step :interrupted}))]
    (swap! made conj tmp)
    (run "j1" {:interrupted 0})
    (ended "j1")
    (reset! now "t2")
    (run "j2" {:interrupted 1})
    (is (= ["t1" "t1"] @given) "an edit since the landing started is not in it")
    (testing "a landing begun anew reads the tip again, and an older one's is never taken for it"
      (run "j3" {:interrupted 0})
      (reset! now "t3")
      (ended "j4")
      (#'land/landing-tip! {:cwd "/wt" :project "nido" :ws-id "x" :unit "u" :job "j"} {:tip "kept"})
      (is (= "t2" (last @given)))
      (run "j5" {:interrupted 1})
      (is (= "t3" (last @given)) "the last interruption is not of the Job that kept t2"))))

(deftest a-step-that-cannot-read-the-core-touches-nothing
  (doseq [which         [:prepare :land]
          [reply cause] [[(nido.core.client/unavailable "/tmp/read.sock") :core-unreachable]
                         [{:error :timeout} :unreadable]]]
    (let [sent (atom []) did (atom []) tmp (fs/create-temp-dir)]
      (swap! made conj tmp)
      (with-redefs [core/nido-root (constantly (str tmp))
                    nido.session.change/one-commit (fn [& _] (swap! did conj :tip) "newer")
                    tasks.nido-envision/review-first! (fn [& _] (swap! did conj :review) nil)
                    land/prepare! (fn [& _] (swap! did conj :prepare) ready-prep)
                    land/gate! (fn [& _] (swap! did conj :gate) {:prepare-again "w" :ms {}})
                    nido.core.client/state (constantly reply)
                    ;; the core is back by the time the step tells it how it ended
                    nido.core.client/command! (fn [_ _ c] (swap! sent conj c) {:events []})]
        (#'land/run-step! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} which))
      (is (= [] @did) "the worktree's newer tip is never read for the landing's own")
      (is (= [[:end-landing :interrupted cause]]
             (map (juxt :command #(get-in % [:outcome :outcome]) #(get-in % [:outcome :cause])) @sent)))
      (is (every? core-landing/outcome? (map :outcome @sent))))))

(deftest a-landing-the-person-has-tried-again-keeps-the-tip-it-read
  (let [cap    (policy/of [:landing :max-interruptions])
        now    (atom nil)
        given  (atom [])
        ledger (atom [])
        fresh! (fn [tip]
                 (let [tmp (fs/create-temp-dir)]
                   (swap! made conj tmp)
                   (reset! now tip) (reset! given []) (reset! ledger [])
                   (str tmp)))
        run    (fn [root job n asks & [place words]]
                 (with-redefs [core/nido-root (constantly root)
                               land/not-the-mothership (constantly "elsewhere")
                               nido.session.change/one-commit (fn [& _] @now)
                               land/prepare! (fn [_ r] (swap! given conj r) ready-prep)
                               nido.coordinator.record.workstream/entries-of (fn [& _] @ledger)
                               nido.core.client/state
                               (constantly {:state {:queued-landing (cond-> {:unit "u" :place (or place 7) :interrupted n}
                                                                      words (assoc :words words))
                                                    :operator-asks  (into {} (for [i (range asks)]
                                                                               [i {:kind :landing-interrupted :concerns "u"}]))}})
                               nido.core.client/command! (fn [& _] {:events []})]
                   (#'land/run-step! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job job} :prepare)
                   (last @given)))
        ended! (fn [& jobs] (doseq [j jobs] (swap! ledger conj {:kind :landing :unit "u" :job j :step :interrupted})))
        died!  (fn [n] (apply ended! (repeatedly n #(str (random-uuid)))))]
    (testing "tried again after the cap, and interrupted again, it lands what it started with"
      (let [root (fresh! "t1")]
        (run root "j1" 0 0)
        (ended! "j1")
        (died! (dec cap))
        (reset! now "t2")
        (is (= "t1" (run root "j2" 0 1)))
        (died! 1)
        (is (= "t1" (run root "j3" 1 1)) "though the attempt before it kept nothing")
        (died! (dec cap))
        (is (= "t1" (run root "j4" 0 2)) "asked about a second time")))
    (testing "a question asked before the tip was read reaches no further back"
      (let [root (fresh! "t1")]
        (run root "j1" 0 1)
        (ended! "j1")
        (reset! now "t2")
        (is (= "t2" (run root "j2" 0 1)) "it needed work after j1, and was queued again")))
    (testing "a tip read before the change needed work stays unused past a later question"
      (let [root (fresh! "t1")]
        (run root "j1" 0 0)
        (ended! "j1")
        (reset! now "t2")
        (died! cap)
        (is (= "t2" (run root "j2" 0 1)))))
    (testing "a change that needed work after the person had it tried again is read anew"
      (let [root (fresh! "t1")]
        (run root "j1" 0 0)
        (ended! "j1")
        (died! (dec cap))
        (is (= "t1" (run root "j2" 0 1)))
        (swap! ledger conj {:kind :landing :unit "u" :job "j3" :step :refused})
        (reset! now "t2")
        (is (= "t2" (run root "j4" 0 1)))
        (ended! "j4")
        (reset! now "t3")
        (is (= "t2" (run root "j5" 1 1)) "and that landing keeps the tip it read in turn")))
    (testing "so is one whose landing was stopped for somebody, which no refusal records"
      (let [root (fresh! "t1")
            words (:words (:queued-landing
                           (#'nido.core.domain/hear-later
                            (assoc nido.core.domain/empty-state
                                   :units {"u" {:id "u" :status :open}}
                                   :queued-landing {:unit "u" :place 7 :step :waiting :interrupted 0})
                            {:kind :session-failed :unit "u"})))]
        (run root "j1" 0 0)
        (ended! "j1")
        (died! (dec cap))
        (reset! now "t2")
        (is (= "t2" (run root "j2" 0 1 7 words)))))
    (testing "a change taken out of the queue and landed anew is read anew"
      (let [root (fresh! "t1")]
        (run root "j1" 0 0)
        (ended! "j1")
        (died! (dec cap))
        (reset! now "t2")
        (is (= "t2" (run root "j2" 0 1 9)))))))

(deftest what-a-review-says-while-the-check-is-read-again-is-read-too
  (let [wt     (repo!)
        said   (atom 0)
        checks (atom 0)
        ;; an objection lands while the check after the suite is being read, and none after
        {:keys [result]} (run-gate wt nil
                                   :review   (fn [& _] {:objections (zipmap (range @said) (repeat "a/b"))})
                                   :on-test  (fn [_] (swap! said inc) 0)
                                   :on-check (fn [_] (when (= 2 (swap! checks inc)) (swap! said inc))))]
    (is (= :landed (:outcome result)) (pr-str result))
    (is (= 3 @checks) "prepared, after the suite, and once more for what was said meanwhile"))
  (testing "what is said right before the admission is read before it"
    (let [wt (repo!) said (atom 0) checks (atom 0) admitted-at (atom nil)
          {:keys [result]} (run-gate wt nil
                                     :review   (fn [& _] {:objections (zipmap (range @said) (repeat "a/b"))})
                                     :on-check (fn [_] (swap! checks inc))
                                     :admit    (fn [_] (reset! admitted-at @checks) nil)
                                     :gate     {:keep! (fn [_] (when (zero? @said) (swap! said inc)))})]
      (is (= :landed (:outcome result)))
      (is (= 2 @admitted-at))))
  (testing "reviews that never fall silent end the attempt unanswered"
    (let [wt (repo!) before (rev wt "main@origin")
          {:keys [result]} (run-gate wt nil :review (fn [& _] (str (random-uuid))))]
      (is (= [:interrupted :unreadable] ((juxt :outcome :cause) result)))
      (is (= before (rev wt "main@origin"))))))

(deftest a-preparation-reads-a-cut-off-push-off-main-first
  (let [wt (repo!) main (rev wt "main@origin") sent (atom []) tmp (fs/create-temp-dir)
        prepared (atom 0)
        rejoined (atom [])
        run (fn [pushing]
              (reset! sent [])
              (with-redefs [core/nido-root (constantly (str tmp))
                            land/prepare! (fn [_ _] (swap! prepared inc) ready-prep)
                            land/record-at (fn [_ _ end!] (end! nil :done) 0)
                            nido.coordinator.record.workstream/check-entry (constantly nil)
                            land/rejoin! (fn [cwd] (swap! rejoined conj [cwd (count @sent)]) nil)
                            nido.core.client/state (constantly {:state {:queued-landing {:unit "u" :pushing pushing}}})
                            nido.core.client/command! (fn [_ _ c] (swap! sent conj c) {:events []})]
                (#'land/keep-pushed! "ws-q" "u" {:pushing main :flaky [{:ns "a" :test "t"}] :surface-only? true})
                (with-out-str
                  (#'land/run-step! {:cwd wt :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} :prepare))))]
    (swap! made conj tmp)
    (run main)
    (is (= [[:record-push-taken nil nil nil true] [:end-landing :landed main [{:ns "a" :test "t"}] true]]
           (map (juxt :command #(get-in % [:outcome :outcome]) #(get-in % [:outcome :commit]) #(get-in % [:outcome :flaky])
                      :dashboard-only?) @sent))
        "a Surface-only landing recovered stays the dashboard's alone")
    (is (= 0 @prepared))
    (is (= [[wt 0]] @rejoined) "the worktree is brought onto main, before the core hears it landed")
    (run "0123456789012345678901234567890123456789")
    (is (= 1 (count @rejoined)) "a push main does not hold moves nothing")
    (is (= [:record-push-refused :record-landing-prepared] (map :command @sent)) "main lacks it: prepared as any other")))

(deftest a-queued-landing-records-its-own-unit-merged-and-no-other
  (let [landed {:outcome :landed :commit "c1" :flaky [] :ms {}}
        state  {:queued-landing {:unit "u" :onto "m" :tip "t"}}
        r      (stepping :land state nil (constantly (with-meta landed {:footprint {:surface-only? true}})))]
    (is (= [:record-push-taken "u" "c1" true]
           ((juxt :command :unit :commit :dashboard-only?) (first (:sent r)))))
    (is (= [[:end-landing "u" landed true]]
           (map (juxt :command :unit #(update (:outcome %) :ms dissoc :record) :dashboard-only?) (rest (:sent r))))
        "told once, of the one unit, though recording the landing tells it too")
    (is (= ["c1"] (:recorded r)) "the merge recorded, and the workstream left open while the core holds it so")
    (is (= ["m" "t"] ((juxt :onto :tip) (:handed r)))))
  (testing "the close its record is due goes with that word, for the core to write or not"
    (let [closes (fn [units]
                   (let [r (stepping :land {:units units :queued-landing {:unit "u"}} nil
                                     (constantly {:outcome :landed :commit "c1" :flaky [] :ms {}}))]
                     [(keep :close (:sent r)) (:checked r)]))]
      (is (= [[{:outcome :done}] [["ws-q" :done]]] (closes {"u" {:id "u" :status :open}})))
      (is (= [[{:outcome :done}] []]
             (closes {"u" {:id "u" :status :open} "v" {:id "v" :status :open}}))
          "one that is not to be written is held to none of the ledger's checks"))))

(deftest a-close-the-ledger-refuses-leaves-the-landing-queued
  (let [sent (atom [])
        answer {:outcome :landed :commit "0123456789abcdef" :flaky [] :ms {}}]
    (with-redefs [land/record-at (fn [_ _ end!] (try (end! {:seq 3} :between-phases) 0 (catch Exception _ 1)))
                  nido.coordinator.record.workstream/check-entry (fn [& _] (throw (ex-info "the ledger refuses it" {})))
                  nido.core.client/state (constantly {:state {:units {"u" {:id "u" :status :open}}}})
                  nido.core.client/command! (fn [_ _ c] (some->> (:outcome c) (swap! sent conj)) {:events []})]
      (with-out-str
        (#'land/end-queued! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} answer)))
    (is (= [[:interrupted :unreadable]] (map (juxt :outcome :cause) @sent))
        "the core is never told it landed, so the next attempt closes it")))

(deftest a-landing-whose-units-could-not-be-read-stays-queued
  (let [sent (atom []) closed (atom 0)
        answer {:outcome :landed :commit "0123456789abcdef" :flaky [] :ms {}}]
    (with-redefs [land/record-at (fn [_ _ end!] (try (end! {:seq 3} :between-phases) 0 (catch Exception _ 1)))
                  nido.coordinator.record.workstream/check-entry (fn [& _] (swap! closed inc))
                  nido.core.client/state (constantly (nido.core.client/unavailable "/tmp/read.sock"))
                  nido.core.client/command! (fn [_ _ c] (some->> (:outcome c) (swap! sent conj)) {:events []})]
      (with-out-str
        (#'land/end-queued! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} answer)))
    (is (zero? @closed))
    (is (= [[:interrupted :unreadable]] (map (juxt :outcome :cause) @sent))
        "a core that did not answer is not a workstream with other units open")))

(deftest a-landing-that-could-not-be-recorded-stays-queued-until-it-is
  (let [sent (atom [])
        answer {:outcome :landed :commit "0123456789abcdef" :flaky [] :ms {:lane 5}}]
    (with-redefs [land/record-at (fn [& _] 1)
                  nido.core.client/command! (fn [_ _ c] (some->> (:outcome c) (swap! sent conj)) {:events []})]
      (#'land/end-queued! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} answer))
    (is (= [[:interrupted :unreadable]] (map (juxt :outcome :cause) @sent)) "its push stays unanswered, so the next attempt records it")
    (is (core-landing/outcome? (first @sent)))))

(deftest that-main-took-a-push-is-told-before-it-is-recorded
  ;; [landed-leaves-the-upgrade-owed]
  (let [did (atom [])
        answer {:outcome :landed :commit "0123456789abcdef" :flaky [] :ms {}}]
    (with-redefs [land/record-at (fn [& _] (swap! did conj :record) 1)
                  nido.core.client/command! (fn [_ _ c] (swap! did conj [(:command c) (:commit c)]) {:events []})]
      (#'land/end-queued! {:cwd "/wt" :k "nido/ws-q" :project "nido" :ws-id "ws-q" :unit "u" :job "j"} answer))
    (is (= [[:record-push-taken "0123456789abcdef"] :record [:end-landing nil]] @did)
        "a landing that cannot be recorded leaves the upgrade onto it owed")))

(deftest a-push-asks-the-core-first
  (let [asked (atom nil)
        r (stepping :land {:queued-landing {:unit "u"}} nil
                    (fn [{:keys [admit!]}] (reset! asked (admit! "c9")) {:prepare-again "main moved" :ms {}}))]
    (is (nil? @asked) "admitted")
    (is (= [[:admit-push "c9" nil] [:prepare-landing-again nil "main moved"]]
           (map (juxt :command :commit :words) (:sent r))))))

;; ── a landing a person starts ────────────────────────────────────────────────

(defn- by-hand [prepared gates]
  (let [kept (atom []) recorded (atom []) gates (atom gates) prepares (atom 0)
        code (atom nil)]
    (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                  land/prepare! (fn [& _] (swap! prepares inc) prepared)
                  land/gate-as-job! (fn [_ _] (let [g (first @gates)] (swap! gates rest) g))
                  land/keep-hand-landing! (fn [_ during o d?] (swap! kept conj [during (:outcome o) d?]))
                  rcwd/project+ws-from-cwd (constantly ["nido" "ws-1"])
                  land/record (fn [& args] (swap! recorded conj (last args)) 0)
                  land/restart-daemon! (fn [& _] (throw (ex-info "a landing upgrades nothing" {})))]
      (let [out (with-out-str (reset! code (land/land ":cwd" "/nowhere")))]
        {:code @code :kept @kept :recorded @recorded :prepares @prepares :out out}))))

(def ^:private ready {:ready true :onto "a" :tip "b" :review "r" :ms {}})

(deftest a-landing-by-hand-goes-through-the-same-two-halves
  (testing "landed: kept, recorded, and no upgrade run"
    (let [r (by-hand ready [{:answer {:outcome :landed :commit "abc" :flaky [] :ms {}} :dashboard-only? true}])]
      (is (= [0 [[:land :landed true]] ["abc"]] ((juxt :code :kept :recorded) r)))))
  (testing "not ready: no landing Job is opened"
    (let [r (by-hand {:outcome :needs-work :cause :conflict :words "w" :ms {}} [])]
      (is (= [1 [[:prepare :needs-work false]] []] ((juxt :code :kept :recorded) r)))
      (is (re-find #"land REFUSED · conflict" (:out r)))))
  (testing "main moved under it: prepared again, a few times"
    (let [again {:answer {:prepare-again "w" :ms {}}}]
      (is (= [0 2] ((juxt :code :prepares) (by-hand ready [again {:answer {:outcome :landed :commit "abc" :flaky [] :ms {}}}]))))
      (is (= [1 3] ((juxt :code :prepares) (by-hand ready [again again again])))))))

(deftest a-landing-by-hand-prepares-again-the-revision-it-started-with
  (let [asked (atom []) gates (atom [{:answer {:prepare-again "w" :ms {}}}
                                     {:answer {:outcome :landed :commit "abc" :flaky [] :ms {}}}])
        handed (atom [])]
    (with-redefs [land/prepare! (fn [_ & [r]] (swap! asked conj r) (cond-> ready r (assoc :named? true)))
                  land/gate-as-job! (fn [_ p] (swap! handed conj (:named? p)) (let [g (first @gates)] (swap! gates rest) g))]
      (with-out-str (#'land/prepare-and-gate! "/nowhere" nil)))
    (is (= [nil "b"] @asked) "the tip the first preparation read, not the worktree's by then")
    (is (= [nil nil] @handed) "still nobody's named revision, so the worktree is brought onto main")))

(deftest a-landing-by-hand-gates-with-the-code-it-started-with
  (let [seen (atom nil) printed (atom nil)]
    (with-redefs [land/prepare! (fn [& _] (reset! printed (deref #'land/*code*)) ready)
                  land/keep-hand-landing! (fn [& _])
                  rcwd/project+ws-from-cwd (constantly nil)
                  nido.boot.jobs/command-runner
                  (fn [_] (fn [argv _]
                            (let [[_ _ cfg] argv]
                              (reset! seen {:argv argv :same? (= (slurp cfg) (slurp (str (fs/path (core/loaded-root) "bb.edn"))))
                                            :src? (fs/exists? (fs/path (fs/parent cfg) "src" "tasks" "nido_land.clj"))}))
                            {:exit -1 :err ""}))]
      (with-out-str (land/land ":cwd" "/nowhere")))
    (is (= ["bb" "--config" (str (fs/path @printed "bb.edn")) "nido:land"] (take 4 (:argv @seen)))
        "from the copy made before anything was printed")
    (is (:same? @seen))
    (is (:src? @seen))
    (is (not (fs/exists? @printed)) "the copy goes with the landing")))

(deftest a-check-runs-the-code-of-the-tree-it-checks
  (let [seen (atom nil)]
    (with-redefs [nido.boot.jobs/command-runner
                  (fn [_] (fn [argv opts] (reset! seen [argv (:dir opts)]) {:exit 0 :out "" :err ""}))]
      (#'land/run-check "/tmp/land-tree" "/tmp/ws" true)
      (is (= [["bb" "nido:land:check"] "/tmp/land-tree"] [(take 2 (first @seen)) (second @seen)]))
      (is (not-any? #{":ask"} (first @seen)))
      (#'land/run-check "/tmp/land-tree" "/tmp/ws" false)
      (is (= [":ask" "false"] (take-last 2 (first @seen))) "told to ask no judge"))))

(deftest the-gate-is-run-by-hand-only-as-the-landing-job
  (with-redefs [land/in-landing-job? (constantly false)
                land/gate! (fn [& _] (throw (ex-info "not here" {})))]
    (is (= 1 (let [c (atom nil)] (with-out-str (reset! c (land/land ":cwd" "/nowhere" ":gate" "/x"))) @c)))))

(deftest a-landing-job-that-said-nothing-is-read-off-main
  (let [wt (repo!) main (rev wt "main@origin")
        run (fn [pushing]
              (with-redefs [nido.boot.jobs/command-runner
                            (fn [type]
                              (is (= :landing type))
                              (fn [argv _]
                                (let [f (last argv)]
                                  (when pushing (spit f (pr-str (assoc ready :pushing pushing :surface-only? true))))
                                  {:exit -1 :err ""})))]
                (let [r (atom nil) out (with-out-str (reset! r (#'land/gate-as-job! wt ready)))] (assoc @r :out out))))]
    (let [{:keys [answer dashboard-only? out]} (run main)]
      (is (= [:landed main] ((juxt :outcome :commit) answer)))
      (is (true? dashboard-only?) "what the Job kept of its arc's classification is kept")
      (is (re-find (re-pattern (str "(?m)^land pushed · " main "$")) out)))
    (is (= [:interrupted :died] ((juxt :outcome :cause) (:answer (run nil)))))))

(deftest a-landing-job-cut-off-after-its-push-still-brings-the-worktree-onto-main
  ;; The Job died between origin taking the push and the gate's own rebase of the worktree.
  (let [run (fn [prepared pushing? exit]
              (let [rejoined (atom [])]
                (with-redefs [land/fetch! (constantly nil)
                              land/on-main? (constantly true)
                              land/rejoin! (fn [cwd] (swap! rejoined conj cwd) nil)
                              nido.boot.jobs/command-runner
                              (fn [_] (fn [argv _]
                                        (when pushing? (spit (last argv) (pr-str (assoc prepared :pushing "c1"))))
                                        exit))]
                  (with-out-str (#'land/gate-as-job! (System/getProperty "user.dir") prepared)))
                (count @rejoined)))
        died {:exit -1 :err ""}]
    (is (= 1 (run ready true died)))
    (is (= 1 (run ready true {:timed-out true})) "however the Job ended")
    (is (= 0 (run (assoc ready :named? true) true died)) "a landing told its revision leaves the worktree alone")
    (is (= 0 (run ready false died)) "and so does one that pushed nothing")))

;; ── a push by hand nobody answered for ───────────────────────────────────────

(defn- settle [states & {:keys [holds fetched answer] :or {holds #{} answer (constantly {:events []})}}]
  (let [sent (atom []) code (atom nil)]
    (with-redefs [land/owing-streams (constantly states)
                  land/mothership-checkout (constantly "/root")
                  land/another-clutch (constantly nil)
                  land/fetch! (constantly fetched)
                  land/on-main? (fn [_ c] (contains? holds c))
                  nido.core.client/command! (fn [k id c] (swap! sent conj [k id c]) (answer id))]
      (with-out-str (reset! code (#'land/settle-hand-pushes!))))
    {:sent @sent :code @code}))

(deftest a-push-by-hand-nobody-answered-for-is-settled-from-main
  ;; [landed-leaves-the-upgrade-owed]
  (let [states {"nido/a" {:hand-pushes {"h" {:at 1 :flaky [{:ns "a" :test "t"}] :dashboard-only? true}}}
                "operator:c" {:hand-pushes {"i" {:at 2 :flaky [] :dashboard-only? false}}} "nido/b" {}}
        {:keys [sent code]} (settle states :holds #{"h"})
        [[k id c] [k2 _ c2]] sent]
    (is (= 0 code))
    (is (= ["nido/a" "landing/by-hand/h/ended"] [k id]) "under the landing's own key, so it is kept once")
    (is (= [:record-hand-landing true] ((juxt :command :dashboard-only?) c)))
    (is (core-landing/outcome? (:outcome c)))
    (is (= [{:ns "a" :test "t"}] (:flaky (:outcome c))))
    (is (= ["operator:c" {:command :record-push-refused :commit "i" :by-hand? true}] [k2 c2]))
    (testing "origin not fetched, or the core not there: told nothing, or tried again"
      (is (= {:sent [] :code 1} (settle states :fetched {:words "no origin"})))
      (is (= 1 (:code (settle states :answer (constantly {:unavailable {}}))))))
    (testing "one refused under its key before is sent as new"
      (is (= 0 (:code (settle (select-keys states ["nido/a"]) :holds #{"h"}
                              :answer #(if (str/ends-with? % "/ended") {:refused {:reason :x}} {:events []}))))))
    (is (= {:sent [] :code 0} (settle {"nido/b" {}})))))

(deftest a-push-by-hand-is-admitted-with-what-it-lands-with
  (let [sent (atom [])]
    (with-redefs [nido.core.client/command! (fn [_ _ c] (swap! sent conj c) {:events []})]
      (let [r (run-gate (repo!) nil :on-test (let [runs (atom [(test-report 1 t1) (test-report 0)])]
                                               (fn [_] (let [r (first @runs)] (swap! runs rest) r)))
                        :admit nil :gate {:admit! (fn [c] (#'land/admit-by-hand! "nido/a" c {:flaky [{:ns "a" :test "t"}] :surface-only? true}))})]
        (is (= :landed (:outcome (:result r))))
        (is (= [{:command :admit-push :commit (:landed r) :by-hand? true :flaky [{:ns "a" :test "t"}] :dashboard-only? true}]
               @sent))))))

;; ── the upgrade owed ─────────────────────────────────────────────────────────

(defn- pay [states answer]
  (let [sent (atom []) ran (atom []) code (atom nil)]
    (with-redefs [land/owing-streams (constantly states)
                  land/restart-daemon! (fn [c] (swap! ran conj [:all c]) answer)
                  land/move-dashboard! (fn [c] (swap! ran conj [:dashboard c]) answer)
                  nido.core.client/command! (fn [k _ c] (swap! sent conj (into [k (:commits c) (:paid? c)] (keep c) [:behind? :tries :words])) {:events []})]
      (with-out-str (reset! code (#'land/pay-owed!))))
    {:sent @sent :ran @ran :code @code}))

(deftest data-that-could-not-be-made-is-said-of-the-landings-it-fails
  (let [run (fn [answer & [tries]]
              (let [sent (atom [])
                    out (with-out-str
                          (with-redefs [land/owing-streams (constantly {"nido/a" {:unpaid-landings [(cond-> {:commit "c1" :at 1 :place 1 :dashboard-only false} tries (assoc :tries tries))]}})
                                        land/not-upgradable (constantly nil)
                                        land/through-core! (constantly answer)
                                        nido.core.release/paths (constantly {})
                                        nido.core.release/readings-prepared! (constantly nil)
                                        nido.core.client/command! (fn [_ _ c] (swap! sent conj [(:paid? c) (:tries c) (:words c)]) {:events []})]
                            (#'land/prepare-owed!)))]
                [@sent (filterv #(re-find #"pays|not upgraded" %) (str/split-lines out))]))
        why "the board's data could not be prepared: it broke"]
    (is (= [[[false nil why]] ["land · pays c1" (str "land · core not upgraded · " why)]] (run {:failed why}))
        "a release at fault: it failed, and waits for a newer landing")
    (is (= [[[false 3 why]] ["land · pays c1" (str "land · core not upgraded · " why)]] (run {:failed "it broke" :held? true} 2))
        "the machine's cause: one more try in a row, in words that say it was the making")
    (is (= [[] []] (run {:prepared "c1" :onto "c1" :image "sha256:i" :groups "g"})) "and nothing where it was made")))

(deftest the-upgrade-pays-what-every-stream-owes-at-once
  (let [one {:commit "c1" :at 1 :dashboard-only true} two {:commit "c2" :at 2 :dashboard-only false}]
    (is (= {:sent [["nido/a" ["c1"] true] ["nido/b" ["c2"] true]] :ran [[:all "c2"]] :code 0}
           (pay {"nido/a" {:unpaid-landings [one]} "nido/b" {:unpaid-landings [two]} "nido/c" {}} {:upgraded "c2"})))
    (testing "it names what it pays before it moves anything [an-upgrade-names-what-it-pays]"
      (let [lines (fn [states]
                    (let [out (with-out-str
                                (with-redefs [land/owing-streams      (constantly states)
                                              land/restart-daemon!    (fn [c] (println "MOVED") {:upgraded c})
                                              land/move-dashboard!    (fn [c] (println "MOVED") {:dashboard-moved c})
                                              nido.core.client/command! (constantly {:events []})]
                                  (#'land/pay-owed!)))]
                      (filter #(re-find #"pays|MOVED" %) (str/split-lines out))))]
        (is (= ["land · pays c1 c2" "MOVED"]
               (lines {"nido/a" {:unpaid-landings [(assoc one :failed? true)]} "nido/b" {:unpaid-landings [two]}})))
        (is (= ["land · pays the dashboard alone · c1" "MOVED"] (lines {"nido/a" {:unpaid-landings [one]}})))
        (is (= [] (lines {"nido/a" {}})))
        (with-redefs [nido.core.release/readings-prepared? (fn [_ c] (= "c1" c))]
          (is (= ["land · pays c1" "MOVED"]
                 (lines {"nido/a" {:unpaid-landings [(assoc one :place 1 :dashboard-only false) (assoc two :place 2)]}}))
              "and not what it leaves unpaid"))
        (with-redefs [nido.core.release/readings-prepared? (constantly false)]
          (is (= ["land · pays c1 c2"]
                 (lines {"nido/a" {:unpaid-landings [(assoc one :place 1) (assoc two :place 2)]}}))
              "and all that is owed where the data of none stands, though nothing is moved"))))
    (is (= [[:dashboard "c1"]] (:ran (pay {"nido/a" {:unpaid-landings [one]}} {:dashboard-moved "c1"}))))
    (testing "a failure is told, and only a newer landing has it tried again"
      (is (= [["nido/a" ["c1"] false "x"]] (:sent (pay {"nido/a" {:unpaid-landings [one]}} {:failed "x" :way-out "w"})))))
    (testing "one that was not tried is told as one more try of what is owed, with why, to every stream"
      (is (= [["nido/a" ["c1"] false 3 "x"] ["nido/b" ["c2"] false 3 "x"]]
             (:sent (pay {"nido/a" {:unpaid-landings [(assoc one :tries 2 :retry-at 5)]} "nido/b" {:unpaid-landings [two]}}
                         {:failed "x" :way-out "w" :held? true})))))
    (testing "another upgrade under way is no try"
      (is (= [["nido/a" ["c1"] false true "x"]]
             (:sent (pay {"nido/a" {:unpaid-landings [(assoc one :tries 2)]}} {:failed "x" :way-out "w" :held? true :another? true})))))
    (testing "nor is one the machine had no room for, however often [upgrade-tries-are-bounded]"
      (is (= [["nido/a" ["c1"] false true "x"]]
             (:sent (pay {"nido/a" {:unpaid-landings [(assoc one :tries 4)]}} {:failed "x" :way-out "w" :held? true :no-room? true})))))
    (testing "one that says it stays owed is told of no landing"
      (is (= [] (:sent (pay {"nido/a" {:unpaid-landings [one]}} {:failed "x" :way-out "w" :stays-owed? true})))))
    (testing "a dashboard that may not move alone has the whole clutch owed instead, and is no try"
      (let [told (atom []) wider {:failed "differs outside the dashboard: a.b" :way-out "w" :wider? true}
            run  (fn [answer]
                   (with-redefs [land/owing-streams (constantly {"nido/a" {:unpaid-landings [one]}})
                                 land/move-dashboard! (constantly wider)
                                 nido.core.client/command! (fn [k _ c] (swap! told conj [k (dissoc c :command :now)]) answer)]
                     (let [code (atom nil)] (with-out-str (reset! code (#'land/pay-owed!))) @code)))]
        (is (= nido.core.release/stays-owed-exit (run {:events []})))
        (is (= [["nido/a" true]] (map (fn [[k c]] [k (:wider? c)]) @told)))
        (is (= ["c1"] (:commits (second (first @told)))))
        (is (= 1 (run {:refused {:reason :x}})) "a core that did not take it has it counted, so it is not built over and over")))
    (testing "where the data of none is made, nothing is moved in the lane, and nobody is told anything"
      (with-redefs [nido.core.release/readings-prepared? (constantly false)]
        (is (= {:sent [] :ran [] :code nido.core.release/stays-owed-exit} (pay {"nido/a" {:unpaid-landings [two]}} {:upgraded "c2"}))
            "its exit says so to the core, which counts no try")))
    (testing "only up to the newest whose release has what it goes on from, and only that much is paid"
      (with-redefs [nido.core.release/readings-prepared? (fn [_ c] (= "c2" c))]
        (is (= {:sent [["nido/a" ["c1" "c2"] true]] :ran [[:all "c2"]] :code 0}
               (pay {"nido/a" {:unpaid-landings [(assoc one :place 1) (assoc two :place 2) {:commit "c3" :at 3 :place 3 :dashboard-only false}]}}
                    {:upgraded "c2"})))))
    (testing "nothing owed runs nothing"
      (is (= {:sent [] :ran [] :code 0} (pay {"nido/a" {}} nil))))
    (testing "a failed upgrade no newer landing has retried is no success, though none is owed"
      (is (= {:sent [] :ran [] :code 1} (pay {"nido/a" {:unpaid-landings [(assoc one :failed? true)]}} nil))))))

(deftest an-upgrade-onto-a-landing-the-services-hold-already-moves-nothing
  ;; A landed and its data was made, B landed after it, and a person upgraded onto B by hand: what each
  ;; service runs, and where they go, is the core's to say (`runtime/start-landing!`, runtime-test)
  (doseq [alone [false true]
          :let [sent (atom []) code (atom nil)
                states {"nido/a" {:unpaid-landings [{:commit "A" :at 1 :place 1 :dashboard-only alone}]}
                        "nido/b" {:unpaid-landings [{:commit "B" :at 2 :place 2 :dashboard-only false}]}}]]
    (with-redefs [land/owing-streams (constantly states)
                  nido.core.landing/upgrade-ready (constantly {:commit "A" :since 1 :dashboard-only alone})
                  land/not-upgradable (constantly nil)
                  nido.core.release/paths (constantly {})
                  nido.core.release/with-upgrade-lock (fn [_ f] (f))
                  nido.core.client/runtime! (constantly {:already "A"})
                  nido.core.client/command! (fn [k _ c] (swap! sent conj [k (:commits c) (:paid? c)]) {:events []})]
      (let [out (with-out-str (reset! code (#'land/pay-owed!)))]
        (is (= "land · the services already run A or newer · nothing was moved" (last (str/split-lines out))))
        (is (= [0 [["nido/a" ["A"] true]]] [@code @sent]) "A is paid and B stays owed")))))

(defn- owing-a
  "Run `f`, of `land`'s private steps, over a home `ps` that owes the landing `c`, its core answering
   `core` (fn [commit opts]) and every word told the streams kept in `told`: its exit code."
  [ps c told core f]
  (with-redefs [land/owing-streams (constantly {"nido/a" {:unpaid-landings [{:commit c :at 9 :place 1 :dashboard-only false}]}})
                land/not-upgradable (constantly nil)
                nido.core.release/paths (constantly ps)
                nido.core.release/readings-prepared said-of
                nido.core.release/with-upgrade-lock (fn [_ f] (f))
                land/through-core! core
                nido.core.client/command! (fn [_ _ c] (swap! told conj (:paid? c)) {:events []})]
    (let [code (atom nil)] (with-out-str (reset! code (f))) @code)))

;; F's push was cut off, S, which touches the dashboard alone, landed after it and moved the dashboard, and
;; F was recorded only then: a full upgrade is owed onto the older of the two.
(deftest an-owed-upgrade-whose-data-went-is-made-again-once
  (let [root  (str (fs/create-temp-dir {:prefix "owed-"}))
        ps    {:core root}
        stood (atom #{}) said (atom []) did (atom []) n (atom 0) runs (atom {:core "older" :dashboard "S"})
        core  (fn [c {:keys [prepare?]}]
                (let [onto (if (= "S" (:dashboard @runs)) "S" c)
                      {:keys [groups] :as p} (nido.core.release/readings-prepared ps c)]
                  (cond
                    (= #{"S"} (set (vals @runs))) {:already c}
                    prepare? (let [g (str "g" (swap! n inc))]
                               (swap! did conj [:made onto]) (reset! stood #{g})
                               {:prepared c :onto onto :image "sha256:i" :release onto :groups g})
                    (= onto (:onto p)) (do (swap! did conj [:upgraded onto groups]) (reset! runs {:core "S" :dashboard "S"}) {:upgraded c})
                    :else {:failed "none stands" :held? true :unprepared? true})))
        run   (fn [f]
                (reset! said []) (reset! did [])
                (with-redefs [nido.core.release/readings-stand? (fn [_ g] (contains? @stood g))]
                  [(owing-a ps "F" said core f) @did @said]))
        prepare #(run (fn [] (#'land/prepare-owed!))) pay #(run (fn [] (#'land/pay-owed!)))
        ;; deleted between what the Job read as owed and the core's own look
        pay-gone #(run (fn [] (with-redefs [nido.core.release/with-upgrade-lock (fn [_ f] (reset! stood #{}) (f))] (#'land/pay-owed!))))]
    (try
      (is (= [0 [[:made "S"]] []] (prepare)) "of the commit the dashboard is on, not of the older one owed")
      (is (= [3 [] []] (pay-gone)) "nothing is moved or told, the lock and the lane are let go")
      (is (= [3 [] []] (pay)) "nor by another try, while it does not stand")
      (is (= [0 [[:made "S"]] []] (prepare)))
      (let [kept @stood]
        (is (= [3 [] []] (pay-gone)))
        (is (= [1 [] [false]] (prepare)) "made twice and gone each time, it is not made a third time: the upgrade failed")
        (reset! stood kept))
      (is (= [0 [[:upgraded "S" "g2"]] [true]] (pay)) "where the second one stands, both services end on S")
      (is (= [0 [] [true]] (pay)) "and hold it from then on")
      (testing "data made for another commit than they go onto now is made again"
        (reset! runs {:core "older" :dashboard "older"})
        (is (= [3 [] []] (pay)))
        (is (= [0 [[:made "F"]] []] (prepare)))
        (is (= [0 [[:upgraded "F" "g3"]] [true]] (pay))))
      (finally (fs/delete-tree root)))))

;; `nido:land:upgrade :prepare true` run by hand as often as one likes.
(deftest preparing-again-while-the-data-stands-fails-no-landing
  (let [core  (str (fs/create-temp-dir {:prefix "again-"}))
        ps    {:core core}
        store (fs/path core "readings-next" "g1.db") mark (fs/path core "readings-next" "g1.db.whole")
        told  (atom [])
        ;; as the maker answers: it says where the store stood and it made none
        make! (fn [] (let [stood? (fs/exists? mark)]
                       (fs/create-dirs (fs/parent store)) (spit (str store) "") (spit (str mark) "")
                       (cond-> {:prepared "A" :onto "A" :image "sha256:i" :release "A" :groups "g1.db"} stood? (assoc :stood? true))))
        prepare (fn [& [meanwhile!]]
                  (owing-a ps "A" told (fn [_ o] (assert (:prepare? o)) (when meanwhile! (meanwhile!)) (make!)) #(#'land/prepare-owed!)))
        delete! #(run! fs/delete [store mark])]
    (try
      (is (= [0 0 0] (vec (repeatedly 3 prepare))) "it stands all the while")
      (delete!)
      (is (= [0 0 0] (vec (repeatedly 3 prepare))) "and so after it was made a second time")
      (is (= [] @told))
      (delete!)
      (is (= 1 (prepare)) "only the second deletion fails the upgrade")
      (is (= [false] @told))
      (testing "two at once, one of which waited for the other's making, made it once"
        (fs/delete-tree (fs/path core "readings-next"))
        (reset! told [])
        (is (= 0 (prepare prepare)))
        (is (= 1 (nido.core.release/readings-made ps "A")))
        (delete!)
        (is (= 0 (prepare prepare)) "so the first deletion has it made again")
        (delete!)
        (is (= [1 [false]] [(prepare) @told])))
      (testing "one that began before another's second making was said fails nothing"
        (fs/delete-tree (fs/path core "readings-next"))
        (reset! told [])
        (prepare) (delete!)
        (let [made nido.core.release/readings-made]
          (is (= 0 (with-redefs [nido.core.release/readings-made
                                 (fn [ps c] (if (fs/exists? mark)
                                              (made ps c)
                                              (do (make!)
                                                  (nido.core.release/readings-prepared! (assoc ps :readings "g1.db" :onto "A") c)
                                                  (made ps c))))]
                     (prepare)))))
        (is (= [] @told)))
      (finally (fs/delete-tree core)))))

;; What a person's own upgrade does to the preparation: the landing is in what the services run already.
(deftest a-landing-the-services-hold-already-has-no-data-made-and-is-paid
  (let [core (str (fs/create-temp-dir {:prefix "held-"}))
        ps   {:core core} told (atom []) asked (atom 0)
        run  (fn [f] (owing-a ps "A" told (fn [_ _] (swap! asked inc) {:already "A"}) f))]
    (try
      (is (= 0 (run #(#'land/prepare-owed!))) "the core says so before it starts a maker, or its maker once the making failed")
      (is (nido.core.release/readings-prepared? ps "A") "so the upgrade is not held back")
      (is (= [0 [true]] [(run #(#'land/pay-owed!)) @told]))
      (is (= 2 @asked))
      (finally (fs/delete-tree core)))))

(deftest what-the-owed-upgrade-goes-on-from-is-made-of-what-the-core-builds
  (let [run  (fn [owed answer]
               (let [did (atom [])]
                 (with-redefs [land/owing-streams (constantly {"nido/a" {:unpaid-landings owed}})
                               land/not-upgradable (constantly nil)
                               land/through-core! (fn [c o] (swap! did conj [:asked c o]) answer)
                               nido.core.release/paths (constantly {})
                               nido.core.release/with-upgrade-lock (fn [& _] (throw (ex-info "the making holds no lock" {})))
                               nido.core.client/command! (fn [_ _ c] (swap! did conj [:told (:commits c) (:paid? c)]) {:events []})
                               nido.core.release/readings-prepared! (fn [ps c] (swap! did conj [:prepared c (dissoc ps :stood?)]) nil)]
                   (let [code (atom nil)]
                     (with-out-str (reset! code (#'land/upgrade-here! :prepare)))
                     [@code @did]))))
        full {:commit "c1" :at 1 :dashboard-only false}
        asked [:asked "c1" {:prepare? true}]]
    (is (= [0 [asked [:prepared "c1" {:readings "g" :onto "c1" :image "sha256:i" :release "r"}]]]
           (run [full] {:prepared "c1" :onto "c1" :image "sha256:i" :release "r" :groups "g"}))
        "and the image it was made by is kept with it: the upgrade goes onto that very one")
    (is (= [1 [asked [:told ["c1"] false]]] (run [full] {:failed "it broke"}))
        "where it could not be made the upgrade failed, and waits for a newer landing")
    (is (= [0 []] (run [(assoc full :dashboard-only true)] {:failed "x"})))))

(deftest a-run-that-only-settles-is-a-job-of-its-own-type
  ;; [figures-give-the-median]: the row a Job leaves names its type, and an upgrade's figures read it
  (let [opened (fn [& args]
                 (let [seen (atom nil)]
                   (with-redefs [nido.coordinator.record.records/awaiting-core-restart (fn [f] (f))
                                 nido.boot.jobs/command-runner
                                 (fn [t] (fn [argv _] (reset! seen [t (vec (drop-while #(not= "nido:land:upgrade" %) argv))]) {:exit 0}))]
                     (apply land/upgrade-cmd args))
                   @seen))]
    (is (= [:core-upgrade ["nido:land:upgrade"]] (opened)))
    (is (= [:landing-settle ["nido:land:upgrade" ":settle" "true"]] (opened ":settle" "true")))
    (is (= [:readings-prepare ["nido:land:upgrade" ":prepare" "true"]] (opened ":prepare" "true"))))
  (testing "and exits on what it was run for alone"
    (let [run (fn [which settled paid]
                (with-redefs [land/settle-hand-pushes! (constantly settled) land/pay-owed! (constantly paid)]
                  (#'land/upgrade-here! which)))]
      (is (= 1 (run :settle 1 0)))
      (is (= 0 (run :upgrade 1 0)) "an upgrade that went through, whatever push stays unanswered")
      (is (= 1 (run :upgrade 0 1))))))

(deftest the-upgrade-reads-every-stream-the-core-does
  (let [held {"nido/a" {} "other/b" {:unpaid-landings [{:commit "c1" :at 1}]} "operator:clutch" {}}]
    (with-redefs [nido.core.client/states
                  (fn [prefix] {:states (into {} (filter #(.startsWith ^String (key %) prefix)) held)})]
      (is (= held (#'land/owing-streams))))))

;; ── the core's upgrade ──────────────────────────────────────────────────────

(defn- through-core
  "`restart-daemon!` (or, with `surface`, `move-dashboard!`) over a core that answers :land-upgrade
   with `answer`, and an upgrader that writes `log` and verdict `verdict`."
  [{:keys [answer verdict surface silent?]}]
  (let [asked (atom nil)
        home  (str (fs/create-temp-dir {:prefix "land-core"}))]
    (try
      (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                    nido.core.release/with-upgrade-lock (fn [_ f] (f))
                    nido.core.release/paths (constantly {:core home})
                    nido.core.client/runtime! (fn [verb arg & _]
                                                (reset! asked [verb arg])
                                                (let [a (or answer {:started "nido-b-upgrade" :id "land-1"})]
                                                  (when (:started a)
                                                    (fs/create-dirs (fs/path home "upgrades"))
                                                    (spit (str (fs/path home "upgrades" "land-1.log")) "putting the landing tip in\n")
                                                    (spit (str (fs/path home "upgrades" "land-1.edn")) (pr-str verdict))
                                                    (when-not silent?
                                                      (spit (str (fs/path home "upgrades" "land-1.exit")) "0")))
                                                  a))]
        (let [result (atom nil)
              out (with-out-str
                    (reset! result (if surface (#'land/move-dashboard! "tip") (#'land/restart-daemon! "tip"))))]
          {:asked @asked :result @result :out out}))
      (finally (fs/delete-tree home)))))

(deftest a-landing-asks-the-core-to-upgrade-onto-it-and-names-no-directory
  (let [{:keys [asked result out]} (through-core {:verdict {:upgraded "tip"}})]
    (is (= [:land-upgrade {:commit "tip" :surface-only? false}] asked)
        "the commit alone: the core puts it into the clutch's own checkout")
    (is (= {:upgraded "tip"} result))
    (is (str/includes? out "putting the landing tip in") "what the upgrader says is printed as it goes")))

(deftest a-core-that-does-not-start-it-fails-the-step-and-says-how-to-upgrade-by-hand
  (let [{:keys [result]} (through-core {:answer {:refused "no"}})]
    (is (re-find #"did not start" (:failed result)))
    (is (re-find #"nido core:upgrade" (:way-out result)))
    (is (not (re-find #"checkout" (:way-out result))) "no stale-checkout way-out")))

(deftest an-upgrade-that-was-not-tried-stays-owed
  ;; a person's upgrade runs, the core is being replaced by one, or one cut off was put back first:
  ;; none says anything of the landing, so none spends its upgrade
  (doseq [[why m] {"another upgrade runs"   {:answer {:refused "an upgrade of clutch m runs (nido-m-upgrade)"}}
                   "the core does not answer" {:answer {:unavailable {:message "no core"}}}
                   "one was put back"       {:verdict {:failed "an earlier upgrade was cut off; it is put back now, so run the upgrade again" :held? true}}}
          surface [false true]]
    (testing why
      (is (:held? (:result (through-core (assoc m :surface surface)))))))
  (testing "another upgrade running is told apart from every other reason, whoever refused: the core, or the lock"
    (is (:another? (:result (through-core {:answer {:refused "an upgrade of clutch m runs (nido-m-upgrade)" :running true}}))))
    (is (:another? (#'land/lock-refusal {:refused "another upgrade of this clutch runs" :held-by "h"})))
    (is (not (:another? (:result (through-core {:answer {:refused "starting the upgrade: exit 125"}}))))))
  (testing "that the machine had no room is passed on, of an upgrade as of a making"
    (is (:no-room? (:result (through-core {:verdict {:failed "no room" :held? true :no-room? true}})))))
  (testing "one cut off before its verdict says nothing of the landing either"
    (is (:held? (:result (through-core {:verdict nil})))))
  (testing "one that ran to its limit without a verdict is no try to make again: it is failed, and told"
    (with-redefs [runtime/upgrade-wait-ms 0]
      (let [{:keys [result]} (through-core {:silent? true})]
        (is (re-find #"no verdict within" (:failed result)))
        (is (not (:held? result)))))
    (testing "nor where the core has put back what it left meanwhile, and gave it the verdict cut off"
      (with-redefs [runtime/upgrade-limit-ms 0]
        (is (not (:held? (:result (through-core {:verdict nil}))))))))
  (testing "one that was tried and did not serve is told, and claims nothing of what serves now"
    (let [{:keys [result]} (through-core {:verdict {:failed "x did not serve — the core stays on y"}})]
      (is (not (:held? result)))
      (is (not (str/includes? (:way-out result) "still serves"))))))

(deftest the-gate-s-job-loads-what-it-registers-from-the-copy-it-runs
  (let [code (#'land/copy-code!)]
    (try
      (let [r (p/shell {:dir code :out :string :err :out :continue true}
                "bb" "--config" (str (fs/path code "bb.edn")) "-e"
                "(require '[nido.boot.jobs :as jobs]) (prn [:registered (jobs/harness-outside-runtime!)])")]
        (is (str/includes? (str (:out r)) "[:registered true]") (str (:out r))))
      (finally (fs/delete-tree code)))))

(deftest an-upgrade-the-upgrader-refused-fails-the-step
  (let [{:keys [result]} (through-core {:verdict {:failed "rebasing /nido/code/nido onto origin's main failed: conflicts, so nothing is upgraded"}})]
    (is (re-find #"conflicts" (:failed result)))
    (is (:way-out result))))

(deftest a-landing-s-upgrade-makes-no-data-and-moves-nothing-without-it
  (doseq [[what prepared forgot] [["deleted since" nil []]
                                  ["made for another commit than they go onto now" {:groups "g" :onto "x"} [nil]]]
          :let [forgotten (atom [])]]
    (with-redefs [nido.core.release/readings-prepared (constantly prepared)
                  nido.core.release/readings-prepared! (fn [_ c] (swap! forgotten conj c) nil)]
      (let [{:keys [result]} (through-core {:answer {:refused "the board's data for it does not stand" :unprepared? true}})]
        (is (= [true "the board's data for it does not stand, so nothing was moved"] ((juxt :stays-owed? :failed) result)) what)
        (is (= forgot @forgotten) "what was said of it is not relied on again")))))

(deftest the-upgrade-the-landings-owe-is-given-its-time
  (let [job-ms (fn [& args]
                 (let [seen (atom nil)]
                   (with-redefs [nido.coordinator.record.records/awaiting-core-restart (fn [f] (f))
                                 nido.boot.jobs/command-runner (fn [_] (fn [_ opts] (reset! seen (:timeout-ms opts)) {:exit 0}))]
                     (apply land/upgrade-cmd args))
                   @seen))]
    (is (< runtime/upgrade-wait-ms (job-ms) (:upgrade runtime/landing-run-ms))
        "the Job outlives the upgrade it follows, and ends before the container it runs in does")
    (is (< runtime/make-wait-ms (job-ms ":prepare" "true") (:prepare runtime/landing-run-ms)))
    (is (<= (* 2 (policy/of [:landing :readings-budget-ms])) runtime/make-limit-ms) "both tries")))

;; What follows a push refuses for another clutch itself, whatever the gate before it answered.
(deftest no-other-clutch-s-services-are-upgraded-by-a-landing
  (let [calls (atom [])]
    (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "brian" :mothership? false
                                                                     :home "/m/homes/brian" :machine "/m"}])
                  nido.platform.enclosure.container/runtime? (constantly true)
                  nido.core.release/with-upgrade-lock (fn [_ f] (f))
                  nido.core.client/runtime! (fn [& asked] (swap! calls conj asked) {:refused "no"})]
      (doseq [step [#'land/restart-daemon! #'land/move-dashboard!]]
        (let [r (step "tip")]
          (is (re-find #"this is clutch brian" (str (:skipped r))))
          (is (:way-out r))))
      (is (empty? @calls) "nothing is asked of any core"))))

(deftest gate-refuses-outside-the-mothership
  (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "brian" :mothership? false}])]
    (doseq [r [(land/gate! "/nowhere" {:onto "a" :tip "b"}) (land/prepare! "/nowhere")]]
      (is (= [:needs-work :gate-failed] ((juxt :outcome :cause) r)))
      (is (re-find #"only from the mothership" (:words r))))))

(deftest a-landing-asks-the-core-whatever-the-registry-names
  ;; r7-core N4: the upgrade builds from the origin store alone, so the projects registry's nido
  ;; entry decides nothing — the core (`start-landing!`) answers whether the clutch takes it
  (with-redefs [nido.platform.config/read-projects (constantly {})]
    (let [{:keys [asked result]} (through-core {:verdict {:upgraded "tip"}})]
      (is (= :land-upgrade (first asked)))
      (is (= {:upgraded "tip"} result)))))

(deftest the-upgrade-prints-one-core-line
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
        tests (atom nil)
        {:keys [result]} (run-gate wt nil :tests tests)]
    (is (= :landed (:outcome result)) (:words result))
    (is (true? (:surface-only? (:footprint (meta result)))))
    (is (= '[[app.ui.page-test]] @tests) "the gate runs exactly the tests whose requires reach Surface")))

(deftest an-arc-touching-anything-else-runs-the-whole-suite
  (let [wt    (surface-repo! "src/app/core/model.clj" "(ns app.core.model)\n(def m 1)\n")
        tests (atom nil)
        {:keys [result]} (run-gate wt nil :tests tests)]
    (is (= :landed (:outcome result)) (:words result))
    (is (false? (:surface-only? (:footprint (meta result)))))
    (is (= [:skip-fukan] @tests) "all of it but the tests that start a real fukan")))

(deftest an-arc-touching-what-the-fukan-tests-exercise-runs-them
  (doseq [[path text] [["src/nido/review/x.clj" "(ns nido.review.x)\n"]
                       ["src/nido/design/x.clj" "(ns nido.design.x)\n"]
                       ["src/nido/coordinator/record/fabric.clj" "(ns nido.coordinator.record.fabric)\n"]
                       ["test/nido/review/x_test.clj" "(ns nido.review.x-test)\n"]
                       ["bb.edn" "{}\n"]]]
    (testing path
      (let [tests (atom nil)]
        (is (= :landed (:outcome (:result (run-gate (surface-repo! path text) nil :tests tests)))))
        (is (= [:all] @tests) "the whole suite"))))
  (testing "paths that cannot be listed"
    (with-redefs [land/arc-paths (constantly nil)]
      (is (true? (:fukan? (#'land/classify "/x" "tip")))))))

(deftest what-the-gate-asks-of-the-suite
  (let [argv (fn [selection]
               (with-redefs [land/run-job! (fn [_ _ _ argv] {:exit 0 :argv argv})]
                 (let [[bb verb flag _file & more] (:argv (#'land/run-tests "/x" selection))]
                   (is (= ["bb" "nido:test" ":report"] [bb verb flag]))
                   (vec more))))]
    (is (= [] (argv :all)))
    (is (= [":suite" ":own" ":skip-fukan" "true"] (argv :skip-fukan)))
    (is (= [":namespaces" "[a b]"] (argv '[a b])))
    (is (= [":tests" "[a/t]"] (argv {:tests '[a/t]})))))

(deftest a-surface-only-landing-asks-the-core-to-move-the-dashboard-alone
  (let [{:keys [asked result]} (through-core {:surface true :verdict {:dashboard-moved "tip"}})]
    (is (= [:land-upgrade {:commit "tip" :surface-only? true}] asked) "the commit and that it is Surface-only, nothing else")
    (is (= {:dashboard-moved "tip"} result)))
  (let [{:keys [result]} (through-core {:surface true :answer {:already "tip"}})]
    (is (= {:already "tip"} result) "the dashboard runs it already: nothing is moved"))
  (let [{:keys [result]} (through-core {:surface true :verdict {:failed "release x differs from the running core (y) outside the dashboard: a.b"}})]
    (is (re-find #"outside the dashboard" (:failed result)) "the upgrader's reading decides, not the landing's paths")
    (is (not (:held? result))))
  (let [{:keys [result]} (through-core {:surface true :verdict {:failed "outside the dashboard: a.b" :wider? true}})]
    (is (true? (:wider? result)) "and says that the whole clutch is to go onto it instead"))
  (let [{:keys [result]} (through-core {:surface true :verdict {:failed "release x did not serve on the dashboard — restored y"}})]
    (is (re-find #"did not serve on the dashboard" (:failed result)) "a move put back is the landing's failure")))

(deftest the-upgrade-says-what-it-did
  (let [line (fn [o] (with-out-str (#'land/report-restart! o)))]
    (is (re-find #"(?m)^land · dashboard moved onto 0123456789ab · core not upgraded$"
                 (line {:dashboard-moved "0123456789abcdef"})))
    (is (re-find #"(?m)^land · core upgraded onto tip$" (line {:upgraded "tip"})))
    (is (re-find #"(?m)^land · the services already run tip or newer · nothing was moved$" (line {:already "tip"})))
    (is (= 1 (let [code (atom nil)] (with-out-str (reset! code (#'land/report-restart! {:failed "x" :way-out "w"}))) @code)))))

(deftest outside-the-runtime-a-landing-upgrades-nothing-and-leaves-the-host-checkout
  ;; r6 decision 9: landing from a host checkout before the cutover touches neither ~/Code/nido nor
  ;; the host's services, and says why where the lander reads it.
  (with-redefs [nido.platform.enclosure.container/runtime? (constantly false)]
    (let [r (#'land/outside-runtime-skip)]
      (is (re-find #"outside nido's runtime" (:skipped r)))
      (is (re-find #"~/Code/nido and the host's services were left as they are" (:skipped r)))
      (is (re-find #"do not rebase ~/Code/nido or run core:upgrade" (:way-out r)))
      (is (re-find #"sitting has begun" (:way-out r)))))
  (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)]
    (is (nil? (#'land/outside-runtime-skip)))))

(deftest a-landing-by-a-nido-that-predates-its-runtime-is-refused-at-its-check
  ;; r6 decision 9: the host's `nido land` runs ~/Code/nido's landing, whose step after the push
  ;; rebases ~/Code/nido; its gate runs this tree's land:check, which refuses it before anything.
  (let [refusal (fn [runtime? env opts]
                  (with-redefs [nido.platform.enclosure.container/runtime? (constantly runtime?)
                                land/landing-env (constantly env)]
                    (#'land/pre-runtime-landing opts)))]
    (is (re-find #"predates its runtime" (str (refusal false "1" {}))) "a landing that did not mark its check")
    (is (nil? (refusal false "1" {:runtime-landing "true"})) "this tree's own landing marks it")
    (is (nil? (refusal false "1" {:runtime-landing true})) "however the flag is read")
    (is (re-find #"predates its runtime" (str (refusal false nil {:report "/x/report.edn"})))
        "nor one a queue's preparation asked for, which runs as no landing Job")
    (is (nil? (refusal false nil {:report "/x/report.edn" :runtime-landing "true"})))
    (is (nil? (refusal false nil {})) "a person's land:check, in no landing, is never refused")
    (is (nil? (refusal true "1" {})) "in the runtime no host checkout is at stake"))
  (testing "a queue of that nido's, whose core still runs, reads why, and that nothing was learnt of the change"
    (let [file (str (fs/path (fs/create-temp-dir) "report.edn"))]
      (#'land/report-pre-runtime! {:report file} "predates")
      (is (= {:outcome :interrupted :cause :unreadable :words "predates"}
             (select-keys (#'land/check-answer {:exit 1 :report (edn/read-string (slurp file))}) [:outcome :cause :words])))
      (is (nil? (#'land/report-pre-runtime! {} "predates")) "a check asked for no report writes none"))))

(deftest a-hex-commit-id-reaches-the-gate-as-written
  ;; EDN reads 59e79580 as a number — Infinity — and the landing refused "could not be read".
  (doseq [rev ["59e79580" "c6573047" "qkrxzlww"]]
    (let [seen (atom nil)]
      (with-redefs [land/prepare! (fn [& args] (reset! seen (vec args))
                                                {:outcome :needs-work :cause :conflict :words "stop here" :ms {}})
                                land/keep-hand-landing! (constantly nil)]
        (with-out-str (land/land ":cwd" "/nowhere" ":rev" rev)))
      (is (= rev (second @seen)) rev))))

(deftest an-upgrade-lock-that-could-not-be-taken-spends-no-landing-s-upgrade
  ;; nothing was asked, so nothing is known against the landing: one more try, never a failed upgrade
  (let [calls (atom [])]
    (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                  nido.core.release/with-upgrade-lock (fn [_ _] {:refused "the upgrade lock could not be taken: no space"})
                  nido.core.client/runtime! (fn [& a] (swap! calls conj a) {:started "x" :id "y"})]
      (doseq [r [(#'land/restart-daemon! "tip") (#'land/move-dashboard! "tip")]]
        (is (re-find #"no space" (str (:failed r))) "it says why")
        (is (:way-out r))
        (is (not (:another? r)))
        (is (= 1 (:tries (#'land/not-paid {} r))) "a try that started no upgrade")
        (is (empty? @calls) "and asks the core nothing")))))

(deftest a-landing-asks-nothing-while-another-upgrade-holds-the-lock
  (let [calls (atom [])]
    (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                  nido.core.release/with-upgrade-lock (fn [_ _] {:refused "another upgrade of this clutch runs (pid 42)" :held-by 42})
                  nido.core.client/runtime! (fn [& a] (swap! calls conj a) {:started "x" :id "y"})]
      (let [r (#'land/restart-daemon! "tip")]
        (is (re-find #"pid 42" (:failed r)) "it says which process holds the lock")
        (is (:way-out r))
        (is (empty? @calls) "and asks the core nothing")
        (is (:held? r) "so the upgrade stays owed, and nobody is told it was tried")))))

;; ── r4-cutover B1: landing from a host checkout ─────────────────────────────────────────────

(deftest outside-the-runtime-a-pushed-landing-asks-no-core-and-takes-no-lock
  ;; The landing that moves nido into its runtime is made from a host checkout: after its push it
  ;; must neither ask a core for an upgrade nor take the upgrade lock in the host's home.
  (let [asked (atom [])
        out   (with-out-str
                (with-redefs [nido.platform.enclosure.container/runtime? (constantly false)
                              land/prepare-and-gate! (fn [& _] [:land {:outcome :landed :commit "0123456789abcdef" :flaky [] :ms {}} false])
                              nido.core.client/command! (fn [& a] (swap! asked conj [:command a]) {:refused {:reason :x}})
                              land/owner-unread (constantly nil)
                              nido.review.cwd/project+ws-from-cwd (constantly nil)
                              nido.core.release/with-upgrade-lock (fn [& a] (swap! asked conj [:lock a]) {:upgraded "x"})
                              nido.core.client/runtime! (fn [& a] (swap! asked conj [:core a]) {:started "x"})]
                  (is (= 0 (land/land ":cwd" "/nowhere")))))]
    (is (empty? @asked) "no lock taken, no core asked")
    (is (re-find #"(?m)^land · core not upgraded · this landing ran outside nido's runtime" out))
    (is (re-find #"(?m)^land ok · 0123456789ab is on origin's main" out))))

(deftest outside-the-runtime-a-push-is-admitted-by-no-core
  ;; a core there is one of a home not yet cut over: a push it admitted would be an upgrade it owes,
  ;; and it would pay it by rebasing the host's checkout and restarting the host's services
  (let [run (fn [runtime?]
              (let [asked (atom [])]
                (with-redefs [nido.platform.enclosure.container/runtime? (constantly runtime?)
                              nido.core.client/command! (fn [_ _ c] (swap! asked conj (:command c)) {:events []})
                              vcs-guard/active? (constantly false)
                              land/not-the-mothership (constantly nil)
                              land/fetch! (constantly nil)
                              land/stream-of (constantly "k")
                              land/holding-slot (fn [_ f] (f))
                              land/on-a-copy (fn [_ _ f] (f {:dir "/x" :tip "c" :onto "m"}))
                              land/land-copy! (fn [_ p _] ((:admit! p) "c") ((:unpushed! p) "c")
                                                {:outcome :interrupted :cause :unreadable :words "w"})]
                  (land/gate! "/nowhere" {:onto "m" :tip "t"}))
                @asked))]
    (is (= [] (run false)))
    (is (= [:admit-push :record-push-refused] (run true)))))

(deftest outside-the-runtime-land-and-its-check-enclose-with-the-harness
  (let [registered (atom 0)]
    (with-redefs [nido.boot.jobs/harness-outside-runtime! (fn [] (swap! registered inc) true)
                  tasks.nido-land/in-landing-job? (constantly true)
                  land/land (fn [& _] 0)
                  land/check (fn [& _] 0)
                  ;; in a landing's own suite the mark is inherited: this check is no landing's
                  land/landing-env (constantly nil)]
      (land/land-cmd)
      (land/cmd))
    (is (= 2 @registered) "bb nido:land and bb nido:land:check each register it at their entry")))

(deftest the-harness-registers-only-outside-the-runtime
  (let [registered (atom 0)]
    (with-redefs [nido.test.enclosure-driver/register! (fn [] (swap! registered inc) nil)]
      (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)]
        (is (false? (nido.boot.jobs/harness-outside-runtime!)) "in the runtime every Job is a container"))
      (is (= 0 @registered))
      (with-redefs [nido.platform.enclosure.container/runtime? (constantly false)]
        (is (true? (nido.boot.jobs/harness-outside-runtime!))))
      (is (= 1 @registered)))))
