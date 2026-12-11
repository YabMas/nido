;; test/tasks/nido_land_test.clj
(ns tasks.nido-land-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as cws]
   [nido.design.check :as design]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.review.layers :as layers]
   [nido.review.stages :as stages]
   [nido.session.change :as change]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]
   [nido.platform.launch :as launch]
   [nido.ui.chat-change :as chat-change]
   [tasks.nido-design :as nido-design]
   [nido.boot.jobs]
   [tasks.nido-land :as land]))

(def ^:private a-design {:format :design :seq 4 :summary "s"})

(defn- run
  "Drive the gate with both halves stubbed. `structure` defaults to nil = the cwd belongs to no
   registered project, which is what every standing-only case wants."
  [{:keys [session? design standing structure elements base activation owed]}]
  (let [out (java.io.StringWriter.)]
    (binding [*out* out]
      (with-redefs [lifecycle/worktree-from-cwd (fn [g] g)
                    stages/project+ws-from-cwd (fn [_] (when session? [:nido "ws-1"]))
                    cws/latest-entry (fn [& _] design)
                    ;; `activation` is the ledger's newest :activated/:deactivated, nil for neither
                    cws/read-ws (fn [& _] {:entries (if activation [{:kind activation}] [])})
                    pipeline/of (fn [& _] {:next {:stage owed}})
                    standing/governing-design (fn [& _] design)
                    standing/of-design (constantly standing)
                    nido-design/coords (fn [_] (when structure [:nido "/wt"]))
                    ;; :files rides on the result — the check resolved the config to run, so
                    ;; the gate is handed where the declaration lives rather than re-resolving it
                    design/check (constantly (cond-> structure
                                               (and structure (not= :unmodelled (:status structure)))
                                               (assoc :files ["/wt/canvas/bands.clj"])))
                    ;; `elements` is the branch's listing; `base` stands in for main's
                    design/elements (constantly (or elements {:status :unmodelled}))]
        (with-redefs-fn {#'land/base-listing (constantly (or base {:status :unmodelled}))}
          (fn [] [(land/check ":cwd" "/wt") (str out)]))))))

;; ── Recording a landing ─────────────────────────────────────────────────────

(def ^:private sha "0123456789abcdef0123456789abcdef01234567")

(defn- record-run
  "Drive the landing record with the repository and the ledger stubbed. `held?` is whether origin's
   main holds the tip, and `design` the newest design (default `a-design`; pass nil for none).
   Returns [exit-code output calls], calls being the writes in the order made."
  [{:keys [held? standing closed? once-result fetch-fails? ws root append-fails? design]
    :or {design a-design}}]
  (let [out   (java.io.StringWriter.)
        calls (atom [])
        tmp   (or root (str (fs/create-temp-dir)))]
    (binding [*out* out]
      (with-redefs [core/nido-root (constantly tmp)
                    lifecycle/worktree-from-cwd (fn [g] g)
                    stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                    jj/jj! (fn [_ & args]
                             (cond
                               (= ["git" "remote" "list"] (vec args))
                               {:exit 0 :out "origin git@github.com:YabMas/nido.git\n"}
                               (= ["git" "fetch" "--remote" "origin"] (vec args))
                               (if fetch-fails? {:exit 1 :err "Error: failed to connect"} {:exit 0 :out ""})
                               (= "log" (first args)) {:exit 0 :out "feat: land it\n"}
                               :else {:exit 0 :out ""}))
                    change/one-commit (fn [_ rev] (when (= rev (change/tip-of "@")) sha))
                    layers/resolve-rev (fn [_ rev] (when held? rev))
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
        [(land/record ":cwd" "/wt") (str out) @calls]))))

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

(deftest a-landing-is-recorded-only-while-its-design-stands
  (let [[code out calls] (record-run {:held? true :standing {:cleared? false}})]
    (is (= 1 code))
    (is (str/includes? out "newest design at entry 4 does not stand"))
    (is (empty? calls))))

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

(deftest a-re-run-on-a-closed-workstream-writes-nothing
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true} :closed? true})]
    (is (= 0 code))
    (is (empty? calls) "neither closed again nor appended after its close")
    (is (str/includes? out "already closed"))))

(deftest a-failed-append-still-closes
  (let [[code out calls] (record-run {:held? true :standing {:cleared? true} :append-fails? true})]
    (is (= 0 code))
    (is (= [:close] (mapv first calls)))
    (is (str/includes? out "not recorded"))))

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

