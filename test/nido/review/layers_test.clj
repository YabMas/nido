;; test/nido/review/layers_test.clj
(ns nido.review.layers-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.review.layers :as layers]
   [nido.platform.jj :as jj]
   [nido.test.repos :as repos]))

(defn- log-out
  "Render rows the way the `row-template` does: commit \\t change \\t bookmarks."
  [rows]
  (str/join "\n" (map (fn [[c ch bms]] (str c "\t" ch "\t" bms)) rows)))

(defn- stub-log
  "jj/jj! stub that answers the `log` call with `out` and records every call."
  [out calls]
  (fn [_dir & args]
    (swap! calls conj (vec args))
    {:exit 0 :out out :err ""}))

;; ---- stack ---------------------------------------------------------------

(deftest stack-reads-layers-bottom-to-top
  (let [out (log-out [["c1" "ch1" ""]
                      ["c2" "ch2" "sess--drop-legacy"]
                      ["c3" "ch3" ""]
                      ["c4" "ch4" "sess--shape-the-seam"]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= [{:bookmark "sess--drop-legacy" :slug "drop-legacy" :tip "c2" :change "ch2"}
              {:bookmark "sess--shape-the-seam" :slug "shape-the-seam" :tip "c4" :change "ch4"}]
             (layers/stack "/w" "sess" "main"))))))

(deftest stack-takes-the-bare-session-bookmark-as-one-implicit-layer
  (let [out (log-out [["c1" "ch1" ""] ["c2" "ch2" "sess"]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= [{:bookmark "sess" :slug nil :tip "c2" :change "ch2"}]
             (layers/stack "/w" "sess" "main"))))))

(deftest stack-ignores-another-sessions-bookmark-in-our-history
  (let [out (log-out [["c1" "ch1" "other--thing"]
                      ["c2" "ch2" "sess--mine"]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= ["sess--mine"] (map :bookmark (layers/stack "/w" "sess" "main")))))))

(deftest stack-prefers-the-layer-bookmark-when-a-commit-carries-several
  (let [out (log-out [["c1" "ch1" "sess sess--mine"]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= ["sess--mine"] (map :bookmark (layers/stack "/w" "sess" "main")))))))

(deftest stack-is-empty-when-nothing-is-bookmarked
  (let [out (log-out [["c1" "ch1" ""] ["c2" "ch2" ""]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= [] (layers/stack "/w" "sess" "main"))))))

(deftest stack-is-empty-when-jj-fails
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "not a workspace"})]
    (is (= [] (layers/stack "/w" "sess" "main")))))

(defn- stub-branch
  "jj/jj! stub answering the `log` of the range with `rows` and each commit's description from
   `messages` — a commit missing from it is one jj could not read."
  [rows messages]
  (fn [_dir & args]
    (if (some #{"description"} args)
      (if-let [m (get messages (nth args 2))]
        {:exit 0 :out m :err ""}
        {:exit 1 :out "" :err "no such revision"})
      {:exit 0 :out (log-out rows) :err ""})))

(deftest commit-briefs-reads-a-branch-no-layer-owns
  ;; A branch with no session bookmark is reviewed whole; its commits' briefs are read all the
  ;; same, unowned.
  (with-redefs [jj/jj! (stub-branch [["c1" "ch1" ""]] {"c1" "One commit\n\nStratum: unknown\n"})]
    (is (= [{:label nil :commit "c1" :stratum "unknown"}]
           (map #(-> % (assoc :stratum (-> % :brief :stratum)) (dissoc :brief))
                (layers/commit-briefs "/w" "sess" "main"))))))

(deftest commit-briefs-labels-each-commit-by-the-layer-owning-it
  (with-redefs [jj/jj! (stub-branch [["c1" "ch1" ""] ["c2" "ch2" "sess--a"] ["c3" "ch3" ""]]
                                    {"c1" "fixup" "c2" "a\n\nStratum: record\n" "c3" "wip"})]
    (is (= [["a" "c1"] ["a" "c2"] ["unbookmarked" "c3"]]
           (map (juxt :label :commit) (layers/commit-briefs "/w" "sess" "main"))))
    (is (= "record" (-> (layers/commit-briefs "/w" "sess" "main") second :brief :stratum)))))

(deftest commit-briefs-reads-an-empty-layer-tip-too
  (with-redefs [jj/jj! (fn [_dir & args]
                         (if (some #{"description"} args)
                           {:exit 0 :out "a\n\nStratum: x\n" :err ""}
                           {:exit 0 :out "c1\tch1\tsess--a\tempty\n" :err ""}))]
    (is (= [["a" "x"]] (map (juxt :label (comp :stratum :brief))
                            (layers/commit-briefs "/w" "sess" "main"))))))

(deftest commit-briefs-throws-on-what-jj-cannot-read
  (with-redefs [jj/jj! (stub-branch [["c1" "ch1" ""]] {})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"message of c1"
                          (layers/commit-briefs "/w" "sess" "main"))))
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "not a workspace"})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not read main\.\.@"
                          (layers/commit-briefs "/w" "sess" "main")))))

