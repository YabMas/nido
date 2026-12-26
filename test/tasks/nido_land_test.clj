;; test/tasks/nido_land_test.clj
(ns tasks.nido-land-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.work :as work]
   [nido.design.check :as design]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.review.cwd :as rcwd]
   [nido.session.change :as change]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]
   [nido.review.envision :as envision]
   [nido.review.implementation :as impl]
   [nido.ui.chat-change :as chat-change]
   [tasks.nido-design :as nido-design]
   [nido.boot.jobs]
   [tasks.nido-land :as land]))

(def ^:private a-design {:format :design :seq 4 :summary "s"})

(def ^:private real-project+ws rcwd/project+ws-from-cwd)

(defn- core-down
  "What a read of the core throws when no core answers."
  [& _]
  (client/value! {:unavailable {:message "the core daemon does not answer" :socket "/s"}} :states))

(defn- run
  "Drive the gate with both halves stubbed. `structure` defaults to nil = the project declares no
   design, which is what every standing-only case wants; `unplaced?` = the cwd belongs to no
   registered project. `named` stands for the read of which workstream
   has the session the cwd is the worktree of, made for real where it is given."
  [{:keys [named unplaced? session? design standing structure activation owed fabric outcome base args read based]}]
  (let [out (java.io.StringWriter.)]
    (binding [*out* out]
      (with-redefs [lifecycle/worktree-from-cwd (fn [g] g)
                    lifecycle/session-from-cwd (fn [& _] (when named {:project "nido" :session "s"}))
                    cws/turn-ws (constantly nil)
                    cws/of-session (or named cws/of-session)
                    rcwd/project+ws-from-cwd (if named real-project+ws (fn [_] (when session? [:nido "ws-1"])))
                    cws/latest-entry (fn [& _] design)
                    ;; `activation` is the ledger's newest :activated/:deactivated, nil for neither
                    cws/read-ws (fn [& _] {:entries (if activation [{:kind activation}] [])})
                    pipeline/of (fn [& _] {:next {:stage owed}})
                    standing/governing-design (fn [& _] design)
                    standing/of-design (constantly standing)
                    nido-design/coords (fn [_] (when-not unplaced? ["nido" "/wt"]))
                    ;; :files rides on the result — the check resolved the config to run, so
                    ;; the gate is handed where the declaration lives rather than re-resolving it
                    design/check (constantly (cond-> (or structure {:status :unmodelled})
                                               (and structure (not= :unmodelled (:status structure)))
                                               (assoc :files ["/wt/canvas/bands.clj"])))
                    ;; `fabric` is what the change's reading answers: nothing at stake by default
                    impl/read-change! (or read (constantly (or fabric {:tip {:status :read :nodes [] :flags {}}
                                                              :agenda {:claims [] :unaccounted []}})))
                    ;; what failed at the base already, and the newest review of the change as it is
                    impl/base-verdicts! (or based (constantly (or base {:pre {} :regress #{} :unknown #{}})))
                    impl/change (constantly {:base "b" :tip "t" :files []})
                    impl/outcome-of (constantly (if (contains? (or fabric {}) ::no-review) nil
                                                    (or outcome {:lens :answered :gaps []})))]
        [(apply land/check ":cwd" "/wt" args) (str out)]))))

(deftest a-worktree-whose-owner-cannot-be-read-does-not-pass
  (let [clear {:structure {:status :satisfied}}]
    (testing "no core answers whose worktree it is"
      (let [[code out] (run (assoc clear :named core-down))]
        (is (= 1 code))
        (is (str/includes? out "land:check REFUSED · the core could not be asked"))
        (is (str/includes? out "the core daemon does not answer") "naming the reason")
        (is (str/includes? out "once the core answers") "and the way out")
        (is (not (str/includes? out "is no nido session")) "it is not taken for nobody's")
        (is (= 1 (count (re-seq #"could not be asked" out))) "said once, whatever number of questions met it")
        (is (str/includes? out "the code obeys nido's declared design") "what needs no core is still answered")))
    (testing "the core goes away after it named the workstream"
      (let [[code out] (run (assoc clear :named (let [n (atom 0)]
                                                  (fn [& _] (if (= 1 (swap! n inc)) "ws-1" (core-down))))
                                   :design a-design :standing {:cleared? true :cleared-by 5}))]
        (is (= 1 code) "each question asks, and one unanswered refuses")
        (is (str/includes? out "land:check REFUSED · the core could not be asked"))))
    (testing "a worktree the core says no workstream owns still passes"
      (let [[code out] (run (assoc clear :named (constantly nil)))]
        (is (= 0 code))
        (is (str/includes? out "is no nido session"))))))

;; ── Recording a landing ─────────────────────────────────────────────────────

(def ^:private sha "0123456789abcdef0123456789abcdef01234567")

(defn- core-answering
  "A stand-in for telling the core of a merge, noting in `calls` that it took it: `answer` is
   :takes-it, :refuses, or :away where it cannot be reached."
  [answer calls]
  (fn [& _]
    (case answer
      :takes-it (do (swap! calls conj [:core]) true)
      :refuses  false
      :away     (throw (ex-info "the core daemon does not answer" {})))))

(defn- record-run
  "Drive the landing record with the repository and the ledger stubbed. `held?` is whether origin's
   main holds the tip, and `design` the newest design (default `a-design`; pass nil for none).
   Returns [exit-code output calls], calls being the writes in the order made."
  [{:keys [held? standing closed? once-result fetch-fails? ws root append-fails? design args owner core]
    :or {design a-design owner [:nido "ws-1"]}}]
  (let [out   (java.io.StringWriter.)
        calls (atom [])
        tmp   (or root (str (fs/create-temp-dir)))]
    (binding [*out* out]
      (with-redefs [core/nido-root (constantly tmp)
                    work/core-merged! (if core (core-answering core calls) work/core-merged!)
                    lifecycle/worktree-from-cwd (fn [g] g)
                    rcwd/project+ws-from-cwd (fn [_] owner)
                    rcwd/session-ws (if (fn? owner) owner (fn [_] owner))
                    jj/jj! (fn [_ & args]
                             (cond
                               (= ["git" "remote" "list"] (vec args))
                               {:exit 0 :out "origin git@github.com:YabMas/nido.git\n"}
                               (= ["git" "fetch" "--remote" "origin"] (vec args))
                               (if fetch-fails? {:exit 1 :err "Error: failed to connect"} {:exit 0 :out ""})
                               (= "log" (first args)) {:exit 0 :out "feat: land it\n"}
                               :else {:exit 0 :out ""}))
                    change/one-commit (fn [_ rev] (when (= rev (change/tip-of "@")) sha))
                    land/resolve-rev (fn [_ rev]
                                       (when held?
                                         (let [id (str/replace rev " & ::main@origin" "")]
                                           (if (str/starts-with? sha id) sha id))))
                    cws/latest-entry (fn [& _] design)
                    standing/governing-design (fn [& _] design)
                    standing/of-design (constantly standing)
                    cws/read-ws (fn [& _] (or ws {:id "ws-1"}))
                    cws/closure (fn [_] (when closed? {:outcome :done}))
                    cws/close! (fn [& args] (swap! calls conj [:close args]) {})
                    cws/append-entry-once! (fn [_ _ entry content same?]
                                             (when append-fails? (throw (ex-info "disk full" {})))
                                             (swap! calls conj [:append entry (read-string content) same?])
                                             (or once-result {:appended "/e/0009-merged.edn"}))]
        [(apply land/record ":cwd" "/wt" args) (str out) @calls]))))

(deftest a-landing-is-recorded-only-once-main-holds-the-tip
  (let [[code out calls] (record-run {:held? false :standing {:cleared? true}})]
    (is (= 1 code))
    (is (str/includes? out "origin's main does not hold the worktree's tip 0123456789ab"))
    (is (str/includes? out "jj git push -b main") "and the way out is the push")
    (is (empty? calls) "nothing is closed or appended")))

(deftest a-landing-is-not-recorded-when-origin-cannot-be-fetched
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true} :fetch-fails? true})]
    (is (= 1 code))
    (is (str/includes? out "origin could not be fetched"))
    (is (str/includes? out "failed to connect") "and says what the fetch answered")
    (is (empty? calls) "nothing is closed or appended on a stale reading of main")))

(deftest a-recording-the-core-cannot-answer-refuses-and-names-the-way-out
  (let [down      (fn [& _] (throw (ex-info "the core daemon does not answer" {:core :unreachable})))
        refused?  (fn [[code out calls] why]
                    (is (= 1 code))
                    (is (str/includes? out (str "land:record REFUSED · " why)))
                    (is (str/includes? out "the core daemon does not answer") "naming the reason")
                    (is (str/includes? out "then run this again") "and the way out")
                    (is (empty? calls) "nothing is closed or appended"))]
    (testing "while it reads the design"
      (let [real @#'land/design-read]
        (with-redefs [land/design-read (fn [& args]
                                         (with-redefs [standing/governing-design down] (apply real args)))]
          (refused? (record-run {:held? true :standing {:cleared? true}})
                    "the workstream's design could not be read"))))
    (testing "while it reads the design's standing"
      (let [real @#'land/design-read]
        (with-redefs [land/design-read (fn [& args]
                                         (with-redefs [standing/of-design down] (apply real args)))]
          (refused? (record-run {:held? true :standing {:cleared? true}})
                    "the workstream's design could not be read"))))
    (testing "while it reads which workstream owns the worktree"
      (refused? (record-run {:held? true :standing {:cleared? true} :owner down})
                "the workstream that owns /wt could not be read"))
    (testing "a worktree the core says none owns is still told so"
      (let [[code out _] (record-run {:held? true :owner nil})]
        (is (= 1 code))
        (is (str/includes? out "/wt is in no open workstream's worktree"))))))

(deftest a-landing-whose-owner-cannot-be-read-is-not-called-unowned
  (let [run (fn [owner]
              (let [out (java.io.StringWriter.)]
                (binding [*out* out]
                  (with-redefs [lifecycle/worktree-from-cwd (fn [g] g)
                                rcwd/owner        owner
                                rcwd/session-ws   owner
                                nido.platform.enclosure.container/runtime? (constantly true)
                                land/prepare-and-gate!  (fn [& _] [nil {:outcome :landed :commit sha :flaky [] :ms {}} false])
                                land/keep-hand-landing! (fn [& _])]
                    [(land/land ":cwd" "/wt") (str out)]))))]
    (let [[code out] (run (fn [_] (throw (ex-info "the core daemon does not answer" {}))))]
      (is (= 1 code) "the landing is on main and unrecorded, so it does not end as a success")
      (is (str/includes? out "land:record REFUSED"))
      (is (str/includes? out "the core daemon does not answer"))
      (is (str/includes? out "the services' upgrade onto it is owed") "and the services are put onto it all the same"))
    (let [[code out] (run (constantly nil))]
      (is (= 0 code))
      (is (str/includes? out "no workstream owns /wt, so no landing is recorded")))))

(deftest a-landing-is-recorded-only-while-its-design-stands
  (let [[code out calls] (record-run {:held? true :standing {:cleared? false}})]
    (is (= 1 code))
    (is (str/includes? out "newest design at entry 4 does not stand"))
    (is (empty? calls))))

(deftest a-landing-is-recorded-whatever-its-design-says-once-the-recipe-is-deactivated
  (let [[code out calls] (record-run {:held? true :standing {:cleared? false}
                                      :ws {:id "ws-1" :entries [{:kind :activated} {:kind :deactivated}]}})
        [[_ _ landing]] calls]
    (is (= 0 code) out)
    (is (= [:append :close] (mapv first calls)))
    (is (not (contains? landing :design)) "the :merged cites no design")))

(deftest a-landing-short-of-a-confirmed-premise-is-refused-by-name
  ;; A buildable design whose premise no design round confirmed stands — it is not "does not
  ;; stand" — and the refusal names the premise and sends the agent to bb nido:review:design.
  (let [[code out calls] (record-run {:held? true
                                      :standing {:cleared? false :buildable? true
                                                 :premises {:unconfirmed ["c-7"]}}})]
    (is (= 1 code))
    (is (str/includes? out "REFUSED · premise-unconfirmed"))
    (is (str/includes? out "c-7"))
    (is (str/includes? out "bb nido:review:design"))
    (is (not (str/includes? out "entry 4 does not stand")))
    (is (empty? calls))))

(deftest a-recorded-landing-names-its-commit-then-closes-the-workstream
  ;; Appended first: a landing's :merged never follows its close, so none can
  ;; follow the gate that close lets open.
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true}})
        [[first-write entry landing same?] [second-write]] calls]
    (is (= 0 code))
    (is (= [:append :close] [first-write second-write]) "appended first, closed after")
    (is (= {:kind :merged} entry))
    (is (= {:format :merged :commit sha :url (str "https://github.com/YabMas/nido/commit/" sha)
            :title "feat: land it" :design {:seq 4}}
           landing))
    (is (and (same? {:commit sha}) (not (same? {:commit "another"}))) "keyed on the commit")
    (is (str/includes? out "is recorded"))))