;; ── The declared claims ─────────────────────────────────────────────────────
;;
;; The third question: does the declaration carry what a round judged? A claim declared and
;; never judged, or judged and never declared, passes standing and structure untouched.

(def ^:private claimed-design
  (assoc a-design :model {:elements [{:id "canvas.a/m" :sort :module}]
                          :claims   [{:id "one-summing-path" :about ["canvas.a/m"]
                                      :statement "the aggregate is the only summing path"
                                      :evidence {:by :round}}]}))

(defn- claim-row [nm doc about]
  {:id (str "canvas.claims/" nm) :name nm :sort :canvas.vocab.claim/Claim
   :declaration (str (hash [nm doc about])) :doc doc :refs {:reads about}})

(defn- listed [& rows] {:status :listed :elements (vec rows)})

(def ^:private stands {:cleared? true :cleared-by 5})

(defn- land-claims [over]
  (run (merge {:session? true :design claimed-design :standing stands
               :structure {:status :satisfied}}
              over)))

(deftest a-branch-declaring-its-designs-claims-lands
  (let [[code out] (land-claims
                    {:elements (listed (claim-row "one-summing-path"
                                                  "the aggregate is the only\n   summing path"
                                                  ["canvas.a/m"]))})]
    (is (zero? code) out)
    (is (str/includes? out "carries the 1 claim the design states")
        "and a docstring wrapped across lines is the same statement")))

(deftest a-project-with-no-canvas-lands-the-claims-its-design-states
  ;; Its claims live in its records alone — an empty declaration would refuse every one of them.
  (let [[code out] (land-claims {:structure {:status :unmodelled}})]
    (is (zero? code) out)
    (is (not (str/includes? out "REFUSED")) out)
    (is (str/includes? out "claims live in its design records alone"))))

(deftest a-claim-the-design-states-and-the-declaration-dropped-is-refused
  (let [[code out] (land-claims {:elements (listed)})]
    (is (= 1 code))
    (is (str/includes? out "one-summing-path — the design states it, and the declaration does not"))
    (is (str/includes? out "How to clear it"))))

(deftest a-claim-declared-and-never-judged-is-refused
  (let [[code out] (land-claims
                    {:elements (listed (claim-row "one-summing-path" "the aggregate is the only summing path"
                                                  ["canvas.a/m"])
                                       (claim-row "rounded-once" "a total is rounded once" ["canvas.a/m"]))})]
    (is (= 1 code))
    (is (str/includes? out "rounded-once — declared on this branch, and no design round judged it"))))

(deftest a-claim-declared-differently-is-refused-saying-how
  (testing "a different statement"
    (let [[code out] (land-claims {:elements (listed (claim-row "one-summing-path" "totals are summed"
                                                                ["canvas.a/m"]))})]
      (is (= 1 code))
      (is (str/includes? out "declared with a statement the design does not make"))))
  (testing "different subjects"
    (let [[code out] (land-claims {:elements (listed (claim-row "one-summing-path"
                                                                "the aggregate is the only summing path"
                                                                ["canvas.a/n"]))})]
      (is (= 1 code))
      (is (str/includes? out "declared about canvas.a/n; the design's is about canvas.a/m")))))

(deftest a-merged-design-is-held-to-the-claims-its-two-designs-state
  ;; A merged design writes out its whole combination, claims it only carries from a baseline
  ;; included, and holding it to everything it states refused every landing after a merge.
  (let [claim  (fn [id] {:id id :about ["canvas.a/m"] :statement (str id " holds") :evidence {:by :round}})
        parent {:format :design :strata [] :seq 7 :model {:elements [] :claims [(claim "parent-claim")]}}
        child  {:format :design :strata [] :seq 3 :model {:elements [] :claims [(claim "child-claim")]}}
        merged (assoc a-design :seq 8 :supersedes {:seq 7} :merges {:ws-id "ws-child" :design {:seq 3}}
                      :model {:elements [{:id "canvas.a/m" :sort :module}]
                              :claims   [(claim "parent-claim") (claim "child-claim")
                                         (claim "carried-from-baseline")]})
        land   (fn [& rows] (run {:session? true :design merged :standing stands
                                  :structure {:status :satisfied} :elements (apply listed rows)}))]
    (with-redefs [cws/entry-at-seq (fn [_ ws-id n] (get {["ws-1" 7] parent ["ws-child" 3] child} [ws-id n]))]
      (let [[code out] (land (claim-row "parent-claim" "parent-claim holds" ["canvas.a/m"])
                             (claim-row "child-claim" "child-claim holds" ["canvas.a/m"]))]
        (is (zero? code) out)
        (is (str/includes? out "carries the 2 claims the design states")
            "a claim carried from the baseline is not one it is held to"))
      (let [[code out] (land (claim-row "parent-claim" "parent-claim holds" ["canvas.a/m"]))]
        (is (= 1 code))
        (is (str/includes? out "child-claim — the design states it, and the declaration does not")
            "but a claim its child's design states still is")))
    (with-redefs [cws/entry-at-seq (fn [_ ws-id n] (get {["ws-1" 7] parent} [ws-id n]))]
      (let [[code out] (land (claim-row "parent-claim" "parent-claim holds" ["canvas.a/m"]))]
        (is (= 2 code))
        (is (str/includes? out "child design it merges at entry 3 on ws-child could not be read")
            "a design it cites that cannot be read refuses, rather than holding it to fewer claims")))))

