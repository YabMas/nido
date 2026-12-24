(ns nido.coordinator.lane.landing-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.lane.landing :as sut]
   [nido.coordinator.record.workstream :as ws]
   [nido.github.client :as github]
   [nido.platform.project :as project]))

(defn- with-landing
  "Run `f` with the project declaring `l` and the workstream bound to what it declares."
  [l f]
  (with-redefs [project/get-project (fn [_] (cond-> {:directory "/x"} (some? l) (assoc :landing l)))
                ws/recipe-binding   (fn [p _] {:qa nil :landing (project/landing p)})]
    (f)))

(deftest a-project-lands-by-the-procedure-it-declares
  (let [calls (atom [])]
    (with-redefs [github/sh!          (fn [args] (throw (ex-info "a real gh call" {:args args})))
                  github/pr-branches  (fn [_ _] {:status :ok :state "open" :base "main" :head "h" :default-branch "main"})
                  github/pr-stack     (fn [_ _] {:status :ok :stack nil})
                  github/land-pr!   (fn [r n] (swap! calls conj [:auto r n]) {:status :ok :via :auto})
                  github/squash-pr! (fn [r n] (swap! calls conj [:squash r n]) {:status :ok :via :squash})]
      (with-landing nil
        #(is (= {:status :ok :via :auto :procedure :pr-auto :pr "o/r#4"} (sut/land! :p "ws" {:pr "o/r#4" :prs ["o/r#4"]}))
             "undeclared is :pr-auto"))
      (with-landing :pr-squash
        #(is (= :squash (:via (sut/land! :p "ws" {:pr "o/r#5" :prs ["o/r#5"]})))))
      (is (= [[:auto "o/r" 4] [:squash "o/r" 5]] @calls) "each runs its own merge and nothing else"))))