(deftest a-landing-with-no-design-is-recorded-citing-none
  ;; land:check lets a design-less branch land, so the record must not strand it.
  (let [[code out calls] (record-run {:held? true :design nil})
        [[_ _ landing] [_ [_ _ outcome]]] calls]
    (is (= 0 code))
    (is (= [:append :close] (mapv first calls)))
    (is (not (contains? landing :design)) "the :merged cites no design")
    (is (= :done outcome))
    (is (str/includes? out "is recorded"))))

(deftest a-re-run-on-a-closed-workstream-writes-nothing-and-is-refused
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true} :closed? true})]
    (is (= 1 code) "the landing it was run for may be unrecorded, so it does not end as a success")
    (is (empty? calls) "neither closed again nor appended after its close")
    (is (str/includes? out "in no open workstream's worktree"))))

(deftest a-run-in-a-turn-records-on-the-open-workstream-it-stands-in-alone
  ;; the turn's own workstream is named whether it is open or not, and wherever the turn moved to
  (let [ran (fn [there]
              (let [out (java.io.StringWriter.)]
                (binding [*out* out]
                  (with-redefs [core/nido-root (constantly (str (fs/create-temp-dir)))
                                cws/turn-ws (constantly [:nido "ws-1"])
                                lifecycle/worktree-from-cwd identity
                                lifecycle/session-from-cwd (constantly {:project "nido" :session "s"})
                                cws/of-session (constantly there)
                                jj/fetch-origin! (constantly {:exit 1 :err "asked for"})]
                    [(land/record ":cwd" "/wt" ":commit" sha) (str out)]))))]
    (let [[code out] (ran nil)]
      (is (= 1 code))
      (is (str/includes? out "in no open workstream's worktree")))
    (is (str/includes? (second (ran "ws-1")) "asked for") "an open one goes on to ask main")))

(deftest a-landing-goes-by-its-full-commit-id-however-it-was-named
  (let [root  (str (fs/create-temp-dir))
        opts  {:held? true :standing {:cleared? true} :root root}
        short (subs sha 0 10)
        [code _ calls] (record-run (assoc opts :args [":commit" short]))]
    (is (= [0 sha] [code (:commit (nth (first calls) 2))]))
    (with-redefs [cws/every-entry-of (constantly [{:commit sha}])]
      (doseq [args [[":commit" sha] [":commit" short] []]]
        (is (= [:close] (mapv first (nth (record-run (assoc opts :args args)) 2))) "never a second :merged")))))

(deftest a-re-run-on-a-closed-workstream-still-has-to-show-its-landing
  (doseq [[why case] {"main does not hold the tip" {:held? false :standing {:cleared? true}}
                      "origin cannot be fetched"   {:held? true :standing {:cleared? true} :fetch-fails? true}
                      "the design does not stand"  {:held? true :standing {:cleared? false}}}]
    (let [[code out calls] (record-run (assoc case :closed? true))]
      (is (= 1 code) why)
      (is (str/includes? out "REFUSED") why)
      (is (empty? calls) why))))

(deftest a-commit-given-by-an-id-that-reads-as-a-number-is-recorded-as-given
  (doseq [id ["0000012300000123000001230000012300000123"
              "1e11111111111111111111111111111111111111"
              "1234567890123456789012345678901234567890"]]
    (let [[code _ calls] (record-run {:held? true :standing {:cleared? true} :args [":commit" id]})]
      (is (= 0 code))
      (is (= id (:commit (nth (first calls) 2)))))))

(deftest a-failed-append-still-closes
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true} :append-fails? true})]
    (is (= 0 code))
    (is (= [:close] (mapv first calls)))
    (is (str/includes? out "not recorded"))))

(deftest a-failed-append-is-not-tried-again-by-a-later-run
  ;; A queued landing whose close failed is recorded again; its :merged is not attempted again.
  (let [root (str (fs/create-temp-dir))
        opts {:held? true :standing {:cleared? true} :root root}]
    (record-run (assoc opts :append-fails? true))
    (with-redefs [cws/every-entry-of (constantly [])]
      (let [[code out calls] (record-run opts)]
        (is (= [0 [:close]] [code (mapv first calls)]))
        (is (str/includes? out "not recorded"))))
    (with-redefs [cws/every-entry-of (constantly [{:commit sha}])]
      (let [[code out calls] (record-run opts)]
        (is (= [0 [:close]] [code (mapv first calls)]))
        (is (str/includes? out "already on the ledger"))))))

(deftest a-landing-recorded-again-over-a-merged-it-cannot-read-names-the-entry
  (let [root (str (fs/create-temp-dir))]
    (with-redefs [core/nido-root (constantly root)]
      (let [{:keys [id]} (cws/create! :nido {:external-refs []})
            again #(with-out-str
                     (#'land/append-merged! :nido (cws/read-ws :nido id) {:format :merged :commit sha :url sha :title "t"}
                                            "/wt" {:outcome :done} false))
            _     (again)
            n     (:seq (last (:entries (cws/read-ws :nido id))))]
        (run! #(reset! % {}) [@#'entry/texts @#'entry/parsed-cache])
        (let [out (with-redefs [client/entry-contents (constantly {:entries {}})] (again))]
          (is (str/includes? out (str "Entry " n " of " id ", a :merged, could not be read")))
          (is (not (str/includes? out "is not on the ledger")))
          (is (str/includes? out (str "bb nido:land:record :project nido :ws " id " :commit " sha))))
        (is (= 1 (count (cws/entries-of :nido id :merged))))
        (is (= "" (again)) "read again, it is found")))))

;; ── Recording a landing by name ─────────────────────────────────────────────

;; Whether the stubbed ledger's append lock is held.
(def ^:private ^:dynamic *locked* false)