(deftest a-claim-carried-unchanged-from-main-is-another-designs
  (let [earlier (claim-row "an-earlier-claim" "landed with some other design" ["canvas.a/m"])
        [code out] (run {:session? true :design a-design :standing stands
                         :structure {:status :satisfied}
                         :elements (listed earlier) :base (listed earlier)})]
    (is (zero? code) out))
  (let [[code out] (run {:session? true :design a-design :standing stands
                         :structure {:status :satisfied}
                         :elements (listed (claim-row "an-earlier-claim" "restated here" ["canvas.a/m"]))
                         :base (listed (claim-row "an-earlier-claim" "landed with some other design"
                                                  ["canvas.a/m"]))})]
    (is (= 1 code) "but changing it on this branch makes it this branch's, and no round judged that")
    (is (str/includes? out "an-earlier-claim — declared on this branch"))))

(deftest mains-declaration-is-read-by-the-fukan-the-worktree-runs
  ;; Unstubbed down to fukan's command. A `:cmd` that answers only where the project's deps.edn
  ;; resolves its `:fukan` alias, and only over main's declaration, stands in for fukan.
  (let [wt      (fs/create-temp-dir)
        row     (claim-row "an-earlier-claim" "landed with some other design" ["canvas.a/m"])
        fukan   ["sh" "-c" (str "test -f deps.edn && grep -q as-on-main canvas/claims.clj"
                                " || { echo ':fukan alias not found' >&2; exit 1; }\n"
                                "cat <<'EOF'\n" (pr-str {:elements [row]}) "\nEOF")]
        at-main {["file" "list" "-r" "fork_point(main | @)"]                     "deps.edn\ncanvas/claims.clj\nsrc/a.clj\n"
                 ["file" "show" "-r" "fork_point(main | @)" "canvas/claims.clj"] ";; as-on-main"}]
    (doseq [[p content] {"deps.edn" "{:aliases {:fukan {:extra-paths [\".\"]}}}"
                         "canvas/claims.clj" ";; as-on-branch"
                         "src/a.clj" "(ns a)"}]
      (fs/create-dirs (fs/parent (fs/path wt p)))
      (spit (str (fs/path wt p)) content))
    (try
      (with-redefs [project/get-project (constantly {:design {:cmd fukan}})
                    jj/jj! (fn [_ & args]
                             (if-let [out (get at-main (vec args))] {:exit 0 :out out} {:exit 1 :out ""}))
                    launch/sh! (let [sh! launch/sh!]
                                 (fn [opts & argv]
                                   (if (= "jj" (first argv))
                                     (if-let [out (get at-main (vec (rest argv)))] {:exit 0 :out out :err ""} {:exit 1 :out "" :err ""})
                                     (apply sh! opts argv))))]
        (is (= {:status :listed :elements [row]} (#'land/base-listing :nido (str wt)))))
      (testing "and deleting what was read deletes none of the worktree it was linked from"
        (is (= ";; as-on-branch" (slurp (str (fs/path wt "canvas/claims.clj")))))
        (is (fs/exists? (fs/path wt "deps.edn")))
        (is (fs/exists? (fs/path wt "src/a.clj"))))
      (finally (fs/delete-tree wt)))))

;; A real jj repo: the branch forks while main declares a claim one way, then main rewords it in
;; a later landing. The branch carries the claim as it was at the fork, which it never changed.
(deftest the-base-is-where-the-branch-left-main-not-mains-tip
  (let [root (fs/create-temp-dir {:prefix "land-base-test"})
        wt   (str (fs/path root "wt"))
        jj!  (fn [& args]
               (let [{:keys [exit err out]} (apply babashka.process/shell
                                                   {:dir wt :out :string :err :string :continue true}
                                                   "jj" args)]
                 (when-not (zero? exit) (throw (ex-info (str "jj " (str/join " " args) ": " err) {})))
                 (str/trim out)))
        claim (fn [text] (spit (str (fs/path wt "canvas/claims.clj")) text))]
    (try
      (babashka.process/shell {:dir (str root) :out :string :err :string} "jj" "git" "init" wt)
      (fs/create-dirs (fs/path wt "canvas"))
      (claim ";; as-at-the-fork")
      (jj! "describe" "-m" "base")
      (jj! "bookmark" "create" "main" "-r" "@")
      (jj! "new" "-m" "the branch")
      (spit (str (fs/path wt "branch.txt")) "work")
      (let [branch (jj! "log" "--no-graph" "-r" "@" "-T" "change_id")]
        (jj! "new" "main" "-m" "a later landing rewords the claim")
        (claim ";; as-main-reworded-it")
        (jj! "bookmark" "set" "main" "-r" "@")
        (jj! "edit" branch))
      (with-redefs [design/design-of (constantly {:spec-dirs ["canvas"]})
                    design/elements  (fn [_ dir] {:status :listed
                                                  :elements [(slurp (str (fs/path dir "canvas/claims.clj")))]})]
        (is (= {:status :listed :elements [";; as-at-the-fork"]} (#'land/base-listing :nido wt))
            "a claim main changed after the fork is main's, not this branch's"))
      (finally (fs/delete-tree root)))))

(deftest a-declaration-nobody-could-read-refuses-rather-than-waving-through
  (let [[code out] (land-claims {:elements {:status :undecidable :error "extraction could not read src/x.clj"}})]
    (is (= 2 code))
    (is (str/includes? out "could not be read: extraction could not read src/x.clj")))
  (let [[code out] (land-claims {:elements (listed (claim-row "one-summing-path"
                                                              "the aggregate is the only summing path"
                                                              ["canvas.a/m"]))
                                 :base {:status :undecidable :error "main names no revision"}})]
    (is (= 2 code) "a base nobody could read cannot say which declared claims are this branch's")
    (is (str/includes? out "main names no revision"))))

(deftest a-slice-that-may-not-land-is-refused-before-the-push
  (with-redefs [cws/read-ws (fn [_ id] {:id id :entries []})
                cws/slice-unlandable (fn [_ w] {:reason :rests-unlanded :message (str (:id w) " rests on plans not yet landed: 3")})]
    (let [[code out] (run {:session? true})]
      (is (= 1 code))
      (is (str/includes? out "land:check REFUSED · rests-unlanded"))))
  (with-redefs [cws/read-ws (fn [_ id] {:id id :entries []})
                cws/slice-unlandable (constantly nil)]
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
      (#'tasks.nido-land/run-check "/tmp/land-tree" "/tmp/ws")
      (is (= [{"NIDO_HOME" "/tmp/m-mothership" "NIDO_MACHINE" "/tmp/m"}
              {"NIDO_HOME" "/tmp/m-mothership" "NIDO_MACHINE" "/tmp/m"}]
             @seen)))))

(deftest a-landing-runs-as-the-landing-job-it-is
  (let [seen (atom nil)]
    ;; Not inside a landing Job, whatever this suite's environment says: a landing runs this
    ;; suite under NIDO_LANDING_JOB=1.
    (with-redefs [tasks.nido-land/in-landing-job? (constantly false)
                  nido.boot.jobs/command-runner
                  (fn [t] (fn [argv opts] (reset! seen [t argv (:env opts)]) {:exit 0 :out "" :err ""}))
                  land/land (fn [& _] (throw (ex-info "the landing ran in no Job" {})))]
      (land/land-cmd ":rev" "abc"))
    (is (= :landing (first @seen)) "opened as a :landing Job at the program's entry")
    (is (= ["nido:land" ":rev" "abc"] (vec (take-last 3 (second @seen)))) "running the landing it was asked for")
    (is (= {"NIDO_LANDING_JOB" "1"} (nth @seen 2)) "which, inside that Job, lands rather than opening another")))