(deftest stack-asks-for-the-base-to-head-revset-reversed
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/stack "/w" "sess" "trunk()")
      (let [args (first @calls)]
        (is (= "log" (first args)))
        (is (some #{"trunk()..@"} args))
        (is (some #{"--reversed"} args))))))

(deftest stack-asks-jj-for-bookmark-NAMES-not-their-display-form
  ;; A bare `local_bookmarks` renders jj's decorated form of each ref: `<name>*`
  ;; once the local bookmark has diverged from a tracked remote — which is
  ;; precisely what landing a fix on an already-pushed layer does. The marker is
  ;; not part of the name, so the round after the first fix would ask jj to
  ;; position on `<layer>*`, which does not exist.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/stack "/w" "sess" "main")
      (let [args (first @calls)
            tmpl (second (drop-while #(not= "-T" %) args))]
        (is (str/includes? tmpl "local_bookmarks.map(|b| b.name())"))))))

;; ---- positioning ---------------------------------------------------------

(deftest position-for-fix-inserts-after-the-layer-bookmark
  ;; By bookmark, not the tip read when the stack was enumerated: landing a fix
  ;; on a lower layer rewrites every layer above, so those tips go stale within
  ;; the round while the bookmark keeps naming the right commit.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/position-for-fix! "/w" {:bookmark "sess--l1" :tip "c2"})
      (is (= [["new" "--insert-after" "sess--l1"]] @calls)))))

(deftest position-for-fix-is-a-noop-without-a-layer
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/position-for-fix! "/w" nil)
      (is (= [] @calls)))))

(deftest position-for-fix-throws-stack-unmovable-when-jj-refuses
  ;; Not :review-failed. A layer is positioned for a fixer after its round's
  ;; reviewers have read it and the warden has ruled, and :review-failed is the
  ;; status that says no review happened — the one that sends a reader to check
  ;; a quota before they open anything.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "no such revision"})]
    (is (= :stack-unmovable
           (try (layers/position-for-fix! "/w" {:bookmark "sess--l1" :tip "c2"})
                nil
                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))

;; ---- landing -------------------------------------------------------------

(deftest land-fix-describes-and-moves-the-layer-bookmark
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "abc123" calls)]
      (is (= "abc123" (layers/land-fix! "/w" {:bookmark "sess--l1" :tip "c2"} "msg")))
      (is (= ["describe" "-m" "msg"] (first @calls)))
      (is (= ["bookmark" "set" "sess--l1" "-r" "@"] (second @calls))))))

(deftest land-fix-never-uses-commit-on-a-layer
  ;; `jj commit` mid-stack creates a second child and forks the stack.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "abc" calls)]
      (layers/land-fix! "/w" {:bookmark "sess--l1" :tip "c2"} "msg")
      (is (not-any? #(= "commit" (first %)) @calls)))))

(deftest land-fix-falls-back-to-commit-without-a-layer
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "abc" calls)]
      (layers/land-fix! "/w" nil "msg")
      (is (= ["commit" "-m" "msg"] (first @calls)))
      (is (some #{"@-"} (second @calls))))))

(def ^:private stale-err
  "jj 0.45's refusal of a working copy another operation rewrote, verbatim."
  (str "Error: The working copy is stale (not updated since operation 87994e892b2b).\n"
       "Hint: Run `jj workspace update-stale` to update it."))

(defn- refusing
  "jj/jj! stub that refuses the command whose first arg is `verb` with `err`,
   answers everything else with `out`, and records every call."
  [verb err out calls]
  (fn [_dir & args]
    (swap! calls conj (vec args))
    (if (= verb (first args))
      {:exit 1 :out "" :err err}
      {:exit 0 :out out :err ""})))

(deftest land-fix-throws-when-the-bookmark-move-is-refused
  ;; The move its own docstring calls not optional. Read by exit code nowhere,
  ;; a refused move returned the commit id as though the fix had landed, and the
  ;; repair then rode up into the layer above under a PR that showed nothing.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (refusing "bookmark" "Error: Refusing to move bookmark" "abc" calls)]
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (layers/land-fix! "/w" {:bookmark "sess--l1"} "msg")))]
        (is (str/includes? (ex-message e) "move sess--l1 onto its fix"))
        (is (= :stack-unmovable (:reason (ex-data e))))))
    (is (not-any? #(= "log" (first %)) @calls)
        "no commit id is read for a landing that did not happen")))

(deftest land-fix-stops-at-the-first-step-jj-refuses
  (let [calls (atom [])]
    (with-redefs [jj/jj! (refusing "describe" stale-err "abc" calls)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (layers/land-fix! "/w" {:bookmark "sess--l1"} "msg")))
      (is (= [["describe" "-m" "msg"]] @calls)
          "the bookmark is never moved onto a commit jj would not describe"))))

(deftest land-fix-on-a-flat-branch-reads-its-exits-too
  (with-redefs [jj/jj! (refusing "commit" stale-err "abc" (atom []))]
    (is (thrown? clojure.lang.ExceptionInfo (layers/land-fix! "/w" nil "msg")))))

(deftest a-stale-refusal-names-the-command-that-lifts-it
  ;; Every jj command fails identically on a stale working copy, the one a hint
  ;; would otherwise prescribe included — so the hint has to be jj's own.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err stale-err})]
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (layers/position-for-fix! "/w" {:bookmark "sess--l1"})))]
      (is (str/includes? (ex-message e) "Run `jj workspace update-stale` before anything else")))))

(deftest a-refusal-that-is-not-staleness-prescribes-no-update
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "Error: Revision doesn't exist"})]
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (layers/position-for-fix! "/w" {:bookmark "sess--l1"})))]
      (is (not (str/includes? (ex-message e) "update-stale"))
          "update-stale is jj's remedy for one failure, and naming it for another
           sends a person to run a command that says there is nothing to do"))))

;; ---- restoring -----------------------------------------------------------

(deftest restore-top-news-onto-the-top-layers-bookmark
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/restore-top! "/w" [{:bookmark "sess--l1"} {:bookmark "sess--l2"}])
      (is (= [["new" "sess--l2"]] @calls)))))

