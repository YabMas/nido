(ns nido.github.client-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.github.client :as gh]
   [nido.platform.launch :as launch]
   [nido.platform.secrets :as secrets]
   [nido.platform.vcs-guard :as vcs-guard]))

(deftest gh-is-handed-the-clutchs-token-where-the-process-holds-it
  ;; intake's container carries no GH_TOKEN, on purpose, and gh has no login of its own there
  (let [calls (atom [])
        ask (fn [held? read]
              (reset! calls [])
              (with-redefs [vcs-guard/holds-secrets? (constantly held?)
                            secrets/read-secret (fn [n] (is (= "nido-github" n)) (read))
                            launch/sh! (fn [opts args] (swap! calls conj [opts args]) {:exit 0 :out "[]" :err ""})]
                (gh/list-merged-prs "o/r")))]
    (testing "in that one call's environment, with no configuration a Job could have written"
      (is (= :ok (:status (ask true (constantly "stand-in")))))
      (let [[[opts args]] @calls]
        (is (= "stand-in" (get-in opts [:env "GH_TOKEN"])))
        (is (not (str/starts-with? (str (get-in opts [:env "GH_CONFIG_DIR"])) "/nido/")))
        (is (some? (get-in opts [:env "GH_CONFIG_DIR"])))
        (is (not-any? #(str/includes? (str %) "stand-in") args) "never an argument")))
    (testing "elsewhere — a host, a Job, a session — gh finds its own, and no credential is read"
      (is (= :ok (:status (ask false #(throw (ex-info "read" {}))))))
      (is (nil? (:env (ffirst @calls)))))
    (testing "without one, or where it cannot be read, GitHub is not asked, and that is no empty answer"
      (let [r (ask true (constantly nil))]
        (is (= :auth (:error r)))
        (is (re-find #"nido-github" (:detail r)))
        (is (not (contains? r :prs))))
      (let [r (ask true #(throw (ex-info "credential nido-github could not be reached: x" {})))]
        (is (= :gh (:error r)))
        (is (re-find #"could not be reached" (:detail r))))
      (is (= [] @calls)))))

(deftest list-merged-parses-json
  (with-redefs [gh/sh! (fn [args]
                         (is (= ["gh" "pr" "list" "--repo" "brian-study/brian"
                                 "--state" "merged" "--json" "number,url,title,mergedAt,baseRefName"
                                 "--limit" "50"] args))
                         {:exit 0
                          :out "[{\"number\":412,\"url\":\"https://github.com/brian-study/brian/pull/412\",\"title\":\"Fix X\",\"mergedAt\":\"2026-06-12T10:00:00Z\",\"baseRefName\":\"main\"}]"})]
    (let [res (gh/list-merged-prs "brian-study/brian")]
      (is (= :ok (:status res)))
      (is (= [{:number    412
               :url       "https://github.com/brian-study/brian/pull/412"
               :title     "Fix X"
               :merged-at "2026-06-12T10:00:00Z"
               :base      "main"}]
             (:prs res))))))

(deftest list-merged-reports-a-missing-base-as-nil
  ;; An older `gh`, or one whose --json contract drifts, simply omits the field.
  ;; It must arrive as nil rather than as a plausible default — the poller's
  ;; landing guard is what reads it, and it blocks on absence.
  (with-redefs [gh/sh! (fn [_]
                         {:exit 0
                          :out "[{\"number\":7,\"url\":\"u\",\"title\":\"t\",\"mergedAt\":\"2026-06-12T10:00:00Z\"}]"})]
    (is (nil? (:base (first (:prs (gh/list-merged-prs "o/r"))))))))

(deftest list-merged-maps-auth-error
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "gh: To get started with GitHub CLI, please run: gh auth login"})]
    (is (= :auth (:error (gh/list-merged-prs "o/r"))))))

(deftest list-merged-maps-generic-error
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "could not resolve to a Repository"})]
    (is (= :gh (:error (gh/list-merged-prs "o/r"))))))

(deftest list-assigned-issues-parses-and-shapes
  (with-redefs [gh/sh! (fn [args]
                         (is (= ["gh" "issue" "list" "--repo" "o/r"
                                 "--assignee" "@me" "--state" "open"
                                 "--json" "number,url,title,updatedAt" "--limit" "1000000"] args))
                         {:exit 0
                          :out "[{\"number\":42,\"url\":\"u\",\"title\":\"t\"}]"
                          :err ""})]
    (is (= {:status :ok :issues [{:number 42 :url "u" :title "t"}]}
           (gh/list-assigned-issues "o/r" "@me")))))

(deftest list-assigned-issues-flags-auth-errors
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "gh auth login required"})]
    (is (= :auth (:error (gh/list-assigned-issues "o/r" "@me"))))))

(deftest view-issue-parses-body
  (with-redefs [gh/sh! (fn [args]
                         (is (= ["gh" "issue" "view" "42" "--repo" "o/r"
                                 "--json" "number,url,title,body,state,assignees,updatedAt"] args))
                         {:exit 0
                          :out "{\"number\":42,\"url\":\"u\",\"title\":\"t\",\"body\":\"do the thing\"}"
                          :err ""})]
    (is (= {:status :ok :issue {:number 42 :url "u" :title "t" :body "do the thing"}}
           (gh/view-issue "o/r" 42)))))

(deftest view-issue-flags-auth-errors
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "gh auth required"})]
    (is (= :auth (:error (gh/view-issue "o/r" 42))))))

