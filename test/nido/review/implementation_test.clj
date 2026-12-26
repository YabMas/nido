(ns nido.review.implementation-test
  "Implementation review on the fabric: what a change put at stake, who each item is routed to, and
   what the lens's defects become."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.activity :as activity]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.report :as report]
            [nido.review.envision :as ev]
            [nido.review.implementation :as impl]))

(defn- claim [id status & {:as more}]
  (merge {:node id :kind :claim :status status :root-cause true
          :why (when (= :due status) [{:because :no-valid-evidence}])}
         more))

(defn- reading [digests & rows]
  {:status :read :nodes (vec rows) :digests digests
   :flags {:compound [] :unaccounted [] :unformed [] :unresolved []}})

(deftest a-claim-is-at-stake-when-the-change-moved-it-or-what-it-reads
  (let [base (reading {"c-body" "1" "c-doc" "1" "c-other" "1" "a/f" "x" "a/g" "y" "b/h" "z"
                       "a/old" "o" "a/as-was" "w" "a/altered" "t1"}
                      (claim "c-body" :due :footprint ["a/f"])
                      (claim "c-doc" :due :footprint ["b/h"])
                      (claim "c-other" :live :footprint ["b/h"]))
        tip  (-> (reading {"c-body" "1" "c-doc" "2" "c-other" "1" "c-new" "1" "a/f" "x2" "a/g" "y" "b/h" "z"
                           "c-moot" "1" "a/old" "o" "a/as-was" "w" "a/altered" "t2" "a/new-fn" "n"}
                          (claim "c-body" :due :footprint ["a/f"])
                          (claim "c-doc" :due :footprint ["b/h"])
                          (claim "c-other" :live :footprint ["b/h"])
                          (claim "c-new" :due :footprint ["a/g"])
                          (claim "c-moot" :moot :footprint ["a/f"]))
                 (assoc-in [:flags :unaccounted] ["a/new-fn" "a/old" "a/as-was" "a/altered" "c/elsewhere"]))
        base (assoc-in base [:flags :unaccounted] ["a/old"])
        ag   (impl/agenda base tip ["a" "b"] #{"a" "b" "z"})]
    (is (= ["c-body" "c-doc" "c-moot" "c-new"] (:claims ag))
        "its code moved, its own text moved, it is new — wanted by nobody yet or not; one whose
         footprint did not move is not asked")
    (is (= ["c-doc" "c-moot" "c-new"] (:redefined ag))
        "its own text moved, or it is new: what the base found of it was found of another claim")
    (is (= ["a/altered" "a/new-fn"] (:unaccounted ag))
        "a public function the change added or altered, in a namespace it touched — never one it left
         as main had it, whether main flagged it (`a/old`) or not (`a/as-was`)"))
  (testing "the base reads only the change's files: code it does not hold moved only in a namespace
            the change touched"
    (let [base (reading {"c" "1" "a/f" "x"} (claim "c" :due :footprint ["a/f"]))
          tip  (reading {"c" "1" "a/f" "x" "z/untouched" "u" "z" "zns" "a/added" "n" "canvas.k/new-el" "e"}
                        (claim "c" :due :footprint ["a/f" "z/untouched" "z"])
                        (claim "d" :due :footprint ["a/added"])
                        (claim "e" :due :footprint ["canvas.k/new-el"]))]
      (is (= ["d" "e"] (:claims (impl/agenda base tip ["a"] #{"a" "z"})))
          "c's footprint reaches code — a function and its namespace — the base never read, in a
           namespace untouched: not moved; a new function in a touched one, or a new canvas element,
           is"))))

(deftest an-instance-only-the-tip-s-files-show-is-the-change-s-only-when-its-generic-is
  ;; the agenda's readings hold the change's files alone, so whether a namespace plays a role there
  ;; can turn on a file the change added: not holding the instance says nothing of main
  (let [base (reading {"design:g" "g" "design:h" "h0" "design:k@sim.board" "k0" "design:k" "k"})
        tip  (reading {"design:g" "g" "design:h" "h1" "design:new" "n" "design:k" "k"
                       "design:g@sim.board" "1" "design:h@sim.board" "2" "design:new@sim.board" "3" "design:k@sim.board" "k1"}
                      (claim "design:g@sim.board" :due :instance-of "design:g")
                      (claim "design:h@sim.board" :due :instance-of "design:h")
                      (claim "design:new@sim.board" :due :instance-of "design:new")
                      (claim "design:k@sim.board" :due :instance-of "design:k"))
        ag   (impl/agenda base tip ["sim.board"] #{"sim.board"})]
    (is (= ["design:h@sim.board" "design:k@sim.board" "design:new@sim.board"] (:redefined ag))
        "of a generic the change reworded or brought, or itself altered; one of a generic main states
         as it is is asked of main")
    (is (some #{"design:g@sim.board"} (:claims ag)) "and is at stake all the same")))

(deftest a-claim-only-moved-is-at-stake-only-if-what-it-reads-moved
  ;; fukan's clauses on elements: a claim written into its owner's form gets another id, its name and
  ;; content the same — the base's claim, not the change's
  (let [base (reading {"canvas.claims.a/kept" "1" "canvas.claims.a/reads-moved" "2" "a/f" "x" "a/g" "y"}
                      (claim "canvas.claims.a/kept" :live :footprint ["a/f"])
                      (claim "canvas.claims.a/reads-moved" :live :footprint ["a/g"]))
        tip  (reading {"canvas.a/kept" "1" "canvas.a/reads-moved" "2" "a/f" "x" "a/g" "y2"}
                      (claim "canvas.a/kept" :live :footprint ["a/f"])
                      (claim "canvas.a/reads-moved" :live :footprint ["a/g"]))
        ag   (impl/agenda base tip ["a"] #{"a"})]
    (is (= ["canvas.a/reads-moved"] (:claims ag))
        "moved, it is at stake only as any claim is: when what it reads moved")
    (is (= [] (:redefined ag)) "and it is never the change's own")
    (is (= {"canvas.a/kept" "canvas.claims.a/kept" "canvas.a/reads-moved" "canvas.claims.a/reads-moved"} (:moved ag)))))

(deftest a-name-several-statements-hold-exempts-no-claim-from-the-stake
  (let [base (reading {"canvas.claims.a/kept" "1"} (claim "canvas.claims.a/kept" :live))
        kept (claim "canvas.a/kept" :live)
        ag   (fn [& more] (impl/agenda base (apply reading {"canvas.a/kept" "1"} kept more) ["a"] #{"a"}))]
    (is (= [] (:claims (ag))) "the one statement of its name is main's claim, moved")
    (doseq [other [kept {:node "canvas.args.c/kept" :kind :justification}]]
      (is (= [["canvas.a/kept"] {}] ((juxt :claims :moved) (ag other)))
          "two hold it, under one id or two: the change brought it, so it is at stake"))
    (is (= [] (:claims (ag {:node "canvas.args.c/arg⊗canvas.a/kept" :kind :obligation})))
        "an obligation computed about it holds no name")))

(deftest each-item-goes-to-the-one-actor-who-must-act
  (let [rows [(claim "judge-me" :due)
              (claim "raised" :due :why [{:because :rebutted :by ["rb-1"]}])
              (claim "broken" :due :why [{:because :failed} {:because :rebutted :by ["rb-2"]}])
              (claim "argued-with" :due :why [{:because :failed} {:because :rebutted :by ["rb-3"]}])
              (claim "fine" :live)
              (claim "assumed" :due :assumption true :why [{:because :unaccepted}])
              (claim "waits" :due :root-cause false
                     :why [{:because :premise-not-met :justification "j" :premises ["p"]}])]
        r    (impl/route (apply reading {} rows)
                         {:claims ["judge-me" "broken" "argued-with" "fine" "assumed" "waits"]
                          :unaccounted ["a/new-fn"]}
                         {:raised ["raised"] :gaps [{:id "gap: x" :statement "x"}]
                          :disputed {"argued-with" "the claim asks for the old order"}
                          :records [{:id "rb-2" :aim "broken" :text "drops archived runs"}]})]
    (is (= ["judge-me" "raised"] (:judge r)) "unjudged, and raised by the lens with nothing failing beside it")
    (is (= [{:id "broken" :found ["drops archived runs"]}] (:fixer r)) "found broken, with what was found")
    (is (= #{["argued-with" :disputed] ["waits" :waiting] ["a/new-fn" :unaccounted] ["gap: x" :gap]}
           (set (map (juxt :id :why) (:agent r)))))
    (is (= ["assumed"] (:person r)))
    (is (= ["fine"] (:live r)))
    (is (false? (:clear? r))))
  (testing "a change whose every at-stake claim is live is clear; an unaccepted assumption is the person's to
            answer and does not hold it back"
    (let [r (impl/route (reading {} (claim "fine" :live)
                                 (claim "assumed" :due :assumption true :why [{:because :unaccepted}]))
                        {:claims ["fine" "assumed"] :unaccounted []} {})]
      (is (true? (:clear? r))))))

(deftest a-refuted-premise-a-claim-at-stake-waits-on-is-named
  (let [waits (fn [id p] (claim id :due :root-cause false
                                :why [{:because :premise-not-met :justification "j" :premises [p]}]))
        fails (fn [id] (claim id :due :why [{:because :failed} {:because :rebutted :by ["rb"]}]))
        stuck (fn [rows claims run] (:stuck-on (impl/route (apply reading {} rows) {:claims claims :unaccounted []} run)))]
    (is (= ["p"] (stuck [(waits "c" "p") (fails "p")] ["c" "p"] {:pre ["p"]})) "main fails it too")
    (is (= ["p"] (stuck [(waits "c" "p") (fails "p")] ["c"] {})) "nobody put it at stake")
    (is (= ["p"] (stuck [(waits "c" "m") (waits "m" "p") (fails "p")] ["c"] {})) "at any depth")
    (is (= [] (stuck [(waits "c" "p") (fails "p")] ["c" "p"] {})) "the change's own failure is the fixer's")
    (is (= [] (stuck [(claim "c" :live) (fails "p")] ["c" "p"] {:pre ["p"]})) "nothing waits on it")
    (is (= [] (stuck [(waits "c" "p") (claim "p" :due :computed true :why [{:because :failed}])] ["c"] {}))
        "a rule that answers fails is no judge's to answer")
    (is (= ["p"] (stuck [(waits "c" "p") (claim "p" :due :computed true :why [{:because :failed} {:because :rebutted :by ["rb"]}])]
                        ["c" "p"] {:pre ["p"]}))
        "a computed claim its rule holds, refuted by a judge or a finding, is asked again too")
    (testing "one with a finding open against it is named, whatever it waits on itself"
      (let [doubted (fn [& why] (claim "p" :due :why (into [{:because :rebutted :by ["rb"]}] why)))
            unmet   {:because :premise-not-met :justification "j" :premises ["q"]}]
        (is (= ["p"] (stuck [(waits "c" "p") (doubted)] ["c"] {})))
        (is (= ["p" "q"] (stuck [(waits "c" "p") (doubted unmet) (fails "q")] ["c"] {})))
        (is (= ["p"] (stuck [(waits "c" "p") (doubted unmet) (claim "q" :due)] ["c" "p"] {:pre ["p"]})))
        (is (= [] (stuck [(waits "c" "p") (assoc (doubted) :assumption true)] ["c"] {}))
            "an assumption is the person's")))))

(deftest a-claim-standing-on-a-judgement-given-without-the-judge-s-rule-is-the-judge-s-again
  (let [rb  {:id "rb-1" :aim "c" :against :truth :by "reviewer" :at (java.util.Date. 100) :text "drops archived runs"}
        old (fn [v] {:id "ev-1" :subject "c" :aspect :truth :verdict v :by "judge" :at (java.util.Date. 200)
                     :trace [["c" "1"] ["a/f" "x"]]})]
    (doseq [[status v why] [[:live :holds nil] [:due :fails [{:because :failed} {:because :rebutted :by ["rb-9"]}]]]]
      (testing (str "an old " v ", given with a finding open, is neither " (if (= :holds v) "live" "the fixer's"))
        (let [tip (nido.review.envision/with-unruled
                    (reading {"c" "1" "a/f" "x"} (claim "c" status :footprint ["a/f"] :why why))
                    [rb (old v)])
              r   (impl/route tip {:claims ["c"] :unaccounted []} {})]
          (is (= ["c"] (:judge r)))
          (is (empty? (:fixer r)))
          (is (empty? (:live r)))
          (is (false? (:clear? r))))))
    (testing "one given with nothing open against it stands, whatever the rule now says"
      (let [tip (nido.review.envision/with-unruled
                  (reading {"c" "1" "a/f" "x"} (claim "c" :live :footprint ["a/f"])) [(old :holds)])
            r   (impl/route tip {:claims ["c"] :unaccounted []} {})]
        (is (empty? (:judge r)))
        (is (true? (:clear? r)))))))

(deftest a-tip-the-fabric-could-not-read-is-the-readings-error-never-a-clear-change
  ;; the agenda's readings answered; the last, over the whole code, did not
  (let [wt (str (babashka.fs/create-temp-dir {:prefix "nido-impl-read"}))]
    (try
      (babashka.fs/create-dirs (babashka.fs/path wt "src" "a"))
      (spit (str (babashka.fs/path wt "src" "a" "b.clj")) "(ns a.b)\n")
      (with-redefs [impl/change (constantly {:base "base" :files ["src/a/b.clj"]})
                    nido.review.envision/home (constantly :canvas)
                    nido.design.check/reading-src (fn [_ _] ["src/a/b.clj"])
                    nido.design.check/spec-dirs (constantly ["canvas"])
                    nido.platform.jj/materialize-files! (fn [& _] (str (babashka.fs/create-temp-dir)))
                    nido.coordinator.record.fabric/project-ledger-files (constantly [])
                    nido.coordinator.record.fabric/write-project-facts! (fn [& _] "/dev/null")
                    nido.design.check/liveness
                    (fn [_ dir {:keys [src]}]
                      (if (= ["src"] src)
                        {:status :undecidable :error "the liveness reading did not finish within 300s"}
                        {:status :read :nodes [{:node "c" :kind :claim :status :due :footprint ["a.b"]}]
                         :digests {"c" (str dir)} :flags {}}))]
        (let [r (impl/read-change! {:project "p" :worktree wt})]
          (is (= "the liveness reading did not finish within 300s" (:error r))
              "never a tip with no nodes, which would route nothing and read as clear")))
      (finally (babashka.fs/delete-tree wt)))))

;; [a-slice-is-judged-on-its-batch]
(deftest a-batch-instance-is-read-over-the-whole-tip-though-the-change-puts-nothing-at-stake
  ;; the change moves only a README: its files' reading states the generic and omits the code its
  ;; instance is about, which only the whole tip holds
  (let [wt     (str (fs/create-temp-dir {:prefix "nido-impl-batch"}))
        wanted (atom nil)]
    (try
      (with-redefs [impl/change (constantly {:base "base" :files ["README.md"]})
                    nido.review.envision/home (constantly :canvas)
                    nido.review.envision/tip-src (constantly ["src"])
                    nido.design.check/reading-src (fn [_ _] [])
                    nido.design.check/spec-dirs (constantly ["canvas"])
                    nido.platform.jj/materialize-files! (fn [& _] (str (fs/create-temp-dir)))
                    nido.coordinator.record.fabric/project-ledger-files (constantly [])
                    nido.coordinator.record.fabric/read-project-records (constantly [])
                    nido.coordinator.record.fabric/write-project-facts!
                    (fn [_ label nodes]
                      (when (str/ends-with? label ".tip.change") (reset! wanted (map #(get-in % [:slots :lower]) nodes)))
                      "/dev/null")
                    nido.design.check/liveness
                    (fn [_ _ {:keys [src]}]
                      (assoc (if (= ["src"] src) (reading {} (claim "g@a" :due)) (reading {}))
                             :status :read :generics [{:generic "g" :holder "d"}]))]
        (let [must ["g@a" "g@fixed"]
              {:keys [tip agenda error]} (impl/read-change! {:project "p" :worktree wt :must-hold must})
              r    (impl/route tip agenda {:must-hold must :records []})]
          (is (nil? error))
          (is (= [] (:claims agenda)) "the change itself puts nothing at stake")
          (is (= #{"g@a" "g@fixed"} (set @wanted)) "the batch is wanted of the tip")
          (is (= ["g@a"] (:judge r)) "an instance whose player still matches is judged")
          (is (= ["g@fixed"] (:left-role r)) "only one the whole tip does not produce left its role")
          (is (false? (:clear? r)))))
      (finally (fs/delete-tree wt)))))

(deftest a-claim-wanted-of-the-change-is-never-excused-by-the-base
  (let [rows [(claim "site" :due :why [{:because :failed} {:because :rebutted :by ["rb"]}])
              (claim "old" :due :why [{:because :failed} {:because :rebutted :by ["rb2"]}])]
        r    (impl/route (apply reading {} rows) {:claims ["old"] :unaccounted []}
                         {:pre ["site" "old"] :must-hold ["site"] :records [{:id "rb" :aim "site" :text "unmigrated"}]})]
    (is (= ["old"] (:pre-existing r)) "a claim that failed on main already is main's")
    (is (= [{:id "site" :found ["unmigrated"]}] (:fixer r))
        "but one the change is wanted to make hold must hold at its tip, whatever the base says")
    (is (some #{"site"} (:at-stake r)) "and is on the agenda whether or not the change moved it")
    (is (false? (:clear? r)))))

(deftest a-wanted-claim-the-reading-no-longer-produces-is-stale-never-dropped
  ;; [a-stale-instance-is-reported]
  (let [r (impl/route (reading {} (claim "g@a" :live)) {:claims [] :unaccounted []}
                      {:must-hold ["g@a" "g@gone"] :records []})]
    (is (= [{:id "g@gone" :why :stale}] (filter #(= :stale (:why %)) (:agent r)))
        "an instance its element no longer produces goes to the agent, named")
    (is (false? (:clear? r)) "and the change is not clear while it is")))

(deftest a-batch-instance-that-left-its-role-is-discharged-not-owed
  ;; [a-stale-instance-is-reported]
  (let [tip (assoc (reading {} (claim "g@a" :live)) :generics [{:generic "g" :holder "d"}])
        r   (impl/route tip {:claims [] :unaccounted []}
                        {:must-hold ["g@a" "g@fixed" "h@gone" "g-graduated"] :records []})]
    (is (= ["g@fixed"] (:left-role r))
        "an instance gone from a generic the tip still states left its role: the slice fixed it")
    (is (= #{"h@gone" "g-graduated"} (set (map :id (filter #(= :stale (:why %)) (:agent r)))))
        "one whose generic is gone, and a claim that is no instance, stay stale")
    (is (false? (:clear? r))))
  (let [tip (assoc (reading {} (claim "g@a" :live)) :generics [{:generic "g" :holder "d"}])
        r   (impl/route tip {:claims [] :unaccounted []} {:must-hold ["g@a" "g@fixed"] :records []})]
    (is (empty? (:agent r)))
    (is (true? (:clear? r)) "a slice whose every other instance holds is clear")))

(deftest a-claim-the-lens-found-broken-that-the-reading-does-not-hold-is-stale-never-dropped
  (let [r (impl/route (reading {} (claim "g@a" :live)) {:claims [] :unaccounted []}
                      {:raised ["g@a" "g@gone"] :records []})]
    (is (= [{:id "g@gone" :why :stale}] (:agent r)))
    (is (false? (:clear? r)))))

(deftest a-defect-names-a-broken-claim-or-a-missing-one-or-is-out-of-scope
  (let [tip (reading {} (claim "board-lists" :live))
        lf  (impl/lens-findings tip [{:where "src/a.clj:3" :why "skips archived runs" :breaks "board-lists" :missing nil}
                                     {:where "src/a.clj:9" :why "sorts by name" :breaks nil
                                      :missing {:statement "The board sorts runs by age." :owner "board" :reads ["board"]}}
                                     {:where "src/a.clj:1" :why "ugly name" :breaks nil :missing nil}
                                     {:where "src/a.clj:2" :why "?" :breaks "no-such-claim" :missing nil}]
                                (java.util.Date. 5) "t0")]
    (is (= [{:aim "board-lists" :against :truth :by "reviewer" :text "src/a.clj:3: skips archived runs"}]
           (map #(select-keys % [:aim :against :by :text]) (:records lf)))
        "a broken claim is a finding raised against it in the fabric")
    (is (= ["board-lists"] (:raised lf)))
    (is (= ["The board sorts runs by age."] (map :statement (:gaps lf))) "a missing claim is a gap")
    (is (= 2 (:dropped lf)) "neither, or a claim the design does not hold: out of scope, counted")))

(deftest a-source-file-names-its-namespace
  (is (= "nido.review.implementation" (impl/path-ns "src/nido/review/implementation.clj")))
  (is (= "sim.board-view" (impl/path-ns "src/sim/board_view.cljc")))
  (is (nil? (impl/path-ns "canvas/claims.clj"))))

(deftest a-source-file-names-its-namespace-under-the-projects-own-paths
  (let [wt (str (fs/create-temp-dir {:prefix "nido-impl-roots-"}))]
    (try
      (spit (str (fs/path wt "deps.edn")) (pr-str {:paths ["backend" "resources"]}))
      (fs/create-dirs (fs/path wt "backend"))
      (spit (str (fs/path wt "backend" "foo.clj")) "(ns foo)")
      (let [roots (ev/source-roots wt)]
        (is (= "foo" (impl/path-ns roots "backend/foo.clj"))
            "a file under a root deps.edn declares names its namespace from that root")
        (is (= "foo" (impl/file-ns roots "backend/foo.clj")))
        (is (nil? (impl/path-ns roots "src/foo.clj")) "a root the project does not declare is none")
        (is (= ["backend"] (ev/tip-src wt)) "a declared root holding no Clojure source is not read"))
      (finally (fs/delete-tree wt)))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(deftest a-change-leaves-main-where-origin-holds-it-when-the-local-bookmark-lags
  (let [tmp    (str (fs/create-temp-dir {:prefix "nido-impl-base-"}))
        origin (str (fs/path tmp "origin.git"))
        wt     (str (fs/path tmp "wt"))
        commit (fn [file msg]
                 (spit (str (fs/path wt file)) msg)
                 (sh! wt "jj" "commit" "-m" msg)
                 (sh! wt "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id"))]
    (try
      (sh! tmp "git" "init" "--bare" "-q" origin)
      (fs/create-dirs wt)
      (sh! wt "jj" "git" "init")
      (sh! wt "jj" "git" "remote" "add" "origin" origin)
      (let [a (commit "a.txt" "a")]
        (sh! wt "jj" "bookmark" "set" "main" "-r" a)
        (sh! wt "jj" "bookmark" "track" "main" "--remote=origin")
        (sh! wt "jj" "git" "push" "-b" "main")
        (let [b (commit "b.txt" "landed")]
          (sh! wt "jj" "bookmark" "set" "main" "-r" b)
          (sh! wt "jj" "git" "push" "-b" "main")
          (sh! wt "jj" "bookmark" "set" "main" "-r" a "--allow-backwards")
          (spit (str (fs/path wt "c.txt")) "the change")
          (let [{:keys [base files]} (impl/change wt)]
            (is (= b base) "the base is origin's main the change sits on, not the lagging local one")
            (is (= ["c.txt"] files) "work origin already landed is not the change's own"))))
      (finally (fs/delete-tree tmp)))))

(defn- repo!
  "A jj repository at a new directory `wt` under `home`, whose main is its one commit."
  [home]
  (let [wt (str (fs/create-dirs (fs/path home "wt")))]
    (sh! wt "jj" "git" "init")
    (sh! wt "jj" "commit" "-m" "base")
    (sh! wt "jj" "bookmark" "set" "main" "-r" "@-")
    (spit (str (fs/path wt "a.txt")) "a\n")
    wt))

(deftest a-gap-the-lens-found-stands-when-a-later-reading-fails
  ;; round 1 reads, the lens finds a missing claim and the judge writes evidence; round 2's reading
  ;; fails — the outcome the landing reads must still name the gap
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-gap"}))
        wt    (repo! home)
        reads (atom 0)
        tip   (reading {"c" "1"} (claim "c" :due :footprint []))]
    (try
      (with-redefs [nido.coordinator.record.fabric/project-fabric-dir (constantly (str (fs/path home "fabric")))
                    nido.coordinator.record.fabric/read-project-records (constantly [])
                    nido.coordinator.record.fabric/write-project-records! (fn [_ _ rs] rs)
                    impl/read-change! (fn [_]
                                        (if (= 1 (swap! reads inc))
                                          {:tip tip :change (impl/change wt) :agenda {:claims ["c"] :unaccounted []}}
                                          {:tip {:status :undecidable} :change (impl/change wt)
                                           :error "the reading did not finish"}))
                    impl/lens-findings (fn [& _] {:records [{:id "x"}] :raised []
                                                  :gaps [{:id "gap: x" :statement "x"}] :dropped 0})
                    nido.review.envision/records (fn [& _] [{:id "e" :subject "c"}])]
        (let [r (impl/review! {:project "p" :worktree wt :max-rounds 4
                               :judge (fn [& _] [{:id "c" :verdict :holds}])
                               :lens (fn [& _] [])
                               :fix (fn [& _] nil)})
              o (impl/outcome-of "p" wt (impl/change wt))]
          (is (= :undecidable (:status r)))
          (is (= :answered (:lens o)))
          (is (= ["x"] (map :statement (:gaps o))) "the gap the earlier round found still stands")))
      (finally (fs/delete-tree home)))))

(deftest a-loop-no-claim-names-is-ended-as-abandoned
  (let [ended (atom [])]
    (with-redefs [records/all-loops     (constantly {"loop:p/a" {:loop {:id "a"}}
                                                     "loop:p/b" {:loop {:id "b"}}
                                                     "loop:p/c" {:loop {:id "c"} :closed? true}})
                  activity/live-run-ids (constantly #{"b"})
                  records/end-loop!     (fn [k status & _] (swap! ended conj [k status]))]
      (is (= ["a"] (impl/end-dead-loops!)))
      (is (= [["loop:p/a" :abandoned]] @ended)
          "only the unended stream no claim names: a live review's is left, an ended one too"))
    (testing "nothing is ended while the core cannot say which claims hold"
      (reset! ended [])
      (with-redefs [records/all-loops     (constantly {"loop:p/a" {:loop {:id "a"}}})
                    activity/live-run-ids #(throw (ex-info "unreachable" {}))
                    records/end-loop!     (fn [k status & _] (swap! ended conj [k status]))]
        (with-out-str (is (= [] (impl/end-dead-loops!))))
        (is (= [] @ended))))))

(deftest a-forks-inherited-delta-is-on-the-tip-it-reviews
  ;; a forked workstream's design lays its own delta over its parent's unlanded one: the tip is read
  ;; over both, or an inherited claim whose code the change moves falls off the agenda
  (let [wt       (str (babashka.fs/create-temp-dir {:prefix "nido-impl-fork"}))
        laid     (atom [])
        composed {:claims {"inherited" {:doc "the parent's" :owner "x" :reads ["x"]}}}]
    (try
      (with-redefs [impl/change (constantly {:base "base" :files []})
                    nido.review.envision/home (constantly :facts)
                    nido.coordinator.record.fabric/read-design (constantly {:elements {} :claims {}})
                    nido.review.envision/design-delta (fn [p ws d] (swap! laid conj [:composed p ws (:seq d)]) composed)
                    nido.coordinator.record.fabric/overlay (fn [held delta] (swap! laid conj [:overlay delta]) held)
                    nido.design.check/reading-src (fn [_ _] [])
                    nido.design.check/spec-dirs (constantly ["canvas"])
                    nido.platform.jj/materialize-files! (fn [& _] (str (babashka.fs/create-temp-dir)))
                    nido.coordinator.record.fabric/project-ledger-files (constantly [])
                    nido.coordinator.record.fabric/touch-ledger! (fn [& _] "/dev/null")
                    nido.coordinator.record.fabric/write-project-facts! (fn [& _] "/dev/null")
                    nido.design.check/liveness (fn [& _] {:status :undecidable :error "stop here"})]
        (impl/read-change! {:project "p" :ws-id "ws-child" :worktree wt
                            :design {:seq 4 :design {:claims {"own" {:doc "the child's"}}}}})
        (is (= [[:composed "p" "ws-child" 4] [:overlay composed]] (take 2 @laid))
            "the delta laid over the held design is the composed one, the fork's inheritance first"))
      (finally (babashka.fs/delete-tree wt)))))

(deftest a-tip-routed-was-always-read-over-the-ledger
  ;; the readings the agenda is taken from read digests alone and no ledger; what is routed is a
  ;; reading of its own, over the ledger, whether or not the change put anything at stake
  (doseq [[what base-digest at-stake] [["a claim at stake" "before" ["c"]] ["nothing at stake" "now" []]]]
    (testing what
      (let [wt    (str (fs/create-temp-dir {:prefix "nido-impl-ledger"}))
            asked (atom [])]
        (try
          (fs/create-dirs (fs/path wt "src" "a"))
          (spit (str (fs/path wt "src" "a" "b.clj")) "(ns a.b)\n")
          (with-redefs [impl/change (constantly {:base "base" :files ["src/a/b.clj"]})
                        nido.review.envision/home (constantly :canvas)
                        nido.review.envision/read-base! (fn [& _] (assoc (reading {"c" base-digest} (claim "c" :due)) :status :read))
                        nido.design.check/reading-src (fn [_ _] ["src/a/b.clj"])
                        nido.coordinator.record.fabric/project-ledger-files (constantly ["/ledger/p.edn"])
                        nido.coordinator.record.fabric/read-project-records (constantly [])
                        nido.coordinator.record.fabric/write-project-facts! (fn [& _] "/dev/null")
                        nido.design.check/liveness
                        (fn [_ _ {:keys [ledger]}]
                          (swap! asked conj (vec ledger))
                          (let [judged? (some #{"/ledger/p.edn"} ledger)]
                            (assoc (reading {"c" "now"} (claim "c" (if judged? :live :due))) :status :read)))]
            (let [{:keys [tip agenda]} (impl/read-change! {:project "p" :worktree wt})]
              (is (= at-stake (:claims agenda)))
              (is (= [:live] (map :status (:nodes tip))) "what it says of the claim is what the ledger says")
              (is (= [false true] (map #(boolean (some #{"/ledger/p.edn"} %)) @asked))
                  "one reading of the digests without it, then the tip's with it")))
          (finally (fs/delete-tree wt)))))))

(deftest only-findings-hold-a-claim-back-when-its-own-judgement-stands
  (let [objected (fn [id & why] (claim id :due :passed true :why (into [{:because :rebutted :by ["f1"]}] why)))
        held     (fn [agenda & rows] (let [r (apply reading {} rows)]
                                       (impl/held-by-findings r (impl/route r (merge {:claims (mapv :node rows)} agenda) {}))))]
    (is (= ["a" "b"] (held {} (objected "a") (objected "b") (claim "c" :live))))
    (is (empty? (held {} (claim "c" :live))) "nothing is held back")
    (is (empty? (held {} (dissoc (objected "a") :passed)))
        "nothing valid says it holds: the fabric names the finding alone, whether or not it was ever judged")
    (is (empty? (held {} (objected "a" {:because :failed}))) "a judgement says it fails")
    (is (empty? (held {} (assoc (objected "a") :unruled true))) "it was judged without the judge's rule")
    (is (empty? (held {} (objected "a") (claim "d" :due))) "another claim is unjudged")
    (is (= ["a"] (held {} (objected "a") (claim "p" :due :assumption true :why [{:because :unaccepted}])))
        "an assumption the person has not accepted holds nothing back")
    (is (empty? (held {} (objected "a") (claim "p" :due :assumption true
                                               :why [{:because :unaccepted} {:because :rebutted :by ["f2"]}])))
        "one a finding stands against does")
    (is (empty? (held {:unaccounted ["x/f"]} (objected "a"))) "something is owed to the design")))

(deftest a-claim-never-judged-on-this-tree-is-not-held-back-by-its-finding-alone
  ;; fukan reads a claim a finding stands against as due for the finding alone, and says nothing of
  ;; its evidence: never judged, and judged on other code, read the same as passed.
  (let [at      (fn [ms m] (assoc m :at (java.util.Date. (long ms))))
        finding (at 200 {:id "f1" :aim "c" :against :truth :by "judge" :text "it does not"})
        judged  (fn [ms id verdict digest]
                  (at ms {:id id :subject "c" :aspect :truth :verdict verdict :by "judge"
                          :trace [["c" "1"] ["a/f" digest]]}))
        held    (fn [& records]
                  (let [wt (str (fs/create-temp-dir {:prefix "nido-impl-passed"}))]
                    (try
                      (fs/create-dirs (fs/path wt "src" "a"))
                      (spit (str (fs/path wt "src" "a" "b.clj")) "(ns a.b)\n")
                      (with-redefs [impl/change (constantly {:base "base" :files ["src/a/b.clj"]})
                                    nido.review.envision/home (constantly :canvas)
                                    nido.review.envision/read-base! (fn [& _] (assoc (reading {"c" "0" "a/f" "x"} (claim "c" :due)) :status :read))
                                    nido.design.check/reading-src (fn [_ _] ["src/a/b.clj"])
                                    nido.coordinator.record.fabric/project-ledger-files (constantly ["/ledger/p.edn"])
                                    nido.coordinator.record.fabric/read-project-records (constantly (vec records))
                                    nido.coordinator.record.fabric/write-project-facts! (fn [& _] "/dev/null")
                                    nido.design.check/liveness
                                    (fn [& _] (reading {"c" "1" "a/f" "x" "f1" "9"}
                                                       (claim "c" :due :why [{:because :rebutted :by ["f1"]}])))]
                        (let [{:keys [tip agenda]} (impl/read-change! {:project "p" :worktree wt})]
                          (is (= ["c"] (:judge (impl/route tip agenda {}))) "the judge's, however it reads")
                          (impl/held-by-findings tip (impl/route tip agenda {}))))
                      (finally (fs/delete-tree wt)))))]
    (is (= ["c"] (held (judged 100 "ev-1" :holds "x") finding)) "it passed on this tree")
    (is (= [] (held finding)) "never judged")
    (is (= [] (held (judged 100 "ev-1" :holds "old") finding)) "judged on code that has moved since")
    (is (= [] (held (judged 100 "ev-1" :holds "x") (judged 150 "ev-2" :fails "x") finding))
        "the newest judgement of it here says it fails")))

(deftest a-claim-asked-again-is-recorded-as-evidence-and-never-as-a-new-finding
  (let [written (atom [])
        tip     (reading {"a" "1" "b" "2" "c" "3" "f1" "9" "f2" "8" ev/rule-id "r"}
                         (claim "a" :due :footprint [] :why [{:because :rebutted :by ["f1"]}])
                         (claim "b" :due :footprint [] :why [{:because :rebutted :by ["f2"]}])
                         (claim "c" :due :footprint [] :why [{:because :rebutted :by ["f2"]}]))
        asked   (atom [])
        {ids :recorded :keys [unanswered]}
                (with-redefs [nido.coordinator.record.fabric/write-project-records!
                              (fn [project run rs] (swap! written conj [project run (vec rs)]) rs)]
                  (impl/judge-again! {:project "p" :run "land-check-1" :token "tk"
                                      :judge (fn [_ _ routed] (swap! asked into (:judge-truth routed))
                                               [{:id "a" :aspect "truth" :verdict "holds" :reason "x"}
                                                {:id "b" :aspect "truth" :verdict "fails" :reason "y"}])}
                                     tip ["a" "b" "c"]))
        [[project run records]] @written]
    (is (= #{"a" "b" "c"} (set @asked)))
    (is (= ["p" "land-check-1"] [project run]))
    (is (= #{["a" :holds] ["f1" :fails] ["b" :fails]} (set (map (juxt :subject :verdict) records)))
        "one that holds dismisses the finding it was shown; one that fails is evidence alone")
    (is (not-any? :aim records))
    (is (every? (comp seq :trace) records) "each traced at what it read")
    (let [read-by (into {} (map (juxt :subject (comp set :trace))) records)]
      (is (every? (read-by "f1") (read-by "a"))
          "the dismissal rests on all its claim's verdict read, so it dismisses nothing where that reads otherwise"))
    (is (= (map :id records) ids))
    (is (= ["c"] unanswered) "the claim it said nothing about is named")
    (is (every? #(str/starts-with? % "impl-tk-") ids))))

(deftest a-claim-judged-at-the-base-dismisses-there-the-findings-it-was-shown
  (let [written (atom [])
        home    (str (fs/create-temp-dir {:prefix "nido-impl-base-home"}))
        at-base (reading {"a" "1" "b" "2" "x/f" "old" "f1" "9" "f2" "8" ev/rule-id "r"}
                         (claim "a" :due :footprint ["x/f"] :why [{:because :rebutted :by ["f1"]}])
                         (claim "b" :due :footprint ["x/f"] :why [{:because :rebutted :by ["f2"]}]))]
    (try
      (let [r (with-redefs [nido.coordinator.record.state/nido-root (constantly home)
                            nido.platform.project/get-project (constantly {})
                            impl/with-base-tree! (fn [_ wt _ f] (f wt))
                            impl/write-facts! (constantly {})
                            impl/change-facts (constantly {})
                            nido.design.check/liveness (constantly at-base)
                            nido.coordinator.record.fabric/write-project-records!
                            (fn [_ _ rs] (swap! written into rs) rs)]
                (impl/base-verdicts! {:project "p" :worktree home :change {:base "main"} :run "r" :token "tk"}
                                     ["a" "b"]
                                     (fn [_ _ _] [{:id "a" :aspect "truth" :verdict "holds" :reason "x"}
                                                  {:id "b" :aspect "truth" :verdict "fails" :reason "y"}])))
            by-subject (into {} (map (juxt :subject identity)) @written)]
        (is (= #{["a" :holds] ["f1" :fails] ["b" :fails]} (set (map (juxt :subject :verdict) @written)))
            "one that holds dismisses the finding it was shown; one that fails is evidence alone")
        (is (not-any? :aim @written))
        (is (= #{["f1" "9"] ["a" "1"] ["x/f" "old"] [ev/rule-id "r"]} (set (:trace (by-subject "f1"))))
            "the dismissal stands only where the code reads as it did at the base")
        (is (= (map :id @written) (:recorded r)) "every record is named as this check's own")
        (is (= [#{"a"} #{"b"} #{}] [(:regress r) (set (keys (:pre r))) (:unknown r)])))
      (finally (fs/delete-tree home)))))

(deftest the-fixer-is-told-to-run-tests-the-way-its-project-declares
  (let [tip (reading {} (claim "c" :due))
        ask #(impl/fix-prompt tip [{:id "c" :found ["broken"]}] ["src/a.clj"] %)]
    (let [p (ask "nido")]
      (is (str/includes? p "`bb nido:test :namespaces '[ns …]'`") "a targeted run in nido")
      (is (str/includes? p "`bb nido:test` for the whole suite"))
      (is (str/includes? p "Never run a test through `bb -e`")
          "and never a bb -e runner, which writes into the live core")
      (is (str/includes? p "writes its fixtures into the person's core") "saying why"))
    (with-redefs [nido.platform.project/test-command (constantly ["make" "test"])]
      (let [p (ask "brian")]
        (is (str/includes? p "`make test`") "another project's tests run with what it declares")
        (is (not (str/includes? p "bb nido:test")) "and are told nothing of nido's own")))
    (with-redefs [nido.platform.project/test-command (constantly nil)]
      (is (str/includes? (ask "brian") "the way its own instructions name")
          "a project that declares none is pointed at its own instructions"))))

(defn- review-past-the-wall-clock
  "Run `review!` over the worktree `wt` (its fabric under `home`) on the one tip `tip`, every round,
   with a wall clock that has run out by the second round — the first round's judge and lens each
   take longer than all of it — and the judge, lens and base stubbed. `[review outcome]`, the
   outcome the landing reads."
  [home wt tip {:keys [based lens]}]
  (with-redefs [nido.coordinator.record.fabric/project-fabric-dir (constantly (str (fs/path home "fabric")))
                nido.coordinator.record.fabric/read-project-records (constantly [])
                nido.coordinator.record.fabric/write-project-records! (fn [_ _ rs] rs)
                impl/read-change! (constantly {:tip tip :change (impl/change wt)
                                               :agenda {:claims ["c"] :unaccounted []}})
                nido.review.envision/records (fn [& _] [{:id "e" :subject "c"}])]
    [(impl/review! {:project "p" :worktree wt :max-rounds 4 :wall-clock-ms 1
                    :judge (fn [& _] (Thread/sleep 20) [{:id "c" :verdict :holds}])
                    :lens (fn [& a] (Thread/sleep 20) (if lens (apply lens a) []))
                    :base (or based (fn [& _] {:pre {} :regress #{} :unknown #{}}))
                    :fix (fn [& _] (throw (ex-info "no fixer past the wall clock" {})))})
     (impl/outcome-of "p" wt (impl/change wt))]))

(deftest a-review-past-its-wall-clock-ends-timed-out-naming-why
  ;; round 1 judges and moves the fabric; by round 2 the wall clock has run out
  (let [home (str (fs/create-temp-dir {:prefix "nido-impl-clock"}))
        wt   (repo! home)]
    (try
      (let [[r o] (review-past-the-wall-clock home wt (reading {"c" "1"} (claim "c" :due :footprint [])) {})]
        (is (= :timed-out (:status r)) "a review that ran out of time is not owed by anyone")
        (is (= 2 (:rounds r)) "it ends at the first reading past the deadline")
        (is (= "the review's wall clock ran out" (:error r)) "and says why")
        (is (= :timed-out (:status o)) "the landing reads the same outcome"))
      (finally (fs/delete-tree home)))))

(deftest a-review-past-its-wall-clock-with-claims-the-base-never-classified-ends-stalled-naming-them
  ;; round 1: the base cannot say whether "c" held, so nobody repairs it; the lens's finding moves
  ;; the fabric. Round 2 is past the wall clock with "c" still unclassified.
  (let [home (str (fs/create-temp-dir {:prefix "nido-impl-clock"}))
        wt   (repo! home)]
    (try
      (let [tip   (reading {"c" "1"} (claim "c" :due :footprint [] :why [{:because :failed}]))
            [r o] (review-past-the-wall-clock
                   home wt tip
                   {:based (fn [& _] {:pre {} :regress #{} :unknown #{"c"}})
                    :lens  (fn [& _] [{:where "src/a.clj:1" :why "breaks c" :breaks "c" :missing nil}])})]
        (is (= :stalled (:status r)) "a claim nobody could classify is nobody's to owe")
        (is (= 2 (:rounds r)))
        (is (str/includes? (:error r) "the base could not say whether 1 claim(s) held") "it names why")
        (is (str/includes? (:error r) ": c") "and the claim")
        (is (str/includes? (:error r) "the review's wall clock ran out") "and that the clock ran out")
        (is (not-any? #(= "c" (:id %)) (:fixer r)) "never handing the claim to the fixer")
        (is (false? (:clear? r)))
        (is (= :stalled (:status o)) "the landing reads the same outcome"))
      (finally (fs/delete-tree home)))))

(deftest a-refuted-premise-is-asked-of-the-judge-once-a-run
  ;; "c" waits on "p", which main fails too: before, no judge was asked and "c" was owed for ever
  (doseq [verdict [:holds :fails]]
    (testing (name verdict)
      (let [home    (str (fs/create-temp-dir {:prefix "nido-impl-stuck"}))
            wt      (repo! home)
            asked   (atom [])
            holds?  (atom false)
            failing (claim "p" :due :footprint [] :why [{:because :failed} {:because :rebutted :by ["rb"]}])
            tip     #(if @holds?
                       (reading {"c" "1" "p" "1" ev/rule-id "r"} (claim "c" :live :footprint []) (claim "p" :live :footprint []))
                       (reading {"c" "1" "p" "1" ev/rule-id "r"} failing
                                (claim "c" :due :root-cause false :footprint []
                                       :why [{:because :premise-not-met :justification "j" :premises ["p"]}])))]
        (try
          (with-redefs [nido.coordinator.record.fabric/project-fabric-dir (constantly (str (fs/path home "fabric")))
                        nido.coordinator.record.fabric/read-project-records (constantly [])
                        nido.coordinator.record.fabric/write-project-records! (fn [_ _ rs] rs)
                        impl/read-change! (fn [& _] {:tip (tip) :change (impl/change wt)
                                                     :agenda {:claims ["c" "p"] :unaccounted []}})]
            (let [r (impl/review! {:project "p" :worktree wt :max-rounds 4 :budget "1m"
                                   :judge (fn [_ _ routed & _]
                                            (swap! asked into (:judge-truth routed))
                                            (when (= :holds verdict) (reset! holds? true))
                                            (for [id (:judge-truth routed)] {:id id :aspect "truth" :verdict (name verdict) :reason "r"}))
                                   :lens (fn [& _] [])
                                   :base (fn [_ ids _] {:pre (zipmap ids (repeat "main")) :regress #{} :unknown #{}})
                                   :fix (fn [& _] (throw (ex-info "main's failure is not the fixer's" {})))})]
              (is (= ["p"] @asked) "once, whatever the answer")
              (if (= :holds verdict)
                (do (is (= :converged (:status r)))
                    (is (empty? (:pre-existing r)) "and it is no longer called main's failure"))
                (do (is (= :agent (:status r)))
                    (is (= [["c" :waiting]] (map (juxt :id :why) (:agent r))))
                    (is (= ["p"] (keys (:pre-existing r))))))))
          (finally (fs/delete-tree home)))))))

(defn- review-with-a-doubted-premise
  "Run `review!` where \"c\", at stake, waits on \"p\", which is not and has a finding open against
   it. The judge says nothing the first `silences` times it is asked, then that \"p\" fails, which
   the next reading holds. `[review the-claims-asked-in-order]`."
  [silences]
  (let [home  (str (fs/create-temp-dir {:prefix "nido-impl-doubted"}))
        wt    (repo! home)
        asked (atom [])
        fails (atom false)
        tip   #(reading {"c" "1" "p" "1" ev/rule-id "r"}
                        (claim "p" :due :footprint []
                               :why (cond->> [{:because :rebutted :by ["rb"]}] @fails (cons {:because :failed})))
                        (claim "c" :due :root-cause false :footprint []
                               :why [{:because :premise-not-met :justification "j" :premises ["p"]}]))]
    (try
      (with-redefs [nido.coordinator.record.fabric/project-fabric-dir (constantly (str (fs/path home "fabric")))
                    nido.coordinator.record.fabric/read-project-records (constantly [])
                    nido.coordinator.record.fabric/write-project-records! (fn [_ _ rs] rs)
                    impl/read-change! (fn [& _] {:tip (tip) :change (impl/change wt)
                                                 :agenda {:claims ["c"] :unaccounted []}})]
        [(impl/review! {:project "p" :worktree wt :max-rounds 4 :budget "1m"
                        :judge (fn [_ _ routed & _]
                                 (swap! asked into (:judge-truth routed))
                                 (when (> (count @asked) silences)
                                   (reset! fails true)
                                   (for [id (:judge-truth routed)]
                                     {:id id :aspect "truth" :verdict "fails" :reason "r"})))
                        :lens (fn [& _] [])
                        :base (fn [_ ids _] {:pre {} :regress (set ids) :unknown #{}})
                        :fix (fn [& _] (throw (ex-info "a premise not at stake is not the fixer's" {})))})
         @asked])
      (finally (fs/delete-tree home)))))

(deftest a-doubted-premise-is-asked-until-the-judge-answers-and-then-no-more
  (let [[r asked] (review-with-a-doubted-premise 0)]
    (is (= ["p"] asked) "refuted now, it is not asked a second time")
    (is (= [["c" :waiting]] (map (juxt :id :why) (:agent r)))))
  (let [[r asked] (review-with-a-doubted-premise 2)]
    (is (= ["p" "p" "p"] asked) "a silent judge is asked again though nothing else moved")
    (is (= :agent (:status r))))
  (let [[r asked] (review-with-a-doubted-premise 99)]
    (is (= ["p" "p" "p" "p"] asked) "as long as rounds are left")
    (is (= :stalled (:status r)))
    (is (str/includes? (:error r) "the judge answered none"))))

(deftest a-claim-the-change-states-refuted-before-its-code-existed-is-judged-again
  ;; At design time the claim's footprint held only the element; once built it reads the code
  ;; realizing it. A failing verdict traced at no code says nothing of that code.
  (let [failed  {:because :failed}
        digests {"colours" "c1" "design:board" "e1" "sim.board/render" "r1"}
        rd      (assoc (reading digests
                                (claim "colours" :due :realized true :why [failed {:because :rebutted :by ["rb-1"]}]
                                       :footprint ["design:board" "sim.board/render"]))
                       :realized {"sim.board/render" ["design:board"]})
        verdict (fn [trace] {:id "ev-1" :subject "colours" :aspect :truth :verdict :fails :by "judge"
                             :at (java.util.Date. 1) :trace trace})
        rb      {:id "rb-1" :aim "colours" :against :truth :text "the toolbar has no colour picker"}
        route   (fn [agenda trace]
                  (impl/route rd agenda {:records [(verdict trace) rb]}))]
    (testing "an own claim failing only on evidence traced at [claim, element] goes to the judge"
      (let [r (route {:claims ["colours"] :redefined ["colours"] :unaccounted []}
                     [["colours" "c1"] ["design:board" "e1"]])]
        (is (= ["colours"] (:judge r)))
        (is (empty? (:fixer r)))))
    (testing "one whose failing evidence read the code still goes to the fixer"
      (let [r (route {:claims ["colours"] :redefined ["colours"] :unaccounted []}
                     [["colours" "c1"] ["design:board" "e1"] ["sim.board/render" "r1"]])]
        (is (empty? (:judge r)))
        (is (= [{:id "colours" :found ["the toolbar has no colour picker"]}] (:fixer r)))))
    (testing "one refuted on evidence that read helpers beside its code, but not the code it names now, goes to the judge"
      (let [rd2 (-> rd
                    (update :digests assoc "sim.board/palette" "p1")
                    (assoc :realized {"sim.board/render" ["design:board"] "sim.board/palette" ["design:board"]})
                    (assoc :nodes [(claim "colours" :due :realized true :why [failed {:because :rebutted :by ["rb-1"]}]
                                          :footprint ["design:board" "sim.board/palette" "sim.board/render"])]))
            r   (impl/route rd2 {:claims ["colours"] :redefined ["colours"] :unaccounted []}
                            {:records [(verdict [["colours" "c1"] ["design:board" "e1"] ["sim.board/palette" "p1"]]) rb]})]
        (is (= ["colours"] (:judge r)) "the verdict never read sim.board/render, which the claim reads now")
        (is (empty? (:fixer r)))))
    (testing "a claim main already held, refuted at no code, is the fixer's as before"
      (let [r (route {:claims ["colours"] :redefined [] :unaccounted []}
                     [["colours" "c1"] ["design:board" "e1"]])]
        (is (empty? (:judge r)))
        (is (= ["colours"] (map :id (:fixer r))))))
    (testing "an instance whose player is itself the code, no element naming it, was refuted at its code
              once the verdict read the player"
      (let [id  "g@sim.board"
            rd3 (reading {id "i1" "g" "g1" "sim.board" "n1"}
                         (claim id :due :instance-of "g" :realized true :why [failed {:because :rebutted :by ["rb-1"]}]
                                :footprint ["sim.board" "g"]))
            to  (fn [trace] (impl/route rd3 {:claims [id] :redefined [id] :unaccounted []}
                                        {:records [(assoc (verdict trace) :subject id) (assoc rb :aim id)]}))]
        (is (= [id] (map :id (:fixer (to [[id "i1"] ["sim.board" "n1"] ["g" "g1"]])))))
        (is (= [id] (:judge (to [[id "i1"] ["g" "g1"]]))) "one that never read the player is blind to it")))
    (testing "evidence traced at an element's digest with its docstring — what fukan digested before
              docstrings left digests — is current while the reading names that digest for it"
      (let [old-trace [["colours" "c1"] ["design:board" "e1-with-doc"]]
            with-doc  (assoc rd :digests-with-doc {"design:board" "e1-with-doc"})]
        (is (= ["colours"] (:judge (impl/route with-doc {:claims ["colours"] :redefined ["colours"] :unaccounted []}
                                               {:records [(verdict old-trace) rb]})))
            "current, and blind to the code: the judge's")
        (is (empty? (:judge (route {:claims ["colours"] :redefined ["colours"] :unaccounted []} old-trace)))
            "a reading naming no such digest reads it stale")))
    (testing "evidence no longer current is not what fails it, and decides nothing here"
      (let [r (route {:claims ["colours"] :redefined ["colours"] :unaccounted []}
                     [["colours" "c0"] ["design:board" "e1"]])]
        (is (= ["colours"] (map :id (:fixer r))))))))

(deftest a-name-the-change-s-design-brought-and-the-build-never-answered-is-owed
  (let [base (assoc-in (reading {}) [:flags :unresolved] ["a/gone"])
        tip  (assoc-in (reading {}) [:flags :unresolved] ["a/gone" "a/never-written"])
        ag   (impl/agenda base tip ["a"] #{"a"})
        r    (impl/route tip ag {})]
    (is (= ["a/never-written"] (:unresolved ag)) "main's own unanswered name is not this change's")
    (is (= [{:id "a/never-written" :why :unresolved}] (:agent r)))
    (is (false? (:clear? r)))))

(defn- argument [id target status & {:as more}]
  (merge {:node id :kind :justification :target target :premises ["g"] :status status} more))

(deftest an-argument-at-stake-is-the-judge-s-and-holds-the-change-until-judged
  (testing "a rely whose discharge is unjudged — read by an older fukan as unaccepted — is not the
            person's: its discharge is routed to the judge, and the change is not clear"
    (let [tip (ev/with-arguments
                (reading {} (claim "rely" :due :assumption true :why [{:because :unaccepted}])
                         (argument "discharge" "rely" :unjudged)))
          r   (impl/route tip {:claims ["rely"] :unaccounted []} {})]
      (is (= [{:because :argument-not-met :justifications ["discharge"]}]
             (:why (first (filter #(= "rely" (:node %)) (:nodes tip))))))
      (is (= ["discharge"] (:judge-just r)))
      (is (empty? (:person r)))
      (is (empty? (:agent r)) "neither waiting nor owed by the agent: its argument is the judge's")
      (is (false? (:clear? r)))))
  (testing "a fukan that reads it :argument-not-met itself is routed the same"
    (let [tip (reading {} (claim "rely" :due :assumption true
                                 :why [{:because :argument-not-met :justifications ["discharge"]}])
                       (argument "discharge" "rely" :rebutted :rebutted-by ["rb-1"]))
          r   (impl/route tip {:claims ["rely"] :unaccounted []} {})]
      (is (= ["discharge"] (:judge-just r)) "rebutted with nothing failing beside it: asked again")
      (is (empty? (:person r)))
      (is (false? (:clear? r)))))
  (testing "a refuted discharge is the agent's to amend"
    (let [tip (reading {} (claim "rely" :due :assumption true
                                 :why [{:because :argument-not-met :justifications ["discharge"]}])
                       (argument "discharge" "rely" :rebutted :failed true :rebutted-by ["rb-1"]))
          r   (impl/route tip {:claims ["rely"] :unaccounted []}
                          {:records [{:id "rb-1" :aim "discharge" :text "the guarantee does not cover retries"}]})]
      (is (empty? (:judge-just r)))
      (is (= [{:id "discharge" :why :refuted-argument :found ["the guarantee does not cover retries"]}] (:agent r)))
      (is (false? (:clear? r)))))
  (testing "an argument for a claim not at stake is nobody's here; one the change wrote is at stake
            whatever it argues for"
    (let [tip (reading {} (claim "elsewhere" :due :why [{:because :no-valid-evidence}])
                       (argument "j-old" "elsewhere" :unjudged)
                       (argument "j-new" "elsewhere" :unjudged))
          r   (impl/route tip {:claims [] :unaccounted [] :arguments ["j-new"]} {})]
      (is (= ["j-new"] (:judge-just r)))))
  (testing "a discharged rely whose discharge was judged reads live, and the change is clear"
    (let [tip (ev/with-arguments
                (reading {} (claim "rely" :live :assumption true)
                         (argument "discharge" "rely" :holds)))
          r   (impl/route tip {:claims ["rely"] :unaccounted []} {})]
      (is (empty? (:judge-just r)))
      (is (true? (:clear? r)))))
  (testing "an assumption nothing argues for stays the person's, and does not hold the change"
    (let [tip (ev/with-arguments
                (reading {} (claim "assumed" :due :assumption true :why [{:because :unaccepted}])))
          r   (impl/route tip {:claims ["assumed"] :unaccounted []} {})]
      (is (= ["assumed"] (:person r)))
      (is (empty? (:judge-just r)))
      (is (true? (:clear? r))))))

(deftest an-unjudged-premise-a-claim-at-stake-waits-on-is-at-stake
  (testing "a neighbour's guarantee the change never moved, that a rely it wrote waits on through
            its discharge, is the judge's: nothing else asks for it"
    (let [tip (reading {} (claim "rely" :due :assumption true
                                 :why [{:because :premise-not-met :justification "discharge" :premises ["g"]}])
                       (claim "g" :due :root-cause true :why [{:because :no-valid-evidence}])
                       (argument "discharge" "rely" :holds))
          r   (impl/route tip {:claims ["rely"] :unaccounted []} {})]
      (is (= ["g" "rely"] (:at-stake r)))
      (is (= ["g"] (:judge r)))
      (is (false? (:clear? r)))))
  (testing "a premise that waits on its own unjudged premise leads to it: the deeper one is asked"
    (let [tip (reading {} (claim "rely" :due :assumption true
                                 :why [{:because :premise-not-met :justification "discharge" :premises ["g"]}])
                       (claim "g" :due :why [{:because :premise-not-met :justification "j" :premises ["h"]}])
                       (claim "h" :due :root-cause true :why [{:because :no-valid-evidence}])
                       (argument "discharge" "rely" :holds))
          r   (impl/route tip {:claims ["rely"] :unaccounted []} {})]
      (is (= ["h" "rely"] (:at-stake r)))
      (is (= ["h"] (:judge r)))))
  (testing "an unmoved premise due only for an unjudged argument has that argument judged; one whose
            argument is refuted is not this change's"
    (doseq [[status judged more] [[:unjudged ["discharge"] {}] [:rebutted [] {:failed true}]]]
      (let [tip (reading {} (claim "c" :due :why [{:because :premise-not-met :justification "j" :premises ["rely"]}])
                         (claim "rely" :due :assumption true
                                :why [{:because :argument-not-met :justifications ["discharge"]}])
                         (merge (argument "discharge" "rely" status) more))
            r   (impl/route tip {:claims ["c"] :unaccounted []} {})]
        (is (= judged (:judge-just r)))
        (is (= [{:id "c" :why :waiting}] (:agent r)))
        (is (false? (:clear? r)))))))

(deftest the-judge-is-asked-the-change-s-arguments-and-its-verdicts-are-recorded
  (let [asked (atom [])
        tip   (reading {"rely" "r1" "discharge" "j1" "g" "g1"}
                       (claim "rely" :due :assumption true :why [{:because :argument-not-met :justifications ["discharge"]}])
                       (argument "discharge" "rely" :unjudged))
        judge (fn [_ _ routed] (swap! asked conj routed)
                (for [id (:judge-just routed)] {:id id :aspect "truth" :verdict "holds" :reason "enough"}))
        vs    (#'impl/judge-all judge {} tip ["discharge"] :judge-just)
        recs  (ev/records tip {:judge-truth [] :judge-just ["discharge"]} (vec vs) (java.util.Date. 1) "judge")]
    (is (= [{:judge-truth [] :judge-form [] :judge-just ["discharge"]}] @asked))
    (is (= [["discharge" "j1"] ["rely" "r1"] ["g" "g1"]] (:trace (first recs)))
        "traced at the argument, what it argues for and its premises")
    (is (str/includes? (ev/judge-prompt tip {:judge-truth [] :judge-form [] :judge-just ["discharge"]})
                       "argues for: `rely`"))))

(deftest the-review-s-own-goal-is-no-offender-of-a-fabric-law
  (let [g   (impl/goal-id "/wt")
        law {:structure :fukan.fabric.realizes/Realizes :law "L2" :key :realizes-off-the-ladder}
        r   (#'impl/without-goal-offenders
             {:laws [(assoc law :offenders [[(str g ":canvas.x/c")] ["design:y"]])
                     (assoc law :key :other :offenders [[(str g ":canvas.x/d")]])]}
             "/wt")]
    (is (= [(assoc law :offenders [["design:y"]])] (:laws r))
        "the change's goal links are the review's scaffolding; a law left with none is no row")))

(defn- rejudged
  "What `rejudge!` answers over the reading `tip`, whose at-stake claims are `claims`, with the judge
   answering `said` of each claim asked, and what it was asked and what was written."
  [tip claims said]
  (let [asked (atom []) wrote (atom [])]
    (with-redefs [impl/change            (constantly {:base "b" :files []})
                  impl/outcome-of        (constantly nil)
                  impl/read-change!      (constantly {:tip tip :agenda {:claims claims :unaccounted []}})
                  nido.coordinator.record.fabric/write-project-records! (fn [_ _ rs] (swap! wrote into rs) rs)]
      (let [r (impl/rejudge! {:project "p" :worktree "/nowhere" :budget "1m"
                              :judge (fn [_ _ routed]
                                       (swap! asked into (mapcat val routed))
                                       (keep said (:judge-truth routed)))})]
        {:answer r :asked @asked :wrote (map :subject @wrote)}))))

(deftest a-change-main-moved-under-is-judged-again-only-where-it-is-unjudged
  (let [tip (reading {"due" "1" "due2" "1" "fine" "1"} (claim "due" :due) (claim "due2" :due) (claim "fine" :live))
        say (fn [verdicts] (fn [id] (when-let [v (verdicts id)] {:id id :aspect "truth" :verdict v :reason "r"})))]
    (testing "what stands judged is not asked, and every verdict is recorded"
      (let [{:keys [answer asked wrote]} (rejudged tip ["due" "due2" "fine"] (say {"due" "holds" "due2" "holds"}))]
        (is (= #{"due" "due2"} (set asked)))
        (is (= #{"due" "due2"} (set wrote)))
        (is (= {:refuted [] :unanswered [] :ran? true} (select-keys answer [:refuted :unanswered :ran?])))))
    (testing "a claim found not to hold is refuted, one given no verdict is unanswered"
      (is (= {:refuted ["due"] :unanswered ["due2"] :ran? true}
             (select-keys (:answer (rejudged tip ["due" "due2"] (say {"due" "fails"}))) [:refuted :unanswered :ran?]))))
    (testing "a judge that gave no verdict at all did not run, and refutes nothing"
      (is (= {:refuted [] :unanswered ["due" "due2"] :ran? false}
             (select-keys (:answer (rejudged tip ["due" "due2"] (constantly nil))) [:refuted :unanswered :ran?]))))))

(deftest every-reason-an-item-is-the-agent-s-can-be-recorded
  (let [r (impl/route (-> (reading {}
                               (claim "argued-with" :due :why [{:because :failed} {:because :rebutted :by ["rb"]}])
                               (claim "two-in-one" :due)
                               (claim "no-rule" :due :why [{:because :unanswered}])
                               (claim "waits" :due :root-cause false
                                      :why [{:because :premise-not-met :justification "j" :premises ["p"]}])
                               (claim "argued" :due :why [{:because :argument-not-met :justifications ["not-read"]}])
                               (argument "bad-argument" "fine" :rebutted :failed true :rebutted-by ["rb-j"])
                               (claim "fine" :live))
                          (assoc-in [:flags :compound] [{:claim "two-in-one"}]))
                      {:claims ["argued-with" "two-in-one" "no-rule" "waits" "argued" "fine"]
                       :unaccounted ["a/new-fn"] :unresolved ["a.never-written"]}
                      {:raised ["left"] :gaps [{:id "gap: x" :statement "x"}]
                       :disputed {"argued-with" "the claim asks for the old order"}
                       :records [{:id "rb" :aim "argued-with" :text "t"}]})]
    (is (= #{:disputed :compound :unanswered :waiting :argument :refuted-argument :unaccounted :unresolved :stale :gap}
           (set (map :why (:agent r))))
        "every reason route gives is among these: one added to it is added here")
    (doseq [item (:agent r)]
      (let [e {:format :fabric-review :status :agent :base "abc123" :rounds 1 :at-stake [] :live []
               :unaccounted [] :agent [(select-keys item [:id :why :because :statement :owner :reads :where])]
               :fixer [] :person [] :judged 0 :dropped 0}]
        (is (= e (report/validate-event :review e)) (str (:why item)))))))