(deftest restore-top-is-a-noop-on-an-empty-stack
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (layers/restore-top! "/w" [])
      (is (= [] @calls)))))

;; ---- ranges --------------------------------------------------------------

(deftest ranges-run-from-the-layer-beneath-and-the-bottom-from-the-fork-point
  (let [st [{:bookmark "s--a" :tip "cA"} {:bookmark "s--b" :tip "cB"}
            {:bookmark "s--c" :tip "cC"}]]
    (is (= [["FORK" "cA"] ["cA" "cB"] ["cB" "cC"]]
           (map (juxt :from :to) (layers/ranges st "FORK"))))))

;; ---- what a range contributes -------------------------------------------
;;
;; Both diffs below are jj 0.45 output for ONE layer, captured either side of a
;; fix landing two commits beneath it that inserted two lines near the top of the
;; file they share. What that layer adds and removes is byte-identical; the blob
;; ids and the hunk offset are not.

(def ^:private upper-layer-before
  (str "diff --git a/shared.txt b/shared.txt\n"
       "index 494fdae787..9c1e1983c8 100644\n"
       "--- a/shared.txt\n"
       "+++ b/shared.txt\n"
       "@@ -15,6 +15,6 @@\n"
       " l15\n l16\n l17\n-l18\n+l18-upper\n l19\n l20\n"))

(def ^:private upper-layer-after
  (str "diff --git a/shared.txt b/shared.txt\n"
       "index 51c80da62f..5fd2c4c831 100644\n"
       "--- a/shared.txt\n"
       "+++ b/shared.txt\n"
       "@@ -17,6 +17,6 @@\n"
       " l15\n l16\n l17\n-l18\n+l18-upper\n l19\n l20\n"))

(deftest a-fix-beneath-a-layer-does-not-change-what-that-layer-contributes
  (is (= (layers/contribution upper-layer-before)
         (layers/contribution upper-layer-after))
      "a layer nobody edited must keep one identity, or the cache cannot skip it"))

(deftest contribution-keeps-the-edit-and-the-file-it-lands-in
  (let [c (layers/contribution upper-layer-before)]
    (is (str/includes? c "-l18\n+l18-upper")
        "dropping the coordinates must not drop the change they were around")
    (is (str/includes? c "--- a/shared.txt")
        "which file a range touches is part of what it contributes")))

(deftest a-different-edit-is-a-different-contribution
  (is (not= (layers/contribution upper-layer-before)
            (layers/contribution (str/replace upper-layer-before "l18-upper" "l18-other")))
      "under-invalidating ships unreviewed code, so only coordinates may be removed"))

(deftest patch-hash-is-taken-over-the-contribution-not-over-jjs-output
  (let [h (fn [out] (with-redefs [jj/jj! (fn [& _] {:exit 0 :out out :err ""})]
                      (layers/patch-hash "/w" "a" "b")))]
    (is (= (h upper-layer-before) (h upper-layer-after))
        "the identity the cache is keyed on is what the range changes")))

(deftest ranges-of-an-empty-stack-are-empty
  (is (= [] (layers/ranges [] "FORK"))))

;; ---- the review brief ----------------------------------------------------

(def ^:private layer-message
  (str "refactor(pay): fold the rounding into the aggregate\n"
       "\n"
       "Body text that is not part of the brief.\n"
       "\n"
       "Layer: mechanical\n"
       "\n"
       "Claims: the rename is uniform across all 40 call sites.\n"
       "Verify: confirm no call site got special handling;\n"
       "  confirm no behavior changed alongside the rename.\n"
       "Lane: lane-malli\n"
       "Out of scope: the new validation logic — that lands in\n"
       "  the layer above.\n"))

(deftest parse-brief-reads-the-four-fields-and-the-mode
  (let [b (layers/parse-brief layer-message)]
    (is (= :mechanical (:mode b)))
    (is (= "the rename is uniform across all 40 call sites." (:claims b)))
    (is (= "lane-malli" (:lane b)))
    (is (= "refactor(pay): fold the rounding into the aggregate" (:subject b)))))

(deftest parse-brief-reads-the-stratum-a-layer-is-written-in
  (is (= "record, lane" (:stratum (layers/parse-brief "Subject\n\nLayer: behavioral\nStratum: record, lane\n"))))
  (is (nil? (:stratum (layers/parse-brief "Subject\n\nLayer: behavioral\n")))))

(deftest parse-brief-joins-a-fields-indented-continuation-lines
  (let [b (layers/parse-brief layer-message)]
    (is (= "confirm no call site got special handling; confirm no behavior changed alongside the rename."
           (:verify b)))
    (is (= "the new validation logic — that lands in the layer above."
           (:out-of-scope b)))))

(deftest parse-brief-keeps-repeated-fields-apart
  ;; A repeated field used to keep only the LAST line. `Deviation` repeats by
  ;; construction — one per claim a run found does not hold.
  (let [b (layers/parse-brief
           (str "feat(x): y\n\nClaims: a\n"
                "Deviation: the rename was not uniform — qualifies the claim: a\n"
                "Deviation: a second thing\n  that continues onto this line\n"))]
    (is (= ["the rename was not uniform — qualifies the claim: a"
            "a second thing that continues onto this line"]
           (:deviations b)))
    (is (= "a" (:claims b)))))

(deftest parse-brief-of-a-message-with-no-deviations-answers-empty
  (is (= [] (:deviations (layers/parse-brief layer-message)))))

;; ---- recording a deviation on a layer ------------------------------------

