(ns nido.review.envision-fabric-test
  "The Design stage end to end, on fukan itself: a project with no canvas establishes the part of
   its design a change needs, converges with a judge, and reconverges after a small edit by asking
   only what the edit moved. The judge is scripted; fukan is real — the one a design check runs by
   default (the host's `:fukan` alias), unless `*fukan-cmd*` says otherwise. The live projects
   registry is never read: a test must not follow the host's configuration."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.state :as state]
            [nido.design.check :as design]
            [nido.platform.project :as project]
            [nido.review.envision :as ev]))

(def ^:dynamic *fukan-cmd*
  "The command fukan runs through; nil for a design check's default."
  nil)

(defn- fukan-cmd []
  (or *fukan-cmd* (:cmd design/default-design)))

(defn- run [argv {:keys [dir timeout-ms]}]
  (let [r (deref (p/process argv {:dir dir :out :string :err :string}) (or timeout-ms 300000) ::timeout)]
    (if (= ::timeout r) {:timed-out true} (select-keys r [:exit :out :err]))))

(def ^:private board-v1
  "(ns sim.board \"The board.\")\n(defn- label [r] (str (:id r)))\n(defn render \"Every run, labelled.\" [runs] (map label runs))\n")

(def ^:private intent {:goal "Show every run." :done-when ["The board lists every run it is given."]})

(def ^:private design
  {:scope ["sim.board"]
   :design {:elements {"board" {:doc "The board: renders the runs it is given." :code "sim.board"}}
            :claims {"board-lists" {:doc "The board renders one entry per run it is given."
                                    :owner "board" :reads ["board"]}}}
   :serves {"board" [1]}
   :argue [{:element "board" :part 1 :premises ["board-lists"]
            :because "Rendering one entry per run lists every run."}]})

(defn- judge [asked]
  (fn [_ctx _reading routed]
    (swap! asked conj (vec (sort (concat (:judge-truth routed) (:judge-form routed) (:judge-just routed)))))
    (vec (concat (for [id (concat (:judge-truth routed) (:judge-just routed))]
                   {:id id :aspect "truth" :verdict "holds" :reason "it does"})
                 (for [id (:judge-form routed)]
                   {:id id :aspect "form" :verdict "holds" :reason "one statement"})))))

(deftest a-change-establishes-its-design-converges-and-reconverges-on-a-small-edit
  (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        asked (atom [])]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (let [ctx {:project "p" :ws-id "ws-1" :worktree wt :intent intent :design design
                     :judge (judge asked) :max-rounds 4}
                first-run (ev/converge! ctx)]
            (testing "with no canvas the design is the facts the change establishes, and it converges"
              (is (= :facts (:home (:reading first-run))))
              (is (= :cleared (:status first-run)) (pr-str (dissoc first-run :reading)))
              (is (= {"sim.board" ["design:board"]} (ev/coverage (:reading first-run) ["sim.board"]))
                  "affirm reads the scope as covered once the element is established"))
            (testing "a body edit asks again about the claim reading that code, and nothing else"
              (reset! asked [])
              (spit (str (fs/path wt "src" "sim" "board.clj"))
                    (str/replace board-v1 "(str (:id r))" "(str \"run \" (:id r))"))
              (let [again (ev/converge! ctx)]
                (is (= :cleared (:status again)))
                (is (= [["design:board-lists"]] @asked))))
            (testing "a docstring edit asks nothing"
              (reset! asked [])
              (spit (str (fs/path wt "src" "sim" "board.clj"))
                    (str/replace (slurp (str (fs/path wt "src" "sim" "board.clj")))
                                 "\"Every run, labelled.\"" "\"Each run, with its label.\""))
              (let [again (ev/converge! ctx)]
                (is (= :cleared (:status again)))
                (is (= [] @asked)))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-held-design-states-a-generic-of-the-players-of-a-role
  (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (let [held {:scope ["sim.board"]
                      :design {:elements {"board" {:doc "The board." :code "sim.board"}
                                          "feed"  {:doc "The feed."}
                                          "rule"  {:doc "The rule: every renderer is pure."}}
                               :roles    {"renderers" {:doc "Elements that render runs." :plays ["board" "feed"]}}
                               :generics {"pure" {:doc "The renderer has no side effects."
                                                  :owner "rule"
                                                  :select '[(plays ?r ?n) [?r :entity/id "design:renderers"]]}}}
                      :serves {"board" [1]}}
                r    (ev/read! "p" "ws-1" wt intent held)]
            (testing "the role and the generic are read from the design nido holds"
              (is (= :read (:status r)) (pr-str (:error r)))
              (is (= [{:generic "design:pure" :holder "design:rule" :instances 2}]
                     (mapv #(select-keys % [:generic :holder :instances]) (:generics r)))))
            (testing "fukan made one instance per player, the generic's text, and only the built one reads code"
              (let [rows (into {} (for [n (:nodes r) :when (re-find #"^design:pure@" (:node n))] [(:node n) n]))]
                (is (= #{"design:pure@design:board" "design:pure@design:feed"} (set (keys rows))))
                (is (= "The renderer has no side effects." (:doc (rows "design:pure@design:board"))))
                (is (true? (:realized (rows "design:pure@design:board"))))
                (is (false? (:realized (rows "design:pure@design:feed"))))
                (is (= {"design:pure@design:board" :due "design:pure@design:feed" :moot}
                       (update-vals rows :status))
                    "board serves this change, so its instance is owed; nothing wants feed or the holder")))
            (testing "once its holder stands — its drain exited — every reading wants its instances"
              (rf/stand! "p" "design:rule")
              (let [again (ev/read! "p" "ws-1" wt intent held)
                    rows  (into {} (for [n (:nodes again) :when (re-find #"^design:pure@" (:node n))] [(:node n) n]))]
                (is (= {"design:pure@design:board" :due "design:pure@design:feed" :due}
                       (update-vals rows :status))))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