(defn- named-run
  "Fail the append of a landing recorded at /wt on a ledger ending at seq 5, then record it by name
   over the ledger `after` leaves behind it: [exit-code output calls]. `kept?` false drops what the
   first run kept, `held?` false has main not hold the commit, `merged` is the seq of a :merged the
   ledger holds, `queued?` has the first run a queued landing's, `short?` the first run given an
   abbreviated commit, `fails?` has the named run's append of the :merged fail too, `shut?` its append of the close, `core` is what
   the core answers the merge (`core-answering`). A :closed in
   `after` is the landing's own unless it says otherwise."
  [{:keys [after kept? held? merged queued? short? fails? shut? args core] :or {kept? true held? true core :takes-it}}]
  (let [root  (str (fs/create-temp-dir))
        calls (atom [])
        first-run {:held? true :standing {:cleared? true} :root root :append-fails? true
                   :ws {:id "ws-1" :entries [{:kind :design :seq 5}]}
                   :args (when short? [":commit" (subs sha 0 10)])}
        w     {:id "ws-1" :entries (into [{:kind :design :seq 5}] after)}
        out   (java.io.StringWriter.)]
    (if queued?
      (with-redefs [land/record (fn [& _] (#'land/record-at "/wt" sha (fn [& _] false)))] (record-run first-run))
      (record-run first-run))
    (when-not kept? (fs/delete-tree root))
    (binding [*out* out]
      (with-redefs [core/nido-root (constantly root)
                    nido.platform.config/read-projects (constantly {"nido" {:directory "/src/nido"}})
                    rcwd/owner (fn [_] (throw (ex-info "a named run asks no directory" {})))
                    jj/fetch-origin! (fn [dir] (is (= "/src/nido" dir)) {:exit 0})
                    land/resolve-rev (fn [_ _] (when held? sha))
                    cws/read-ws (fn [_ id] (when (= "ws-1" id) w))
                    cws/entries-of (fn [_ _ kind]
                                     (case kind
                                       :merged (if merged [{:commit sha :seq merged}] [])
                                       :closed (for [e after :when (= :closed (:kind e))]
                                                 (merge {:outcome :done} (dissoc e :kind)))))
                    cws/appending! (fn [p id f]
                                     (binding [*locked* true]
                                       (f {:w w :append! (fn [{:keys [kind] :as e} c]
                                                           (when (if (= :merged kind) fails? shut?)
                                                             (throw (ex-info "still full" {})))
                                                           (let [{:keys [outcome design] :as said} (read-string c)]
                                                             (swap! calls conj (if (= :closed kind)
                                                                                 [:close [p id outcome (:seq design)]]
                                                                                 [:append e said]))))})))
                    ;; the ledger may move once the lock is let go, so the merge is told under it
                    work/core-merged! (fn [& args] (is *locked*) (apply (core-answering core calls) args))
                    cws/close! (fn [& _] (throw (ex-info "a close of its own lock" {})))]
        [(apply land/record (or args [":project" "nido" ":ws" "ws-1" ":commit" sha])) (str out) @calls]))))

(deftest a-named-run-completes-what-the-first-one-left-undone
  (testing "the workstream closed and nothing came after: the :merged is appended as it was kept"
    (let [[code out calls] (named-run {:after [{:kind :closed :seq 6}]})]
      (is (= 0 code) out)
      (is (= [[:append {:kind :merged}
               {:format :merged :commit sha :url (str "https://github.com/YabMas/nido/commit/" sha)
                :title "feat: land it" :design {:seq 4}}]]
             calls))))
  (testing "first recorded by an abbreviated commit"
    (let [[code out calls] (named-run {:short? true :after [{:kind :closed :seq 6}]})]
      (is (= [0 [:append]] [code (mapv first calls)]) out)))
  (testing "a queued landing the core closed"
    (let [[code out calls] (named-run {:queued? true :after [{:kind :landing :seq 6} {:kind :closed :seq 7}]})]
      (is (= [0 [:append]] [code (mapv first calls)]) out)))
  (testing "the close is owed too"
    (let [[code _ calls] (named-run {:after [{:kind :landing :seq 6}]})]
      (is (= [0 [:append :core :close]] [code (mapv first calls)]))
      (is (= [:nido "ws-1" :done nil] (second (last calls))))))
  (testing "a queued landing's close is the core's to write"
    (let [[code out calls] (named-run {:after [] :queued? true})]
      (is (= [0 [:append]] [code (mapv first calls)]))
      (is (str/includes? out "it stays open")))))

(deftest a-named-run-completes-a-landing-on-a-ledger-the-core-holds
  (let [root (str (fs/create-temp-dir))]
    (with-redefs [core/nido-root (constantly root)
                  nido.platform.config/read-projects (constantly {"nido" {:directory "/src/nido"}})
                  jj/fetch-origin! (constantly {:exit 0})
                  land/resolve-rev (fn [_ _] sha)]
      (let [{:keys [id]} (cws/create! :nido {:external-refs []})
            kinds  #(mapv :kind (:entries (cws/read-ws :nido id)))
            named  #(let [code (atom nil)
                          out  (with-out-str (reset! code (land/record ":project" "nido" ":ws" id ":commit" sha)))]
                      [@code out])
            before (count (kinds))]
        (with-redefs [cws/append-entry-once! (fn [& _] (throw (ex-info "disk full" {})))]
          (with-out-str
            (#'land/append-merged! :nido (cws/read-ws :nido id) {:format :merged :commit sha :url sha :title "t"}
                                   "/wt" {:outcome :done} false)))
        (is (= before (count (kinds))) "the first run's append failed, and it died before its close")
        (let [[code out] (named)]
          (is (= 0 code) out)
          (is (= [:merged :closed] (subvec (kinds) before))))
        (is (= 0 (first (named))) "run again")
        (is (= [:merged :closed] (subvec (kinds) before)) "it writes nothing more")))))

(def ^:private recordings
  "What a recording writes, says and exits with, by where the ledger stands, whether the append of
   the :merged works and whether the core takes the merge. REFUSED leaves nothing recorded, or
   nothing a run may still write; INCOMPLETE leaves half, and names what writes the rest, if anything may."
  (let [merged [{:kind :merged :seq 6}]
        closed [{:kind :closed :seq 6}]]
    ;; run, ledger, append works?, core → writes, word, exit code
    [[:named {:after []}                         true  :takes-it [:append :core :close] "ok"         0]
     [:named {:after []}                         false :takes-it [:core :close]         "INCOMPLETE" 1]
     [:named {:after []}                         true  :refuses  [:append]              "INCOMPLETE" 1]
     [:named {:after []}                         true  :away     [:append]              "INCOMPLETE" 1]
     [:named {:after []}                         false :away     []                     "REFUSED"    1]
     [:named {:after merged :merged 6}           true  :takes-it [:core :close]         "ok"         0]
     [:named {:after merged :merged 6}           true  :away     []                     "INCOMPLETE" 1]
     [:named {:after [] :queued? true}           true  :away     [:append]              "ok"         0]
     [:named {:after [] :queued? true}           false :away     []                     "REFUSED"    1]
     [:named {:after merged :merged 6 :queued? true} true :away  []                     "ok"         0]
     [:named {:after closed}                     true  :away     [:append]              "ok"         0]
     [:named {:after closed}                     false :away     []                     "INCOMPLETE" 1]
     [:plain {}                                  true  :takes-it [:append :core :close] "ok"         0]
     [:plain {}                                  false :takes-it [:core :close]         "ok"         0]
     [:plain {}                                  true  :away     [:append :close]       "ok"         0]
     [:plain {}                                  false :away     [:close]               "ok"         0]
     [:plain {:closed? true}                     true  :takes-it []                     "REFUSED"    1]]))

(deftest every-recording-writes-says-and-exits-as-the-table-has-it
  (doseq [[run opts appends? core writes word exit :as row] recordings]
    (let [[code out calls]
          (if (= :named run)
            (named-run (assoc opts :fails? (not appends?) :core core))
            (record-run (assoc opts :held? true :standing {:cleared? true} :append-fails? (not appends?) :core core)))]
      (is (= [writes exit] [(mapv first calls) code]) (pr-str row))
      (is (= [word] (distinct (map second (re-seq #"land:record (ok|INCOMPLETE|REFUSED) ·" out)))) (pr-str row out))
      (when (or (and (= "INCOMPLETE" word) (seq writes)) (and (= :named run) (not appends?)))
        (is (str/includes? out (str "bb nido:land:record :project nido :ws ws-1 :commit " sha))
            "names the run that completes it")))))

(def ^:private standings
  "What a named run answers by what the ledger holds of the landing and whether work followed it:
   [:merged held?, the close since, work since?] → writes, word, exit code; `:queued` is that where a
   queued landing's differs, its close being the queue's."
  {[true  nil      false] {:run [[:core :close] "ok" 0] :queued [[] "ok" 0]}
   [true  nil      true]  {:run [[] "INCOMPLETE" 1]     :queued [[] "ok" 0]}
   [true  :own     false] {:run [[] "ok" 0]}
   [true  :own     true]  {:run [[] "ok" 0]}
   [true  :another false] {:run [[] "ok" 0]}
   [true  :another true]  {:run [[] "ok" 0]}
   [false nil      false] {:run [[:append :core :close] "ok" 0] :queued [[:append] "ok" 0]}
   [false nil      true]  {:run [[] "REFUSED" 1]}
   [false :own     false] {:run [[:append] "ok" 0]}
   [false :own     true]  {:run [[] "INCOMPLETE" 1]}
   [false :another false] {:run [[] "INCOMPLETE" 1]}
   [false :another true]  {:run [[] "INCOMPLETE" 1]}})

(deftest a-named-run-answers-every-standing-of-the-ledger
  (is (= (set (for [m [true false] c [nil :own :another] l [true false]] [m c l])) (set (keys standings))))
  (doseq [[[held? close later?] {:keys [run queued]}] standings
          queued?      [false true]
          closed       (case close
                         nil      [nil]
                         :own     [{:kind :closed}]
                         :another [{:kind :closed :outcome :dismissed} {:kind :closed :by :person}
                                   {:kind :closed :design {:seq 9}}])
          [work & since] (if later?
                           (into [[[{:kind :design}] nil]]
                                 (when closed [[nil [{:kind :reopened}]]
                                               [nil [{:kind :reopened} {:kind :closed :outcome :dismissed}]]]))
                           [[nil nil]])
          :let [entries (->> (concat (when held? [{:kind :merged}]) work (when closed [closed]) (first since))
                             (map-indexed (fn [i e] (assoc e :seq (+ 6 i)))) vec)
                [code out calls] (named-run (cond-> {:after entries :queued? queued?} held? (assoc :merged 6)))
                [writes word exit] (or (when queued? queued) run)
                said (pr-str entries queued? out)]]
    (is (= [writes exit] [(mapv first calls) code]) said)
    (is (= [word] (map second (re-seq #"land:record (ok|INCOMPLETE|REFUSED) ·" out))) said)
    (is (= (pos? exit) (str/includes? out "no run can write")) said)
    (is (= (and (pos? exit) (nil? closed) (not queued?))
           (str/includes? out "bb nido:workstream:close :project nido :ws-id ws-1 :outcome done"))
        (str "names the verb that closes a workstream work left open: " said))))

(deftest a-close-that-could-not-be-appended-is-written-by-the-next-named-run
  (let [[code out calls] (named-run {:after [] :shut? true})]
    (is (= [1 [:append :core]] [code (mapv first calls)]))
    (is (str/includes? out "land:record INCOMPLETE"))
    (is (str/includes? out (str "bb nido:land:record :project nido :ws ws-1 :commit " sha)))))

(deftest a-close-the-core-did-not-take-is-written-by-the-next-named-run
  (let [[_ out calls] (named-run {:after [] :core :away})]
    (is (= [:append] (mapv first calls)))
    (is (str/includes? out "the core did not take the merge, so the close is not written")))
  (let [[code _ calls] (named-run {:after [{:kind :merged :seq 6}] :merged 6})]
    (is (= [0 [:core :close]] [code (mapv first calls)]))))

(deftest a-named-run-never-writes-a-second-record-of-one-landing
  (let [[code _ calls] (named-run {:merged 6 :after [{:kind :merged :seq 6} {:kind :closed :seq 7}]})]
    (is (= [0 []] [code calls])))
  (let [[code _ calls] (named-run {:merged 6 :after [{:kind :merged :seq 6}]})]
    (is (= [0 [:core :close]] [code (mapv first calls)]) "only the close was missing")))

(deftest a-named-run-that-can-show-no-landing-writes-nothing
  (doseq [[why opts said] [["nothing was kept" {:kept? false} "kept no landing"]
                           ["main does not hold it" {:held? false} "does not hold"]
                           ["no such workstream" {:args [":project" "nido" ":ws" "ws-9" ":commit" sha]} "no workstream ws-9"]
                           ["no such project" {:args [":project" "other" ":ws" "ws-1" ":commit" sha]} "no checkout for other"]
                           ["a name in part" {:args [":ws" "ws-1" ":commit" sha]} "named by its project"]]]
    (let [[code out calls] (named-run opts)]
      (is (= 1 code) why)
      (is (str/includes? out "land:record REFUSED") why)
      (is (str/includes? out said) why)
      (is (empty? calls) why))))

(deftest a-failure-names-the-command-that-completes-the-landing
  (let [full (str "bb nido:land:record :project nido :ws ws-1 :commit " sha)
        root (str (fs/create-temp-dir))
        opts {:held? true :standing {:cleared? true} :root root}]
    (is (str/includes? (second (record-run (assoc opts :append-fails? true))) full) "a failed append")
    (let [real record-run]
      (with-redefs [land/record-merge-in-core! (fn [& _] (throw (ex-info "no close" {})))]
        (let [[code out _] (real opts)]
          (is (= 1 code))
          (is (str/includes? out full) "a failed close"))))
    (let [[code out calls] (record-run (assoc opts :owner nil))]
      (is (= [1 []] [code calls]))
      (is (str/includes? out full) "a plain re-run from the closed workstream's worktree"))))

(deftest a-queued-landing-is-ended-over-a-failed-append
  ;; The :merged is appended once and best-effort: a queued landing whose append failed is ended
  ;; all the same, and nothing tries the append again.
  (doseq [fails? [true false]]
    (let [ended (atom 0) code (atom nil)]
      (with-redefs [land/record (fn [& _] (reset! code (#'land/record-at "/wt" sha (fn [& _] (swap! ended inc) true))) @code)]
        (let [[_ _ calls] (record-run {:held? true :standing {:cleared? true} :append-fails? fails?})]
          (is (= (if fails? [0 1 []] [0 1 [:append]]) [@code @ended (mapv first calls)])))))))

(deftest a-standing-approved-design-lands
  ;; A grant written before grants were refused still decides the design it names.
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decided? true :cleared? true :approved-by 7}})]
    (is (zero? code))
    (is (str/includes? out "ok"))
    (is (str/includes? out "approved at entry 7"))))

(deftest a-cleared-design-lands-without-a-grant
  ;; No design gets a grant any more, so a gate asking :decided? would refuse
  ;; every design a round cleared.
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :decided? false
                                    :cleared? true :cleared-by 6}})]
    (is (zero? code))
    (is (str/includes? out "cleared at entry 6"))))

(deftest a-cleared-design-nobody-granted-lands
  ;; The arc let it through on a clearance, so refusing it here as unapproved
  ;; would ask for a grant nothing can write.
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :decided? false
                                    :cleared? true :cleared-by 8}})]
    (is (zero? code))
    (is (str/includes? out "cleared at entry 8"))))