(deftest deviation-line-names-the-defect-then-the-claim-it-qualifies
  (is (= "Old interruptions discharge the new turn — qualifies the claim: the contract holds"
         (layers/deviation-line {:title "Old interruptions discharge the new turn"
                                 :of "the contract holds"})))
  (is (= "Just the title" (layers/deviation-line {:title "Just the title"})))
  (is (nil? (layers/deviation-line {:of "a claim with no finding"}))))

(deftest deviation-line-folds-a-multi-line-claim-onto-one-line
  ;; A `Deviation:` value that carried a newline would parse as two fields.
  (is (= "T — qualifies the claim: a b c"
         (layers/deviation-line {:title "T" :of "a\n  b\nc"}))))

(deftest with-deviations-appends-and-is-idempotent-on-the-line
  (let [once  (layers/with-deviations "feat(x): y\n\nClaims: a\n" ["one"])
        twice (layers/with-deviations once ["one" "two"])]
    (is (= ["one"] (:deviations (layers/parse-brief once))))
    ;; "one" is already carried, so only "two" is added — and into the same
    ;; block, not a second one.
    (is (= ["one" "two"] (:deviations (layers/parse-brief twice))))
    (is (str/includes? twice "Deviation: one\nDeviation: two"))
    (is (= twice (layers/with-deviations twice ["one" "two"])))))

(deftest with-deviations-of-nothing-leaves-the-message-alone
  (is (= "feat(x): y" (layers/with-deviations "feat(x): y" [])))
  (is (= "feat(x): y" (layers/with-deviations "feat(x): y" ["" "   "]))))

(deftest record-deviations!-stamps-the-layer-its-warden-named
  (let [described (atom [])]
    (with-redefs [jj/jj! (fn [_dir & args]
                           (case (first args)
                             "log"      {:exit 0 :out "feat(a): one\n\nClaims: uniform\n" :err ""}
                             "describe" (do (swap! described conj (vec args))
                                            {:exit 0 :out "" :err ""})))]
      (let [stack [{:bookmark "s--a" :slug "a" :tip "cA"}
                   {:bookmark "s--b" :slug "b" :tip "cB"}]
            done  (layers/record-deviations!
                   "/w" stack
                   [{:owner-layer "a" :title "not uniform" :of "uniform"}])]
        (is (= ["a"] done))
        (is (= 1 (count @described)))
        (let [[_ _ bm _ msg] (first @described)]
          (is (= "s--a" bm) "stamped by BOOKMARK of the layer the warden named")
          (is (str/includes? msg "Deviation: not uniform — qualifies the claim: uniform")))))))

(deftest record-deviations!-ignores-a-layer-this-stack-does-not-have
  ;; A deviation on an unlayered branch, or one naming a layer a reshape folded
  ;; away. There is no commit whose claim it is, so there is nothing to stamp.
  (let [described (atom [])]
    (with-redefs [jj/jj! (fn [_dir & args]
                           (case (first args)
                             "log"      {:exit 0 :out "feat(a): one\n" :err ""}
                             "describe" (do (swap! described conj (vec args))
                                            {:exit 0 :out "" :err ""})))]
      (is (= [] (layers/record-deviations!
                 "/w" [{:bookmark "s--a" :slug "a" :tip "cA"}]
                 [{:owner-layer "gone" :title "t" :of "c"}])))
      (is (empty? @described)))))

(deftest parse-brief-tolerates-a-commit-with-no-brief
  ;; A fixup on a layer, or any commit predating the doctrine. Not an error.
  (let [b (layers/parse-brief "review-loop: iter 1 fixes")]
    (is (nil? (:mode b)))
    (is (nil? (:claims b)))
    (is (= "review-loop: iter 1 fixes" (:subject b)))))

(deftest parse-brief-of-nothing-is-nil
  (is (nil? (layers/parse-brief nil)))
  (is (nil? (layers/parse-brief "   "))))

(defn- stub-messages
  "jj/jj! stub for a range whose commits, bottom→top, carry `messages`: the listing of
   `from..to` answers their ids, and `description` of each answers its message."
  [messages]
  (let [ids (mapv #(str "c" %) (range (count messages)))
        by  (zipmap ids messages)]
    (fn [_dir & args]
      (let [rev (second (drop-while #(not= "-r" %) args))]
        (if (str/includes? (str rev) "..")
          {:exit 0 :out (str (str/join "\n" ids) "\n") :err ""}
          {:exit 0 :out (get by rev "") :err ""})))))

(deftest brief-reads-the-earliest-commit-of-the-range-that-carries-one
  (with-redefs [jj/jj! (stub-messages ["chore: scaffolding with no brief"
                                       layer-message
                                       "review-loop: iter 1 fixes\n\nDeviation: one"
                                       "review-loop: iter 2 fixes\n\nLane: a fixer's own line"])]
    (let [b (layers/brief "/w" "FORK" "c3")]
      (is (= :mechanical (:mode b)))
      (is (str/starts-with? (:claims b) "the rename is uniform"))
      (is (= "lane-malli" (:lane b)) "the layer's own brief, not the later commit's field")
      (is (= ["one"] (:deviations b)) "a deviation stamped on a fix commit is still the layer's"))))

(deftest brief-of-a-range-with-none-is-its-tips-message
  (with-redefs [jj/jj! (stub-messages ["one" "two"])]
    (let [b (layers/brief "/w" "FORK" "c1")]
      (is (= "two" (:subject b)))
      (is (false? (layers/carries-brief? b))))))

(deftest restore-top-fails-loud-rather-than-parking-the-working-copy-mid-stack
  ;; Swallowing the exit code here does not degrade this run, it corrupts the
  ;; next one: `<base>..@` read from mid-stack spans fewer layers than the
  ;; branch has, and the review reports success over the part it could see.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "Revision doesn't exist"})]
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (layers/restore-top! "/w" [{:bookmark "sess--top"}])))]
      (is (= :stack-unmovable (:reason (ex-data e))))
      (is (str/includes? (ex-message e) "sess--top")))))