(def ^:private stacked-refusal
  "What GitHub answers any merge, auto-merge or enqueue request on a pull request in an open stack."
  {:exit 1 :out "" :err "This pull request is part of a stack and must be enqueued using the asynchronous merge REST API"})

(defn- named
  "A gh call named by what it does."
  [args]
  (let [s (str/join " " args)]
    (cond (str/includes? s "/unstack")             :unstack
          (str/includes? s "/stacks?")             :stack
          (str/includes? s "/compare/")            :compare
          (re-find #"repos/[^ ]+/pulls/\d+$" s)    :pull
          (some #{"--auto"} args)                  :auto
          (str/includes? s "enqueuePullRequest")   :enqueue
          (str/includes? s "isMergeQueueEnabled")  :route
          (some #{"--squash"} args)                :squash
          (some #{"--base"} args)                  :retarget
          (str/includes? s "merge-async")          :merge-async
          (str/includes? s "/merge")               :rest-merge
          :else                                    (keyword (nth args 2)))))

(def ^:private merge-requests
  "Every call that asks GitHub for a merge, an auto-merge or an enqueue."
  #{:auto :enqueue :squash :merge :merge-async :rest-merge})

(defn- gh-stub
  "A gh that answers each call by `answers` (name → answer, or a fn of the call's PR number), each
   PR of the stack `stack` ({:number :base :prs}) stacked until an unstack —
   refusing any merge request on a stacked PR as GitHub does, and recording [name pr stacked?]
   for every call in `calls`."
  [calls {:keys [stack answers draft?]}]
  (let [live (atom stack)
        last (atom nil)]
    (fn [args]
      (let [c   (named args)
            s   (str/join " " args)
            ;; a call naming no PR (the route read, the enqueue by node id) is about the last named
            pr  (or (some->> (or (re-find #"pull_request=(\d+)" s) (re-find #"pr \w+ (\d+)" s)
                                 (re-find #"pulls/(\d+)" s))
                             second parse-long)
                    (when-not (= :unstack c) @last))
            _   (when pr (reset! last pr))
            in? (boolean (and @live pr (some #{pr} (:prs @live))))]
        (swap! calls conj [c pr in?])
        (cond
          (and in? (merge-requests c)) stacked-refusal
          (contains? answers c) (let [a (get answers c)] (if (fn? a) (a pr) a))
          :else
          (case c
            :stack   {:exit 0 :out (json/generate-string
                                    (if (and @live in?)
                                      [{:number (:number @live) :open true :base {:ref (:base @live)}
                                        :pull_requests (mapv (fn [n] {:number n}) (:prs @live))}]
                                      []))}
            :unstack (do (reset! live nil) {:exit 0 :out ""})
            :view    {:exit 0 :out (if draft? "true" "false")}
            :route   {:exit 0 :out (json/generate-string {:data {:repository {:autoMergeAllowed false :squashMergeAllowed true
                                                                              :pullRequest {:id "PR_1" :isMergeQueueEnabled true}}}})}
            {:exit 0 :out ""}))))))

(defn- run-gh
  "Run `f` against `gh-stub` configured by `opts`; answer [result calls]."
  [opts f]
  (let [calls (atom [])]
    (with-redefs [gh/sh! (gh-stub calls opts)]
      [(f) @calls])))

(deftest squash-pr-readies-a-draft-once-then-squash-merges
  (let [[r calls] (run-gh {:draft? true} #(gh/squash-pr! "o/r" 5))]
    (is (= {:status :ok :via :squash} r))
    (is (= [:stack :view :ready :squash] (mapv first calls))))
  (let [[r calls] (run-gh {:answers {:squash {:exit 1 :err "not mergeable"}}} #(gh/squash-pr! "o/r" 5))]
    (is (= {:error :gh :reason :merge :detail "not mergeable"} r) "gh's refusal in its own words")
    (is (= [:stack :view :squash] (mapv first calls)) "a ready PR is not readied")))

(defn- land-pr-with
  "Run land-pr! on PR 7, in no stack and not a draft, against a gh whose `--auto` answers `auto`,
   whose route read answers `route` (the repository map) and whose every other call succeeds;
   answer [result calls], each call named by what it does."
  [auto route]
  (let [[r calls] (run-gh {:answers {:auto  auto
                                     :route {:exit 0 :out (json/generate-string {:data {:repository route}})}}}
                          #(gh/land-pr! "o/r" 7))]
    [r (mapv first calls)]))

(def ^:private method-required
  {:exit 1 :out "" :err "--merge, --rebase, or --squash required when not running interactively"})

(deftest land-pr-puts-a-pr-on-auto-merge-where-the-repository-allows-it
  (is (= [{:status :ok :via :auto} [:stack :view :auto]] (land-pr-with {:exit 0 :out ""} nil))))

(deftest land-pr-enqueues-on-a-merge-queue-where-auto-merge-is-refused
  (is (= [{:status :ok :via :queue} [:stack :view :auto :route :enqueue]]
         (land-pr-with {:exit 1 :err "Pull request Auto merge is not allowed for this repository"}
                       {:autoMergeAllowed false :squashMergeAllowed true
                        :pullRequest {:id "PR_1" :isMergeQueueEnabled true}}))))

(defn- enqueue-answering
  "Run land-pr! on PR 7 against a merge queue whose enqueues answer `answers` in turn, the last one
   from then on; answer [result enqueues pauses], pausing for no time."
  [& answers]
  (let [left   (atom answers)
        pauses (atom 0)]
    (with-redefs [gh/pause! (fn [_] (swap! pauses inc))]
      (let [[r calls] (run-gh {:answers {:auto    {:exit 1 :err "Auto merge is not allowed for this repository"}
                                         :enqueue (fn [_] (let [a (first @left)]
                                                            (swap! left #(or (next %) %))
                                                            a))}}
                              #(gh/land-pr! "o/r" 7))]
        [r (count (filter #{:enqueue} (map first calls))) @pauses]))))

(def ^:private checks-expected
  {:exit 1 :out "" :err "gh: Pull request 4 of 4 required status checks are expected."})

(deftest an-enqueue-waits-for-required-checks-that-have-yet-to-report
  (is (= [{:status :ok :via :queue} 3 2]
         (enqueue-answering checks-expected checks-expected {:exit 0 :out ""}))))

(deftest an-enqueue-stops-waiting-for-checks-that-never-report
  (let [[r enqueues pauses] (enqueue-answering checks-expected)]
    (is (= {:error :gh :reason :merge :detail (:err checks-expected)} r) "GitHub's own words")
    (is (= [13 12] [enqueues pauses]))))

(deftest an-enqueue-refused-for-any-other-reason-is-not-asked-again
  (doseq [words ["gh: Pull request 1 of 4 required status checks are failing."
                 "gh: Pull request is not mergeable"]]
    (is (= [{:error :gh :reason :merge :detail words} 1 0]
           (enqueue-answering {:exit 1 :out "" :err words})))))

(deftest land-pr-squash-merges-where-the-repository-has-neither-queue-nor-auto-merge
  ;; brian-study/babel: auto-merge off, no merge queue — gh demands a method, and nothing would
  ;; ever merge a PR left waiting, so the landing is the squash-merge its PRs were merged by.
  (is (= [{:status :ok :via :squash} [:stack :view :auto :route :squash]]
         (land-pr-with method-required
                       {:autoMergeAllowed false :squashMergeAllowed true
                        :pullRequest {:id "PR_1" :isMergeQueueEnabled false}}))))

(deftest land-pr-runs-no-merge-the-repository-has-not-allowed
  (testing "auto-merge allowed but no queue: gh's own refusal, and no direct merge"
    (is (= [{:error :gh :reason :merge :detail (:err method-required)} [:stack :view :auto :route]]
           (land-pr-with method-required
                         {:autoMergeAllowed true :squashMergeAllowed true
                          :pullRequest {:id "PR_1" :isMergeQueueEnabled false}}))))
  (testing "squash merges disallowed: refused, saying so"
    (let [[r calls] (land-pr-with method-required
                                  {:autoMergeAllowed false :squashMergeAllowed false
                                   :pullRequest {:id "PR_1" :isMergeQueueEnabled false}})]
      (is (= [:gh :no-route] [(:error r) (:reason r)]))
      (is (re-find #"disallows squash" (:detail r)))
      (is (= [:stack :view :auto :route] calls))))
  (testing "a refusal that is not about the route is answered as it is"
    (is (= [{:error :gh :reason :merge :detail "required checks are failing"} [:stack :view :auto]]
           (land-pr-with {:exit 1 :err "required checks are failing"} nil))))
  (testing "a route read that answers no pull request is refused, never merged"
    (let [[r calls] (land-pr-with method-required {:autoMergeAllowed false :squashMergeAllowed true})]
      (is (= :gh (:error r)))
      (is (= [:stack :view :auto :route] calls)))))

(def ^:private stack-6658
  "The shape ws-20261120-d22b85 left: seven layers, one open stack based on main."
  {:number 6658 :base "main" :prs [6652 6653 6654 6655 6656 6657 6743]})

(defn- no-merge-while-stacked [calls]
  (not-any? (fn [[c _ in?]] (and in? (merge-requests c))) calls))

(deftest land-pr-collapses-the-stack-it-tops-into-one-merge
  (doseq [[route answers]
          [[:queue {:auto {:exit 1 :err "Pull request Auto merge is not allowed for this repository"}}]
           [:auto  {}]]]
    (let [[r calls] (run-gh {:stack stack-6658 :draft? true :answers answers} #(gh/land-pr! "o/r" 6743))]
      (is (= {:status :ok :via route :collapsed 6658} r))
      (is (= [:stack :unstack :retarget :view :ready] (mapv first (take 5 calls)))
          "the stack is read first, removed, the base moved, the draft readied — and only then a merge")
      (is (no-merge-while-stacked calls) "no merge request on a PR GitHub still holds stacked")
      (is (every? #(= 6743 (second %)) (filter (comp merge-requests first) calls))
          "and none on any PR but the top"))))

(deftest land-pr-moves-the-top-onto-the-stacks-base
  (let [seen  (atom nil)
        calls (atom [])
        stub  (gh-stub calls {:stack stack-6658})]
    (with-redefs [gh/sh! (fn [args] (when (= :retarget (named args)) (reset! seen args)) (stub args))]
      (gh/land-pr! "o/r" 6743))
    (is (= ["gh" "pr" "edit" "6743" "--repo" "o/r" "--base" "main"] @seen))))

(deftest land-pr-refuses-a-layer-that-is-not-its-stacks-top
  (doseq [f [#(gh/land-pr! "o/r" 6654) #(gh/squash-pr! "o/r" 6654)]]
    (let [[r calls] (run-gh {:stack stack-6658} f)]
      (is (= [:gh :not-top 6743 6658] ((juxt :error :reason :top :stack) r)))
      (is (= [:stack] (mapv first calls)) "nothing is unstacked, retargeted, readied or merged"))))

(deftest a-stack-read-decides-whether-the-landing-may-go-on
  (testing "a failed stack read refuses before any write"
    (doseq [f [#(gh/land-pr! "o/r" 6743) #(gh/squash-pr! "o/r" 6743)]]
      (let [[r calls] (run-gh {:stack stack-6658 :answers {:stack {:exit 1 :err "gh: Server Error (HTTP 502)"}}} f)]
        (is (= [:gh :stack-read] ((juxt :error :reason) r)))
        (is (= [:stack] (mapv first calls))))))
  (testing "GitHub's 404 — stacks not enabled — is no stack"
    (let [[r calls] (run-gh {:answers {:stack {:exit 1 :err "gh: Not Found (HTTP 404)"}}} #(gh/land-pr! "o/r" 7))]
      (is (= {:status :ok :via :auto} r))
      (is (= [:stack :view :auto] (mapv first calls)))))
  (testing "a failed unstack or retarget stops there, asking no merge"
    (doseq [[step answers] [[:unstack {:unstack {:exit 1 :err "a PR in the stack is queued"}}]
                            [:retarget {:retarget {:exit 1 :err "Cannot change the base branch"}}]]
            f [#(gh/land-pr! "o/r" 6743) #(gh/squash-pr! "o/r" 6743)]]
      (let [[r calls] (run-gh {:stack stack-6658 :answers answers} f)]
        (is (= [:gh step] ((juxt :error :reason) r)))
        (is (not-any? (comp merge-requests first) calls))
        (is (= step (first (peek calls))) "the failed step is the last call")))))

(deftest squash-pr-collapses-the-stack-it-tops-first
  (let [[r calls] (run-gh {:stack stack-6658} #(gh/squash-pr! "o/r" 6743))]
    (is (= {:status :ok :via :squash :collapsed 6658} r))
    (is (= [:stack :unstack :retarget :view :squash] (mapv first calls)))
    (is (no-merge-while-stacked calls))))

(deftest the-stack-and-branch-reads-shape-what-github-answers
  (testing "a stack no longer open is no stack"
    (with-redefs [gh/sh! (fn [_] {:exit 0 :out (json/generate-string [{:number 3 :open false :base {:ref "main"}
                                                                       :pull_requests [{:number 7}]}])})]
      (is (= {:status :ok :stack nil} (gh/pr-stack "o/r" 7)))))
  (testing "an open stack, bottom to top"
    (with-redefs [gh/sh! (fn [_] {:exit 0 :out (json/generate-string [{:number 3 :open true :base {:ref "main"}
                                                                       :pull_requests [{:number 5} {:number 7}]}])})]
      (is (= {:status :ok :stack {:number 3 :base "main" :prs [5 7]}} (gh/pr-stack "o/r" 5)))))
  (testing "a pull request's branches"
    (with-redefs [gh/sh! (fn [_] {:exit 0 :out (json/generate-string {:state "open" :draft true
                                                                      :base {:ref "s--a" :repo {:default_branch "main" :full_name "O/R"}}
                                                                      :head {:ref "s--b" :sha "bbb" :repo {:full_name "Fork/R"}}})})]
      (is (= {:status :ok :state "open" :draft? true :base "s--a" :base-repo "o/r" :head "s--b" :head-repo "fork/r"
              :head-sha "bbb" :default-branch "main"}
             (gh/pr-branches "o/r" 7)))))
  (testing "head containment is a compare of the two heads"
    (let [seen (atom [])]
      (with-redefs [gh/sh! (fn [args]
                             (swap! seen conj args)
                             (if (str/includes? (str/join " " args) "/compare/")
                               {:exit 0 :out "ahead\n"}
                               {:exit 0 :out (json/generate-string {:state "open" :base {:ref "main"}
                                                                    :head {:ref "h" :sha (if (str/ends-with? (nth args 2) "/7") "aaa" "bbb")}})}))]
        (is (= {:status :ok :contains? true} (gh/head-contains? "o/r" 7 5)))
        (is (= "repos/o/r/compare/bbb...aaa" (nth (peek @seen) 2)) "base is b's head, head is a's")))))

(deftest commit-containment-is-a-compare-and-an-unknown-commit-is-in-no-head
  (doseq [[answer expected] [[{:exit 0 :out "identical\n"} {:status :ok :contains? true}]
                             [{:exit 0 :out "ahead\n"}     {:status :ok :contains? true}]
                             [{:exit 0 :out "diverged\n"}  {:status :ok :contains? false}]
                             [{:exit 0 :out "behind\n"}    {:status :ok :contains? false}]
                             [{:exit 1 :out "" :err "gh: Not Found (HTTP 404)"} {:status :ok :contains? false}]]]
    (let [seen (atom nil)]
      (with-redefs [gh/sh! (fn [args] (reset! seen args) answer)]
        (is (= expected (gh/commit-contains? "o/r" "head" "mine")) (pr-str answer))
        (is (= "repos/o/r/compare/mine...head" (nth @seen 2)) "the finished commit is the base"))))
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "connection reset"})]
    (is (= [:gh :compare] ((juxt :error :reason) (gh/commit-contains? "o/r" "head" "mine")))
        "a read that failed says so, and is never read as a missing commit")))

(deftest merge-queue-timeline-reads-the-merged-flag-and-queue-events-in-one-read
  (let [calls (atom [])]
    (with-redefs [gh/sh! (fn [args] (swap! calls conj args)
                           {:exit 0
                            :out  (str "{\"data\":{\"repository\":{\"pullRequest\":{\"merged\":false,\"timelineItems\":{\"nodes\":["
                                       "{\"__typename\":\"AddedToMergeQueueEvent\",\"id\":\"A1\",\"createdAt\":\"t1\"},"
                                       "{\"__typename\":\"RemovedFromMergeQueueEvent\",\"id\":\"R1\",\"createdAt\":\"t2\",\"reason\":\"CI failed\"},"
                                       "{\"__typename\":\"RemovedFromMergeQueueEvent\",\"id\":\"R2\",\"createdAt\":\"t3\",\"reason\":null}]}}}}}")})]
      (is (= {:status :ok :merged? false
              :events [{:type :added :id "A1" :at "t1"}
                       {:type :removed :id "R1" :at "t2" :reason "CI failed"}
                       {:type :removed :id "R2" :at "t3"}]}
             (gh/merge-queue-timeline "o/r" 5)))
      (is (= 1 (count @calls)) "one request answers both")
      (is (some #{"owner=o"} (first @calls)))
      (is (some #{"number=5"} (first @calls)))))
  (with-redefs [gh/sh! (fn [_] {:exit 1 :out "" :err "gh auth login required"})]
    (is (= :auth (:error (gh/merge-queue-timeline "o/r" 5))))))

(deftest merge-state-says-what-github-is-doing-with-a-pr
  ;; [merge-state-unread-is-an-error]
  (let [answering (fn [r] (with-redefs [gh/sh! (fn [_] r)] (gh/merge-state "o/r" 5)))
        pr        (fn [json] (answering {:exit 0 :out (str "{\"data\":{\"repository\":{\"pullRequest\":" json "}}}")}))]
    (is (= {:status :ok :merge :queued :head "h"} (pr "{\"state\":\"OPEN\",\"headRefOid\":\"h\",\"isInMergeQueue\":true,\"autoMergeRequest\":null}")))
    (is (= {:status :ok :merge :auto :head "h"} (pr "{\"state\":\"OPEN\",\"headRefOid\":\"h\",\"isInMergeQueue\":false,\"autoMergeRequest\":{\"enabledAt\":\"t\"}}")))
    (is (= {:status :ok :merge :none :head "h"} (pr "{\"state\":\"OPEN\",\"headRefOid\":\"h\",\"isInMergeQueue\":false,\"autoMergeRequest\":null}")))
    (is (= {:status :ok :merge :merged :head "h"} (pr "{\"state\":\"MERGED\",\"headRefOid\":\"h\",\"isInMergeQueue\":false}")))
    (is (= {:status :ok :merge :none :head "h"} (pr "{\"state\":\"CLOSED\",\"headRefOid\":\"h\",\"isInMergeQueue\":false}")))
    (testing "an answer that does not say is no answer"
      (doseq [a ["null" "{\"state\":\"OPEN\",\"headRefOid\":\"h\"}" "{\"state\":\"MERGED\"}" "{}"]]
        (is (= [:gh :merge-state] ((juxt :error :reason) (pr a))) a))
      (is (= :gh (:error (answering {:exit 0 :out "<html>"}))))
      (is (= :gh (:error (answering {:exit 1 :out "" :err "connection reset"}))))
      (is (= :auth (:error (answering {:exit 1 :out "" :err "gh auth login required"})))))))

(deftest merge-queue-timeline-reads-every-page-of-the-queue-history
  (let [calls (atom [])
        page  (fn [merged nodes next-cursor]
                {:exit 0
                 :out  (json/generate-string
                        {:data {:repository {:pullRequest
                                             {:merged merged
                                              :timelineItems {:nodes    nodes
                                                              :pageInfo {:hasNextPage (some? next-cursor)
                                                                         :endCursor   next-cursor}}}}}})})]
    (with-redefs [gh/sh! (fn [args]
                           (swap! calls conj args)
                           (if (some #{"cursor=C1"} args)
                             (page true [{:__typename "RemovedFromMergeQueueEvent" :id "R1" :createdAt "t2" :reason "CI failed"}] nil)
                             (page false [{:__typename "AddedToMergeQueueEvent" :id "A1" :createdAt "t1"}] "C1")))]
      (is (= {:status :ok :merged? true
              :events [{:type :added :id "A1" :at "t1"}
                       {:type :removed :id "R1" :at "t2" :reason "CI failed"}]}
             (gh/merge-queue-timeline "o/r" 5))
          "every page's events, oldest first, and the merged flag of the newest read")
      (is (= 2 (count @calls)))
      (is (not-any? #(re-find #"^cursor=" %) (first @calls)) "the first page asks from the start"))))