(deftest a-landing-that-cannot-run-is-refused-before-anything-runs
  (with-redefs [github/land-pr!   (fn [& _] (throw (ex-info "ran" {})))
                github/squash-pr! (fn [& _] (throw (ex-info "ran" {})))]
    (with-landing :pr-squash
      #(is (= :refused (:error (sut/land! :p "ws" {}))) "a PR procedure needs the PR"))
    (with-landing :pr-merge-please
      (fn []
        (is (= :refused (:error (sut/land! :p "ws" {:pr "o/r#1"}))) "an undeclared value is refused by name")
        (with-redefs [ws/recipe-binding (fn [p _] {:qa nil :landing (project/landing p)})]
          (is (map? (sut/names-pr? :p "ws")) "and a workstream bound to it reads neither answer"))))
    (with-landing :push-main
      (fn []
        (with-redefs [ws/recipe-binding (fn [p _] {:qa nil :landing (project/landing p)})]
          (is (false? (sut/names-pr? :p "ws"))))
        (is (= :refused (:error (sut/land! :p "ws" {}))) "a push needs the worktree to run in")))))

(deftest a-named-pr-lands-only-when-it-is-the-workstreams-own
  ;; [verb-picks-the-landing-pr]: land! itself refuses a named PR its :prs does not hold.
  (with-redefs [github/land-pr!   (fn [& _] (throw (ex-info "ran" {})))
                github/squash-pr! (fn [& _] (throw (ex-info "ran" {})))
                github/pr-branches (fn [& _] (throw (ex-info "read" {})))]
    (with-landing :pr-auto
      (fn []
        (let [r (sut/land! :p "ws" {:pr "o/r#9" :prs []})]
          (is (= :refused (:error r)))
          (is (re-find #"not one this workstream records" (:detail r)) (pr-str r)))
        (is (= :refused (:error (sut/land! :p "ws" {:pr "o/r#9" :prs ["o/r#4" "x/y#9"]})))
            "another number, or the same number in another repository, is not its own")))))

(defn- fake-run
  "The job-client running a :landing Job of `bb nido:land` that printed `out` and `err` and exited
   `exit`: its output echoed as the real one echoes it, kept where the call names, answered as the
   job-client answers."
  [exit out err]
  (fn [call]
    (spit (:out-file call) out)
    (spit (:err-file call) err)
    (print out) (flush)
    (if (zero? exit)
      {:answer :succeeded :job "landing-1" :output {}}
      {:answer :ended :job "landing-1" :state :failed :outcome {:ended :exited :exit exit}})))

(defn- push-run
  "What land! answers for a :push-main run that printed `out` and `err` and exited `exit`, and what
   it passed through to this process's output."
  [exit out err]
  (with-redefs [agent/launch! (fake-run exit out err)]
    (let [seen (java.io.StringWriter.)
          r    (binding [*out* seen *err* seen]
                 (with-landing :push-main #(sut/land! :p "ws" {:dir "/wt"})))]
      [r (str seen)])))

(deftest a-push-landing-is-answered-in-the-words-it-reported
  (testing "a refusal is answered in its REFUSED line and its way out, passed through as it printed"
    (let [out    (str "land · fetching\nland REFUSED · the copy conflicts with origin's main over 8 files\n"
                      "\nHow to clear it:\n  jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again\n")
          [r seen] (push-run 1 out "")]
      (is (= :refused (:error r)))
      (is (= (str "land REFUSED · the copy conflicts with origin's main over 8 files\nHow to clear it:\n"
                  "jj rebase -b @ -d main@origin in the worktree, resolve the conflicts, then run it again")
             (:detail r)))
      (is (re-find #"land · fetching" seen) "its output is passed through")))
  (testing "a refusal is answered whole: the lines that continue it, as a failed fetch's stderr does"
    (let [out (str "land · fetching origin\n"
                   "land REFUSED · origin could not be fetched: Error: failed to connect\n"
                   "Caused by: ssh: Could not resolve hostname github.com\n"
                   "\nHow to clear it:\n  check the network, then run it again\n")
          [r] (push-run 1 out "")]
      (is (= (str "land REFUSED · origin could not be fetched: Error: failed to connect\n"
                  "Caused by: ssh: Could not resolve hostname github.com\n"
                  "How to clear it:\ncheck the network, then run it again")
             (:detail r)))))
  (testing "a run that pushed is ok whatever its exit code"
    (is (= {:status :ok :via :push :procedure :push-main}
           (first (push-run 1 "land pushed · abc123\nland · the landing could not be recorded\n" "")))))
  (testing "a run that failed before its gate answered is quoted by its last lines, error output included"
    (let [[r] (push-run 1 "" "Syntax error compiling at (nido/x.clj:3:1).\nUnable to resolve symbol: foo\n")]
      (is (re-find #"Unable to resolve symbol: foo" (:detail r)))
      (is (not= "bb nido:land exited 1" (:detail r)) "never the exit code alone"))))

(deftest a-push-landing-acts-for-the-clutch-that-asks-for-it
  ;; bb nido:land runs in the worktree, outside the home: it is handed the clutch, or resolves none.
  (let [opts (atom nil)]
    (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "m" :home "/tmp/x-m" :machine "/tmp/x"}])
                  agent/launch!                (fn [call] (reset! opts call) ((fake-run 0 "" "") call))]
      (with-landing :push-main
        #(is (= :ok (:status (sut/land! :p "ws" {:dir "/wt"})))))
      (is (= {"NIDO_HOME" "/tmp/x-m" "NIDO_MACHINE" "/tmp/x" "NIDO_LANDING_JOB" "1"} (:env @opts))
          "told it runs as its landing Job already, so it opens no second one")
      (is (= :landing (:job-type @opts)) "it runs as a :landing Job")
      (is (true? (:or-operator? @opts)) "owned by the calling Job, else its clutch's operator"))))

;; ── settling the PR a landing with no :pr lands ─────────────────────────────────────────────

(def ^:private layers
  "ws-20261120-d22b85's refs: seven layers, each based on the one beneath, the bottom on main."
  [6652 6653 6654 6655 6656 6657 6743])

(defn- ref-of [n] (str "brian-study/brian#" n))

(defn- chain
  "Open PRs `ns`, each based on the previous one's head, the first on main."
  [ns]
  (into {} (map (fn [[below n]] [n {:state "open" :base (if below (str "s--" below) "main") :head (str "s--" n)}])
                (map vector (cons nil ns) ns))))

(defn- in-world
  "Run `f` against a GitHub of `prs` ({n {:state :base :head}}, the default branch main), the open
   stacks `stacks` ([{:number :base :prs}]) and head containment `contains?` (a fn of [a b]),
   every adapter read answered from it and every write recorded — sh! itself refusing to run, so
   nothing here reaches a real gh. Answer [result writes]."
  [{:keys [prs stacks contains? land]} f]
  (let [writes (atom [])
        prs    (atom prs)]
    (with-redefs [github/sh!            (fn [args] (throw (ex-info "a real gh call" {:args args})))
                  github/pr-branches    (fn [_ n] (if-let [p (get @prs n)]
                                                    (assoc p :status :ok :default-branch "main" :head-sha (str "sha" n))
                                                    {:error :gh :reason :pr-read :detail "gh: Not Found (HTTP 404)"}))
                  github/pr-stack       (fn [_ n] {:status :ok :stack (some #(when (some #{n} (:prs %)) %) stacks)})
                  github/head-contains? (fn [_ a b] {:status :ok :contains? (boolean ((or contains? (constantly false)) a b))})
                  github/retarget-pr!   (fn [_ n base] (swap! writes conj [:retarget n base])
                                          (swap! prs assoc-in [n :base] base) {:status :ok})
                  github/land-pr!       (fn [_ n] (swap! writes conj [:land n]) (or land {:status :ok :via :queue}))
                  github/squash-pr!     (fn [_ n] (swap! writes conj [:squash n]) {:status :ok :via :squash})]
      (with-landing nil #(swap! writes conj [:result (f)])))
    (let [ws @writes] [(second (peek ws)) (vec (butlast ws))])))

(defn- land-own [] (sut/land! :p "ws" {:prs (mapv ref-of layers)}))

(deftest with-no-pr-the-landing-settles-on-its-stacks-top
  (let [[r writes] (in-world {:prs (chain layers) :stacks [{:number 6658 :base "main" :prs layers}]} land-own)]
    (is (= {:status :ok :via :queue :procedure :pr-auto :pr (ref-of 6743)} r))
    (is (= [[:land 6743]] writes) "the top alone is handed on — land-pr! collapses it — and nothing else is written")))

(deftest a-landing-cut-short-is-finished-by-the-next
  (testing "after its unstack: the top is the one PR nothing is based on, moved onto main and landed"
    (let [[r writes] (in-world {:prs (chain layers)} land-own)]
      (is (= (ref-of 6743) (:pr r)))
      (is (= [[:retarget 6743 "main"] [:land 6743]] writes) "only the settled PR is retargeted, then landed")))
  (testing "after its retarget: two PRs nothing is based on, and the one holding the other's commits lands"
    (let [[r writes] (in-world {:prs      (assoc-in (chain layers) [6743 :base] "main")
                                :contains? (fn [a _] (= a 6743))}
                               land-own)]
      (is (= (ref-of 6743) (:pr r)))
      (is (= [[:land 6743]] writes) "already on main: no retarget")))
  (testing "two tips neither of which holds the other's commits is refused, asking for no PR"
    (let [[r writes] (in-world {:prs (assoc-in (chain layers) [6743 :base] "main")} land-own)]
      (is (= :refused (:error r)))
      (is (= [] writes))
      (is (not (re-find #":pr\b|name a PR|which PR" (:detail r))))
      (is (re-find #"press Land again" (:detail r))))))

(deftest a-named-pr-cut-short-is-finished-as-an-inferred-one-is
  (testing "after its unstack, before its retarget: the named top is moved onto main, then landed"
    (let [[r writes] (in-world {:prs (chain layers)}
                               #(sut/land! :p "ws" {:pr (ref-of 6743) :prs (mapv ref-of layers)}))]
      (is (= (ref-of 6743) (:pr r)))
      (is (= [[:retarget 6743 "main"] [:land 6743]] writes) "never a merge into the layer beneath")))
  (testing "the same for :pr-squash"
    (let [writes (atom [])]
      (with-redefs [github/sh!            (fn [args] (throw (ex-info "a real gh call" {:args args})))
                    github/pr-branches    (fn [_ n] (assoc (get (chain layers) n) :status :ok :default-branch "main"))
                    github/pr-stack       (fn [_ _] {:status :ok :stack nil})
                    github/retarget-pr!   (fn [_ n base] (swap! writes conj [:retarget n base]) {:status :ok})
                    github/squash-pr!     (fn [_ n] (swap! writes conj [:squash n]) {:status :ok :via :squash})]
        (with-landing :pr-squash
          #(sut/land! :p "ws" {:pr (ref-of 6743) :prs (mapv ref-of layers)}))
        (is (= [[:retarget 6743 "main"] [:squash 6743]] @writes)))))
  (testing "a named PR based on a branch no own PR heads is refused, nothing written"
    (let [[r writes] (in-world {:prs (assoc-in (chain layers) [6743 :base] "someone-elses-branch")}
                               #(sut/land! :p "ws" {:pr (ref-of 6743) :prs (mapv ref-of layers)}))]
      (is (= :refused (:error r)))
      (is (= [] writes))
      (is (re-find #"press Land again" (:detail r)))))
  (testing "a named PR in a stack is handed to land-pr!, which collapses it"
    (let [[_ writes] (in-world {:prs (chain layers) :stacks [{:number 6658 :base "main" :prs layers}]}
                               #(sut/land! :p "ws" {:pr (ref-of 6743) :prs (mapv ref-of layers)}))]
      (is (= [[:land 6743]] writes)))))

(deftest a-landing-the-prs-do-not-settle-is-refused-before-anything-is-written
  (doseq [[why world]
          [["some stacked, some not"
            {:prs (chain layers) :stacks [{:number 6658 :base "main" :prs (vec (take 4 layers))}]}]
           ["in two stacks"
            {:prs (chain layers) :stacks [{:number 1 :base "main" :prs (vec (take 4 layers))}
                                          {:number 2 :base "s--6655" :prs (vec (drop 4 layers))}]}]
           ["a stack whose top is not the workstream's"
            {:prs (chain layers) :stacks [{:number 6658 :base "main" :prs (conj layers 9999)}]}]
           ["a PR based on a branch that is no own PR's and not main"
            {:prs (assoc-in (chain layers) [6652 :base] "someone-elses-branch")}]
           ["none open"
            {:prs (update-vals (chain layers) #(assoc % :state "closed"))}]]]
    (let [[r writes] (in-world world land-own)]
      (is (= :refused (:error r)) why)
      (is (= [] writes) (str why ": nothing written"))
      (is (re-find #"brian-study/brian#" (:detail r)) (str why ": the sentence names the refs"))
      (is (re-find #"press Land again" (:detail r)) (str why ": and says what to do next"))
      (is (not (re-find #":pr\b|name a PR|which PR" (:detail r))) (str why ": and asks for no PR")))))

(deftest a-stack-on-a-foreign-branch-is-refused-before-its-collapse
  (doseq [[why f] [["inferred" land-own]
                   ["named" #(sut/land! :p "ws" {:pr (ref-of 6743) :prs (mapv ref-of layers)})]]]
    (let [[r writes] (in-world {:prs    (assoc-in (chain layers) [6652 :base] "someone-elses-branch")
                                :stacks [{:number 6658 :base "someone-elses-branch" :prs layers}]}
                               f)]
      (is (= :refused (:error r)) why)
      (is (= [] writes) (str why ": nothing handed to GitHub"))
      (is (re-find #"press Land again" (:detail r)) why))))

(deftest a-slug-is-one-repository-whatever-its-case
  (let [[r writes] (in-world {:prs (chain layers) :stacks [{:number 6658 :base "main" :prs layers}]}
                             #(sut/land! :p "ws" {:prs (mapv (fn [n] (str (if (odd? n) "Brian-Study/Brian#" "brian-study/brian#") n))
                                                             layers)}))]
    (is (= :ok (:status r)) (pr-str r))
    (is (= [[:land 6743]] writes))))

(deftest one-pr-recorded-under-two-spellings-is-one-candidate
  (testing "the one open PR, on main"
    (let [[r writes] (in-world {:prs {4 {:state "open" :base "main" :head "s"}}}
                               #(sut/land! :p "ws" {:prs ["Brian-Study/Brian#4" (ref-of 4)]}))]
      (is (= :ok (:status r)) (pr-str r))
      (is (= "Brian-Study/Brian#4" (:pr r)) "under the first spelling recorded")
      (is (= [[:land 4]] writes))))
  (testing "a collapse cut short after its retarget, its top recorded twice"
    (let [[r writes] (in-world {:prs      (assoc-in (chain layers) [6743 :base] "main")
                                :contains? (fn [a _] (= a 6743))}
                               #(sut/land! :p "ws" {:prs (conj (mapv ref-of layers) "BRIAN-STUDY/brian#6743")}))]
      (is (= (ref-of 6743) (:pr r)) (pr-str r))
      (is (= [[:land 6743]] writes)))))

(deftest a-base-is-owned-only-within-its-own-repository
  (let [world  {["a/repo" 1] {:state "open" :base "feature" :head "a1" :default-branch "main"
                             :base-repo "a/repo" :head-repo "a/repo"}
                ["b/repo" 2] {:state "open" :base "master" :head "feature" :default-branch "master"
                             :base-repo "b/repo" :head-repo "b/repo"}}
        writes (atom [])
        go     (fn [world pr]
                 (with-redefs [github/sh!          (fn [args] (throw (ex-info "a real gh call" {:args args})))
                               github/pr-branches  (fn [r n] (assoc (get world [r n]) :status :ok))
                               github/pr-stack     (fn [_ _] {:status :ok :stack nil})
                               github/retarget-pr! (fn [_ n b] (swap! writes conj [:retarget n b]) {:status :ok})
                               github/land-pr!     (fn [_ n] (swap! writes conj [:land n]) {:status :ok :via :auto})]
                   (with-landing nil #(sut/land! :p "ws" {:pr pr :prs ["a/repo#1" "b/repo#2"]}))))]
    (is (= :refused (:error (go (assoc world ["b/repo" 2] {:state "open" :base "main" :head "feature"
                                                          :default-branch "main"
                                                          :base-repo "b/repo" :head-repo "b/repo"})
                                "a/repo#1")))
        "a branch named feature in b/repo is no own base in a/repo")
    (is (= [] @writes))
    (is (= :ok (:status (go (assoc-in world [["a/repo" 1] :base] "main") "a/repo#1")))
        "each PR is held to its own repository's default branch")
    (is (= [[:land 1]] @writes))))

(deftest a-fork-main-into-main-is-a-pr-like-any-other
  (testing "one PR whose head is a fork's main and whose base is the repository's main"
    (let [[r writes] (in-world {:prs {4 {:state "open" :base "main" :head "main"
                                         :base-repo "brian-study/brian" :head-repo "someone/brian"}}}
                               #(sut/land! :p "ws" {:prs [(ref-of 4)]}))]
      (is (= :ok (:status r)) (pr-str r))
      (is (= [[:land 4]] writes))))
  (testing "a fork's head named like a base repository branch is not that branch"
    (let [[r writes] (in-world {:prs {4 {:state "open" :base "main" :head "feature"
                                         :base-repo "brian-study/brian" :head-repo "someone/brian"}
                                      5 {:state "open" :base "feature" :head "s5"
                                         :base-repo "brian-study/brian" :head-repo "brian-study/brian"}}}
                               #(sut/land! :p "ws" {:prs [(ref-of 4) (ref-of 5)]}))]
      (is (= :refused (:error r)) "#5 sits on the base repository's feature, which no own PR heads")
      (is (= [] writes)))))

(deftest one-ref-is-the-pr-that-lands
  (let [[r writes] (in-world {:prs {4 {:state "open" :base "main" :head "s"}}}
                             #(sut/land! :p "ws" {:prs [(ref-of 4)]}))]
    (is (= (ref-of 4) (:pr r)))
    (is (= [[:land 4]] writes)))
  (let [[r writes] (in-world {} #(sut/land! :p "ws" {:prs []}))]
    (is (= :refused (:error r)) "no PR recorded at all")
    (is (= [] writes))))

(deftest a-refusal-says-what-blocked-it-and-what-to-do-next-with-githubs-words-beside-it
  (doseq [[refused github?]
          [[{:error :gh :reason :merge :detail "required checks are failing"} true]
           [{:error :gh :reason :unstack :stack 6658 :detail "a PR in the stack is queued"} true]
           [{:error :gh :reason :retarget :stack 6658 :base "main" :detail "Cannot change the base branch"} true]
           [{:error :gh :reason :stack-read :detail "gh: Server Error (HTTP 502)"} true]
           [{:error :auth :reason :merge :detail "gh auth login required"} true]
           [{:error :gh :reason :not-top :stack 6658 :top 6743 :detail "pull request 6654 is in stack 6658"} false]
           [{:error :gh :reason :no-route :detail "o/r has no merge queue"} false]]]
    (let [[r _] (in-world {:prs {6743 {:state "open" :base "main" :head "s"}} :land refused}
                          #(sut/land! :p "ws" {:pr (ref-of 6743) :prs [(ref-of 6743)]}))]
      (is (= (:error refused) (:error r)))
      (is (re-find #"(?i)press Land again|Land again" (:detail r)) (pr-str (:reason refused)))
      (is (not= (:detail refused) (:detail r)) "never gh's words in place of the sentence")
      (if github?
        (is (= (:detail refused) (:github r)) "GitHub's words beside it")
        (is (nil? (:github r)))))))

(deftest a-workstream-bound-to-no-recipe-names-no-landing
  (with-redefs [ws/recipe-binding (constantly nil)
                github/land-pr!   (fn [& _] (throw (ex-info "ran" {})))]
    (let [r (sut/names-pr? :p "ws-1")]
      (is (= :unbound (:error r)) "neither a PR nor a push: refused, never :pr-auto by default")
      (is (re-find #"bindings :backfill true" (:detail r)) "naming the backfill"))
    (is (= :unbound (:error (sut/land! :p "ws-1" {:pr "o/r#4"}))) "and lands by no default")))

(deftest a-workstream-lands-by-the-landing-it-was-bound-to
  (let [calls (atom [])]
    (with-redefs [project/get-project (fn [_] {:directory "/x" :landing :pr-auto})
                  ws/recipe-binding   (fn [_ _] {:qa nil :landing :push-main})
                  github/land-pr!     (fn [& _] (throw (ex-info "ran" {})))]
      (with-redefs-fn {#'sut/push-main! (fn [dir] (swap! calls conj dir) {:status :ok :via :push})}
        #(is (= {:status :ok :via :push :procedure :push-main} (sut/land! :p "ws" {:dir "/wt"}))
             "a registry edit after binding moves no workstream already bound"))
      (is (= ["/wt"] @calls)))))

(deftest a-pr-that-lacks-the-finished-commit-is-refused-before-anything-is-written
  (let [asked (atom [])
        prs   {4 {:state "open" :base "main" :head "h"}}
        land  (fn [answer opts]
                (in-world {:prs prs}
                          #(with-redefs [github/commit-contains?
                                           (fn [& args] (swap! asked conj (vec args)) answer)]
                               (sut/land! :p "ws" (merge {:prs ["o/r#4"]} opts)))))]
    (testing "a commit never pushed to the PR"
      (doseq [opts [{:commit "mine"} {:commit "mine" :pr "o/r#4"}]]
        (let [[r writes] (land {:status :ok :contains? false} opts)]
          (is (= [:refused "o/r#4"] ((juxt :error :pr) r)))
          (is (re-find #"holds commit sha4, not this working copy's finished commit mine" (:detail r)))
          (is (re-find #"Push mine to the PR's branch, then land again" (:detail r)))
          (is (= [] writes) "nothing was merged or moved")))
      (is (= [["o/r" "sha4" "mine"] ["o/r" "sha4" "mine"]] @asked)))
    (testing "a PR that holds it lands"
      (is (= [[:land 4]] (second (land {:status :ok :contains? true} {:commit "mine"})))))
    (testing "a comparison GitHub did not answer refuses, landing nothing"
      (let [[r writes] (land {:error :gh :reason :compare :detail "connection reset"} {:commit "mine"})]
        (is (= [:gh []] [(:error r) writes]))))
    (testing "no finished commit to compare leaves the landing as it was"
      (reset! asked [])
      (is (= [[:land 4]] (second (land {:status :ok :contains? false} {}))))
      (is (= [] @asked)))))

;; ── a landing already on its way ────────────────────────────────────────────

(def ^:private handed [[:review] [:landing {:step :submitted :pr "o/r#4"}]])

(defn- way
  "[what on-its-way answers, how often GitHub was asked], over the ledger `rows` ([kind entry], by
   seq) with GitHub answering `state`."
  [rows state & [opts]]
  (let [asked   (atom 0)
        entries (map-indexed (fn [i [k e]] (assoc e :kind k :seq (inc i))) rows)]
    (with-redefs [ws/read-ws         (fn [_ _] {:entries (mapv #(select-keys % [:kind :seq]) entries)})
                  ws/entries-of      (fn [_ _ k] (filterv #(= k (:kind %)) entries))
                  github/sh!         (fn [args] (throw (ex-info "a real gh call" {:args args})))
                  github/merge-state (fn [_ _] (swap! asked inc) (if (fn? state) (state) state))]
      [(sut/on-its-way :p "ws" (merge {:prs ["o/r#4"]} opts)) @asked])))

(deftest a-landing-is-on-its-way-only-when-the-record-and-github-say-so
  ;; [on-its-way-by-the-record-and-github] [an-unread-queue-is-undecided]
  (doseq [m [:queued :auto :merged]]
    (is (= [{:status :ok :already m :pr "o/r#4"} 1] (way handed {:status :ok :merge m}))))
  (is (= :queued (:already (first (way (conj handed [:landing {:step :queued :pr "o/r#4"}]) {:status :ok :merge :queued})))))
  (testing "a PR the queue dropped with nothing recorded is landed anew"
    (is (= [nil 1] (way handed {:status :ok :merge :none}))))
  (testing "a record that says otherwise settles it, GitHub unasked"
    (doseq [after [[:landing {:step :refused :words "w"}]
                   [:landing {:step :ejected :pr "O/R#4"}]
                   [:merged] [:phase-gate] [:reopened] [:sent-back]]]
      (is (= [nil 0] (way (conj handed after) {:status :ok :merge :queued})) (pr-str after)))
    (is (= [nil 0] (way [[:review]] {:status :ok :merge :queued}))))
  (testing "handed over again after a failure, it is on its way again"
    (is (= :queued (:already (first (way (into handed [[:landing {:step :ejected :pr "o/r#4"}]
                                                       [:landing {:step :submitted :pr "o/r#4"}]])
                                         {:status :ok :merge :queued}))))))
  (testing "an answer that cannot be had is neither"
    (doseq [s [{:error :gh :detail "connection reset"} #(throw (ex-info "no gh" {}))]]
      (let [[r] (way handed s)]
        (is (= [:undecided "o/r#4"] ((juxt :status :pr) r)))
        (is (re-find #"nothing was done.*Push nothing to it" (:detail r)))))))

(deftest a-merged-pr-answers-only-for-itself
  (is (= [nil 1] (way handed {:status :ok :merge :merged} {:prs ["o/r#4" "o/r#5"]})) "another may be what is to land")
  (is (= :merged (:already (first (way handed {:status :ok :merge :merged} {:prs ["o/r#4" "o/r#5"] :pr "o/r#4"})))))
  (is (= [nil 0] (way handed {:status :ok :merge :queued} {:prs ["o/r#4" "o/r#5"] :pr "o/r#5"})) "never handed over"))

(deftest a-commit-left-out-is-never-a-plain-success
  (let [ask (fn [m answer & [tip]]
              (with-redefs [github/commit-contains? (fn [repo head commit]
                                                      (is (= ["o/r" "head" "c9"] [repo head commit]))
                                                      answer)]
                (first (way handed {:status :ok :merge m :head "head"} {:tip (or tip (constantly "c9"))}))))
        lacks {:status :ok :contains? false}
        holds {:status :ok :contains? true}
        cut   {:error :gh :detail "connection reset"}]
    (testing "a PR only set to auto-merge can still take the commit, so it is told to, never answered as a success"
      (let [r (ask :auto lacks)]
        (is (= [:undecided nil] ((juxt :status :already) r)))
        (is (re-find #"nothing was done\. Push c9 to the PR's branch, then run this again" (:detail r))))
      (is (= {:status :ok :already :auto :pr "o/r#4"} (ask :auto holds)) "pushed, it is on its way"))
    (testing "one in the queue or merged is on its way without it, and says which commit is left out"
      (doseq [m [:queued :merged]]
        (is (= {:status :ok :already m :pr "o/r#4" :left-out "c9"} (ask m lacks)))
        (is (= {:status :ok :already m :pr "o/r#4"} (ask m holds)))))
    (testing "what could not be read is never answered as held"
      (doseq [[answer tip] [[cut nil] [holds #(throw (ex-info "several tips" {}))]]]
        (is (= :undecided (:status (ask :auto answer tip))))
        (is (= [:queued true] ((juxt :already (comp string? :unread)) (ask :queued answer tip))))))
    (is (= {:status :ok :already :auto :pr "o/r#4"} (ask :auto lacks (constantly nil))) "no finished commit leaves none behind")))