(deftest restore-top-on-a-stale-copy-puts-the-update-before-its-own-remedy
  ;; Its remedy is `jj new <top>`, which is the call that just failed. On a
  ;; stale working copy that remedy fails identically, and jj's own
  ;; `update-stale` sat in the quoted text above a sentence telling the reader
  ;; to run the other one.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err stale-err})]
    (let [e   (is (thrown? clojure.lang.ExceptionInfo
                           (layers/restore-top! "/w" [{:bookmark "sess--top"}])))
          msg (ex-message e)
          at  #(str/index-of msg %)]
      (is (< (at "Run `jj workspace update-stale` before anything else")
             (at "`jj new sess--top`"))
          "the update first — nothing after it can run until it has"))))

(deftest restore-top-is-a-no-op-on-an-empty-stack
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "" calls)]
      (is (nil? (layers/restore-top! "/w" [])))
      (is (empty? @calls)))))

;; ---- reshaping the stack -------------------------------------------------

(defn- scripted
  "jj/jj! stub answering each command from `answers` (keyed by the first arg),
   recording every call. Anything unscripted succeeds silently."
  [answers calls]
  (fn [_dir & args]
    (swap! calls conj (vec args))
    (get answers (first args) {:exit 0 :out "" :err ""})))

(deftest conflicted-asks-the-conflicts-revset-not-resolve
  ;; `jj resolve --list` inspects ONE revision, and an illegal reorder leaves
  ;; its conflict on a rewritten commit mid-stack — so it answers "no conflicts"
  ;; for the legal and the illegal case alike. Scoped to this stack because the
  ;; revset is repo-wide.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"log" {:exit 0 :out "abc\ndef" :err ""}} calls)]
      (is (= ["abc" "def"] (layers/conflicted "/w" "main"))))
    (is (str/starts-with? (nth (first @calls) 2) "conflicts() & ((main | present(main@origin))..@)"))
    (is (not-any? #(some #{"resolve"} %) @calls))))

(deftest conflicted-leaves-out-a-working-copy-that-holds-nothing-of-its-own
  ;; A conflict propagates to every descendant and restore-top! parks an empty
  ;; @ on the stack top, so an unfiltered sweep leads with a change id that is
  ;; new every round. Across three runs on one branch the two ids that named
  ;; the actual seam were identical and the first differed each time, so
  ;; comparing two fix-conflicted entries meant reading past the difference.
  ;; A NON-empty @ is still swept: on an unstacked branch the session bookmark
  ;; is on the working copy, which makes @ the top layer.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"log" {:exit 0 :out "abc" :err ""}} calls)]
      (layers/conflicted "/w" "main"))
    (is (= "conflicts() & ((main | present(main@origin))..@) ~ (@ & empty())" (nth (first @calls) 2))
        "`..@-` would exclude the working copy even when it is the top layer")))

(deftest conflicted-refuses-to-answer-for-a-workspace-jj-refused
  ;; [] says the stack was read and holds no markers, and the fix stage lands
  ;; its next repair on that. A refusal read as [] is a landing onto markers the
  ;; stage was told were not there.
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err stale-err})]
    (is (thrown? clojure.lang.ExceptionInfo (layers/conflicted "/w" "main")))))

