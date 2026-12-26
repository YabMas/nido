(ns ^:starts-fukan nido.review.implementation-fabric-test
  "Implementation review end to end, on fukan itself and a real jj repo: a project whose design nido
   holds, a change that moves a claim's code, a judge that confirms it, and the readings after it.
   The judge, the lens and the fixer are scripted; fukan is real — the one the nido project's
   registry entry runs."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.state :as state]
            [nido.design.check :as design]
            [nido.platform.project :as project]
            [nido.review.envision :as ev]
            [nido.review.implementation :as impl]
            [nido.review.launch :as launch]
            [nido.test.real-fukan :as real-fukan]))

(defn- fukan-cmd []
  (or (get-in (project/get-project "nido") [:design :cmd]) (:cmd design/default-design)))

(use-fixtures :once (real-fukan/required fukan-cmd))

(defn- run [argv {:keys [dir timeout-ms]}]
  (let [r (deref (p/process argv {:dir dir :out :string :err :string}) (or timeout-ms 300000) ::timeout)]
    (if (= ::timeout r) {:timed-out true} (select-keys r [:exit :out :err]))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(def ^:private board-v1
  "(ns sim.board \"The board.\")\n(defn- label [r] (str (:id r)))\n(defn render \"Every run, labelled.\" [runs] (map label runs))\n")

(def ^:private other-v1 "(ns sim.other \"Elsewhere.\")\n(defn- x [] 1)\n")

(def ^:private store
  {:elements {"board" {:doc "The board: renders the runs it is given." :code "sim.board"}}
   :claims   {"board-lists" {:doc "The board renders one entry per run it is given."
                             :owner "board" :reads ["board"]}}})

(defn- judge
  "A scripted judge: `@verdict` of the worktree `wt` it reviews; of any other tree — the change's
   base, checked out apart — the claim held."
  [asked verdict wt & [base]]
  (fn [ctx _reading routed]
    (let [here? (= (str wt) (str (:worktree ctx)))]
      (when here? (swap! asked conj (vec (sort (:judge-truth routed)))))
      (vec (for [id (:judge-truth routed)]
             {:id id :aspect "truth" :verdict (if here? @verdict (if base @base "holds")) :reason "read it"})))))

(deftest a-change-is-reviewed-on-what-it-moved-and-judged-once
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-wt"}))
        asked (atom [])
        verdict (atom "holds")
        base    (atom "holds")
        lensed (atom 0)
        fixes  (atom [])]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (spit (str (fs/path wt "src" "sim" "other.clj")) other-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store))
        (binding [design/*runner* run]
          (let [ctx {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 4
                     :judge (judge asked verdict wt base)
                     :lens  (fn [_ _ _] (swap! lensed inc) [])
                     :fix   (fn [_ _ items] (swap! fixes conj (mapv :id items))
                              (reset! verdict "holds")
                              (spit (str (fs/path wt "src" "sim" "board.clj"))
                                    (str/replace (slurp (str (fs/path wt "src" "sim" "board.clj"))) "(str \"run \"" "(str \"run: \""))
                              {:fixed (mapv :id items) :disputed {} :files ["src/sim/board.clj"]})}]
            (testing "a change that moves nothing a claim reads asks nothing"
              (spit (str (fs/path wt "src" "sim" "other.clj")) (str/replace other-v1 "1)" "2)"))
              (let [r (impl/review! ctx)]
                (is (= :clean (:status r)) (pr-str (dissoc r :change)))
                (is (= [] (:at-stake r)))
                (is (= [] @asked))))
            (testing "a body edit puts the claim reading that code at stake; the judge confirms it"
              (spit (str (fs/path wt "src" "sim" "board.clj"))
                    (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
              (let [r (impl/review! ctx)]
                (is (= :converged (:status r)) (pr-str (dissoc r :change)))
                (is (= ["design:board-lists"] (:at-stake r)))
                (is (= [["design:board-lists"]] @asked))
                (is (= 2 @lensed) "the lens looked once a run, whatever was at stake")))
            (testing "reviewed again on the same tree, its judgement holds and nothing is asked"
              (reset! asked [])
              (let [r (impl/review! ctx)]
                (is (= :clean (:status r)))
                (is (= ["design:board-lists"] (:live r)))
                (is (= [] @asked))))
            (testing "a claim the judge finds broken goes to the fixer, and is judged again once fixed"
              (reset! asked [])
              (reset! verdict "fails")
              (spit (str (fs/path wt "src" "sim" "board.clj"))
                    (str/replace (slurp (str (fs/path wt "src" "sim" "board.clj"))) "(map label runs)" "(map label (rest runs))"))
              (let [r (impl/review! ctx)]
                (is (= :converged (:status r)) (pr-str (dissoc r :change)))
                (is (= [["design:board-lists"]] @fixes))
                (is (= [["design:board-lists"] ["design:board-lists"]] @asked)
                    "once to find it broken, once again after the fix moved its code")))
            (testing "a claim failing at the base too is main's, not this change's: never the fixer's, never owed"
              (reset! asked []) (reset! fixes [])
              (reset! verdict "fails") (reset! base "fails")
              (spit (str (fs/path wt "src" "sim" "board.clj"))
                    (str/replace (slurp (str (fs/path wt "src" "sim" "board.clj"))) "(map label" "(mapv label"))
              (let [r (impl/review! ctx)]
                (is (= :converged (:status r)) (pr-str (dissoc r :change)))
                (is (= ["design:board-lists"] (keys (:pre-existing r))) (pr-str (dissoc r :change :agenda)))
                (is (= [] @fixes) "the fixer is never asked about it")
                (is (empty? (:agent r)) "and nobody owes it")
                (is (seq (fs/glob (fs/path home "projects" "p" "fabric" "review") "*/pre-existing.edn"))
                    "it is written beside the run"))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-claim-the-fixer-finds-already-holding-goes-back-to-the-judge
  ;; valid failing evidence traced at a footprint the repair lies outside: the fixer writes nothing,
  ;; and only a fresh verdict can say the claim holds now
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-rejudge-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-rejudge-wt"}))
        calls (atom 0)
        fixes (atom 0)]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store))
        (binding [design/*runner* run]
          (let [r (impl/review! {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 4
                                 :judge (fn [ctx _ routed]
                                          (let [here? (= wt (:worktree ctx))
                                                n     (when here? (swap! calls inc))]
                                            (vec (for [id (:judge-truth routed)]
                                                   {:id id :aspect "truth" :reason "read it"
                                                    :verdict (if (and here? (= 1 n)) "fails" "holds")}))))
                                 :lens  (fn [_ _ _] [])
                                 :fix   (fn [_ _ items]
                                          (swap! fixes inc)
                                          {:fixed (mapv #(str (:id %) " — already holds, no edit") items)
                                           :disputed {} :files []})})]
            (is (= :converged (:status r)) (pr-str (dissoc r :change)))
            (is (= 1 @fixes) "the fixer is asked once")
            (is (= 2 @calls) "then the judge again, whose verdict decides"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-claim-the-fixer-disputes-goes-back-to-the-judge-shown-why
  ;; the fixer disputes the finding, reading the code as it is now: the judge is asked again, once,
  ;; shown why, and its verdict decides — the dispute is the agent's only if the judge still refutes
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-dispute-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-dispute-wt"}))
        calls (atom 0)
        fixes (atom 0)
        shown (atom [])]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store))
        (binding [design/*runner* run]
          (let [r (impl/review! {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 4
                                 :judge (fn [ctx _ routed]
                                          (let [here? (= wt (:worktree ctx))
                                                n     (when here? (swap! calls inc))
                                                _     (when here? (swap! shown conj (:disputes ctx)))]
                                            (vec (for [id (:judge-truth routed)]
                                                   {:id id :aspect "truth" :reason "read it"
                                                    :verdict (if (and here? (= 1 n)) "fails" "holds")}))))
                                 :lens  (fn [_ _ _] [])
                                 :fix   (fn [_ _ items]
                                          (swap! fixes inc)
                                          {:fixed []
                                           :disputed (into {} (map (fn [i] [(:id i) "the finding names code that is gone"])) items)
                                           :files []})})]
            (is (= :converged (:status r)) (pr-str (dissoc r :change)))
            (is (= 1 @fixes) "the fixer is asked once")
            (is (= 2 @calls) "then the judge again, whose verdict decides")
            (is (= [{} {"design:board-lists" "the finding names code that is gone"}]
                   @shown)
                "shown the fixer's why the second time"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(defn- review-scripted
  "Review a body edit of the board under `store*`, the judge's, the lens's and the fixer's answers
   scripted: `(judge n ids disputes)` the change's nth judging, as `{claim-id verdict}` — a claim it
   leaves out goes unanswered — and `(fix n ids)` the fixer's nth answer. `opts` joins the context."
  [store* judge fix opts]
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-scripted-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-scripted-wt"}))
        calls (atom 0)
        fixes (atom 0)]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store*))
        (binding [design/*runner* run]
          (impl/review! (merge {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 5
                                :judge (fn [ctx _ routed]
                                         (let [ids (:judge-truth routed)]
                                           (vec (for [[id v] (if (= wt (:worktree ctx))
                                                               (judge (swap! calls inc) (set ids) (:disputes ctx))
                                                               (zipmap ids (repeat "holds")))]
                                                  {:id id :aspect "truth" :verdict v :reason "read it"}))))
                                :lens  (fn [_ _ _] [])
                                :fix   (fn [_ _ items] (fix (swap! fixes inc) (mapv :id items)))}
                               opts))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(defn- disputing [ids] {:fixed [] :disputed (zipmap ids (repeat "it is gone")) :files []})

(deftest a-disputed-claim-the-judge-leaves-out-stays-the-judges
  ;; asked again of two disputed claims, the judge answers one: the other is asked of it once more,
  ;; and is never the agent's on the refutation the fixer disputed
  (let [a "design:board-lists" b "design:board-labels"
        asked (atom [])
        r (review-scripted (assoc-in store [:claims "board-labels"]
                                     {:doc "The board labels each run by its id." :owner "board" :reads ["board"]})
                           (fn [n ids disputes]
                             (swap! asked conj [ids (set (keys disputes))])
                             (case (int n) 1 {a "fails" b "fails"} 2 {a "fails"} {}))
                           (fn [_ ids] (disputing ids))
                           {})]
    (is (= [[#{a b} #{}] [#{a b} #{a b}] [#{b} #{b}]] @asked))
    (is (= :stalled (:status r)) (pr-str (dissoc r :change :agenda)))
    (is (= [b] (:judge r)) "the one never answered is still the judge's")
    (is (= [[a :disputed]] (map (juxt :id :why) (:agent r))) "the one refuted again is the agent's")))

(deftest a-dispute-the-wall-clock-cuts-off-is-not-the-agents
  ;; the reading is canned — the claim refuted throughout — so the clock runs out in the fixer's
  ;; hands and nowhere else, however slow the machine
  (let [id    "design:board-lists"
        home  (str (fs/create-temp-dir {:prefix "nido-impl-clock-home"}))
        fixes (atom 0)]
    (try
      (sh! home "jj" "git" "init")
      (sh! home "jj" "commit" "-m" "base")
      (sh! home "jj" "bookmark" "set" "main" "-r" "@-")
      (with-redefs [state/nido-root   (constantly home)
                    impl/read-change! (constantly {:tip    {:nodes [{:kind :claim :node id :status :due
                                                                     :why [{:because :failed}]}]}
                                                   :change (impl/change home)
                                                   :agenda {:claims [id]}})]
        (let [r (impl/review! {:project "p" :worktree home :dir (str (fs/path home "run"))
                               :wall-clock-ms 3000
                               :base  (fn [_ ids _] {:pre {} :regress (set ids) :unknown #{}})
                               :judge (fn [_ _ _] [])
                               :lens  (fn [_ _ _] [])
                               :fix   (fn [_ _ items]
                                        (swap! fixes inc)
                                        (while (pos? (launch/budget-left-ms 1)) (Thread/sleep 50))
                                        (Thread/sleep 50)
                                        (disputing (map :id items)))})]
          (is (= :timed-out (:status r)) (pr-str r))
          (is (= 1 @fixes))
          (is (= [id] (:judge r)) "it is still the judge's to rule on again")
          (is (empty? (:agent r)) "the judge never refuted it again, so the agent owes nothing")))
      (finally (fs/delete-tree home)))))

(deftest a-claim-disputed-after-it-was-judged-again-as-holding-still-goes-back-shown-why
  (let [id    "design:board-lists"
        shown (atom [])
        r (review-scripted store
                           (fn [n ids disputes]
                             (swap! shown conj disputes)
                             (zipmap ids (repeat (if (< n 3) "fails" "holds"))))
                           (fn [n ids] (if (= 1 n) {:fixed ids :disputed {} :files []} (disputing ids)))
                           {})]
    (is (= :converged (:status r)) (pr-str (dissoc r :change :agenda)))
    (is (= [{} {} {id "it is gone"}] @shown))))

(deftest a-claim-the-repair-did-not-reach-is-judged-again-however-the-fixer-words-it
  (doseq [[why fixed files] [["its id ends in a colon"      #(str % ": already holds, no edit") []]
                             ["it names the claim otherwise" (constantly "board-lists already holds") []]
                             ["it says nothing of the claim" nil []]
                             ["it wrote for another claim"  #(str % ": already holds") ["src/sim/other.clj"]]]]
    (testing why
      (let [asked (atom 0) fixes (atom 0)
            r (review-scripted store
                               (fn [n ids _] (swap! asked inc) (zipmap ids (repeat (if (= 1 n) "fails" "holds"))))
                               (fn [_ ids] (swap! fixes inc)
                                 {:fixed (if fixed (mapv fixed ids) []) :disputed {} :files files})
                               {})]
        (is (= :converged (:status r)) (pr-str (dissoc r :change :agenda)))
        (is (= [2 1] [@asked @fixes]) "one fixer, then the judge, whose fresh verdict decides"))))
  (testing "once a run: failing again, it is the fixer's, and the review ends"
    (let [asked (atom 0)
          r (review-scripted store
                             (fn [_ ids _] (swap! asked inc) (zipmap ids (repeat "fails")))
                             (fn [_ ids] {:fixed (mapv #(str % ": already holds") ids) :disputed {} :files []})
                             {})]
      (is (= :stalled (:status r)) (pr-str (dissoc r :change :agenda)))
      (is (= 2 @asked)))))

(deftest the-fixer-keeps-its-repair-as-a-commit-of-its-own-in-the-changes-files
  (let [wt (str (fs/create-temp-dir {:prefix "nido-fix-wt"}))
        dir (str (fs/create-temp-dir {:prefix "nido-fix-run"}))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (spit (str (fs/path wt "src" "sim" "other.clj")) other-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (sh! wt "jj" "commit" "-m" "the change")
      (is (= "true" (sh! wt "jj" "log" "--no-graph" "-r" "@" "-T" "empty && description == \"\""))
          "the working copy is a blank commit, which jj abandons once the working copy leaves it")
      (let [r (impl/fix! {:worktree wt :dir dir :change {:files ["src/sim/board.clj"]}
                          :launch (fn [call]
                                    (is (= [:full "Bash"] [(:tools call) (get-in call [:hooks :PreToolUse 0 :matcher])])
                                        "its open shell is under nido's commit gate")
                                    (spit (str (fs/path wt "src" "sim" "board.clj"))
                                          (str/replace (slurp (str (fs/path wt "src" "sim" "board.clj"))) "\"run \"" "\"run: \""))
                                    (spit (str (fs/path wt "src" "sim" "other.clj")) "(ns sim.other)\n(defn- x [] 99)\n")
                                    {:exit-code 0})}
                         {:nodes []} [{:id "design:board-lists" :found ["drops the colon"]}])]
        (is (= ["src/sim/board.clj"] (:files r)))
        (is (= ["src/sim/other.clj"] (:reverted r)) "an edit outside the change's files is undone")
        (is (= other-v1 (slurp (str (fs/path wt "src" "sim" "other.clj")))))
        (is (str/includes? (sh! wt "jj" "file" "show" "-r" "@-" "src/sim/board.clj") "\"run: \"")
            "the repair is kept in a commit of its own on top of the stack")
        (is (str/starts-with? (sh! wt "jj" "log" "--no-graph" "-r" "@-" "-T" "description") "Review repairs")
            "described as the review's repairs, for the author to fold")
        (is (not (str/includes? (sh! wt "jj" "file" "show" "-r" "@--" "src/sim/board.clj") "\"run: \""))
            "and never absorbed into the layer below it")
        (is (= (:commit r) (sh! wt "jj" "log" "--no-graph" "-r" "@-" "-T" "change_id")))
        (is (str/blank? (sh! wt "jj" "diff" "--name-only" "-r" "@")) "and the working copy is blank again"))
      (finally (fs/delete-tree wt) (fs/delete-tree dir)))))

(deftest a-claim-the-base-does-not-declare-is-the-changes-own
  ;; a claim the change brought fails at the tip: main cannot have got it wrong, so it is the
  ;; change's to repair, and no judge is asked about it in a tree that does not declare it
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-newclaim-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-newclaim-wt"}))
        asked (atom [])]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "other.clj")) other-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})
                    design/liveness     (fn [& _] {:status :read
                                                   :nodes  [{:kind :claim :node "design:old" :status :live}]})]
        (let [r (impl/base-verdicts! {:project "p" :worktree wt :change {:base "main"} :run "r" :token "t"}
                                     ["design:new" "design:old"]
                                     (fn [_ _ ids] (swap! asked conj ids) []))]
          (is (= #{"design:new" "design:old"} (:regress r)) (pr-str r))
          (is (= {} (:pre r)))
          (is (empty? (:unknown r)))
          (is (= [] @asked) "the judge is asked nothing")))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-claim-the-change-only-moved-is-the-bases-under-the-id-it-had
  ;; written elsewhere and otherwise unchanged, a claim is main's under its old id: what main got
  ;; wrong there is pre-existing, and one nothing answers for is asked of the judge under that id
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-moved-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-moved-wt"}))
        asked (atom [])]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "other.clj")) other-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})
                    design/liveness     (fn [& _] {:status :read :digests {"old/fails" "1" "old/unjudged" "2"}
                                                   :nodes  [{:kind :claim :node "old/fails" :status :failing
                                                             :why [{:because :failed}]}
                                                            {:kind :claim :node "old/live" :status :live}
                                                            {:kind :claim :node "old/unjudged" :status :due
                                                             :why [{:because :no-verdict}]}
                                                            {:kind :claim :node "old/silent" :status :due
                                                             :why [{:because :no-verdict}]}]})]
        (let [r (impl/base-verdicts! {:project "p" :worktree wt :change {:base "main"} :run "r" :token "t"
                                      :found {"new/fails" ["broken"]}
                                      :moved {"new/fails" "old/fails" "new/live" "old/live"
                                              "new/unjudged" "old/unjudged" "new/silent" "old/silent"}}
                                     ["new/fails" "new/live" "new/unjudged" "new/silent"]
                                     (fn [_ _ routed]
                                       (swap! asked into (:judge-truth routed))
                                       [{:id "old/unjudged" :aspect "truth" :verdict "fails" :reason "read it"}]))]
          (is (= {"new/fails" "broken" "new/unjudged" ""} (:pre r)) (pr-str r))
          (is (= #{"new/live"} (:regress r)))
          (is (= #{"new/silent"} (:unknown r)))
          (is (= #{"old/unjudged" "old/silent"} (set @asked)))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-claim-the-change-rewrote-is-the-changes-own-whatever-the-base-found
  ;; the base's failing evidence is of the claim as it read there: a change that rewrote the claim's
  ;; statement or subjects brought another guarantee, which never failed on main
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-rewrote-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-rewrote-wt"}))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "other.clj")) other-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})
                    design/liveness     (fn [& _] {:status :read
                                                   :nodes  [{:kind :claim :node "design:same" :status :failing
                                                             :why [{:because :failed}]}
                                                            {:kind :claim :node "design:rewritten" :status :failing
                                                             :why [{:because :failed}]}]})]
        (let [r (impl/base-verdicts! {:project "p" :worktree wt :change {:base "main"} :run "r" :token "t"
                                      :redefined ["design:rewritten"]}
                                     ["design:same" "design:rewritten"] nil)]
          (is (= #{"design:rewritten"} (:regress r)) (pr-str r))
          (is (= #{"design:same"} (set (keys (:pre r)))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-run-whose-launches-the-core-refused-is-an-error-that-routes-nothing
  ;; the core unreachable: the judge's launch never ran. What the round would route is evidence
  ;; nobody looked at again, so the run names the outage and lists nothing as broken
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-outage-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-outage-wt"}))
        fixes (atom 0)]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store))
        (binding [design/*runner* run]
          (let [r (impl/review! {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 4
                                 :judge (fn [_ _ _]
                                          (launch/note-refusal! :codex {:answer :unreachable
                                                                        :cause  "the core daemon is not running"})
                                          [])
                                 :lens  (fn [_ _ _] [])
                                 :fix   (fn [_ _ _] (swap! fixes inc) {:fixed [] :disputed {} :files []})})]
            (is (= :undecidable (:status r)) (pr-str (dissoc r :change)))
            (is (str/includes? (str (:error r)) "the core could not be reached") "it names the outage")
            (is (empty? (:fixer r)) "nothing is listed as broken")
            (is (empty? (:agent r)) "and nothing is owed")
            (is (= 0 @fixes) "the fixer is never launched on what nobody judged"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-claim-the-base-cannot-classify-is-nobodys-to-repair
  ;; the claim fails at the tip, and the base's judge answers nothing: whether the change broke it
  ;; is unknown, so the fixer is never told it held before the change
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-unbased-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-unbased-wt"}))
        fixes (atom 0)]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str store))
        (binding [design/*runner* run]
          (doseq [cap [4 1]
                  :let [_ (reset! fixes 0)
                        r (impl/review! {:project "p" :worktree wt :dir (str (fs/path home "run" (str cap))) :max-rounds cap
                                 :judge (fn [ctx _ routed]
                                          (if (= wt (:worktree ctx))
                                            (vec (for [id (:judge-truth routed)]
                                                   {:id id :aspect "truth" :verdict "fails" :reason "read it"}))
                                            []))
                                 :lens  (fn [_ _ _] [])
                                 :fix   (fn [_ _ _] (swap! fixes inc) {:fixed [] :disputed {} :files []})})]]
            ;; at the round cap too: a review that can do no more while the base is unanswered
            ;; ends :stalled naming the claim, never owed by the agent or the person
            (is (= :stalled (:status r)) (pr-str cap (dissoc r :change)))
            (is (str/includes? (str (:error r)) "the base could not say") "it says why nothing was repaired")
            (is (= 0 @fixes) "the fixer is never told a claim held before the change on no evidence")
            (is (empty? (:pre-existing r)) "nor is it main's"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(def ^:private reachers-store
  "A design whose one generic is of every namespace of sim that calls a function of sim.store.*."
  {:elements {"store" {:doc "The store."}}
   :roles    {"reachers" {:doc "Namespaces whose own code calls the store."
                          :derive '[(is ?n :fukan.common.extraction.clojure.module/Ns)
                                    [?n :entity/name ?nn]
                                    (not [(clojure.string/starts-with? ?nn "sim.store")])
                                    (contains ?n ?f) (calls ?f ?g) (contains ?d ?g)
                                    [?d :entity/name ?dn]
                                    [(clojure.string/starts-with? ?dn "sim.store.")]]}}
   :generics {"by-a-door" {:doc "It passes its connection on to the store alone." :owner "store"
                           :select '[(plays ?r ?n) [?r :entity/id "design:reachers"]]}}})

(deftest an-instance-main-has-too-is-asked-of-main-though-the-change-s-files-show-it-only-at-the-tip
  ;; The board calls a store the change leaves alone, and now one it adds: over the change's files
  ;; alone it plays the role at the tip and not at the base, while main's whole code has it too.
  ;; [a-claim-goes-to-the-fixer-only-once-the-base-has-answered]
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-instance-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-instance-wt"}))
        id    "design:by-a-door@sim.board"
        write (fn [path text]
                (let [f (fs/path wt "src" "sim" path)] (fs/create-dirs (fs/parent f)) (spit (str f) text)))
        board (fn [requires call]
                (str "(ns sim.board \"The board.\" (:require [sim.store.runs :as runs]" requires "))\n"
                     "(defn render \"Every run.\" [conn] " call ")\n"))
        asked (atom [])
        fixes (atom [])]
    (try
      (write "store/runs.clj" "(ns sim.store.runs \"Runs.\")\n(defn all \"Every run.\" [conn] [conn])\n")
      (write "board.clj" (board "" "(runs/all conn)"))
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "commit" "-m" "base")
      (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
      (write "store/names.clj" "(ns sim.store.names \"Names.\")\n(defn named \"Named.\" [conn r] [conn r])\n")
      (write "board.clj" (board " [sim.store.names :as names]" "(names/named conn (runs/all conn))"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (fs/create-dirs (fs/parent (rf/design-store-path "p")))
        (spit (rf/design-store-path "p") (pr-str reachers-store))
        (binding [design/*runner* run]
          (let [review (fn [base-verdict opts]
                         (reset! asked []) (reset! fixes [])
                         (impl/review! (merge {:project "p" :worktree wt :dir (str (fs/path home "run")) :max-rounds 4
                                               :judge (fn [ctx _ routed]
                                                        (let [here? (= wt (:worktree ctx))]
                                                          (vec (for [i (:judge-truth routed)]
                                                                 (do (swap! asked conj [(if here? :tip :base) i])
                                                                     {:id i :aspect "truth" :reason "read it"
                                                                      :verdict (if (= id i) (if here? "fails" base-verdict) "holds")})))))
                                               :lens  (fn [_ _ _] [])
                                               :fix   (fn [_ _ items]
                                                        (swap! fixes conj (mapv :id items))
                                                        {:fixed [] :disputed (zipmap (map :id items) (repeat "it is a door")) :files []})}
                                              opts)))]
            (testing "failing on main too, it is main's: judged once at each end, and owed by nobody"
              (let [r (review "fails" {})]
                (is (= :converged (:status r)) (pr-str (dissoc r :change)))
                (is (= [id] (keys (:pre-existing r))))
                (is (= [[:tip id] [:base id]] (filter (comp #{id} second) @asked)))
                (is (= [] @fixes))))
            (testing "wanted of the change, it is the fixer's to repair or dispute, never the judge's every round"
              (let [r (review "fails" {:must-hold [id]})]
                (is (= [[id]] @fixes) (pr-str (dissoc r :change)))
                (is (= [[id :disputed]] (map (juxt :id :why) (:agent r))))
                (is (= :agent (:status r))))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-test-the-design-names-is-read-where-an-alias-keeps-it
  ;; the change's design is about a test: its code lives under a root only the :test alias adds,
  ;; which no reading of the project's own code holds
  (doseq [on-main? [false true]]
    (testing (if on-main? "a test main holds, which the change edits" "a test the change brings")
      (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-home"}))
            wt    (str (fs/create-temp-dir {:prefix "nido-impl-wt"}))
            guard (str (fs/path wt "test" "sim" "guard_test.clj"))
            v1    "(ns sim.guard-test \"Holds the board to its runs.\")\n(defn refuses \"Names a stray.\" [x] x)\n"
            store' (-> store
                       (assoc-in [:elements "guard"] {:doc "The guard of the board." :code "sim.guard-test"})
                       (assoc-in [:claims "guard-names"] {:doc "The guard names a stray." :owner "guard" :reads ["guard"]}))
            design {:scope ["sim.guard-test"] :design store'}]
        (try
          (doseq [d ["src" "test"]] (fs/create-dirs (fs/path wt d "sim")))
          (spit (str (fs/path wt "deps.edn")) (pr-str {:paths ["src"] :aliases {:test {:extra-paths ["test"]}}}))
          (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
          (spit (str (fs/path wt "test" "sim" "other_test.clj")) "(ns sim.other-test)\n(defn stray [] 1)\n")
          (when on-main? (spit guard v1))
          (sh! wt "jj" "git" "init")
          (sh! wt "jj" "describe" "-m" "main")
          (sh! wt "jj" "bookmark" "create" "main" "-r" "@")
          (sh! wt "jj" "new" "-m" "the change")
          (spit guard (if on-main? (str/replace v1 "[x] x" "[x] [x]") v1))
          (with-redefs [state/nido-root     (constantly home)
                        project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
            (binding [design/*runner* run]
              (rf/fold-design! "p" (if on-main? store' store))
              (let [{:keys [tip agenda error]} (impl/read-change! {:project "p" :ws-id "ws-1" :worktree wt :design design})]
                (is (nil? error))
                (is (= [] (:unresolved agenda)) "the test is there, so nothing says it was never written")
                (is (some #{"design:guard-names"} (:claims agenda)) (pr-str agenda))
                (is (not-any? #{"design:board-lists"} (:claims agenda)) "the untouched claim is not at stake")
                (is (= [] (:unaccounted agenda)) "a test's functions are owed no element")
                (is (contains? (:digests tip) "sim.guard-test/refuses") "the judge's verdict is traced at the test")
                (is (not (contains? (:digests tip) "sim.other-test/stray")) "a test the design does not name is not read"))
              (let [rd (ev/read! "p" "ws-1" wt {:summary "s" :done-when ["The guard names a stray."] :seq 1} design)]
                (is (nil? (:base-error rd)) (str (:base-error rd)))
                (is (= [] (:own-unresolved rd)))
                (is (not-any? #(str/starts-with? % "sim.guard-test") (get-in rd [:flags :unaccounted]))))))
          (finally (fs/delete-tree home) (fs/delete-tree wt)))))))

(deftest a-test-main-s-design-names-that-the-change-deletes-puts-its-claims-at-stake
  (doseq [[case deps] {"the root stays"                {}
                       "its root goes with it"         {:paths ["src"] :aliases {:test {:extra-paths []}}}
                       "another root takes its place"  {:paths ["src"] :aliases {:test {:extra-paths ["spec"]}}}}
          :let [deps (not-empty deps)]]
    (testing case
      (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-home"}))
            wt    (str (fs/create-temp-dir {:prefix "nido-impl-wt"}))
            guard (str (fs/path wt "test" "sim" "guard_test.clj"))]
        (try
          (doseq [d ["src" "test"]] (fs/create-dirs (fs/path wt d "sim")))
          (spit (str (fs/path wt "deps.edn")) (pr-str {:paths ["src"] :aliases {:test {:extra-paths ["test"]}}}))
          (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
          (spit guard "(ns sim.guard-test \"Holds the board to its runs.\")\n(defn refuses \"Names a stray.\" [x] x)\n")
          (sh! wt "jj" "git" "init")
          (sh! wt "jj" "describe" "-m" "main")
          (sh! wt "jj" "bookmark" "create" "main" "-r" "@")
          (sh! wt "jj" "new" "-m" "the change")
          (fs/delete guard)
          (when deps (spit (str (fs/path wt "deps.edn")) (pr-str deps)))
          (with-redefs [state/nido-root     (constantly home)
                        project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
            (binding [design/*runner* run]
              (rf/fold-design! "p" (-> store
                                       (assoc-in [:elements "guard"] {:doc "The guard of the board." :code "sim.guard-test"})
                                       (assoc-in [:claims "guard-names"] {:doc "The guard names a stray." :owner "guard" :reads ["guard"]})))
              (let [{:keys [base agenda error]} (impl/read-change! {:project "p" :worktree wt})]
                (is (nil? error))
                (is (contains? (:digests base) "sim.guard-test/refuses") "the base reads the test as main held it")
                (is (some #{"design:guard-names"} (:claims agenda)) (pr-str agenda))
                (is (not-any? #{"design:board-lists"} (:claims agenda))))))
          (finally (fs/delete-tree home) (fs/delete-tree wt)))))))

(defn- read-aside-change
  "`read-change!` and the Design stage's reading of a change in a project whose `test` root only an
   alias adds, its held design `held`: main holds the files `before` (`{path text}`) and the change
   leaves `after`, a nil text deleting the file."
  [held scope before after]
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-impl-wt"}))
        write (fn [files]
                (doseq [[path text] files :let [f (fs/path wt path)]]
                  (if text
                    (do (fs/create-dirs (fs/parent f)) (spit (str f) text))
                    (fs/delete f))))]
    (try
      (write {"deps.edn"          (pr-str {:paths ["src"] :aliases {:test {:extra-paths ["test"]}}})
              "src/sim/board.clj" board-v1})
      (write before)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "describe" "-m" "main")
      (sh! wt "jj" "bookmark" "create" "main" "-r" "@")
      (sh! wt "jj" "new" "-m" "the change")
      (write after)
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (rf/fold-design! "p" held)
          {:change (impl/read-change! {:project "p" :worktree wt})
           :design (ev/read! "p" "ws-1" wt {:summary "s" :done-when ["Runs are kept."] :seq 1} {:scope scope})}))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest code-moved-to-a-root-only-an-alias-adds-is-owed-no-element
  ;; the deleted source file puts sim.store among the namespaces the change touched, and the design
  ;; names one of its functions, so fukan flags the others
  (let [text "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n(defn all \"Every one.\" [] [])\n"
        {:keys [change design]}
        (read-aside-change (-> store
                               (assoc-in [:elements "store"] {:doc "Keeps one run." :code "sim.store/put!"})
                               (assoc-in [:claims "store-keeps"] {:doc "Putting a run returns it." :owner "store" :reads ["store"]}))
                           ["sim.store"]
                           {"src/sim/store.clj" text}
                           {"src/sim/store.clj" nil "test/sim/store.clj" text})]
    (is (nil? (:error change)))
    (is (contains? (get-in change [:tip :digests]) "sim.store/put!") "the moved file is read")
    (is (= [] (get-in change [:agenda :unaccounted])))
    (is (= [] (get-in change [:tip :flags :unaccounted])))
    (is (= [] (get-in design [:flags :unaccounted])) "as the Design stage reads it")))

(deftest a-test-whose-namespace-has-one-segment-is-read-at-both-ends
  (doseq [[what code reads] [["an element's code" "guard-test" ["guard"]]
                             ["a function a claim reads" nil ["guard-test/refuses"]]]]
    (testing what
      (let [text "(ns guard-test \"Holds the board to its runs.\")\n(defn refuses \"Names a stray.\" [x] x)\n"
            {:keys [change]}
            (read-aside-change (-> store
                                   (assoc-in [:elements "guard"] (cond-> {:doc "The guard of the board."} code (assoc :code code)))
                                   (assoc-in [:claims "guard-names"] {:doc "The guard names a stray." :owner "guard" :reads reads}))
                               ["guard-test"]
                               {"test/guard_test.clj" text
                                ;; a file an element's bare name happens to spell is not one it names
                                "test/board.clj"      "(ns board)\n(defn stray [] 1)\n"}
                               {"test/guard_test.clj" (str/replace text "[x] x" "[x] [x]")})]
        (is (nil? (:error change)))
        (is (contains? (get-in change [:base :digests]) "guard-test/refuses"))
        (is (contains? (get-in change [:tip :digests]) "guard-test/refuses"))
        (is (= ["design:guard-names"] (get-in change [:agenda :claims])))
        (is (= [] (get-in change [:tip :flags :unresolved])))
        (is (not (contains? (get-in change [:tip :digests]) "board/stray")))))))