(deftest a-workstream-with-no-design-lands
  ;; Most have none — scratch workstreams, pickups mid-flight — and a gate that
  ;; demanded one of every branch would stop the work that has not reached a
  ;; design yet, which is not what this is for.
  (let [[code out] (run {:session? true :design nil})]
    (is (zero? code))
    (is (str/includes? out "design record holds nothing")
        "the workstream's design RECORD, named as a record — the project's declared
         design is the other subject on this gate and used to be called a structure
         only so the two lines could not be confused")))

(deftest an-activated-workstream-with-no-design-is-refused
  ;; It runs nido's recipe, so it owes a design; landing it without one is the skip this refuses.
  (let [[code out] (run {:session? true :design nil :activation :activated :owed :write-baseline})]
    (is (= 1 code))
    (is (str/includes? out "REFUSED · no-design"))
    (is (str/includes? out "owed write-baseline") "names the stage the ledger owes, not a guess"))
  (testing "a deactivated one is waived, as a person said"
    (let [[code out] (run {:session? true :design nil :activation :deactivated})]
      (is (zero? code))
      (is (str/includes? out "deactivated")))))

(deftest the-chat-reads-a-check-refusal-as-the-check-printed-it
  ;; The dashboard's reader and the gate share a grammar only by what one prints and the other
  ;; reads: fed what check itself printed, the outcome carries the refusal's headline, its detail
  ;; and its way out.
  (let [[code out] (run {:session? true :design nil :activation :activated :owed :write-baseline})
        lines      (str/split-lines out)
        {:keys [blocks]} (#'chat-change/read-outcome (conj lines "publish exited · 1"))
        block      (some #(when (= "land:check REFUSED · no-design" (first %)) %) blocks)
        printed    #(some (fn [l] (when (str/includes? l %) l)) lines)]
    (is (= 1 code))
    (is (some? block) "the headline opens a block")
    (doseq [part ["nido's recipe runs on this workstream" "How to clear it:" "owed write-baseline"
                  "bb nido:review:design clear the design" "bb nido:deactivate"]]
      (is (some #{(printed part)} block) part))))

(deftest the-chat-reads-what-failed-after-a-push-as-the-landing-printed-it
  (let [out (with-out-str
              (#'land/report-restart! {:failed "the release did not serve" :way-out "bb nido:core:upgrade"}))
        o   (#'chat-change/read-outcome (conj (vec (cons "land pushed · 0123456789ab" (str/split-lines out)))
                                            "publish exited · 1"))]
    (is (= "0123456789ab" (:pushed o)))
    (is (= "the release did not serve" (:failed o)))))

(deftest a-cwd-that-is-no-session-lands
  (let [[code _] (run {:session? false})]
    (is (zero? code))))

(deftest a-tree-of-no-known-project-is-refused-and-says-why
  ;; [the-landing-wants-an-answered-lens]: not knowing whose tree it is, nothing was asked of it.
  (let [[code out] (run {:session? false :unplaced? true})]
    (is (= 1 code) out)
    (is (str/includes? out "/wt belongs to no project nido holds"))
    (is (str/includes? out "whether its code obeys a declared design cannot be told"))
    (is (str/includes? out "whether a review saw this change"))
    (is (str/includes? out "nido:project:add") "and how to clear it"))
  (testing "claims-check alone refuses it, whatever a review's outcome would say"
    (with-redefs [nido-design/coords (constantly nil)
                  impl/outcome-of    (constantly {:lens :answered :gaps []})]
      (let [code (atom nil)]
        (with-out-str (reset! code (land/claims-check "/wt" "/wt")))
        (is (= 1 @code)))))
  (testing "a landing reads it as a question not answered, never as the change refused"
    (let [f      (str (fs/path (fs/create-temp-dir) "report.edn"))
          [code] (run {:session? false :unplaced? true :args [":report" f]})]
      (is (pos? code))
      (is (= :interrupted (:outcome (#'land/check-answer {:exit code :report (edn/read-string (slurp f))})))))))

(deftest a-worktree-no-session-owns-is-still-its-projects
  (with-redefs [lifecycle/session-from-cwd (constantly nil)
                nido.platform.config/read-projects
                (constantly {"nido"  {:directory "/code/nido"}
                             "other" {:directory "/code/other"}})]
    (doseq [d ["/code/nido" "/code/nido/src" "/code/nido-worktrees/close-ui"]]
      (is (= ["nido" d] (nido-design/coords d))))
    (is (nil? (nido-design/coords "/tmp/a-copy-of-nido")) "elsewhere, nothing says whose it is")))

(deftest a-design-nothing-cleared-is-refused-and-told-how-to-clear-it
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :decided? false}})]
    (is (= 1 code))
    (is (str/includes? out "REFUSED"))
    (is (str/includes? out "not-cleared"))
    (is (str/includes? out "a round that proceeds clears it"))
    (is (not (str/includes? out "gate inbox")) "no grant at a gate clears a design")))

(deftest a-retracted-premise-is-refused-naming-the-entry-and-the-counterexample
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? false :decided? false
                                    :blocked {:reason :premise-retracted :seq 9
                                              :replaced-by 12
                                              :detail "the baseline at entry 2 was retracted by entry 9"}}})]
    (is (= 1 code))
    (is (str/includes? out "entry 9") "the entry responsible")
    (is (str/includes? out "found it FALSE") "and that this is not mere staleness")
    (is (str/includes? out "entry 12 corrects it") "and where to start from")))

(deftest a-retracted-goal-is-refused-and-told-to-restate-it
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? false :decided? false
                                    :blocked {:reason :goal-retracted :seq 7 :intent 1
                                              :detail "the design serves the goal at entry 1, retracted by entry 7"}}})]
    (is (= 1 code))
    (is (str/includes? out "entry 7") "the retraction responsible")
    (is (str/includes? out ":supersedes naming the retracted one") "and how to answer it")))

(deftest an-unreadable-ledger-refuses-rather-than-waving-through
  (let [[code out] (run {:session? true :design a-design
                         :standing {:indeterminate? true
                                    :blocked {:reason :unreadable-ledger
                                              :detail "an entry could not be read"}}})]
    (is (= 1 code))
    (is (str/includes? out "fails closed"))))

(deftest every-refusal-standing-can-produce-names-a-way-out
  ;; The rule this gate is built on: an agent told only that it is blocked will
  ;; guess or stop. A reason with no route is a wall.
  (let [way-out #'land/way-out]
    (doseq [reason [:premise-unconfirmed :premise-retracted :design-retracted :goal-retracted
                    :design-invalidated :premise-superseded
                    :no-premise :not-cleared :unreadable-ledger]]
      (let [txt (way-out {:reason reason :seq 3})]
        (is (not (str/includes? txt "No route recorded"))
            (str reason " must name what to do"))
        (is (< 40 (count txt)) (str reason " must say more than a sentence fragment"))))
    (testing "and an unrecognised one says so rather than pretending"
      (is (str/includes? (way-out {:reason :something-new}) "No route recorded")))))

;; ── the second question: does the code still obey the declared structure? ──────
;; Standing asks whether anyone still believes the premise this branch was written
;; against. Structure asks whether the branch left the codebase in the shape the
;; project says it has. A branch can pass one and fail the other in either
;; direction, so neither substitutes for the other.

(deftest a-project-with-no-declared-design-lands
  (let [[code out] (run {:session? true :design nil :structure {:status :unmodelled}})]
    (is (zero? code))
    (is (str/includes? out "declares no design")
        "one sentence, the seam's, shared by every terminal reading")))

(deftest code-that-broke-the-declared-structure-is-refused-with-the-offending-edge
  (let [[code out] (run {:session? true :design nil
                         :structure {:status :violated
                                     :violations [{:law "no undeclared edge"
                                                   :vars ["?from" "?to"]
                                                   :offenders [["a.b" "c.d"]]}]}})]
    (is (= 1 code))
    (is (str/includes? out "REFUSED"))
    (is (str/includes? out "from=a.b  to=c.d") "the finding, not just its count")
    (is (str/includes? out "canvas/bands.clj") "and where the declaration lives")))

(deftest a-structure-check-that-did-not-complete-refuses-rather-than-waving-through
  (let [[code out] (run {:session? true :design nil
                         :structure {:status :undecidable :error "a law would not compile"}})]
    (is (= 2 code) "distinct from a violation: nobody could tell, which is not a clean bill")
    (is (str/includes? out "did not complete"))
    (is (str/includes? out "Fix the checker"))))

(deftest both-questions-are-asked-even-when-the-first-one-refuses
  ;; An agent that has to discover its blockers one push at a time makes one trip
  ;; per blocker.
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :decided? false}
                         :structure {:status :violated
                                     :violations [{:law "no undeclared edge"
                                                   :vars ["?from" "?to"]
                                                   :offenders [["a.b" "c.d"]]}]}})]
    (is (= 1 code))
    (is (str/includes? out "not-cleared") "the standing refusal")
    (is (str/includes? out "from=a.b  to=c.d") "and the structural one, in the same run")))

;; ── The fabric, for this change ─────────────────────────────────────────────
;;
;; The third question: is what this change put at stake clear on the tree being landed? Read back
;; from the fabric's ledgers; nothing is judged here.

(def ^:private stands {:cleared? true :cleared-by 5})

(defn- fabric-reading [& rows]
  {:status :read :nodes (vec rows) :digests {}
   :flags {:compound [] :unaccounted [] :unformed [] :unresolved []}})

(defn- land-fabric [fabric]
  (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
        :fabric fabric}))

(deftest a-change-whose-every-claim-at-stake-is-live-lands
  (let [[code out] (land-fabric {:tip (fabric-reading {:node "c" :kind :claim :status :live})
                                 :agenda {:claims ["c"] :unaccounted []}})]
    (is (zero? code) out)
    (is (str/includes? out "land:check ok · the fabric holds every claim this change put at stake (1 — 0 failing on main already)"))))

