(ns ^:starts-fukan nido.review.envision-fabric-test
  "The Design stage end to end, on fukan itself: a project with no canvas establishes the part of
   its design a change needs, converges with a judge, and reconverges after a small edit by asking
   only what the edit moved. The judge is scripted; fukan is real — the one a design check runs by
   default (the host's `:fukan` alias), unless `*fukan-cmd*` says otherwise. The live projects
   registry is never read: a test must not follow the host's configuration."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.record.fabric :as rf]
            [nido.coordinator.record.state :as state]
            [nido.design.check :as design]
            [nido.platform.project :as project]
            [nido.review.envision :as ev]
            [nido.test.real-fukan :as real-fukan]))

(def ^:dynamic *fukan-cmd*
  "The command fukan runs through; nil for a design check's default."
  nil)

(defn- fukan-cmd []
  (or *fukan-cmd* (:cmd design/default-design)))

(use-fixtures :once (real-fukan/required fukan-cmd))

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

(deftest a-judgement-is-asked-again-when-the-judge-s-rule-for-what-was-raised-changes
  (let [home  (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        asked (atom [])
        design (-> design
                   (assoc-in [:design :claims "board-labels"]
                             {:doc "The board labels each run by its id." :owner "board" :reads ["board"]})
                   (assoc-in [:argue 0 :premises] ["board-lists" "board-labels"]))
        ledger #(rf/ledger-path "p" "ws-1")
        traces (fn [] (set (for [r (rf/read-records "p" "ws-1") :when (:subject r)
                                 :when (some (fn [[i _]] (= ev/rule-id i)) (:trace r))]
                             (:subject r))))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-v1)
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (let [ctx {:project "p" :ws-id "ws-1" :worktree wt :intent intent :design design
                     :judge (judge asked) :max-rounds 4}
                again! (fn [] (reset! asked []) (let [r (ev/converge! ctx)] (is (= :cleared (:status r)) (pr-str (dissoc r :reading))) @asked))]
            (is (= :cleared (:status (ev/converge! ctx))))
            (is (empty? (traces)) "judged with nothing raised, no judgement reads the rule")
            (rf/write-records! "p" "ws-1" [{:id "rb-x" :aim "design:board-lists" :against :truth :by "reviewer"
                                            :at (java.util.Date.) :text "Skips archived runs."}])
            (testing "a finding raised against a claim is ruled on under the rule, and traced at it"
              (is (= [["design:board-lists"]] (again!)))
              (is (= #{"design:board-lists" "rb-x"} (traces))))
            (testing "while the rule reads the same, the judgement stands"
              (is (= [] (again!))))
            (testing "a judgement recorded before judgements were traced at the rule, with a finding shown
                      to it, does not stand: it is asked again"
              (spit (ledger) (apply str (for [r (rf/read-records "p" "ws-1")]
                                          (str (pr-str (cond-> r (:trace r) (update :trace (fn [t] (vec (remove #(= ev/rule-id (first %)) t))))))
                                               "\n"))))
              (is (empty? (traces)))
              (is (= [["design:board-lists"]] (again!)))
              (is (= [] (again!)) "and, traced at the rule now, stands"))
            (testing "the rule reworded asks again exactly the judgements that read it"
              (with-redefs [ev/raised-rule "A claim something was raised against holds only if nothing raised is true.\n"]
                (is (= [["design:board-lists"]] (again!)))
                (is (= [] (again!))))))))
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


(defn- jj! [dir & args]
  (let [r (run (into ["jj"] args) {:dir dir})]
    (when-not (zero? (long (:exit r 1)))
      (throw (ex-info (str "jj " (str/join " " args) ": " (:err r)) r)))
    (:out r)))

(def ^:private board-main
  "(ns sim.board \"The board.\")\n(defn- label [r] (str (:id r)))\n(defn render \"Every run, labelled.\" [runs] (map label runs))\n(defn legacy \"Left over.\" [] nil)\n")

(deftest a-change-s-own-claims-are-argued-at-design-time-and-judged-once-built
  ;; main holds the board and one claim about it; the change adds a claim no code makes true yet,
  ;; and a public function. A judge that would refute the new claim is never asked its truth.
  (let [home  (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        asked (atom [])
        judge (fn [_ctx _reading routed]
                (swap! asked into (:judge-truth routed))
                (vec (concat (for [id (concat (:judge-truth routed) (:judge-just routed))]
                               {:id id :aspect "truth" :verdict (if (= id "design:board-colours") "fails" "holds")
                                :reason "as read"})
                             (for [id (:judge-form routed)]
                               {:id id :aspect "form" :verdict "holds" :reason "one statement"}))))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "board.clj")) board-main)
      (jj! wt "git" "init")
      (jj! wt "describe" "-m" "main")
      (jj! wt "bookmark" "create" "main" "-r" "@")
      (jj! wt "new")
      (spit (str (fs/path wt "src" "sim" "board.clj")) (str board-main "(defn added \"New.\" [] nil)\n"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          ;; realized function by function, so the namespace is itemized: main leaves `legacy` unaccounted
          (rf/fold-design! "p" {:elements {"board" {:doc "The board: renders the runs it is given." :code "sim.board/render"}}
                                :claims {"board-lists" {:doc "The board renders one entry per run it is given."
                                                        :owner "board" :reads ["board"]}}})
          (let [design {:scope ["sim.board"]
                        :design {:elements {"board-added" {:doc "What the change adds." :code "sim.board/added"}}
                                 :claims {"board-colours" {:doc "The board renders each run in its status colour."
                                                           :owner "board" :reads ["board"]}}}
                        :serves {"board" [1]}
                        :argue [{:element "board" :part 1 :premises ["board-lists" "board-colours"]
                                 :because "One coloured entry per run lists every run."}]}
                r      (ev/converge! {:project "p" :ws-id "ws-1" :worktree wt :intent intent :design design
                                      :judge judge :max-rounds 4})
                rd     (:reading r)]
            (is (nil? (:base-error rd)) (str (:base-error rd)))
            (is (some #{"design:board-colours"} (:own rd)) "the claim the change brings is its own")
            (is (not-any? #{"design:board-lists"} (:own rd)) "main's reads the same at both ends")
            (is (= #{"design:board-lists"} (set @asked)) "main's claim is judged true; the change's never")
            (is (= ["design:board-colours"] (:waiting r)))
            (is (= :cleared (:status r)) (pr-str (dissoc r :reading)))
            (is (not-any? #(= "sim.board/legacy" (:id %)) (:designer r))
                "what main already left unaccounted for is not owed")
            (is (= ["sim.board/legacy"] (:main-unaccounted rd)))
            (is (some #{"sim.board/legacy"} (get-in rd [:flags :unaccounted])) "still unaccounted at the tip"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-change-naming-a-namespace-main-never-itemized-owes-only-what-it-wrote
  ;; main's design names nothing in sim.queue, so fukan flags none of its functions there; the
  ;; change names one, which flags them all at the tip. Only what it added or altered is owed.
  (let [home  (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        queue "(ns sim.queue \"The queue.\")\n(defn enqueue \"Adds a run.\" [q r] (conj q r))\n(defn size \"How many.\" [q] (count q))\n(defn peek-run \"The next run.\" [q] (first q))\n"]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "queue.clj")) queue)
      (jj! wt "git" "init")
      (jj! wt "describe" "-m" "main")
      (jj! wt "bookmark" "create" "main" "-r" "@")
      (jj! wt "new")
      (spit (str (fs/path wt "src" "sim" "queue.clj"))
            (-> queue
                (str/replace "(first q)" "(peek q)")
                (str "(defn drain \"Empties it.\" [q] (empty q))\n")))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          ;; main's design names code that is gone; the change's names code it has yet to write
          (rf/fold-design! "p" {:elements {"queue-gone" {:doc "What the queue dropped." :code "sim.queue/gone"}}})
          (let [design {:scope ["sim.queue"]
                        :design {:elements {"queue-add"   {:doc "Adding a run to the queue." :code "sim.queue/enqueue"}
                                            "queue-later" {:doc "Running it later." :code "sim.queue/later"}}}}
                rd     (ev/read! "p" "ws-1" wt intent design)
                r      (ev/route rd "ws-1" intent design)
                owed   (set (keep #(when (= :unaccounted (:why %)) (:id %)) (:designer r)))]
            (is (nil? (:base-error rd)) (str (:base-error rd)))
            (is (= #{"sim.queue/size" "sim.queue/peek-run" "sim.queue/drain"}
                   (set (get-in rd [:flags :unaccounted])))
                "naming one function flags every other in the namespace")
            (is (= #{"sim.queue/drain" "sim.queue/peek-run"} owed) "added, and altered")
            (is (= ["sim.queue/size"] (:main-unaccounted rd)) "left as main had it: main's")
            (testing "a name the change's design brings for code not written yet waits on the build"
              (is (= ["sim.queue/later"] (:own-unresolved rd)))
              (is (not-any? #(= "sim.queue/later" (:id %)) (:designer r))))
            (testing "one main's design names and nothing answers is not this change's to answer"
              (is (some #{"sim.queue/gone"} (get-in rd [:flags :unresolved])) (pr-str (:flags rd)))
              (is (= ["sim.queue/gone"] (:main-unresolved rd)))
              (is (not-any? #(= "sim.queue/gone" (:id %)) (:designer r)))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-change-is-read-beside-main-over-the-same-code
  ;; the held design names sim.store, which is outside the change's scope and which the scope's
  ;; code calls: read at one end only, every caller's digest would differ for the reading's sake
  (let [home  (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt    (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        queue "(ns sim.queue \"The queue.\" (:require [sim.store :as store]))\n(defn enqueue \"Adds a run.\" [r] (store/put! r))\n(defn size \"How many.\" [] (count (store/all)))\n"]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "queue.clj")) queue)
      (spit (str (fs/path wt "src" "sim" "store.clj"))
            "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n(defn all \"Every one.\" [] [])\n")
      (jj! wt "git" "init")
      (jj! wt "describe" "-m" "main")
      (jj! wt "bookmark" "create" "main" "-r" "@")
      (jj! wt "new")
      (spit (str (fs/path wt "src" "sim" "queue.clj"))
            (str queue "(defn any-run? \"Whether it holds one.\" [] (boolean (seq (store/all))))\n"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (rf/fold-design! "p" {:elements {"store" {:doc "Where runs are kept." :code "sim.store"}}})
          (rf/stand! "p" "store")
          (let [design {:scope ["sim.queue"]
                        :design {:elements {"queue-any" {:doc "Whether a run waits." :code "sim.queue/any-run?"}}}}
                rd     (ev/read! "p" "ws-1" wt intent design)
                r      (ev/route rd "ws-1" intent design)]
            (is (= :read (:status rd)) (pr-str (:error rd)))
            (is (nil? (:base-error rd)) (str (:base-error rd)))
            (is (= ["sim.queue/enqueue" "sim.queue/size"] (:main-unaccounted rd))
                "functions the change left alone are main's, whatever they call")
            (is (empty? (get-in rd [:flags :unresolved]))
                "the stood holder and its code are both answered")
            (is (not-any? #(#{:unaccounted :unresolved} (:why %)) (:designer r)) (pr-str (:designer r))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-name-whose-code-the-change-deleted-is-the-changes
  ;; main's design names two namespaces: one the change deletes, one main had already lost
  (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "queue.clj"))
            "(ns sim.queue \"The queue.\")\n(defn size \"How many.\" [q] (count q))\n")
      (spit (str (fs/path wt "src" "sim" "store.clj"))
            "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
      (jj! wt "git" "init")
      (jj! wt "describe" "-m" "main")
      (jj! wt "bookmark" "create" "main" "-r" "@")
      (jj! wt "new")
      (fs/delete (fs/path wt "src" "sim" "store.clj"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (rf/fold-design! "p" {:elements {"store" {:doc "Where runs are kept." :code "sim.store"}
                                           "lost"  {:doc "What main lost." :code "sim.lost"}}})
          (let [design {:scope ["sim.queue"]
                        :design {:elements {"queue" {:doc "The queue." :code "sim.queue"}}}}
                rd     (ev/read! "p" "ws-1" wt intent design)
                owed   (set (keep #(when (= :unresolved (:why %)) (:id %)) (:designer (ev/route rd "ws-1" intent design))))]
            (is (nil? (:base-error rd)) (str (:base-error rd)))
            (is (= #{"sim.store" "sim.lost"} (set (get-in rd [:flags :unresolved]))) (pr-str (:flags rd)))
            (is (= ["sim.lost"] (:main-unresolved rd)))
            (is (= #{"sim.store"} owed) "main answered it until the change deleted its file"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-name-at-the-code-an-element-was-moved-from-is-the-changes-once-that-code-is-gone
  ;; main's design holds the store at sim.store and a claim reads a function there; the change moves
  ;; the store to sim.new, outside its scope, and leaves the claim as it was
  (doseq [gone? [true false]]
    (testing (if gone? "the old code deleted" "the old code kept")
      (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
            wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
            src  #(str (fs/path wt "src" "sim" %))]
        (try
          (fs/create-dirs (fs/path wt "src" "sim"))
          (spit (src "queue.clj") "(ns sim.queue \"The queue.\")\n(defn size \"How many.\" [q] (count q))\n")
          (spit (src "store.clj") "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
          (jj! wt "git" "init")
          (jj! wt "describe" "-m" "main")
          (jj! wt "bookmark" "create" "main" "-r" "@")
          (jj! wt "new")
          (spit (src "new.clj") "(ns sim.new \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
          (when gone? (fs/delete (src "store.clj")))
          (with-redefs [state/nido-root     (constantly home)
                        project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
            (binding [design/*runner* run]
              (rf/fold-design! "p" {:elements {"store" {:doc "Where runs are kept." :code "sim.store"}}
                                    :claims   {"store-keeps" {:doc "Putting a run returns it."
                                                              :owner "store" :reads ["sim.store/put!"]}}})
              (let [design {:scope ["sim.queue"]
                            :design {:elements {"store" {:doc "Where runs are kept." :code "sim.new"}}}}
                    rd     (ev/read! "p" "ws-1" wt intent design)
                    owed   (set (keep #(when (= :unresolved (:why %)) (:id %)) (:designer (ev/route rd "ws-1" intent design))))]
                (is (nil? (:base-error rd)) (str (:base-error rd)))
                (is (= [] (:main-unresolved rd)) "main answered it")
                (is (= (if gone? #{"sim.store/put!"} #{}) owed) (pr-str (:flags rd))))))
          (finally (fs/delete-tree home) (fs/delete-tree wt)))))))

(deftest a-name-only-a-claim-gives-the-code-of-is-read-at-both-ends
  ;; no element of main's design has sim.store as its code: a claim alone names a function there,
  ;; outside the change's scope
  ;; every reading reads the roots deps.edn :paths declares (`ev/tip-src`), and of a root only an
  ;; alias adds — brian's src/test, src/dev — the code the design names (`ev/code-src`), at both ends
  ;; — and the base reads its own roots: one whose last source the change deleted is no root of the
  ;; tip, and is still read at the base
  (doseq [[root store-root deps] [["src" "src" nil] ["lib" "lib" "{:paths [\"lib\"]}"]
                                  ["src" "lib" "{:paths [\"src\" \"lib\"]}"]
                                  ["src" "test" "{:paths [\"src\"] :aliases {:test {:extra-paths [\"test\"]}}}"]]
          gone? [true false]]
    (testing (str "under " store-root (if gone? ", the code deleted" ", the code kept"))
      (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
            wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
            store (str (fs/path wt store-root "sim" "store.clj"))]
        (try
          (doseq [r [root store-root]] (fs/create-dirs (fs/path wt r "sim")))
          (when deps (spit (str (fs/path wt "deps.edn")) deps))
          (spit (str (fs/path wt root "sim" "queue.clj")) "(ns sim.queue \"The queue.\")\n(defn size \"How many.\" [q] (count q))\n")
          (spit store "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
          (jj! wt "git" "init")
          (jj! wt "describe" "-m" "main")
          (jj! wt "bookmark" "create" "main" "-r" "@")
          (jj! wt "new")
          (when gone? (fs/delete store))
          (with-redefs [state/nido-root     (constantly home)
                        project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
            (binding [design/*runner* run]
              (rf/fold-design! "p" {:elements {"runs" {:doc "What keeps runs."}}
                                    :claims   {"runs-kept" {:doc "Putting a run returns it."
                                                            :owner "runs" :reads ["sim.store/put!"]}}})
              (let [design {:scope ["sim.queue"]
                            :design {:elements {"queue" {:doc "The queue." :code "sim.queue"}}}}
                    rd     (ev/read! "p" "ws-1" wt intent design)
                    owed   (set (keep #(when (= :unresolved (:why %)) (:id %)) (:designer (ev/route rd "ws-1" intent design))))]
                (is (nil? (:base-error rd)) (str (:base-error rd)))
                (is (= [] (:main-unresolved rd)) "main answered it")
                (is (= (if gone? #{"sim.store/put!"} #{}) owed) (pr-str (:flags rd))))))
          (finally (fs/delete-tree home) (fs/delete-tree wt)))))))

(deftest a-name-under-a-root-only-mains-alias-adds-is-read-where-main-kept-it
  ;; main's alias adds test/, where the design names a function; the change takes the function away
  ;; and, with it, what would lead to the file from the tip's own tree
  (let [aliased #(str "{:paths [\"src\"] :aliases {:test {:extra-paths [\"" % "\"]}}}")
        without "(ns sim.store \"The store.\")\n(defn all \"Every one.\" [] [])\n"]
    (doseq [[what deps moved-to spelled]
            [["the alias dropped" "{:paths [\"src\"]}" nil]
             ["the root spelled ./test, the file deleted" (aliased "./test") nil "./test"]
             ["the root spelled .//test/, the function deleted" (aliased ".//test/") "test" ".//test/"]
             ["the alias's root renamed" (aliased "itest") "itest"]
             ["the namespace moved under a source root" (aliased "test") "src"]]]
      (testing what
        (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
              wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
              file (fn [root nm] (let [f (fs/path wt root "sim" nm)] (fs/create-dirs (fs/parent f)) (str f)))]
          (try
            (spit (str (fs/path wt "deps.edn")) (aliased (or spelled "test")))
            (spit (file "src" "queue.clj") "(ns sim.queue \"The queue.\")\n(defn size \"How many.\" [q] (count q))\n")
            (spit (file "test" "store.clj") "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
            (jj! wt "git" "init")
            (jj! wt "describe" "-m" "main")
            (jj! wt "bookmark" "create" "main" "-r" "@")
            (jj! wt "new")
            (spit (str (fs/path wt "deps.edn")) deps)
            (fs/delete (file "test" "store.clj"))
            (when moved-to (spit (file moved-to "store.clj") without))
            (with-redefs [state/nido-root     (constantly home)
                          project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
              (binding [design/*runner* run]
                (rf/fold-design! "p" {:elements {"runs" {:doc "What keeps runs."}}
                                      :claims   {"runs-kept" {:doc "Putting a run returns it."
                                                              :owner "runs" :reads ["sim.store/put!"]}}})
                (let [design {:scope ["sim.queue"]
                              :design {:elements {"queue" {:doc "The queue." :code "sim.queue"}}}}
                      rd     (ev/read! "p" "ws-1" wt intent design)
                      owed   (set (keep #(when (= :unresolved (:why %)) (:id %)) (:designer (ev/route rd "ws-1" intent design))))]
                  (is (nil? (:base-error rd)) (str (:base-error rd)))
                  (is (= [] (:main-unresolved rd)) "main answered it")
                  (is (= #{"sim.store/put!"} owed) (pr-str (:flags rd))))))
            (finally (fs/delete-tree home) (fs/delete-tree wt))))))))

(deftest a-verdict-the-review-records-stands-in-the-design-reading-on-unchanged-code
  ;; the held design names only sim.board, whose render calls into sim.store, which it does not
  ;; name. A function's fingerprint holds the calls it makes, so a reading of only the named code
  ;; and the review's reading of the whole disagreed on it, and a verdict one recorded never stood
  ;; in the other. Both read the same code now (`ev/tip-src`).
  (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (str (fs/path wt "src" "sim" "store.clj"))
            "(ns sim.store \"The store.\")\n(defn fetch \"Every run.\" [] [{:id 1}])\n")
      (spit (str (fs/path wt "src" "sim" "board.clj"))
            (str "(ns sim.board \"The board.\" (:require [sim.store]))\n"
                 "(defn render \"Every run, labelled.\" [] (map :id (sim.store/fetch)))\n"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (let [design-reading (ev/read! "p" "ws-1" wt intent design false)
                ;; the implementation review's tip: the whole code, over an empty ledger
                ledger         (str (fs/create-temp-file {:prefix "nido-review-ledger-" :suffix ".edn"}))
                review-reading (design/liveness "p" wt {:ledger [ledger] :src (ev/tip-src wt)
                                                         :facts {"design" [(rf/write-project-facts! "p" "review.design"
                                                                                                   (ev/design-facts (:design design)))]}})]
            (is (= :read (:status design-reading)) (pr-str (:error design-reading)))
            (is (= :read (:status review-reading)) (pr-str (:error review-reading)))
            (is (some? (get-in design-reading [:digests "sim.board/render"])))
            (is (= (get-in review-reading [:digests "sim.board/render"])
                   (get-in design-reading [:digests "sim.board/render"]))
                "the review and the design reading fingerprint unchanged code alike, so a verdict
                 traced at one is valid in the other"))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))

(deftest a-name-only-a-role-gives-the-code-of-is-the-changes-once-that-code-is-gone
  ;; main's design has no element and no claim at sim.store: a role alone names a function there as
  ;; its player, so main's reading carries neither its digest nor a realization of it
  (let [home (str (fs/create-temp-dir {:prefix "nido-envision-home"}))
        wt   (str (fs/create-temp-dir {:prefix "nido-envision-wt"}))
        src  #(str (fs/path wt "src" "sim" %))]
    (try
      (fs/create-dirs (fs/path wt "src" "sim"))
      (spit (src "queue.clj") "(ns sim.queue \"The queue.\")\n(defn size \"How many.\" [q] (count q))\n")
      (spit (src "store.clj") "(ns sim.store \"The store.\")\n(defn put! \"Keeps one.\" [r] r)\n")
      (jj! wt "git" "init")
      (jj! wt "describe" "-m" "main")
      (jj! wt "bookmark" "create" "main" "-r" "@")
      (jj! wt "new")
      (fs/delete (src "store.clj"))
      (with-redefs [state/nido-root     (constantly home)
                    project/get-project (constantly {:design {:cmd (fukan-cmd) :spec-dirs ["canvas"]}})]
        (binding [design/*runner* run]
          (rf/fold-design! "p" {:roles {"keepers" {:doc "What keeps a run." :plays ["sim.store/put!"]}}})
          (let [design {:scope ["sim.queue"]
                        :design {:elements {"queue" {:doc "The queue." :code "sim.queue"}}}}
                rd     (ev/read! "p" "ws-1" wt intent design)
                owed   (set (keep #(when (= :unresolved (:why %)) (:id %)) (:designer (ev/route rd "ws-1" intent design))))]
            (is (nil? (:base-error rd)) (str (:base-error rd)))
            (is (some #{"sim.store/put!"} (map #(str/replace % #"^design:" "") (get-in rd [:flags :unresolved]))) (pr-str (:flags rd)))
            (is (= [] (:main-unresolved rd)) "main answered it")
            (is (= [] (:own-unresolved rd)) "the change did not bring it")
            (is (seq owed) (pr-str (:flags rd))))))
      (finally (fs/delete-tree home) (fs/delete-tree wt)))))