(deftest a-reshape-whose-conflicts-jj-will-not-read-is-still-kept
  ;; The reshape stage's reading of an unaskable workspace, unchanged by the fix
  ;; stage's: whether a reshape should roll back on it is its own guard (FU-98).
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"  {:exit 0 :out "op42" :err ""}
                                    "log" {:exit 1 :out "" :err stale-err}} calls)]
      (is (:ok? (layers/attempt-reshape! "/w" "main" (fn [] {:exit 0 :out "" :err ""})))))
    (is (not-any? #{["op" "restore" "op42"]} @calls))))

(deftest a-reshape-that-conflicts-leaves-the-stack-as-it-was
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"  {:exit 0 :out "op42" :err ""}
                                    "log" {:exit 0 :out "abc" :err ""}} calls)]
      (let [r (layers/attempt-reshape! "/w" "main" (fn [] {:exit 0 :out "" :err ""}))]
        (is (false? (:ok? r)))
        (is (str/includes? (:reason r) "the order they are in is the order they need"))))
    (is (some #{["op" "restore" "op42"]} @calls) "rolled back by operation id")))

(deftest a-reshape-jj-refuses-leaves-the-stack-as-it-was
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op" {:exit 0 :out "op42" :err ""}} calls)]
      (let [r (layers/attempt-reshape! "/w" "main"
                                       (fn [] {:exit 1 :out "" :err "no such bookmark"}))]
        (is (false? (:ok? r)))
        (is (str/includes? (:reason r) "no such bookmark"))))
    (is (some #{["op" "restore" "op42"]} @calls))))

(deftest a-clean-reshape-is-kept
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"  {:exit 0 :out "op42" :err ""}
                                    "log" {:exit 0 :out "" :err ""}} calls)]
      (is (:ok? (layers/attempt-reshape! "/w" "main" (fn [] {:exit 0 :out "" :err ""})))))
    (is (not-any? #{["op" "restore" "op42"]} @calls) "nothing to roll back")))

(deftest a-fold-deletes-the-bookmark-it-absorbed
  ;; jj leaves both bookmarks on the squashed commit and layer-bookmark takes
  ;; the first match, so leaving them would hide one layer from every later read
  ;; while whatever it published stayed published.
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"  {:exit 0 :out "op42" :err ""}
                                    "log" {:exit 0 :out "" :err ""}} calls)]
      (is (:ok? (layers/fold! "/w" "main" {:bookmark "s--upper"} {:bookmark "s--lower"}))))
    (is (some #{["bookmark" "delete" "s--upper"]} @calls))))

(deftest a-fold-that-did-not-apply-deletes-nothing
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"     {:exit 0 :out "op42" :err ""}
                                    "squash" {:exit 1 :out "" :err "nope"}} calls)]
      (is (false? (:ok? (layers/fold! "/w" "main" {:bookmark "s--upper"} {:bookmark "s--lower"})))))
    (is (not-any? #(= ["bookmark" "delete" "s--upper"] %) @calls))))

(deftest reorder-moves-the-layer-below-the-other
  (let [calls (atom [])]
    (with-redefs [jj/jj! (scripted {"op"  {:exit 0 :out "op42" :err ""}
                                    "log" {:exit 0 :out "" :err ""}} calls)]
      (is (:ok? (layers/reorder! "/w" "main" {:bookmark "s--upper"} {:bookmark "s--lower"}))))
    (is (some #{["rebase" "-r" "s--upper" "--insert-before" "s--lower"]} @calls))))

;; ---- a working copy jj refuses -------------------------------------------

(defn- build-edited-workspace!
  "Into `root`: a real repo and a secondary workspace `work` parked on top of it, the way a
   session worktree is, whose files then take three edits jj never records: a changed file, a new
   one and a deleted one. The commit the edits were made on is kept in `root`/from, read before
   them, since a jj call in `work` after them would record them."
  [root]
  (let [home (str (fs/path root "repo"))
        work (str (fs/path root "work"))]
    (jj/jj! (str root) "git" "init" "repo")
    (doseq [f ["base" "keep" "fix"]] (spit (str (fs/path home (str f ".txt"))) (str f "\n")))
    (jj/jj! home "commit" "-m" "base")
    (jj/jj! home "bookmark" "create" "main" "-r" "@-")
    (jj/jj! home "workspace" "add" "--name" "work" work)
    (spit (str (fs/path root "from")) (layers/resolve-rev work "@"))
    (spit (str (fs/path work "fix.txt")) "fixed\n")
    (spit (str (fs/path work "added.txt")) "new\n")
    (fs/delete (fs/path work "keep.txt"))))

(defn- edited-workspace!
  "A copy of the namespace's one edited workspace (`build-edited-workspace!`), at a directory of
   the caller's own. Answers {:root :work :home :from}, `:from` being the commit the edits were
   made on; the caller removes `:root`."
  []
  (let [root (repos/copy! ::edited-workspace build-edited-workspace!)]
    {:root root
     :work (str (fs/path root "work"))
     :home (str (fs/path root "repo"))
     :from (slurp (str (fs/path root "from")))}))

(defn- rewrite-under!
  "Change `main`'s content from the default workspace, which rebases `work`'s
   commit onto the result and leaves its files as they were: stale."
  [home]
  (jj/jj! home "new" "main")
  (spit (str (fs/path home "outside.txt")) "outside\n")
  (jj/jj! home "squash" "--into" "main"))

(deftest a-workspace-rewritten-from-elsewhere-is-stale
  (let [{:keys [root work home]} (edited-workspace!)]
    (try
      (is (false? (layers/stale? work)) "nothing has touched it yet")
      (rewrite-under! home)
      (is (true? (layers/stale? work)))
      (is (false? (layers/descends-from? work "@"))
          "the descent check reads the same refusal as a move, which is why
           staleness is asked apart from it")
      (finally (fs/delete-tree root)))))

(deftest a-stale-workspace-names-the-operation-that-staled-it
  ;; A drift that recurs on one workspace was attributable from agent.log alone,
  ;; where a later agent's own jj call happened to print the op id. The stale
  ;; reading is what names it, from the op log a stale copy still lets jj read.
  (let [{:keys [root work home]} (edited-workspace!)]
    (try
      (is (nil? (layers/staleness work)) "a copy jj answers for is not stale")
      (rewrite-under! home)
      (let [{:keys [since-op moved-by]} (layers/staleness work)]
        (is (re-matches #"[0-9a-f]+" (str since-op))
            "the operation jj says the copy was last updated at")
        (is (seq moved-by) "the operations recorded since, which the rewrite is among")
        (is (some #(str/includes? (str (:args %)) "squash --into main") moved-by)
            "the rewrite's own command line, which is what names who did it")
        (is (not-any? #(str/starts-with? since-op (:op %)) moved-by)
            "the copy's own last update is not one of the operations that moved it"))
      (finally (fs/delete-tree root)))))

(deftest the-edits-of-a-stale-workspace-are-still-read-without-jj
  ;; `jj diff` is refused on a stale working copy, and the edits in it are not
  ;; in any commit — so a copy has to be read off the disk, or there is none.
  (let [{:keys [root work home from]} (edited-workspace!)]
    (try
      (rewrite-under! home)
      (is (not (zero? (:exit (jj/jj! work "diff" "--git")))) "the precondition: jj refuses")
      (let [p (layers/working-copy-patch work from)]
        (is (str/includes? p "+fixed") "a changed file")
        (is (re-find #"(?s)new file mode.*\+new" p) "a new file, whole")
        (is (re-find #"(?s)deleted file mode.*-keep" p) "a deleted file")
        (is (not (str/includes? p "outside"))
            "what the other workspace wrote is not on this disk, so not in the patch")
        (is (not (str/includes? p ".jj/")) "jj's own state is not an edit"))
      (finally (fs/delete-tree root)))))

(deftest a-workspace-nothing-was-written-to-patches-to-nothing
  ;; "" and nil are different answers: nothing was written, as against no
  ;; reading could be taken.
  (let [root (fs/create-temp-dir {:prefix "nido-layers-clean"})
        dir  (str root)]
    (try
      (jj/jj! dir "git" "init" ".")
      (spit (str (fs/path dir "a.txt")) "a\n")
      (jj/jj! dir "commit" "-m" "a")
      (is (= "" (layers/working-copy-patch dir (layers/resolve-rev dir "@"))))
      (is (nil? (layers/working-copy-patch dir nil)) "no starting commit, no reading")
      (finally (fs/delete-tree root)))))

(deftest a-deviation-is-stamped-on-the-layer-whose-claim-it-quotes
  ;; The warden's owner is where a fixer works. Two rulings quoted
  ;; chatbot-domain's claim and were owned by chatbot-transport, so the line
  ;; qualifying the claim landed on a layer that never made it.
  (let [claims [{:label "chatbot-domain"
                 :claim "brian.domain.dialogue.chatbot answers the chatbot save as one command."}
                {:label "chatbot-transport" :claim "the route calls the domain."}]]
    (is (= "chatbot-domain"
           (layers/claim-layer claims {:of "brian.domain.dialogue.chatbot answers the chatbot save as one command"
                                       :owner-layer "chatbot-transport"})))
    (is (= "chatbot-transport"
           (layers/claim-layer claims {:of "a claim nobody made" :owner-layer "chatbot-transport"}))
        "a claim no layer holds goes where the warden put it")))

(defn- log-out4
  "`log-out` with the template's fourth field, `empty` for an empty commit."
  [rows]
  (str/join "\n" (map (fn [[c ch bms e]] (str c "\t" ch "\t" bms "\t" e)) rows)))

(deftest commits-above-the-top-bookmark-are-one-more-layer
  ;; Two unbookmarked commits sat above the only bookmark. The review read
  ;; base..@ while every fix landed on the bookmark, beneath code the reviewer
  ;; cited and the fixer could not see.
  (let [out (log-out4 [["c1" "ch1" "sess--pdf-extraction" ""]
                       ["c2" "ch2" "" ""]
                       ["c3" "ch3" "" ""]
                       ["c4" "ch4" "" "empty"]])]
    (with-redefs [jj/jj! (stub-log out (atom []))]
      (is (= [{:bookmark "sess--pdf-extraction" :slug "pdf-extraction" :tip "c1" :change "ch1"}
              {:bookmark nil :slug layers/unbookmarked-slug :tip "c3" :change "ch3"}]
             (layers/stack "/w" "sess" "main"))
          "one layer up to the highest non-empty commit; the empty working copy is nobody's"))
    (with-redefs [jj/jj! (stub-log (log-out4 [["c1" "ch1" "sess--a" ""] ["c2" "ch2" "" "empty"]])
                                   (atom []))]
      (is (= ["sess--a"] (map :bookmark (layers/stack "/w" "sess" "main")))
          "an empty working copy above the top bookmark adds no layer"))))

(deftest the-unbookmarked-top-layer-is-fixed-and-restored-by-change-id
  (let [calls (atom [])
        top   {:bookmark nil :slug "unbookmarked" :tip "c3" :change "ch3"}]
    (with-redefs [jj/jj! (stub-log "abc123" calls)]
      (layers/position-for-fix! "/w" top)
      (is (= "abc123" (layers/land-fix! "/w" top "msg")))
      (layers/restore-top! "/w" [top]))
    (is (= ["new" "--insert-after" "ch3"] (first @calls))
        "positioned after its tip by change id, which a fix below does not rewrite")
    (is (not-any? #(= "bookmark" (first %)) @calls) "there is no bookmark to move")
    (is (= ["new" "latest(heads(ch3:: ~ (@ & empty())))"] (last @calls))
        "back on the newest commit above it, so a fix landed there is not forked off")
    (is (false? (:ok? (layers/reorder! "/w" "main" top {:bookmark "sess--a"})))
        "a reshape has no bookmark to move it by, and refuses rather than guessing")))

(deftest fixing-a-top-layer-that-carries-the-session-bookmark-keeps-the-stack
  ;; The top layer's tip also carried the bare session bookmark. Only the layer
  ;; bookmark moved onto the fix, so the next read found the bare one as a layer
  ;; of its own holding the unfixed change, and a defect the fix had already
  ;; closed was reviewed there again and stamped as a deviation.
  (let [root (fs/create-temp-dir {:prefix "nido-layers-bare"})
        repo (str (fs/path root "repo"))
        put! (fn [f] (spit (str (fs/path repo f)) (str f "\n")))]
    (try
      (jj/jj! (str root) "git" "init" "repo")
      (put! "base.txt")
      (jj/jj! repo "commit" "-m" "base")
      (jj/jj! repo "bookmark" "create" "main" "-r" "@-")
      (put! "lower.txt")
      (jj/jj! repo "commit" "-m" "lower")
      (jj/jj! repo "bookmark" "create" "sess--lower" "-r" "@-")
      (put! "upper.txt")
      (jj/jj! repo "commit" "-m" "upper")
      (jj/jj! repo "bookmark" "create" "sess--upper" "sess" "-r" "@-")
      (let [before (layers/stack repo "sess" "main")
            top    (peek before)]
        (layers/position-for-fix! repo top)
        (put! "fix.txt")
        (layers/land-fix! repo top "fix upper")
        (let [after (layers/stack repo "sess" "main")]
          (is (= ["sess--lower" "sess--upper"] (map :bookmark before)))
          (is (= (map :bookmark before) (map :bookmark after))
              "a fix adds a commit to its layer, never a layer to the stack")
          (is (= (map :slug before) (map :slug after)))
          (is (= (layers/resolve-rev repo "sess--upper") (layers/resolve-rev repo "sess"))
              "the session bookmark stays on the top layer's tip, fix included")))
      (finally (fs/delete-tree root)))))

(deftest a-session-bookmark-off-the-fixed-layer-is-not-moved
  (let [calls (atom [])]
    (with-redefs [jj/jj! (stub-log "abc" calls)]
      (layers/land-fix! "/w" {:bookmark "sess--l1" :slug "l1" :tip "c2"} "msg"))
    (is (some #{["bookmark" "move" "exact:sess" "--from" "@-" "--to" "@"]} @calls)
        "moved only FROM the layer's old tip, so a bare bookmark anywhere else stays put")))

(deftest a-layers-brief-survives-a-fix-landed-on-it
  ;; Read off the layer's tip, the brief was gone after its first fix: the tip is
  ;; then the fix commit, and every later prompt went without the layer's Claims,
  ;; Out of scope and Lane.
  (let [root (fs/create-temp-dir {:prefix "nido-layers-brief"})
        dir  (str root)]
    (try
      (jj/jj! dir "git" "init" ".")
      (spit (str (fs/path dir "base.txt")) "base\n")
      (jj/jj! dir "commit" "-m" "base")
      (jj/jj! dir "bookmark" "create" "main" "-r" "@-")
      (spit (str (fs/path dir "pay.txt")) "pay\n")
      (jj/jj! dir "commit" "-m" layer-message)
      (jj/jj! dir "bookmark" "create" "sess--pay" "-r" "@-")
      (let [fork  (layers/resolve-rev dir "main")
            layer (first (layers/stack dir "sess" "main"))]
        (layers/position-for-fix! dir layer)
        (spit (str (fs/path dir "pay.txt")) "pay, fixed\n")
        (layers/land-fix! dir layer "review-loop: iter 1 fixes")
        (let [{:keys [from to]} (first (layers/ranges (layers/stack dir "sess" "main") fork))
              b                 (layers/brief dir from to)]
          (is (= "review-loop: iter 1 fixes" (:subject (layers/parse-brief (layers/description dir to))))
              "the layer's tip is now its fix")
          (is (str/starts-with? (str (:claims b)) "the rename is uniform"))
          (is (str/starts-with? (str (:out-of-scope b)) "the new validation logic"))
          (is (= "lane-malli" (:lane b)))))
      (finally (fs/delete-tree root)))))

;; ---- read-only layers -----------------------------------------------------

(defn- build-two-layer-repo!
  "Into `root`: a repo with `main`, and above it the layers `s--lower` and `s--upper`, the
   working copy on top."
  [root]
  (let [repo (str (fs/path root "repo"))
        put! (fn [f] (spit (str (fs/path repo f)) (str f "\n")))]
    (jj/jj! (str root) "git" "init" "repo")
    (put! "base") (jj/jj! repo "commit" "-m" "base")
    (jj/jj! repo "bookmark" "create" "main" "-r" "@-")
    (put! "lower") (jj/jj! repo "commit" "-m" "lower")
    (jj/jj! repo "bookmark" "create" "s--lower" "-r" "@-")
    (put! "upper") (jj/jj! repo "commit" "-m" "upper")
    (jj/jj! repo "bookmark" "create" "s--upper" "-r" "@-")))

(defn- two-layer-repo!
  "A copy of the namespace's one two-layer repo (`build-two-layer-repo!`), at a directory of the
   caller's own, which the caller removes: {:root :repo}."
  []
  (let [root (repos/copy! ::two-layer-repo build-two-layer-repo!)]
    {:root root :repo (str (fs/path root "repo"))}))

(deftest no-layer-is-read-only-on-a-branch-jj-holds-nothing-of
  (let [{:keys [root repo]} (two-layer-repo!)]
    (try
      (is (= {} (layers/read-only repo (layers/stack repo "s" "main") "main")))
      (finally (fs/delete-tree root)))))

(deftest a-layer-under-an-immutable-head-is-read-only-with-jjs-reason
  ;; Two review runs ended `:stack-unmovable` on jj's "Commit … is immutable"
  ;; for one layer, leaving a mutable layer's findings unattempted beside it.
  ;; The layer is named before any fixer is positioned, and only it.
  (let [{:keys [root repo]} (two-layer-repo!)]
    (try
      (jj/jj! repo "config" "set" "--repo" "revset-aliases.\"immutable_heads()\"" "s--lower")
      (let [ro (layers/read-only repo (layers/stack repo "s" "main") "main")]
        (is (= #{"lower"} (set (keys ro))) "the layer above it stays writable")
        (is (str/includes? (get ro "lower") "is immutable"))
        (is (str/includes? (get ro "lower") "s--lower")
            "the reason names the immutable head that holds it"))
      (finally (fs/delete-tree root)))))

(deftest read-only-is-empty-when-jj-cannot-answer
  (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "no"})]
    (is (= {} (layers/read-only "/w" [{:bookmark "s--a" :slug "a" :tip "c1"}] "main")))))