(deftest a-passed-check-leaves-what-nothing-it-checked-rests-on
  (let [f    (str (fs/path (fs/create-temp-dir) "report.edn"))
        live (fn [id] {:node id :kind :claim :status :live})
        tip  (fabric-reading (live "at-stake") (live "premise") (live "moved/new-id") (live "theirs")
                             {:node "why" :kind :justification :status :holds :target "at-stake"
                              :premises ["premise"]})
        base (fabric-reading (live "at-stake") (live "moved/old-id"))
        ask  (fn [tip & [base]]
               (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                     :fabric {:base base :tip tip
                              :agenda {:claims ["at-stake" "moved/new-id"] :unaccounted []}}
                     :args [":report" f]}))
        left (fn [] (:left (edn/read-string (slurp f))))]
    (is (zero? (first (ask tip base))))
    (let [{:keys [elsewhere known]} (left)]
      (is (= #{"theirs"} elsewhere)
          "never the claims at stake, the arguments for them, or their premises")
      (is (= #{"at-stake" "premise" "moved/new-id" "moved/old-id" "theirs" "why"} known)
          "every id the tree or main names, a renamed claim's old one among them"))
    (is (zero? (first (ask (assoc tip :generics [{:generic "rule/every-one" :holder "rule"}])
                           (assoc base :generics [{:generic "rule/was" :holder "rule"}])))))
    (let [{:keys [elsewhere known] :as left} (left)
          objection (fn [id] (#'land/spoken-since? {:objections {}} {:objections {"r" id}} left))]
      (is (every? known ["rule/every-one" "rule/was"]) "a generic no claim is an instance of is named too")
      (is (not-any? elsewhere ["rule/every-one" "rule/was"]))
      (is (objection "rule/every-one") "so an objection to it has the check run again")
      (is (not (objection "rule/nobody-here-has"))))
    (is (zero? (first (ask tip))))
    (is (nil? (:known (left))) "nothing is said to be unknown where main was not read")
    (is (= 1 (first (ask (update-in tip [:nodes 0] assoc :status :due :root-cause true
                                    :why [{:because :no-valid-evidence}])))))
    (is (nil? (left)) "a check that refuses leaves nothing")))

(deftest a-reported-check-the-core-cannot-answer-is-no-answer-about-the-change
  (let [f      (str (fs/path (fs/create-temp-dir) "report.edn"))
        report (fn [opts]
                 (let [[code out] (run (merge {:named core-down :structure {:status :satisfied} :args [":report" f]} opts))]
                   (is (pos? code))
                   (is (= 1 (count (re-seq #"REFUSED · the core could not be asked" out))) "said once")
                   (#'land/check-answer {:exit code :report (edn/read-string (slurp f))})))]
    (let [{:keys [outcome cause words refusal]} (report {})]
      (is (= [:interrupted :unreadable] [outcome cause]) "it is tried again, not sent back as needing work")
      (is (str/includes? words "the core daemon does not answer") "naming the reason")
      (is (nil? refusal)))
    (is (= :needs-work (:outcome (report {:structure {:status :violated :findings []}})))
        "what refused it without the core refuses it still")))

(deftest a-check-that-dies-part-way-leaves-every-answer-before-it
  ;; [check-answers-kept-as-given]
  (let [f    (str (fs/path (fs/create-temp-dir) "report.edn"))
        dies (fn [standing]
               (is (thrown-with-msg? Exception #"the fabric went away"
                                     (run {:session? true :design a-design :standing standing :structure {:status :satisfied}
                                           :read (fn [& _] (throw (ex-info "the fabric went away" {})))
                                           :args [":report" f]})))
               (edn/read-string (slurp f)))
        answer (fn [report] (#'land/check-answer {:exit 1 :report report}))]
    (let [report (dies {:cleared? false})]
      (is (= [[:standing 1] [:structure 0] [:settled 0]] (map (juxt :check :code) (:checks report))))
      (is (str/includes? (:words report) "land:check REFUSED"))
      (is (= [:needs-work :check-refused] ((juxt :outcome :cause) (answer report)))))
    (let [report (dies stands)]
      (is (every? (comp zero? :code) (:checks report)))
      (is (nil? (:left report)))
      (is (= [:interrupted :unreadable] ((juxt :outcome :cause) (answer report)))
          "answers that all pass are no clear check when the last question never answered"))))

(deftest a-fabric-law-the-change-breaks-is-a-note-never-a-refusal
  (let [law {:structure :fukan.fabric.claim/Claim :law "every claim has an owner" :offenders [["c"] ["d"]]}
        [code out] (land-fabric {:tip (fabric-reading {:node "c" :kind :claim :status :live})
                                 :agenda {:claims ["c"] :unaccounted []}
                                 :laws {:own [law] :main [(assoc law :law "main's own")] :undecided []
                                        :attributed? true}})]
    (is (zero? code) out)
    (is (str/includes? out "land:check note · this change breaks a fabric law main does not: fukan.fabric.claim/Claim — every claim has an owner (2 offending: c, d)"))
    (is (not (str/includes? out "main's own")) "main's laws are not the landing's to note")
    (is (not (str/includes? out "REFUSED")))))

(deftest a-claim-at-stake-and-unjudged-on-this-tree-is-refused
  (let [[code out] (land-fabric {:tip (fabric-reading {:node "c" :kind :claim :status :due :root-cause true
                                                       :why [{:because :no-valid-evidence}]})
                                 :agenda {:claims ["c"] :unaccounted []}})]
    (is (= 1 code))
    (is (str/includes? out "REFUSED · what this change put at stake is not clear"))
    (is (str/includes? out "bb nido:review:loop"))))

;; ── asked again: a claim that passed, held back by a finding alone ───────────

(def ^:private passed-but-objected
  {:node "c" :kind :claim :status :due :root-cause true :passed true :why [{:because :rebutted :by ["rb"]}]})
(def ^:private failed {:node "c" :kind :claim :status :due :root-cause true
                       :why [{:because :failed} {:because :rebutted :by ["rb"]}]})
(def ^:private held-now {:node "c" :kind :claim :status :live})

(defn- ask-run
  "Run the check over a tip that reads as `rows`, and as `after` once the judge was asked. `answered`
   is what the judge records; `at-base` what main's tree says of what fails, by whether a judge was
   handed to it. `stage`, when given, is the rows the workstream's envisioned design reads as beside
   those. Returns {:code :out :asked :base-judged :left :claims}, `:left` what a passed check leaves
   and `:claims` what the report says of the claims question."
  [{:keys [rows after answered at-base agenda standing structure outcome stage activation]}]
  (let [asked (atom []) judged (atom [])
        f     (str (fs/path (fs/create-temp-dir) "elsewhere.edn"))
        agenda (or agenda {:claims ["c"] :unaccounted []})]
    (with-redefs [impl/judge-again! (fn [_ _ ids] (swap! asked conj (vec ids))
                                      (let [recorded (if (fn? answered) (answered) (or answered []))]
                                        {:recorded recorded :unanswered (if (seq recorded) [] (vec ids))}))
                  land/judge-ctx (fn [& _] {:judge ::judge})
                  envision/read! (fn [& _] (apply fabric-reading (concat (if (seq @asked) after rows) stage)))]
      (let [read-change (fn [_] {:base (fabric-reading held-now) :agenda agenda
                                 :tip (apply fabric-reading (if (seq @asked) after rows))})
            based       (fn [_ ids judge]
                          (when judge (swap! judged conj (vec ids)))
                          (if (seq ids) ((or at-base (constantly {:pre {} :regress #{} :unknown (set ids)})) judge)
                              {:pre {} :regress #{} :unknown #{}}))
            [code said] (run {:session? true :design (cond-> a-design stage (assoc :envisioned true))
                              :standing (or standing stands) :activation activation
                              :structure (or structure {:status :satisfied})
                              :outcome outcome :read read-change :based based :args [":report" f]})
            report      (edn/read-string (slurp f))]
        {:code code :out said :asked @asked :base-judged @judged
         :left   (:left report)
         :claims (first (filter #(= :claims (:check %)) (:checks report)))}))))

(deftest a-claim-only-a-finding-holds-back-is-asked-again-and-lands-when-it-holds
  (let [{:keys [code out asked left base-judged]}
        (ask-run {:rows [passed-but-objected] :after [held-now] :answered ["ev-1" "ev-2"]})]
    (is (zero? code) out)
    (is (= [["c"]] asked) "once, of exactly that claim")
    (is (empty? base-judged) "main is asked of nothing that holds here")
    (is (= #{"ev-1" "ev-2"} (:recorded left)) "what it recorded is left for the landing")
    (is (not (#'land/spoken-since? {:objections {}} {:objections {"ev-1" "c"}} left))
        "and is no objection made since the check")
    (is (#'land/spoken-since? {:objections {}} {:objections {"other" "c"}} left) "another's still is")))

(deftest a-claim-its-judge-finds-failing-lands-only-where-main-fails-it-too
  (let [base (fn [answer] (fn [judge] (if judge answer {:pre {} :regress #{} :unknown #{"c"}})))
        ask  #(ask-run {:rows [passed-but-objected] :after [failed] :answered ["ev-1"] :at-base (base %)})]
    (let [{:keys [code out base-judged left]} (ask {:pre {"c" "never did"} :regress #{} :unknown #{} :recorded ["b-1"]})]
      (is (zero? code) out)
      (is (= [["c"]] base-judged))
      (is (str/includes? out "1 failing on main already"))
      (is (= #{"ev-1" "b-1"} (:recorded left)) "both verdicts, at each tree"))
    (let [{:keys [code out]} (ask {:pre {} :regress #{"c"} :unknown #{}})]
      (is (= 1 code) "it held on main: this change broke it")
      (is (str/includes? out "c — the judge, asked again of this tree, found it failing")))
    (is (= 1 (:code (ask {:pre {} :regress #{} :unknown #{"c"}}))) "main's judge answered nothing")))

(deftest what-main-s-ledgers-answer-is-asked-of-nobody
  (let [{:keys [code base-judged]} (ask-run {:rows [passed-but-objected] :after [failed] :answered ["ev-1"]
                                             :at-base (constantly {:pre {"c" "never did"} :regress #{} :unknown #{}})})]
    (is (zero? code))
    (is (empty? base-judged))))

(deftest a-check-told-to-ask-nothing-leaves-the-claim-unjudged
  (let [asked  (atom 0)
        report (str (fs/path (fs/create-temp-dir) "report.edn"))]
    (with-redefs [impl/judge-again! (fn [& _] (swap! asked inc) {:recorded [] :unanswered []})]
      (let [[code] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                         :fabric {:tip (fabric-reading passed-but-objected) :agenda {:claims ["c"] :unaccounted []}}
                         :args [":ask" "false" ":report" report]})
            {:keys [checks]} (edn/read-string (slurp report))]
        (is (= 1 code))
        (is (zero? @asked) "the gate holds the merge lane, and waits for no judge in it")
        (is (= {:unjudged ["c"] :refuted [] :owed []}
               (select-keys (first (filter #(= :claims (:check %)) checks)) [:unjudged :refuted :owed]))
            "which sends the change back to be prepared, where the judge is asked")))))

(deftest only-what-refuses-the-change-is-reported-owed
  ;; [unanswered-question-is-no-refusal]: a verdict nobody gave is all that is missing in the first ones
  (let [due     (fn [id & whys] {:node id :kind :claim :status :due :root-cause true :why (vec whys)})
        p       (due "p" {:because :no-valid-evidence})
        waits   (fn [id & on] (assoc (due id {:because :premise-not-met :justification "j" :premises (vec on)}) :root-cause false))
        rely    (fn [& js] (assoc (due "rely" {:because :argument-not-met :justifications (vec js)}) :assumption true :root-cause false))
        arg     (fn [id status & {:as more}] (merge {:node id :kind :justification :target "rely" :premises ["g"] :status status} more))
        assumed (fn [& whys] (assoc (apply due "assumed" (map #(hash-map :because %) whys)) :assumption true))
        answer  (fn [rows]
                  (let [f (str (fs/path (fs/create-temp-dir) "report.edn"))
                        [code] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                                     :fabric {:tip (apply fabric-reading rows)
                                              :agenda {:claims (into [] (comp (filter #(= :claim (:kind %))) (remove :off-agenda) (map :node)) rows)
                                                       :unaccounted []}}
                                     :args [":report" f]})]
                    (is (= 1 code) "the check itself still holds the landing")
                    (#'land/check-answer {:exit code :report (edn/read-string (slurp f))})))]
    (doseq [[why rows] {"an assumption merely unaccepted" [p (assumed :unaccepted)]
                        "a claim waiting on the unjudged one, at any depth" [p (waits "c" "p") (waits "d" "c")]
                        "a claim waiting on a rely whose argument is unjudged" [(waits "c" "rely") (rely "j") (arg "j" :unjudged)]
                        "one waiting on such a rely the change never moved"
                        [(waits "c" "rely") (assoc (rely "j") :off-agenda true) (arg "j" :unjudged)]
                        "a waiting claim with an open finding of its own"
                        [p (update (waits "c" "p") :why conj {:because :rebutted :by ["rb"]})]}]
      (testing why (is (:unjudged (answer rows)))))
    (doseq [[why rows] {"a finding against an assumption" [p (assumed :unaccepted :rebutted)]
                        "a claim waiting on more than a verdict" [p (assumed :unaccepted) (waits "c" "p" "assumed")]
                        "a claim waiting on a rely whose argument is refuted"
                        [p (waits "c" "rely" "p") (rely "j") (arg "j" :rebutted :failed true)]
                        "a circle of premises" [p (waits "c" "d") (waits "d" "c")]}]
      (testing why (is (= [:needs-work :check-refused] ((juxt :outcome :cause) (answer rows))))))))

(deftest every-reason-fukan-gives-is-a-missing-verdict-or-a-refusal
  ;; [unanswered-question-is-no-refusal], over the reasons of fukan's liveness reading, one by one
  ;; and as the premise another claim waits on
  (let [row    (fn [id & {:as more}] (merge {:node id :kind :claim :status :due} more))
        arg    (fn [status & {:as more}] (merge {:node "j" :kind :justification :target "p" :premises [] :status status} more))
        behind (row "c" :why [{:because :premise-not-met :justification "k" :premises ["p"]}])
        answer (fn [rows]
                 (let [f (str (fs/path (fs/create-temp-dir) "report.edn"))
                       [code] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                                    :fabric {:tip (apply fabric-reading rows)
                                             :agenda {:claims (into [] (comp (filter #(= :claim (:kind %))) (map :node)) rows)
                                                      :unaccounted []}}
                                    :args [":report" f]})]
                   (is (= 1 code))
                   (#'land/check-answer {:exit code :report (edn/read-string (slurp f))})))
        p      (fn [because more] (merge (row "p" :why [(merge {:because because} (select-keys more [:justifications :premises :by]))])
                                         (dissoc more :justifications :premises :by)))]
    (doseq [[why rows] {:no-valid-evidence [(p :no-valid-evidence {:root-cause true})]
                        :rebutted          [(p :rebutted {:root-cause true :by ["rb"]})]
                        :argument-not-met  [(p :argument-not-met {:assumption true :justifications ["j"]}) (arg :unjudged)]
                        :premise-not-met   [(p :premise-not-met {:premises ["q"]})
                                            (row "q" :root-cause true :why [{:because :no-valid-evidence}])]}]
      (testing (str why ": a verdict is all that is missing")
        (is (:unjudged (answer rows)))
        (is (:unjudged (answer (conj rows behind))) "and behind a claim that waits on it")))
    (doseq [[why rows] {:failed             [(p :failed {:root-cause true})]
                        :broken             [(p :broken {:assumption true})]
                        :unanswered         [(p :unanswered {:computed true :root-cause true})]
                        "a rebutted assumption" [(p :rebutted {:assumption true :by ["rb"]})]
                        "a refuted argument"    [(p :argument-not-met {:assumption true :justifications ["j"]})
                                                 (arg :rebutted :failed true)]
                        "an instance of an element not built"
                        [(p :no-valid-evidence {:root-cause true :instance-of "g" :realized false})]
                        "a reason nido does not know"  [(p :reason-to-come {:root-cause true})]}]
      (testing (str why ": something is to change")
        (is (= :needs-work (:outcome (answer rows))))
        (is (= :needs-work (:outcome (answer (conj rows behind)))))))
    (testing ":compound: the claim is to be split"
      (let [rows [(p :compound {:root-cause true})]
            f    (str (fs/path (fs/create-temp-dir) "report.edn"))
            [code] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                         :fabric {:tip (assoc-in (apply fabric-reading rows) [:flags :compound] [{:claim "p"}])
                                  :agenda {:claims ["p"] :unaccounted []}}
                         :args [":report" f]})]
        (is (= :needs-work (:outcome (#'land/check-answer {:exit code :report (edn/read-string (slurp f))}))))))
    (testing ":unaccepted: holds nothing itself, and refuses for what waits on it"
      (let [assumed (p :unaccepted {:assumption true})
            other   (row "q" :root-cause true :why [{:because :no-valid-evidence}])]
        (is (:unjudged (answer [assumed other])))
        (is (= :needs-work (:outcome (answer [assumed other behind]))))))))

(deftest a-claim-main-already-fails-does-not-turn-an-unanswered-one-into-a-refusal
  ;; [unanswered-question-is-no-refusal]: the judge refutes "a", which fails on main too, so the
  ;; second check holds nothing against the change but "b", which the judge gave no verdict on
  (let [ended (fn [judged after]
                (let [answers (atom [{:unjudged true :unjudged? true :words "first"} after])]
                  (with-redefs [land/not-the-mothership (constantly nil)
                                change/tip-of           (constantly "@-")
                                change/one-commit       (constantly "tip")
                                land/jj-out             (constantly "a change")
                                land/fetch!             (constantly nil)
                                land/on-main?           (constantly false)
                                land/on-a-copy          (fn [_ _ f] (f {:dir "/copy" :onto "main" :tip "tip"}))
                                land/read-check         (fn [& _] (let [a (first @answers)] (swap! answers rest) a))
                                land/rejudge-copy!      (constantly judged)]
                    (let [r (atom nil)]
                      (with-out-str (reset! r (land/prepare! "/w")))
                      ((juxt :outcome :cause) @r)))))
        refused {:outcome :needs-work :cause :claim-refuted :words "w"}]
    (is (= [:interrupted :unreadable]
           (ended {:refuted ["a"] :unanswered ["b"] :ran? true} {:unjudged true :unjudged? true :words "w"})))
    (is (= [:needs-work :claim-refuted]
           (ended {:refuted ["a"] :unanswered ["b"] :ran? true} (assoc refused :unjudged? true)))
        "one that holds the change is the check's own refusal")))

(deftest a-claim-its-judge-left-unanswered-refuses-though-another-review-cleared-it-since
  (let [{:keys [code out asked]} (ask-run {:rows [passed-but-objected] :after [held-now] :answered []})]
    (is (= [["c"]] asked))
    (is (= 1 code) out)
    (is (str/includes? out "c — the judge, asked again of this tree, did not settle it"))))

(deftest a-judge-that-answers-nothing-or-cannot-be-asked-refuses
  (doseq [answered [[] (fn [] (throw (ex-info "no reviewer installed" {})))]]
    (let [{:keys [code out asked]} (ask-run {:rows [passed-but-objected] :after [passed-but-objected] :answered answered})]
      (is (= 1 code) out)
      (is (= 1 (count asked)) "and it is not asked twice")
      (is (str/includes? out "c — the judge, asked again of this tree, did not settle it")))))

(deftest nothing-is-asked-where-anything-else-holds-the-change-back
  (doseq [[why m] {"a claim nothing answers for"  {:rows [passed-but-objected {:node "d" :kind :claim :status :due :root-cause true
                                                                              :why [{:because :no-valid-evidence}]}]
                                                   :agenda {:claims ["c" "d"] :unaccounted []}}
                   "the claim's own evidence moved" {:rows [(dissoc passed-but-objected :passed)]}
                   "a claim that fails"            {:rows [passed-but-objected (assoc failed :node "d")]
                                                   :agenda {:claims ["c" "d"] :unaccounted []}}
                   "a function unaccounted for"    {:rows [passed-but-objected] :agenda {:claims ["c"] :unaccounted ["a/stray"]}}
                   "a review that saw nothing"     {:rows [passed-but-objected] :outcome {:lens nil :gaps []}}
                   "a design that does not stand"  {:rows [passed-but-objected] :standing {:cleared? false}}
                   "code that breaks the design"   {:rows [passed-but-objected] :structure {:status :violated :violations [{}]}}}]
    (testing why
      (let [{:keys [code out asked]} (ask-run (merge {:after [held-now] :answered ["ev-1"]} m))]
        (is (pos? code) out)
        (is (empty? asked))))))

(deftest an-assumption-nobody-accepted-yet-keeps-no-judge-from-being-asked
  (let [assumed (fn [& whys] {:node "assumed" :kind :claim :status :due :assumption true
                              :why (mapv #(hash-map :because %) whys)})
        ask     (fn [row] (ask-run {:rows [passed-but-objected row] :after [held-now row] :answered ["ev-1"]
                                    :agenda {:claims ["c" "assumed"] :unaccounted []}}))]
    (let [{:keys [code out asked]} (ask (assumed :unaccepted))]
      (is (zero? code) out)
      (is (= [["c"]] asked)))
    (testing "one a finding stands against holds the change back itself"
      (let [{:keys [code asked]} (ask (assumed :unaccepted :rebutted))]
        (is (= 1 code))
        (is (empty? asked))))))

(deftest a-design-resting-on-an-assumption-nobody-accepted-waits-for-the-person
  (let [ob      "ws-1:realizes:board:1⊗ws-1:done-when-1"
        ob-row  (fn [status] {:node ob :kind :obligation :status status})
        why     (fn [premises] {:node "j" :kind :justification :target ob :status :holds :premises premises})
        assumed (fn [& whys] {:node "assumed" :kind :claim :status :due :assumption true :serves [ob]
                              :species :rely :doc "One writer runs at a time." :why (mapv #(hash-map :because %) whys)})
        live    {:node "c" :kind :claim :status :live :serves [ob]}
        check   (fn [& stage] (ask-run {:rows [live] :after [live] :stage stage}))
        command "bb nido:design:accept :claim <claim id>"]
    (testing "all that is owed is the acceptance"
      (let [{:keys [code out]} (check (ob-row :due) (why ["c" "assumed"]) (assumed :unaccepted))]
        (is (= 1 code) out)
        (is (str/includes? out "rests on an assumption the person has not accepted\n  assumed  — One writer runs at a time."))
        (is (str/includes? out command))
        (is (not (str/includes? out "no longer clears")))))
    (testing "a deactivated recipe's design holds no landing, so nothing waits on the acceptance"
      (let [stage [(ob-row :due) (why ["c" "assumed"]) (assumed :unaccepted)]
            {:keys [code out]} (ask-run {:rows [live] :after [live] :stage stage :activation :deactivated})]
        (is (zero? code) out)
        (is (not (str/includes? out "the person has not accepted")))))
    (testing "a rely whose argument rests on it is met with it, however many arguments lie between"
      (let [relies  (fn [id on & [m]]
                      [(merge {:node id :kind :claim :species :rely :status :due :assumption true :serves [ob]
                               :why [{:because :premise-not-met :justification (str "for-" id) :premises [on]}]}
                              m)
                       {:node (str "for-" id) :kind :justification :target id :status :holds :premises [on]}])
            through (fn [& [m]] (apply check (ob-row :due) (why ["c" "r1"]) (assumed :unaccepted)
                                       (concat (relies "r1" "r2") (relies "r2" "assumed" m))))]
        (let [{:keys [code out]} (through)]
          (is (= 1 code) out)
          (is (str/includes? out "rests on an assumption the person has not accepted\n  assumed  — One writer runs at a time."))
          (is (not (str/includes? out "no longer clears"))))
        (testing "one a finding stands against is named with it, since only the person settles that"
          (let [{:keys [code out]} (through {:doc "Its caller holds the lock."
                                             :why [{:because :rebutted :by ["rb"]}
                                                   {:because :premise-not-met :justification "for-r2" :premises ["assumed"]}]})]
            (is (= 1 code) out)
            (is (str/includes? out "rests on assumptions the person has not accepted\n  assumed  — One writer runs at a time.\n  r2  — Its caller holds the lock."))))
        (testing "and so is a world assumption, which no argument meets"
          (let [{:keys [code out]} (through {:species :assumption})]
            (is (= 1 code) out)
            (is (str/includes? out "rests on assumptions the person has not accepted\n  assumed  — One writer runs at a time.\n  r2"))))))
    (testing "one a finding stands against is named, with what it says and how it is accepted"
      (let [{:keys [code out]} (check (ob-row :due) (why ["c" "assumed"]) (assumed :rebutted))]
        (is (= 1 code) out)
        (is (str/includes? out "rests on an assumption the person has not accepted\n  assumed  — One writer runs at a time."))
        (is (str/includes? out command))))
    (testing "a rely whose own argument is refuted is met by acceptance alone"
      (let [{:keys [code out]} (check (ob-row :due) (why ["c" "assumed"])
                                      {:node "for-it" :kind :justification :target "assumed" :status :rebutted
                                       :failed true :premises []}
                                      (assoc (assumed :argument-not-met) :unaccepted true))]
        (is (= 1 code) out)
        (is (str/includes? out "rests on an assumption the person has not accepted\n  assumed  — One writer runs at a time."))
        (is (str/includes? out command))))
    (testing "a compound or broken one is named too, though accepting it does not clear the design"
      (doseq [whys [[:compound] [:broken] [:compound :rebutted]]]
        (let [{:keys [code out]} (check (ob-row :due) (why ["c" "assumed"])
                                        (assoc (apply assumed whys) :unaccepted true))]
          (is (= 1 code) out)
          (is (str/includes? out "no longer clears on this tree"))
          (is (str/includes? out (str "and by the person — accept (" command ")")))
          (is (str/includes? out "\n  assumed  — One writer runs at a time.")))))
    (testing "a claim argued through it goes live with it only where an argument can meet it"
      (let [behind (fn [m & whys]
                     (check (ob-row :due) (why ["assumed" "ruled"]) (assumed :unaccepted)
                            (merge {:node "ruled" :kind :claim :species :guarantee :status :due :serves [ob]
                                    :why (conj (mapv #(hash-map :because %) whys)
                                               {:because :premise-not-met :justification "for-it" :premises ["assumed"]})}
                                   m)
                            {:node "for-it" :kind :justification :target "ruled" :status :holds :premises ["assumed"]}))
            alone  "rests on an assumption the person has not accepted\n  assumed  — One writer runs at a time."]
        (doseq [[m whys] [[{} []] [{} [:no-valid-evidence]] [{} [:argument-not-met]] [{:species :rely :assumption true} [:unaccepted]]
                          [{} [:failed]] [{:computed true} [:unanswered]]]]
          (let [{:keys [code out]} (apply behind m whys)]
            (is (= 1 code) out)
            (is (str/includes? out alone) (pr-str m whys))))
        (doseq [[m whys] [[{:computed true} [:failed]] [{} [:rebutted]] [{} [:failed :rebutted]] [{} [:compound]]
                          [{:species :assumption :assumption true} [:broken]] [{} [:a-reason-to-come]]]]
          (let [{:keys [code out]} (apply behind m whys)]
            (is (= 1 code) out)
            (is (not (str/includes? out alone)) (pr-str m whys))
            (is (str/includes? out "\nand by the person — accept (") (pr-str m whys))))
        (is (str/includes? (:out (behind {:computed true} :failed)) "no longer clears on this tree\n  ruled\nand by the person")
            "a rule that fails is named as owed beside it")))
    (testing "an argument waiting only on the judge carries the part: the person is asked nothing"
      (let [{:keys [code out claims]} (check (ob-row :due) (why ["assumed"]) (assoc (why ["d"]) :node "j2")
                                             (assumed :unaccepted)
                                             {:node "d" :kind :claim :status :due :root-cause true :serves [ob]
                                              :why [{:because :no-valid-evidence}]})]
        (is (= 1 code) out)
        (is (not (str/includes? out "by the person")))
        (is (= {:unjudged ["d"] :owed []} (select-keys claims [:unjudged :owed]))
            "so the change is judged again rather than refused")))
    (testing "what else is owed is named as it was, the assumption beside it"
      (let [{:keys [code out]} (check (ob-row :due) (why ["c" "assumed" "d"]) (assumed :unaccepted)
                                      {:node "d" :kind :claim :status :due :root-cause true :serves [ob]
                                       :why [{:because :no-valid-evidence}]})]
        (is (= 1 code) out)
        (is (str/includes? out "no longer clears on this tree\n  d\nand by the person — accept (" ))
        (is (str/includes? out "\n  assumed  — One writer runs at a time."))))
    (testing "accepted, or needed by no part, it holds nothing back"
      (doseq [stage [;; a second argument carries the part, which waits only on the build
                     [(ob-row :due) (why ["assumed"]) (assoc (why ["c"]) :node "j2") (assumed :unaccepted)]
                     [(ob-row :live) (why ["c" "assumed"]) (dissoc (assoc (assumed) :status :live) :why)]
                     [(ob-row :live) (why ["c"]) (assumed :unaccepted)]]]
        (let [{:keys [code out]} (apply check stage)]
          (is (zero? code) out))))))

(deftest a-judge-is-asked-only-where-the-envisioned-design-would-clear-without-the-findings
  (let [ob       "ws-1:realizes:board:1⊗ws-1:done-when-1"
        objected (assoc passed-but-objected :serves [ob])
        held     (assoc held-now :serves [ob])
        argued   (fn [& premises] [{:node ob :kind :obligation :status :due}
                                   {:node "j" :kind :justification :target ob :status :holds :premises (vec premises)}])
        ask      (fn [stage] (ask-run {:rows [objected] :after [held] :answered ["ev-1"] :stage stage}))]
    (testing "the finding is all that holds the design's obligation back"
      (let [{:keys [code out asked]} (ask (argued "c"))]
        (is (zero? code) out)
        (is (= [["c"]] asked))))
    (doseq [[why stage]
            {"an assumption it rests on is refuted"
             (conj (argued "c") {:node "assumed" :kind :claim :status :due :assumption true :serves [ob]
                                 :why [{:because :unaccepted} {:because :rebutted :by ["rb-2"]}]})
             "its obligation waits on another premise too"
             (conj (argued "c" "p") {:node "p" :kind :claim :status :due :assumption true
                                     :why [{:because :unaccepted}]})
             "another claim of it is unjudged"
             (conj (argued "c") {:node "d" :kind :claim :status :due :root-cause true :serves [ob]
                                 :why [{:because :no-valid-evidence}]})}]
      (testing why
        (let [{:keys [code out asked]} (ask stage)]
          (is (= 1 code) out)
          (is (empty? asked)))))))

(deftest a-public-function-the-design-does-not-account-for-is-refused
  (let [[code out] (land-fabric {:tip (fabric-reading) :agenda {:claims [] :unaccounted ["a/stray"]}})]
    (is (= 1 code))
    (is (str/includes? out "a/stray"))))

(deftest a-claim-failing-on-main-already-does-not-hold-the-change
  (let [failing {:node "c" :kind :claim :status :due :root-cause true
                 :why [{:because :failed} {:because :rebutted :by ["rb"]}]}
        fabric  {:tip (fabric-reading failing) :agenda {:claims ["c"] :unaccounted []}}]
    (is (= 1 (first (land-fabric fabric))) "broken by the change: refused")
    (let [[code out] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                           :fabric fabric :base {:pre {"c" "it never did"} :regress #{} :unknown #{}}})]
      (is (zero? code) out)
      (is (str/includes? out "1 failing on main already")))))

(deftest a-claim-the-review-s-lens-found-broken-holds-the-landing-whatever-moved
  ;; "c" is off the digest-derived agenda; the review's lens raised it, and it stands refuted
  (let [broken {:node "c" :kind :claim :status :due :root-cause true
                :why [{:because :failed} {:because :rebutted :by ["rb"]}]}
        [code out] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                         :fabric {:tip (fabric-reading broken) :agenda {:claims [] :unaccounted []}}
                         :outcome {:lens :answered :gaps [] :raised ["c"]}})]
    (is (= 1 code) out)
    (is (str/includes? out "  c"))))

(deftest a-claim-the-review-s-lens-found-broken-that-this-tree-s-reading-lacks-holds-the-landing
  (let [[code out] (run {:session? true :design a-design :standing stands :structure {:status :satisfied}
                         :fabric {:tip (fabric-reading {:node "c" :kind :claim :status :live})
                                  :agenda {:claims ["c"] :unaccounted []}}
                         :outcome {:lens :answered :gaps [] :raised ["gone"]}})]
    (is (= 1 code) out)
    (is (str/includes? out "  gone"))))

(deftest a-change-no-review-saw-or-whose-review-found-a-gap-is-refused
  (let [fabric {:tip (fabric-reading {:node "c" :kind :claim :status :live}) :agenda {:claims ["c"] :unaccounted []}}
        land   #(run (merge {:session? true :design a-design :standing stands :structure {:status :satisfied}
                             :fabric fabric} %))]
    (let [[code out] (land {:fabric (assoc fabric ::no-review true)})]
      (is (= 1 code))
      (is (str/includes? out "no review has seen the change as it is")))
    (let [[code out] (land {:outcome {:lens :answered :gaps [{:statement "The board sorts runs by age."}]}})]
      (is (= 1 code))
      (is (str/includes? out "The board sorts runs by age.")))
    (let [[code out] (land {:outcome {:status :unreadable :unreadable ["/r/outcome.edn"]
                                      :lens nil :gaps [] :raised []}})]
      (is (= 1 code) "an outcome nobody can read is never taken for one that stands")
      (is (str/includes? out "cannot be read (/r/outcome.edn)")))
    (let [[code out] (land {:outcome {:lens :silent :gaps []}})]
      (is (= 1 code))
      (is (str/includes? out "no defect search was made")))))

(deftest a-review-jj-could-not-place-refuses-nothing-and-clears-nothing
  (let [unread  {:status :unreadable :unreadable ["/r/outcome.edn"] :unanswered "the store is locked"
                 :lens nil :gaps [] :raised []}
        live    {:node "c" :kind :claim :status :live}
        failing {:node "c" :kind :claim :status :due :root-cause true
                 :why [{:because :failed} {:because :rebutted :by ["rb"]}]}
        land    #(run (merge {:session? true :design a-design :standing stands :structure {:status :satisfied}
                              :outcome unread} %))
        fabric  (fn [row] {:tip (fabric-reading row) :agenda {:claims ["c"] :unaccounted []}})]
    (let [[code out] (land {:fabric (fabric live)})]
      (is (= 2 code) out)
      (is (str/includes? out "UNANSWERED"))
      (is (str/includes? out "the store is locked"))
      (is (not (str/includes? out "REFUSED"))))
    (testing "what the fabric says against the change refuses it all the same"
      (let [[code out] (land {:fabric (fabric failing)})]
        (is (= 1 code) out)
        (is (str/includes? out "  c"))))))

(deftest the-claims-are-checked-against-the-workstream-of-the-landings-session
  ;; `coords` names the project as a string, the session's workstream as a keyword
  (let [seen (atom nil)]
    (with-redefs-fn {#'land/implementation-reading (fn [project ws-id _ design & _]
                                                     (reset! seen [project ws-id design]) {:error "unread"})}
      #(land-fabric nil))
    (is (= ["nido" "ws-1" a-design] @seen))))

(deftest a-fabric-nobody-could-read-refuses-rather-than-waving-through
  (let [[code out] (land-fabric {:error "the liveness reading did not finish within 300s"})]
    (is (= 2 code))
    (is (str/includes? out "could not be read on this tree: the liveness reading did not finish"))))

(deftest a-slice-that-may-not-land-is-refused-before-the-push
  (with-redefs [pipeline/landing-held (fn [_ id] {:reason :rests-unlanded :message (str id " rests on plans not yet landed: 3")})]
    (let [[code out] (run {:session? true})]
      (is (= 1 code))
      (is (str/includes? out "land:check REFUSED · rests-unlanded"))))
  (with-redefs [pipeline/landing-held (constantly nil)]
    (is (= 0 (first (run {:session? true}))) "a landable slice, or no slice, passes")))

;; ── clearance-needs-confirmed-premises, at the landing ──────────────────────

(deftest a-granted-design-with-an-unconfirmed-premise-is-refused-by-name
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :buildable? true :cleared? false
                                    :approved-by 9
                                    :premises {:derived ["agg-sums"] :confirmed []
                                               :unconfirmed ["agg-sums"]}}})]
    (is (= 1 code) "a grant lets the design be built, not landed over a premise nobody checked")
    (is (str/includes? out "REFUSED · premise-unconfirmed"))
    (is (str/includes? out "agg-sums"))
    (is (str/includes? out "bb nido:review:design") "and the way out is the round that checks it")
    (is (not (str/includes? out "nido:review:baseline")))))

(deftest a-cleared-design-names-the-premises-it-landed-on
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :buildable? true :cleared? true :cleared-by 7
                                    :premises {:derived ["agg-sums"] :confirmed ["agg-sums"]
                                               :unconfirmed []}}})]
    (is (zero? code))
    (is (str/includes? out "1 premise(s) confirmed"))))

(deftest a-cleared-design-names-the-premises-out-of-the-code-s-reach-to-its-lander
  (let [[code out] (run {:session? true :design a-design
                         :standing {:decidable? true :buildable? true :cleared? true :cleared-by 7
                                    :premises {:derived ["agg-sums" "store-read-cost"]
                                               :confirmed ["agg-sums"]
                                               :out-of-reach ["store-read-cost"]
                                               :unconfirmed []}}})]
    (is (zero? code) "no round can confirm it, so the landing does not wait on one")
    (is (str/includes? out "1 premise(s) confirmed"))
    (is (str/includes? out "[store-read-cost]") "and whoever lands it is told what it vouches for")))

(deftest the-landing-checks-act-for-the-clutch-that-lands
  ;; They run in the landing's workspace, outside the home: a mothership resolved from cwd hands
  ;; itself on, or nido:test and nido:land:check resolve no clutch.
  (let [seen (atom [])]
    (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "mothership" :home "/tmp/m-mothership"
                                                                     :machine "/tmp/m"}])
                  nido.boot.jobs/command-runner (fn [_] (fn [_ opts] (swap! seen conj (:env opts)) {:exit 0 :out "" :err ""}))]
      (#'tasks.nido-land/run-tests "/tmp/land-tree" nil)
      (#'tasks.nido-land/run-check "/tmp/land-tree" "/tmp/ws" true)
      (is (= [{"NIDO_HOME" "/tmp/m-mothership" "NIDO_MACHINE" "/tmp/m"}
              {"NIDO_HOME" "/tmp/m-mothership" "NIDO_MACHINE" "/tmp/m"}]
             @seen)))))

(deftest only-the-gate-of-a-landing-runs-as-the-landing-job
  (let [seen (atom nil)]
    (with-redefs [nido.boot.jobs/command-runner
                  (fn [t] (fn [argv opts] (reset! seen [t argv (:env opts)]) {:exit 0 :out "" :err ""}))]
      (#'land/gate-as-job! (System/getProperty "user.dir") {:ready true :onto "a" :tip "b" :ms {}}))
    (is (= :landing (first @seen)) "a :landing Job, which waits for the merge lane")
    (is (some #{"nido:land"} (second @seen)))
    (is (some #{":gate"} (second @seen)) "handed what was prepared outside it")
    (is (= {"NIDO_LANDING_JOB" "1"} (nth @seen 2)) "told it is that Job, so it opens no other")))

(deftest a-landing-is-reviewed-before-it-opens-its-job
  (let [did (atom [])
        run (fn [answer in-job? & args]
              (reset! did [])
              (with-redefs [tasks.nido-land/in-landing-job?     (constantly in-job?)
                            tasks.nido-land/not-the-mothership (constantly nil)
                            nido.session.change/one-commit     (constantly "t1")
                            tasks.nido-envision/review-first!  (fn [cwd] (swap! did conj [:review cwd]) answer)
                            land/land (fn [& _] (swap! did conj :land) 0)]
                (let [code (atom nil)
                      out  (with-out-str (reset! code (#'tasks.nido-land/landing-code args)))]
                  [@code (mapv #(if (vector? %) (first %) %) @did) out])))]
    (is (= [0 [:review :land]] (take 2 (run nil false))) "the review first, then the landing, which prepares and opens its Job")
    (let [[code steps out] (run {:refused "it did not end clear" :way-out "settle it"} false)]
      (is (= [1 [:review]] [code steps]) "what the review leaves open prepares nothing and opens no Job")
      (is (str/includes? out "land REFUSED · it did not end clear"))
      (is (str/includes? out "settle it")))
    (is (= [0 [:land]] (take 2 (run nil true))) "inside its Job the landing asks nothing again")
    (is (= [0 [:land]] (take 2 (run nil false ":rev" "abc"))) "a named revision is the gate's to refuse")
    (let [code (atom nil)]
      (with-redefs [tasks.nido-land/in-landing-job?     (constantly false)
                    tasks.nido-land/not-the-mothership (constantly nil)
                    land/land (fn [& _] (reset! code @#'tasks.nido-land/*code*) 0)]
        (#'tasks.nido-land/landing-code [":rev" "abc"])
        (is (some? @code) "yet it lands with a copy of the code it started with")
        (is (not (fs/exists? @code)) "which goes with the landing")))
    (run nil false ":cwd" "/tmp/elsewhere")
    (is (= [:review "/tmp/elsewhere"] (first @did)) "the worktree it lands is the one reviewed")
    (with-redefs [tasks.nido-land/in-landing-job?     (constantly false)
                  tasks.nido-land/not-the-mothership (constantly {:refused "no"})
                  tasks.nido-envision/review-first!  (fn [_] (throw (ex-info "reviewed for a clutch that lands nothing" {})))
                  land/land (constantly 1)]
      (is (= 1 (#'tasks.nido-land/landing-code [])) "a clutch that lands nothing reviews nothing"))))

(deftest a-landing-fixes-its-code-and-its-revision-before-its-review
  (let [run (fn [after]
              (let [tip (atom "t1") seen (atom {}) code (atom nil)]
                (with-redefs [tasks.nido-land/in-landing-job?     (constantly false)
                              tasks.nido-land/not-the-mothership (constantly nil)
                              nido.session.change/one-commit     (fn [& _] @tip)
                              tasks.nido-envision/review-first!
                              (fn [_] (swap! seen assoc :at-review @#'tasks.nido-land/*code*) (reset! tip after) nil)
                              tasks.nido-land/prepare!
                              (fn [_ & [rev]]
                                (swap! seen assoc :prepared rev :at-prepare @#'tasks.nido-land/*code*)
                                {:ready true :onto "m" :tip rev :named? true :ms {}})
                              tasks.nido-land/gate-as-job!
                              (fn [_ p]
                                (swap! seen assoc :named? (:named? p))
                                {:answer {:outcome :needs-work :cause :tests-red :words "w" :ms {}}})
                              tasks.nido-land/keep-hand-landing! (fn [& _])]
                  (let [out (with-out-str (reset! code (#'tasks.nido-land/landing-code [":cwd" "/nowhere"])))]
                    (assoc @seen :out out :code @code)))))]
    (let [{:keys [at-review at-prepare prepared named?]} (run "t1")]
      (is (some? at-review) "its code is copied before the review runs")
      (is (= at-review at-prepare) "and that copy is the one it lands with")
      (is (not (babashka.fs/exists? at-review)) "which goes with the landing")
      (is (= "t1" prepared) "the tip read before the review")
      (is (nil? named?) "still nobody's named revision"))
    (let [{:keys [code out at-review] :as r} (run "t2")]
      (is (= 1 code))
      (is (not (contains? r :prepared)) "what was added since the start is never landed by it")
      (is (str/includes? out "land REFUSED · the change moved while it was reviewed"))
      (is (not (babashka.fs/exists? at-review))))))

(deftest in-the-runtime-only-a-registered-mothership-lands-nido
  (let [refusal #(with-redefs [nido.platform.clutch/current (constantly %1)
                               nido.platform.enclosure.container/runtime? (constantly %2)]
                   (#'land/not-the-mothership))]
    (is (nil? (refusal [:legacy "/Users/p/.nido"] false)) "a host not yet adopted lands from its legacy home")
    (is (re-find #"registered in no clutches.edn" (str (:words (refusal [:legacy "/nido/machine/homes/x"] true))))
        "in the runtime a home no list names is no mothership")
    (is (re-find #"clutch brian" (str (:words (refusal [:clutch {:name "brian" :mothership? false}] true)))))
    (is (nil? (refusal [:clutch {:name "mothership" :mothership? true}] true)))))
