(ns nido.design.check-test
  "The seam between nido and fukan, exercised without a JVM: `:cmd` is configuration, so a test
   substitutes a shell script that answers the way fukan would and asserts what nido makes of it."
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.design.check :as design]
   [nido.platform.process]
   [nido.platform.project :as project]))

(defn- worktree-with
  "A temp worktree holding `files` (path → content)."
  [files]
  (let [tmp (fs/create-temp-dir)]
    (doseq [[p content] files
            :let [f (fs/path tmp p)]]
      (fs/create-dirs (fs/parent f))
      (spit (str f) content))
    tmp))

(defn- answering
  "A `:cmd` that prints `out` and exits `code` — fukan's contract, without fukan."
  [out code]
  ["sh" "-c" (str "cat <<'EOF'\n" out "\nEOF\nexit " code)])

(deftest a-project-with-no-canvas-declares-no-design
  (let [wt (worktree-with {"src/nido/platform/core.clj" "(ns nido.platform.core)"})]
    (try
      (with-redefs [project/get-project (constantly nil)]
        (is (nil? (design/design-of "p" wt)))
        (is (= :unmodelled (:status (design/check "p" wt)))
            "an unmodelled project is not a broken one — most projects nido drives declare nothing"))
      (finally (fs/delete-tree wt)))))

(deftest a-canvas-in-the-worktree-is-the-declaration
  (testing "detection is by convention: .clj under the spec-dirs, no registration"
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project (constantly nil)]
          (let [d (design/design-of "p" wt)]
            (is (some? d))
            (is (= 1 (count (:files d))))
            (is (str/ends-with? (first (:files d)) "canvas/bands.clj"))))
        (finally (fs/delete-tree wt))))))

(deftest a-project-may-override-where-its-design-lives
  (let [wt (worktree-with {"design/model.clj" "(ns design.model)"})]
    (try
      (with-redefs [project/get-project (constantly {:design {:spec-dirs ["design"] :src "src/main"}})]
        (let [d (design/design-of "p" wt)]
          (is (some? d) "the override is where it looks")
          (is (= "src/main" (:src d)))
          (is (= (:cmd design/default-design) (:cmd d))
              "an override supplies only what it changes")))
      (finally (fs/delete-tree wt)))))

(deftest the-element-listing-is-read-as-data
  (let [wt     (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        row    {:id "canvas.a/m" :sort :fukan.common.vocab.code.module/Module
                :ns "a" :file "src/a.clj" :declaration "d1"}
        listed (fn [out code]
                 (with-redefs [project/get-project (constantly {:design {:cmd (answering out code)}})]
                   (design/elements "p" wt)))]
    (try
      (testing "a listing fukan printed comes back as its rows, whatever else each row carries"
        (is (= {:status :listed :elements [row]} (listed (pr-str {:elements [row]}) 0))))
      (testing "an empty listing is an answer when fukan printed one"
        (is (= {:status :listed :elements []} (listed "{:elements []}" 0))))
      (testing "a failed or unreadable listing is undecidable, never an empty one — a caller
                resolving names against [] would read every name as undeclared"
        (is (= :undecidable (:status (listed "" 2))))
        (is (= :undecidable (:status (listed "not a listing" 0)))))
      (finally (fs/delete-tree wt)))))

(deftest a-listing-says-why-there-is-none-as-data
  (let [wt     (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        listed (fn [out code]
                 (with-redefs [project/get-project (constantly {:design {:cmd (answering out code)}})]
                   (design/elements "p" wt)))]
    (try
      (testing "a run that printed no listing for any reason but a load is :unanswered"
        (is (= :unanswered (:cause (listed "" 2))))
        (is (= :unanswered (:cause (listed "not a listing" 0))))
        (is (= :unanswered (:cause (listed (pr-str {:undecidable true :error "a law would not compile"}) 2)))))
      (testing "a listing is never tagged"
        (is (not (contains? (listed "{:elements []}" 0) :cause))))
      (finally (fs/delete-tree wt)))))

(deftest a-load-failure-names-the-namespace-that-broke
  ;; ws-20261126-da4bc4: an amender added a second (Operation payload …) to canvas/review/core.clj,
  ;; and fukan answered "failed to load canvas namespace canvas.claims.amend-refusal" — a bystander
  ;; that merely requires the module that broke. Requiring the edited namespace on its own is what
  ;; names the form.
  (let [wt       (worktree-with {"canvas/review/core.clj"         "(ns canvas.review.core)"
                                 "canvas/claims/amend_refusal.clj" "(ns canvas.claims.amend-refusal)"})
        fukan    (answering (pr-str {:undecidable true
                                     :error "canvas-source: failed to load canvas namespace canvas.claims.amend-refusal"
                                     :because []})
                            2)
        ;; requires canvas.review.core as Clojure would report it; the bystander loads
        loader   ["sh" "-c" (str "case \"$1\" in *canvas.review.core*)"
                                 " echo 'WARNING: run! already refers to: #clojure.core/run!' >&2;"
                                 " echo 'Syntax error macroexpanding Module at (canvas/review/core.clj:22:1).' >&2;"
                                 " echo 'Module review-analysis: authors 2 instances named `payload` — one `def`, so only the last survives and the others are lost. Rename them.' >&2;"
                                 " echo 'Full report at:' >&2; echo '/tmp/clojure-1.edn' >&2; exit 1;;"
                                 " *) exit 0;; esac")
                  "loader"]
        listing  (fn [changed]
                   (with-redefs [project/get-project (constantly {:design {:cmd fukan :load-cmd loader}})]
                     (design/elements "p" wt changed)))]
    (try
      (testing "the edited namespace is required on its own, and its own error is the one handed on"
        (let [r (listing ["canvas/review/core.clj"])]
          (is (= :undecidable (:status r)))
          (is (= :load-failure (:cause r)))
          (is (str/includes? (:error r) "canvas.review.core"))
          (is (str/includes? (:error r) "authors 2 instances named `payload`"))
          (is (not (str/includes? (:error r) "WARNING")) "the classpath's warnings are not the cause")
          (is (not (str/includes? (:error r) "Full report")))))
      (testing "with no edited namespace named, the one fukan named is required — and its load
                error, which Clojure reports at the form that broke, is still the cause"
        (let [r (with-redefs [project/get-project
                              (constantly {:design {:cmd fukan
                                                    :load-cmd ["sh" "-c" (str "echo 'Syntax error macroexpanding Module at (canvas/review/core.clj:22:1).' >&2;"
                                                                              " echo 'Module review-analysis: authors 2 instances named `payload`.' >&2; exit 1")
                                                               "loader"]}})]
                  (design/elements "p" wt))]
          (is (= :load-failure (:cause r)))
          (is (str/includes? (:error r) "canvas/review/core.clj:22"))))
      (testing "a load nothing can trace keeps fukan's own error, still tagged as a load failure"
        (let [r (with-redefs [project/get-project
                              (constantly {:design {:cmd fukan :load-cmd ["sh" "-c" "exit 0" "loader"]}})]
                  (design/elements "p" wt))]
          (is (= :load-failure (:cause r)))
          (is (str/includes? (:error r) "canvas.claims.amend-refusal"))))
      (finally (fs/delete-tree wt)))))

(deftest a-project-with-no-canvas-lists-no-elements
  (let [wt (worktree-with {"src/a.clj" "(ns a)"})]
    (try
      (with-redefs [project/get-project (constantly nil)]
        (is (= {:status :unmodelled} (design/elements "p" wt))))
      (finally (fs/delete-tree wt)))))

(deftest the-checkers-exit-code-is-the-verdict
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})
        run (fn [out code]
              (with-redefs [project/get-project (constantly {:design {:cmd (answering out code)}})]
                (design/check "p" wt)))]
    (try
      (is (= :satisfied (:status (run "{:ok true :violations []}" 0))))

      (testing "a violation carries its named offender TUPLES through unflattened"
        (let [r (run (pr-str {:ok false
                              :violations [{:law "no undeclared edge"
                                            :offenders [["a.b" "c.d" "Review" "Vsdd"]]}]})
                     1)]
          (is (= :violated (:status r)))
          (is (= [["a.b" "c.d" "Review" "Vsdd"]] (:offenders (first (:violations r)))))))

      (testing "a checker that did not decide is never read as a clean bill of health"
        (is (= :undecidable (:status (run "{:undecidable true :error \"a law would not compile\"}" 2))))
        (is (= :undecidable (:status (run "this is not edn at all" 1)))
            "exit 1 with an unreadable report decided nothing either"))
      (finally (fs/delete-tree wt)))))

(deftest an-offender-row-is-labelled-by-the-law-s-own-var-names
  (testing "four names in a line read as a four-hop chain, which is not what they are. The
            labels come from the law, so nido never holds a second, drifting copy of what
            each law's columns mean."
    (let [text (design/violation-text
                {:status :violated
                 :violations [{:law "no undeclared edge"
                               :vars ["?from" "?to" "?from-band" "?to-band"]
                               :offenders [["a.b" "c.d" "Review" "Vsdd"]]}]})]
      (is (str/includes? text "from=a.b  to=c.d  from-band=Review  to-band=Vsdd"))))

  (testing "a law that named no vars still renders every column — the second half of an edge
            is the half that says what to do about it"
    (let [text (design/violation-text
                {:status :violated
                 :violations [{:law "no undeclared edge" :offenders [["a.b" "c.d"]]}]})]
      (is (str/includes? text "a.b · c.d"))))

  (is (= "" (design/violation-text {:status :satisfied}))
      "nothing to say renders as nothing, so a caller can splice it in unconditionally"))

(deftest the-design-document-comes-from-fukan-not-from-the-files
  (testing "fukan is what knows what a design IS — which vocabularies were instantiated, which
            nodes are the project's rather than the meta-grammar's, how an instance was
            authored. Reading canvas/**.clj worked only where a design happens to be one
            hand-written file, which is a property of one project, not of designs."
    (let [wt (worktree-with {"canvas/bands.clj" ";; requires and helper fns live here too"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd (answering "(Band Platform \"the floor\" {})" 0)}})]
          (is (= {:status :described :document "(Band Platform \"the floor\" {})"}
                 (design/describe "p" wt))
              "what fukan rendered, not what the file said"))
        (finally (fs/delete-tree wt))))))

(deftest a-project-with-no-canvas-is-unmodelled-rather-than-undecidable
  (let [wt (worktree-with {"src/a.clj" "(ns a)"})]
    (try
      (with-redefs [project/get-project (constantly nil)]
        (is (= {:status :unmodelled} (design/describe "p" wt))
            "nothing to render, and nothing went wrong — the two must not share an answer"))
      (finally (fs/delete-tree wt)))))

(deftest a-renderer-that-failed-says-so-rather-than-answering-unmodelled
  (testing "the failure that used to be invisible. Both cases produced nil, so a briefing
            omitted its section either way and a modelled project whose render broke was
            briefed exactly like a project that declares nothing — while the landing gate went
            on refusing violations of the declaration nobody was shown."
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd (answering "{:undecidable true}" 2)}})]
          (is (= :undecidable (:status (design/describe "p" wt)))
              "a render that exited non-zero is nobody being able to tell, not an absent design")
          (is (seq (:error (design/describe "p" wt)))
              "and it carries why, since the reader's next move depends on which failure it was"))
        (finally (fs/delete-tree wt))))))

(deftest a-render-that-runs-out-of-time-names-selection-as-the-way-out
  (testing "the case that actually bit nido: unscoped, a large model cannot render inside a
            session start's budget, and the fix is to ask for less rather than to wait longer.
            Said only when nothing narrowed it — a reader who already set a scope must not be
            sent after a knob they turned."
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd ["sh" "-c" "sleep 30"]}})]
          ;; var-quoted because the budget is private: it is a property of the seam, not a knob
          (with-redefs-fn {#'design/describe-timeout-ms 200}
            (fn []
              (let [{:keys [status error]} (design/describe "p" wt)]
                (is (= :undecidable status))
                (is (str/includes? error "--select")
                    "the message names the escape — the reader is an agent or a hurried human")))))
        (finally (fs/delete-tree wt))))))

(deftest a-render-the-machine-has-no-room-for-is-given-up
  ;; a session's start holds a lease while it renders: waiting for good, starts wait on each other
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"}) withdrawn (promise)]
    (try
      (with-redefs [project/get-project (constantly {:design {:cmd ["fukan"]}})]
        (with-redefs-fn {#'design/render-admission-ms 100
                         #'design/*runner* (fn [_ _] (try (Thread/sleep 30000) {:exit 0 :out "late" :err ""}
                                                          (catch InterruptedException e (deliver withdrawn true) (throw e))))}
          (fn []
            (let [{:keys [status error]} (design/describe "p" wt)]
              (is (= :undecidable status))
              (is (str/includes? error "had no room for the render's Job"))
              (is (true? (deref withdrawn 5000 nil)) "its Job is withdrawn, never left in line")))))
      (finally (fs/delete-tree wt)))))

(deftest the-document-is-whole-however-large-it-is
  (testing "the seam renders, it does not budget. A cap here was inherited by every reader,
            including the one that compares two renderings — for which a truncated document is
            not a smaller answer but a wrong one, since every change past the cut reads as no
            change. The briefing that has a budget applies its own."
    (let [wt (worktree-with {"canvas/big.clj" "(ns canvas.big)"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd (answering (str/join (repeat 20000 "x")) 0)}})]
          (let [{:keys [status document]} (design/describe "p" wt)]
            (is (= :described status))
            (is (= 20000 (count document)) "whole, not capped")))
        (finally (fs/delete-tree wt))))))

(defn- echoing-args
  "A `:cmd` that prints the arguments nido appended to it — the verb lands in `$0`, its flags
   in `$*` — so a test can assert what was actually asked of fukan."
  []
  ["sh" "-c" "echo \"$0 $*\"; exit 0"])

(deftest a-configured-selection-reaches-the-renderer
  (testing "a design that has outgrown a briefing is SCOPED rather than cut: `:select` carries
            datalog clauses through to fukan, which answers a narrower question in full instead
            of a wide one truncated"
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd (echoing-args) :select '[(Band ?n)]}})]
          (let [asked (:document (design/describe "p" wt))]
            (is (str/includes? asked "describe"))
            (is (str/includes? asked "--select [(Band ?n)]")
                "the clauses arrive as one argument, readable by fukan's edn parse")))
        (finally (fs/delete-tree wt))))))

(deftest no-selection-asks-for-the-whole-design
  (testing "the default is everything. Most projects declare a design small enough to read
            whole, and a default that scoped it would hide the rest without saying so"
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project (constantly {:design {:cmd (echoing-args)}})]
          (is (not (str/includes? (:document (design/describe "p" wt)) "--select"))))
        (finally (fs/delete-tree wt))))))

(deftest an-explicit-scope-beats-the-projects-configured-default
  (testing "the caller with a scope got it from a baseline that read the code; the project
            default was set by someone who had not"
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project
                      (constantly {:design {:cmd (echoing-args) :select '[(Band ?n)]}})]
          (is (str/includes? (:document (design/describe "p" wt '[(Module ?n)])) "--select [(Module ?n)]")
              "the workstream's scope, not the project's"))
        (finally (fs/delete-tree wt))))))

(deftest no-scope-and-no-default-asks-for-everything
  (testing "before its workstream is baselined a session has no scope, and that is right: the
            round whose job is to establish one cannot be handed one"
    (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
      (try
        (with-redefs [project/get-project (constantly {:design {:cmd (echoing-args)}})]
          (is (not (str/includes? (:document (design/describe "p" wt nil)) "--select"))))
        (finally (fs/delete-tree wt))))))

;; ── diff: what a branch changes about the declaration ────────────────────────

(defn- rendering
  "A `describe` that answers `by-dir`: {<dir> <document>}. A dir it does not know declares
   nothing, which is how the adoption case is set up."
  [by-dir]
  (fn [_project dir & _]
    (if-let [doc (get by-dir dir)]
      {:status :described :document doc}
      {:status :unmodelled})))

(deftest a-branch-that-changed-nothing-says-so-rather-than-showing-an-empty-diff
  (testing "unchanged and unmodelled are different answers, and only the first is a fact about
            the branch — a project with no design never had one to leave alone"
    (with-redefs [design/describe (rendering {"/head" "(Band A)" "/base" "(Band A)"})]
      (let [{:keys [status digest diff]} (design/diff "p" "/head" "/base")]
        (is (= :unchanged status))
        (is (seq digest) "and still names what it read, so an approval can quote it")
        (is (nil? diff))))))

(deftest a-changed-declaration-comes-back-as-a-diff-of-fukans-own-renderings
  (with-redefs [design/describe (rendering {"/head" "(Band A)\n(Band B)" "/base" "(Band A)"})]
    (let [{:keys [status diff digest]} (design/diff "p" "/head" "/base")]
      (is (= :changed status))
      (is (str/includes? diff "+(Band B)") "the addition, in fukan's words rather than the file's")
      (is (str/includes? diff "the design at the base"))
      (is (seq digest)))))

(deftest adopting-fukan-is-a-change-rather-than-an-error
  (testing "a branch that adds a canvas changes the declared design from nothing to something,
            which is exactly what a reviewer wants to see"
    (with-redefs [design/describe (rendering {"/head" "(Band A)"})]
      (let [{:keys [status diff]} (design/diff "p" "/head" "/base")]
        (is (= :changed status))
        (is (str/includes? diff "+(Band A)"))))))

(deftest a-project-with-no-design-at-either-end-has-no-diff-to-show
  (with-redefs [design/describe (rendering {})]
    (is (= {:status :unmodelled} (design/diff "p" "/head" "/base"))
        "neither end declares one, so there is no design here to have changed")))

(deftest deleting-the-last-declaration-is-a-change-not-an-unmodelled-project
  (with-redefs [design/describe (rendering {"/base" "(Band A)"})]
    (let [{:keys [status diff]} (design/diff "p" "/head" "/base")]
      (is (= :changed status)
          "the mirror of adopting fukan, and the change a reviewer would least like to see
           reported as `this project declares no design`")
      (is (str/includes? diff "-(Band A)")))))

(deftest an-end-that-would-not-render-is-undecidable-and-says-which-end
  (testing "the two failures need different fixes — a branch that broke its own canvas and a
            base that cannot be rendered are not the same problem"
    (with-redefs [design/describe (fn [_ dir & _]
                                    (if (= dir "/head")
                                      {:status :undecidable :error "boom"}
                                      {:status :described :document "(Band A)"}))]
      (is (str/includes? (:error (design/diff "p" "/head" "/base")) "this branch's")))
    (with-redefs [design/describe (fn [_ dir & _]
                                    (if (= dir "/base")
                                      {:status :undecidable :error "boom"}
                                      {:status :described :document "(Band A)"}))]
      (let [{:keys [status error]} (design/diff "p" "/head" "/base")]
        (is (= :undecidable status))
        (is (str/includes? error "the base's"))))))

(deftest every-fukan-verb-runs-as-a-job-capped-at-8g
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})
        asked (atom nil)
        orig design/*runner*]
    (try
      (with-redefs [project/get-project (constantly {:design {:cmd (answering "{:violations []}" 0)}})]
        (binding [design/*runner* (fn [argv opts] (reset! asked [argv opts]) (orig argv opts))]
          (is (= :satisfied (:status (design/check "p" wt))))
          (is (= {:memory (* 8 1024 1024 1024)} (:caps (second @asked)) design/fukan-caps)
              "its Job's :job Enclosure is capped at 8G")
          (is (not-any? #(re-find #"systemd-run" (str %)) (first @asked))
              "the argv places nothing itself: the Enclosure's driver does")
          (is (not-any? #(re-find #"nido-admission" (str %)) (first @asked))
              "the argv takes no lease inside its Job: the Job's admission is its gate")))
      (finally (fs/delete-tree wt)))))

(deftest a-fukan-verb-killed-by-a-signal-is-undecidable
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
    (try
      (with-redefs [project/get-project (constantly {:design {:cmd ["sh" "-c" "kill -9 $$"]}})]
        (is (= :undecidable (:status (design/check "p" wt))) "as the cap's kill reads"))
      (finally (fs/delete-tree wt)))))

(deftest the-load-error-diagnostic-runs-as-a-fukan-job-on-its-own-admission
  ;; It is a process on fukan's classpath design-check starts: a :fukan-check Job like any fukan
  ;; reading, admitted as that Job and gated no further inside it [nested-work-runs-on-its-allocation].
  (let [ran (atom nil)]
    (binding [design/*runner* (fn [argv opts] (reset! ran [argv opts]) {:exit 1 :out "" :err "boom"})]
      (is (= "boom" (#'design/load-error {:load-cmd ["clojure" "-e"]} (str (fs/temp-dir)) "canvas.x"))))
    (is (= ["clojure" "-e" "(require 'canvas.x)"] (first @ran)) "its argv takes no lease of its own")
    (is (= design/fukan-caps (:caps (second @ran))))))

(deftest every-modelled-check-says-which-fukan-answered
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})
        run (fn [rev]
              (with-redefs [project/get-project (constantly {:design {:cmd (answering "{:ok true}" 0)}})
                            design/fukan-revision (fn [& _] rev)]
                (design/check "p" wt)))]
    (try
      (testing "carried on the result, as read"
        (is (= {:kind :root :root "/f"} (:fukan (run {:kind :root :root "/f"})))))
      (testing "an unread revision never changes the status"
        (is (= (:status (run {:kind :root :root "/f"}))
               (:status (run {:kind :unread :unread "no"})))))
      (testing "a command whose classpath nido cannot ask for is unread, and the check still answers"
        (with-redefs [project/get-project (constantly {:design {:cmd (answering "{:ok true}" 0)}})]
          (let [r (design/check "p" wt)]
            (is (= :satisfied (:status r)))
            (is (= :unread (get-in r [:fukan :kind]))))))
      (finally (fs/delete-tree wt)))))

(defn- sh! [dir & argv]
  (let [r (babashka.process/sh (vec argv) {:dir (str dir)})]
    (when-not (zero? (:exit r)) (throw (ex-info (str "failed: " argv " " (:err r)) r)))
    (str/trim (:out r))))

(deftest the-check-reports-the-fukan-its-own-run-resolves
  ;; The revision is read where the check runs fukan, by the same executable under the same
  ;; environment — never from a directory re-derived off the declaration's path. The worktree
  ;; here sits under a directory named like its spec dir (`<outer>/canvas/project`), where the
  ;; first `/canvas/` of a declaration's path names <outer>, and <outer> resolves another fukan.
  (let [outer  (fs/create-temp-dir)
        wt     (fs/path outer "canvas" "project")
        mine   (worktree-with {"deps.edn" "{}" "src/fukan/cli.clj" "(ns fukan.cli)"})
        decoy  (worktree-with {"deps.edn" "{}" "src/fukan/cli.clj" "(ns fukan.cli)"})
        bin    (worktree-with {})
        log    (str (fs/path bin "log"))
        exe    (str (fs/path bin "clojure"))
        ;; resolves fukan from a file in its cwd — what a deps.edn alias is to the real one — and
        ;; logs, per invocation, the cwd and every variable the clojure CLI's resolution reads
        script (str "#!/bin/sh\n"
                    "echo \"$1|$(pwd)|$HOME|${CLJ_CONFIG-}|${XDG_CONFIG_HOME-}|${CLJ_CACHE-}|$PATH\" >> " log "\n"
                    "if [ \"$1\" = -Spath ]; then echo \"$(cat fukan-at)/src\"; exit 0; fi\n"
                    "echo '{:ok true}'\n")]
    (try
      (fs/create-dirs (fs/path wt "canvas"))
      (spit (str (fs/path wt "canvas" "bands.clj")) "(ns canvas.bands)")
      (spit (str (fs/path wt "fukan-at")) (str mine))
      (spit (str (fs/path outer "fukan-at")) (str decoy))
      (spit exe script)
      (fs/set-posix-file-permissions exe "rwxr-xr-x")
      (with-redefs [project/get-project (constantly {:design {:cmd [exe "-M:fukan" "-m" "fukan.cli"]}})]
        (let [r (design/check "p" (str wt))]
          (is (= :satisfied (:status r)))
          (testing "the root is the fukan the worktree resolves, not the one its outer directory does"
            (is (= {:kind :root :root (str (fs/canonicalize mine))} (:fukan r))))
          (testing "the classpath was read where, and under what, the check's own run resolved"
            (let [[spath run :as lines] (map #(str/split % #"\|" -1) (str/split-lines (slurp log)))]
              (is (= 2 (count lines)))
              (is (= "-Spath" (first spath)))
              (is (= "-M:fukan" (first run)))
              (is (= (rest run) (rest spath)) "same cwd, same CLI configuration, same PATH")
              (is (= (str (fs/canonicalize wt)) (str (fs/canonicalize (second run)))))))))
      (finally (doseq [d [outer mine decoy bin]] (fs/delete-tree d))))))

(deftest the-fukan-revision-is-read-from-the-workspace-the-command-resolves
  (let [fukan (worktree-with {"deps.edn" "{}" "src/fukan/cli.clj" "(ns fukan.cli)" "README" "fukan"})
        bin   (worktree-with {"clojure" (str "#!/bin/sh\necho '/nowhere/x.jar:" fukan "/src'\n")})
        wt    (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})
        cmd   [(str (fs/path bin "clojure")) "-M:fukan" "-m" "fukan.cli"]
        root  (str (fs/canonicalize fukan))
        cfg   #(hash-map :cmd cmd :spec-dirs ["canvas"] :files [(str (fs/path wt "canvas/bands.clj"))])]
    (try
      (fs/set-posix-file-permissions (fs/path bin "clojure") "rwxr-xr-x")
      (testing "a root that is no jj workspace says only where it is"
        (is (= {:kind :root :root root} (design/fukan-revision (cfg) (str wt)))))
      (testing "a command entering through a wrapper the worktree holds is still read at fukan's root"
        (let [wrap (worktree-with {"deps.edn" "{}" "scripts/fukan_roots.clj" "(ns scripts.fukan-roots)"})
              b2   (worktree-with {"clojure" (str "#!/bin/sh\necho '" wrap ":" fukan "/src'\n")})]
          (try
            (fs/set-posix-file-permissions (fs/path b2 "clojure") "rwxr-xr-x")
            (is (= {:kind :root :root root}
                   (design/fukan-revision (assoc (cfg) :cmd [(str (fs/path b2 "clojure")) "-M:fukan" "-m" "scripts.fukan-roots"])
                                          (str wt))))
            (finally (fs/delete-tree wrap) (fs/delete-tree b2)))))
      (testing "a git checkout, as a git dependency's fetched tree is: the commit it is at, and its edits"
        (let [git (fn [& argv] (apply sh! fukan "git" "-c" "user.name=t" "-c" "user.email=t@t" argv))
              dep (fs/path (fs/create-temp-dir) "dep")
              b3  (worktree-with {"clojure" (str "#!/bin/sh\necho '" dep "/src'\n")})
              rev #(design/fukan-revision (assoc (cfg) :cmd [(str (fs/path b3 "clojure")) "-M:fukan" "-m" "fukan.cli"])
                                          (str wt))]
          (try
            (fs/set-posix-file-permissions (fs/path b3 "clojure") "rwxr-xr-x")
            (git "init" "-q") (git "add" ".") (git "commit" "-qm" "fukan")
            (git "worktree" "add" "-q" "--detach" (str dep))
            (let [at {:kind :checkout :root (str (fs/canonicalize dep)) :commit (git "rev-parse" "HEAD")
                      :edited false :working-copy false}]
              (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
                (is (= at (rev)))
                (spit (str (fs/path dep "README")) "edited")
                (is (= (assoc at :edited true) (rev)) "an edited checkout says so, so no answer of it is reused")))
            (finally (fs/delete-tree (fs/parent dep)) (fs/delete-tree b3) (fs/delete-tree (fs/path fukan ".git"))))))
      (sh! fukan "jj" "git" "init")
      (sh! fukan "jj" "commit" "-m" "fukan")
      (let [base (sh! fukan "jj" "log" "-r" "@-" "--no-graph" "-T" "commit_id")
            ops  #(sh! fukan "jj" "op" "log" "--no-graph" "-T" "id ++ \"\\n\"" "--ignore-working-copy")
            before (ops)]
        (testing "a pinned workspace: the commit it sits on, not fukan's registered checkout"
          (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
            (is (= {:kind :workspace :root root :commit base :edited false :working-copy false}
                   (design/fukan-revision (cfg) (str wt))))))
        (testing "fukan's registered checkout reads as the working copy"
          (with-redefs [project/get-project (constantly {:directory (str fukan)})]
            (is (true? (:working-copy (design/fukan-revision (cfg) (str wt)))))))
        (testing "reading it moves nothing: jj records no operation"
          (is (= before (ops))))
        (testing "an edit jj has not snapshotted is an edit: fukan runs the files on disk"
          (spit (str (fs/path fukan "src/fukan/cli.clj")) "(ns fukan.cli) (def edited 1)")
          (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
            (let [rev (design/fukan-revision (cfg) (str wt))]
              (is (true? (:edited rev)))
              (is (= base (:commit rev)))))
          (is (= before (ops)) "and reading it still snapshots nothing")
          (spit (str (fs/path fukan "src/fukan/cli.clj")) "(ns fukan.cli)")
          (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
            (is (false? (:edited (design/fukan-revision (cfg) (str wt)))) "put back, the copy is clean again")))
        (testing "a new file jj has not recorded, or a removed one, is an edit too"
          (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
            (spit (str (fs/path fukan "src/fukan/new.clj")) "(ns fukan.new)")
            (is (true? (:edited (design/fukan-revision (cfg) (str wt)))))
            (fs/delete (fs/path fukan "src/fukan/new.clj"))
            (fs/delete (fs/path fukan "README"))
            (is (true? (:edited (design/fukan-revision (cfg) (str wt)))))))
        (is (= before (ops)) "no read along the way recorded a jj operation")
        (testing "what counts is the files against the commit reported, whatever jj last recorded"
          (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
            (spit (str (fs/path fukan "README")) "fukan")
            (spit (str (fs/path fukan "src/fukan/cli.clj")) "(ns fukan.cli) (def edited 1)")
            (sh! fukan "jj" "status")
            (is (true? (:edited (design/fukan-revision (cfg) (str wt)))) "a snapshotted edit is an edit")
            (spit (str (fs/path fukan "src/fukan/cli.clj")) "(ns fukan.cli)")
            (is (false? (:edited (design/fukan-revision (cfg) (str wt))))
                "reverted on disk after jj recorded it, the files are the commit's again")))
        (testing "a workspace another one made stale names the commit its files hold, not jj's newest"
          (fs/delete-tree (fs/path fukan "src/fukan/new.clj"))
          (spit (str (fs/path fukan "README")) "fukan")
          (let [other (str (fs/path (fs/temp-dir) (str "fukan-other-" (random-uuid))))]
            (try
              (sh! fukan "jj" "workspace" "add" "--name" "other" other)
              (sh! other "jj" "new" base "-m" "elsewhere")
              (spit (str (fs/path other "OTHER")) "x")
              (sh! other "jj" "rebase" "-r" "default@" "-d" "@")
              (with-redefs [project/get-project (constantly {:directory "/elsewhere"})]
                (is (= base (:commit (design/fukan-revision (cfg) (str wt))))))
              (finally (fs/delete-tree other))))))
      (finally (fs/delete-tree fukan) (fs/delete-tree bin) (fs/delete-tree wt)))))

(defn- counting
  "A `:cmd` that prints `out`, exits `code`, and appends a line to `counter` each time it runs."
  [counter out code]
  ["sh" "-c" (str "echo run >> '" counter "'\ncat <<'EOF'\n" out "\nEOF\nexit " code)])

(defn- runs [counter] (if (fs/exists? counter) (count (fs/read-all-lines counter)) 0))

(def ^:private pinned-fukan
  {:kind :workspace :root "/fukan-pin" :commit "abc" :edited false :working-copy false})

(deftest a-heavy-reading-of-inputs-already-read-is-answered-from-memory
  (testing "fukan is a cold JVM and minutes of model build; the same code read by the same fukan
            commit prints the same listing, so it is read once, not once per caller"
    (let [wt      (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          gate    (fs/create-temp-dir)
          counter (str (fs/path gate "count"))
          listed  (fn [cmd revision]
                    (with-redefs-fn {#'project/get-project (constantly {:design {:cmd cmd}})
                                     #'design/fukan-revision (constantly revision)
                                     #'design/gate-dir (constantly (fs/path gate "g"))}
                      #(design/elements "p" wt)))
          ok      (counting counter "{:elements []}" 0)]
      (try
        (is (= :listed (:status (listed ok pinned-fukan))))
        (is (= :listed (:status (listed ok pinned-fukan))))
        (is (= 1 (runs counter)) "the second identical reading ran nothing")
        (spit (str (fs/path wt "src/a.clj")) "(ns a) (def x 1)")
        (is (= :listed (:status (listed ok pinned-fukan))))
        (is (= 2 (runs counter)) "an edit to the code is a new reading")
        (listed ok (assoc pinned-fukan :edited true))
        (listed ok (assoc pinned-fukan :edited true))
        (is (= 4 (runs counter)) "a fukan with edits of its own is never answered from memory")
        (finally (fs/delete-tree wt) (fs/delete-tree gate))))))

(deftest a-readings-files-are-its-inputs-by-what-they-hold-never-by-name
  (testing "a ledger or a facts file is written under a new name for each reading of the same thing"
    (let [wt  (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          dir (fs/create-temp-dir)
          put (fn [n text] (let [f (str (fs/path dir n))] (spit f text) f))
          k   (fn [& flags] (#'design/reading-key {:cmd ["fukan"] :src "src" :spec-dirs ["canvas"]} wt "liveness" flags pinned-fukan))
          one (put "one.edn" "") two (put "two.edn" "") held (put "held.edn" "{:id 1}")]
      (try
        (is (string? (k "--ledger" one)))
        (is (= (k "--ledger" one) (k "--ledger" two)) "the same contents under another name are the same input")
        (is (= (k "--facts" (str "tip=" one)) (k "--facts" (str "tip=" two))))
        (is (not= (k "--ledger" one) (k "--ledger" held)) "other contents are another")
        (is (not= (k "--facts" (str "tip=" one)) (k "--facts" (str "goal=" one))) "and so is another plane")
        (is (not= (k "--facts" (str "a=" one) "--facts" (str "b=" held))
                  (k "--facts" (str "a=" held) "--facts" (str "b=" one))) "or the same two on each other's")
        (is (not= (k "--src" "src/a.clj") (k "--src" "src/b.clj")) "a path in the tree is still read by name")
        (finally (fs/delete-tree wt) (fs/delete-tree dir))))))

(deftest a-readings-code-outside-the-designs-source-root-is-its-input-too
  (let [wt  (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"
                            "lib/src/b.clj" "(ns b)" "other/c.clj" "(ns c)"
                            "scripts/my_roots.clj" "(ns scripts.my-roots)"
                            "fukan.edn" "{:extra-src [\"lib/src\"]}"})
        k   (fn [& flags]
              (#'design/reading-key {:cmd ["clojure" "-M:fukan" "-m" "scripts.my-roots"]
                                     :src "src" :spec-dirs ["canvas"]}
                                    wt "liveness" flags pinned-fukan))
        put (fn [f text] (spit (str (fs/path wt f)) text))
        moves? (fn [flags f text] (let [before (apply k flags)]
                                    (put f text)
                                    (and (string? before) (not= before (apply k flags)))))]
    (try
      (is (= (k "--src" "src") (k "--src" "src")))
      (is (moves? ["--src" "src"] "lib/src/b.clj" "(ns b) (def x 1)")
          "a root the tree's fukan.edn adds is read with the whole tree")
      (is (moves? ["--src" "src"] "scripts/my_roots.clj" "(ns scripts.my-roots) (def x 1)")
          "the wrapper the command enters through decides what is read")
      (is (moves? ["--src" "src,other"] "other/c.clj" "(ns c) (def x 1)")
          "a directory a flag names is read by what its files hold")
      (is (moves? ["--src" "other/c.clj"] "other/c.clj" "(ns c) (def x 2)")
          "and so is a file it names, in the worktree")
      (is (not (moves? ["--src" "src"] "other/c.clj" "(ns c) (def x 3)"))
          "code nothing names is no input")
      (is (moves? ["--src" "src"] "fukan.edn" "{:extra-src []}")
          "the roots themselves are an input")
      (testing "a wrapper the tree does not hold where it is looked for leaves nothing to remember by"
        (let [enters (fn [main] (#'design/reading-key {:cmd ["clojure" "-M:fukan" "-m" main]
                                                       :src "src" :spec-dirs ["canvas"]}
                                                      wt "liveness" ["--src" "src"] pinned-fukan))]
          (fs/create-dirs (fs/path wt "tools" "check"))
          (put "tools/check/wrapper.clj" "(ns check.wrapper)")
          (is (nil? (enters "check.wrapper")))
          (is (string? (enters "fukan.cli")) "fukan's own is the fukan commit's")))
      (finally (fs/delete-tree wt)))))

(deftest a-reading-is-named-by-any-fukan-at-a-known-unedited-commit
  (let [wt  (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        k   (fn [revision]
              (#'design/reading-key {:cmd ["clojure" "-M:fukan" "-m" "fukan.cli"] :src "src" :spec-dirs ["canvas"]}
                                    wt "liveness" ["--src" "src"] revision))
        at  {:kind :checkout :root "/deps/fukan" :commit "abc" :edited false :working-copy false}]
    (try
      (is (string? (k at)) "a git checkout, as a git dependency's is")
      (is (= (k at) (k at)))
      (is (not= (k at) (k (assoc at :commit "def"))) "another commit could answer otherwise")
      (is (nil? (k (assoc at :edited true))))
      (is (nil? (k {:kind :root :root "/deps/fukan"})) "a root with no commit names nothing")
      (finally (fs/delete-tree wt)))))

(deftest a-failed-heavy-reading-is-not-remembered
  (let [wt      (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        gate    (fs/create-temp-dir)
        counter (str (fs/path gate "count"))
        listed  (fn [] (with-redefs-fn {#'project/get-project (constantly {:design {:cmd (counting counter "" 137)}})
                                        #'design/fukan-revision (constantly pinned-fukan)
                                        #'design/gate-dir (constantly (fs/path gate "g"))}
                         #(design/elements "p" wt)))]
    (try
      (is (= :undecidable (:status (listed))))
      (is (= :undecidable (:status (listed))))
      (is (= 2 (runs counter)) "a killed run is asked again, never answered from memory")
      (finally (fs/delete-tree wt) (fs/delete-tree gate)))))

(deftest a-reading-whose-job-never-started-is-logged-unrun
  (testing "a Job the port refused ran no fukan: its exit -1 is logged as unrun, never as a run"
    (let [wt   (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          gate (fs/create-temp-dir)]
      (try
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))}
          #(binding [design/*runner* (fn [_ _] {:not-started true :message "refused"})]
             (design/elements "p" wt)
             (let [[line :as lines] (design/readings)]
               (is (= 1 (count lines)))
               (is (= {:exit -1 :unrun :start} (select-keys line [:exit :unrun]))))))
        (finally (fs/delete-tree wt) (fs/delete-tree gate))))))

;; A job port standing in for the core's: a reading over a worktree in `held` waits at the gate —
;; its Job never admitted, its on-start never called — until `release` is delivered; one over a
;; worktree in `running` is admitted (on-start called) and then waits for `release`; any other is
;; admitted and answers at once. Every call is counted per worktree in `asked`.
(defn- gate-port [{:keys [held running release asked]}]
  (fn [_argv {:keys [dir on-start]}]
    (swap! asked update dir (fnil inc 0))
    (cond
      (contains? held dir)    (do @release (when on-start (on-start {})) {:exit 0 :out "{:elements []}" :err ""})
      (contains? running dir) (do (when on-start (on-start {})) @release {:exit 0 :out "{:elements []}" :err ""})
      :else                   (do (when on-start (on-start {})) {:exit 0 :out "{:elements []}" :err ""}))))

(deftest a-reading-the-gate-holds-holds-no-other-reading-back
  (testing "2026-12-18: a landing's check, a Job's nested reading, queued behind readings the gate
            held for memory the landing's own leases kept; those readings held the host's fukan
            slots while they waited, so the check never reached the gate, and the landing never
            ended to free what they waited on. Only the gate holds a reading back: one made while
            others wait there — an identical one among them — reaches it and runs"
    (let [nested  (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          same    (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          others  (for [i (range 3)] (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" (str "(ns a" i ")")}))
          gate    (fs/create-temp-dir)
          release (promise)
          asked   (atom {})
          port    (gate-port {:held (set (map str (cons same others))) :release release :asked asked})]
      (try
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))
                         #'design/*runner* port}
          (fn []
            (let [waiting (mapv #(future (design/elements "p" (str %))) (cons same others))
                  _       (loop [n 0] (when (and (< n 100) (< (count @asked) 4)) (Thread/sleep 50) (recur (inc n))))
                  _       (is (= 4 (count @asked)) "every other reading is waiting at the gate")
                  mine    (future (design/elements "p" (str nested)))
                  answer  (deref mine 10000 ::stuck)]
              (is (not= ::stuck answer) "the reading made while others wait at the gate was not held back")
              (is (= :listed (:status answer)))
              (is (= 1 (get @asked (str nested))) "it ran, rather than waiting on the identical reading the gate holds")
              (future-cancel mine)
              (deliver release true)
              (is (every? #(= :listed (:status (deref % 10000 nil))) waiting) "and the held ones run once admitted"))))
        (finally (deliver release true)
                 (doseq [d (concat [nested same gate] others)] (fs/delete-tree d)))))))

(deftest an-identical-reading-that-runs-is-waited-on-not-run-again
  (testing "a reading whose identical reading runs now — its Job admitted — waits for that one's
            answer and runs nothing; past the wait it answers as a reading that did not finish"
    (let [wt      (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          twin    (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          gate    (fs/create-temp-dir)
          asked   (atom {})
          ready   #(loop [n 0] (when (and (< n 100) (not (get @asked (str twin)))) (Thread/sleep 50) (recur (inc n))))]
      (try
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))}
          (fn []
            (let [release (promise)]
              (with-redefs-fn {#'design/*runner* (gate-port {:running #{(str twin)} :release release :asked asked})}
                (fn []
                  (let [first-one (future (design/elements "p" (str twin)))
                        _         (ready)
                        mine      (future (design/elements "p" (str wt)))]
                    (Thread/sleep 1500)
                    (is (not (realized? mine)) "it waits while the identical reading runs")
                    (deliver release true)
                    (is (= :listed (:status (deref mine 10000 nil))))
                    (is (= :listed (:status (deref first-one 10000 nil))))
                    (is (nil? (get @asked (str wt))) "and is answered by it, running nothing")))))
            (reset! asked {})
            (spit (str (fs/path wt "src/a.clj")) "(ns a) (def x 1)")
            (spit (str (fs/path twin "src/a.clj")) "(ns a) (def x 1)")
            (let [release (promise)]
              (try
                (with-redefs-fn {#'design/*runner* (gate-port {:running #{(str twin)} :release release :asked asked})
                                 #'design/inflight-wait-ms 1500}
                  (fn []
                    (future (design/elements "p" (str twin)))
                    (ready)
                    (let [r (design/elements "p" (str wt))]
                      (is (= :undecidable (:status r)))
                      (is (= :timeout (:cause r)))
                      (is (nil? (get @asked (str wt))) "nothing ran while it waited")
                      (let [line (last (filter #(:unrun %) (design/readings)))]
                        (is (= {:verb "elements" :remembered false :timeout true :unrun :inflight}
                               (select-keys line [:verb :remembered :timeout :unrun])))
                        (is (>= (:wait-ms line) 1000) "with how long it waited")))))
                (finally (deliver release true))))))
        (finally (fs/delete-tree wt) (fs/delete-tree twin) (fs/delete-tree gate))))))

;; Whether another process can lock `f`: what this process's own lock table says is not asked.
(defn- lockable-elsewhere? [f]
  (= "free" (:out (babashka.process/shell {:out :string}
                              "bb" "-e"
                              (str "(with-open [c (java.nio.channels.FileChannel/open (.toPath (java.io.File. " (pr-str (str f)) "))"
                                   " (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/WRITE]))]"
                                   " (print (if (.tryLock c) \"free\" \"held\")))")))))

(deftest every-identical-reading-that-runs-is-waited-on
  (testing "two identical readings admitted before either ran both run; when the first crashes,
            leaving no answer, the second still runs, and a third waits on it and runs nothing"
    (let [tree    #(worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          [a b c] [(tree) (tree) (tree)]
          gate    (fs/create-temp-dir)
          admit   (promise)
          ends    {(str a) (promise) (str b) (promise)}
          asked   (atom #{})
          running (atom #{})
          upto    (fn [n at] (loop [i 0] (when (and (< i 100) (< (count @at) n)) (Thread/sleep 50) (recur (inc i)))))
          port    (fn [_argv {:keys [dir on-start]}]
                    (swap! asked conj dir)
                    (when (ends dir) @admit)
                    (on-start {})
                    (swap! running conj dir)
                    (if-let [end (ends dir)] @end {:exit 0 :out "{:elements []}" :err ""}))]
      (try
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))
                         #'design/*runner* port}
          (fn []
            (let [read! #(future (design/elements "p" (str %)))
                  one   (read! a)
                  two   (read! b)]
              (upto 2 asked)
              (is (= 2 (count @asked)) "both wait at the gate")
              (deliver admit true)
              (upto 2 running)
              (is (= 2 (count @running)) "both run")
              (let [locks (fs/glob (fs/path gate "g" "inflight") "*.lock")]
                (is (= 2 (count locks)))
                (is (not-any? lockable-elsewhere? locks) "each holds a lock every process sees"))
              (deliver (ends (str a)) {:exit 137 :out "" :err ""})
              (is (= :undecidable (:status (deref one 10000 nil))))
              (let [three (read! c)]
                (Thread/sleep 1500)
                (is (not (realized? three)) "the third waits on the one that still runs")
                (is (= 1 (count (remove lockable-elsewhere? (fs/glob (fs/path gate "g" "inflight") "*.lock"))))
                    "and its waiting dropped nobody's lock")
                (deliver (ends (str b)) {:exit 0 :out "{:elements []}" :err ""})
                (is (= :listed (:status (deref two 10000 nil))))
                (is (= :listed (:status (deref three 10000 nil))))
                (is (not (contains? @asked (str c))) "answered by it, running nothing")))))
        (finally (deliver admit true)
                 (doseq [p (vals ends)] (deliver p {:exit 137 :out "" :err ""}))
                 (doseq [d [a b c gate]] (fs/delete-tree d)))))))

(deftest a-reading-asked-again-without-stats-holds-no-identical-reading-back-while-it-waits
  (testing "a fukan that refuses --stats is asked again by a second Job; the first one's in-flight
            lock is given up before that Job waits at the gate, so an identical reading made then
            reaches the gate and runs"
    (let [wt      (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          twin    (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
          gate    (fs/create-temp-dir)
          release (promise)
          asked   (atom [])
          port    (fn [argv {:keys [dir on-start]}]
                    (swap! asked conj [dir (boolean (some #{"--stats"} argv))])
                    (cond
                      (not= dir (str wt))         (do (when on-start (on-start {}))
                                                      {:exit 0 :out "{:elements []}" :err ""})
                      (some #{"--stats"} argv)    (do (when on-start (on-start {}))
                                                      {:exit 2 :out "" :err "unknown option --stats"})
                      :else                       (do @release (when on-start (on-start {}))
                                                      {:exit 0 :out "{:elements []}" :err ""})))]
      (try
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))
                         #'design/*runner* port}
          (fn []
            (let [retrying (future (design/elements "p" (str wt)))
                  _        (loop [n 0] (when (and (< n 100) (< (count @asked) 2)) (Thread/sleep 50) (recur (inc n))))
                  _        (is (= [[(str wt) true] [(str wt) false]] @asked) "its second Job waits at the gate")
                  mine     (future (design/elements "p" (str twin)))
                  answer   (deref mine 10000 ::stuck)]
              (is (not= ::stuck answer) "the identical reading was not held back by the one the gate holds")
              (is (= :listed (:status answer)))
              (future-cancel mine)
              (deliver release true)
              (is (= :listed (:status (deref retrying 10000 nil)))))))
        (finally (deliver release true)
                 (fs/delete-tree wt) (fs/delete-tree twin) (fs/delete-tree gate))))))

(deftest a-claims-subjects-are-its-reads-or-a-pre-fabric-about
  (let [listing {:status :listed
                 :elements [{:name "now" :sort :canvas.vocab.claim/Claim :doc "A  claim."
                             :refs {:reads ["canvas.m/m"] :owner ["canvas.m/m"]}}
                            {:name "before" :sort :canvas.vocab.claim/Claim :doc "B."
                             :refs {:about ["canvas.m/m"]}}
                            {:name "relied" :sort :fukan.fabric.claim/Rely :doc "R."
                             :refs {:reads ["canvas.n/n"] :owner ["canvas.m/m"]}}
                            {:name "m" :sort :fukan.common.vocab.code.module/Module :refs {}}]}]
    (is (= {"now" {:statement "A claim." :about #{"canvas.m/m"}}
            "before" {:statement "B." :about #{"canvas.m/m"}}
            "relied" {:statement "R." :about #{"canvas.n/n"}}}
           (design/declared-claims listing))
        "a fabric statement type is a claim too")))

(deftest a-remembered-reading-is-keyed-by-the-files-its-flags-name
  ;; A liveness reading reads a ledger and facts outside the worktree, at the same paths from one
  ;; reading to the next: keyed by their paths alone, a reading after the judge wrote its records
  ;; was answered from the one before, and the Design stage never converged.
  (let [wt     (str (fs/create-temp-dir))
        ledger (str (fs/create-temp-file))
        facts  (str (fs/create-temp-file))
        key    #(#'design/reading-key {:cmd ["fukan"] :src "src" :spec-dirs ["canvas"]} wt "liveness"
                                      ["--ledger" ledger "--facts" (str "intent=" facts)]
                                      {:kind :workspace :edited false :commit "c" :root "/f"})]
    (try
      (spit ledger "[]")
      (spit facts "[]")
      (let [k0 (key)]
        (is (string? k0))
        (is (= k0 (key)) "the same files, the same key")
        (spit ledger "[{:id \"r\"}]")
        (let [k1 (key)]
          (is (not= k0 k1) "a record the ledger gained is a new reading")
          (spit facts "[{:id \"n\"}]")
          (is (not= k1 (key)) "and so is a facts file a plane names")))
      (finally (fs/delete-tree wt) (fs/delete-if-exists ledger) (fs/delete-if-exists facts)))))

(deftest a-trees-source-dirs-are-its-declared-paths
  (let [wt (str (worktree-with {"deps.edn" "{:paths [\"src\" \"./dev/\" \".\" \"../out\" :alias \"resources\"]}"}))]
    (try
      (is (= ["src" "dev" "resources"] (design/source-dirs wt)) "normalized, the root itself never")
      (spit (str (fs/path wt "deps.edn"))
            "{:paths [\"src/./\" \"src/../lib\" \"lib//x/..\" \"src/../..\" \"/abs/src\" \"a/../\"]}")
      (is (= ["src" "lib"] (design/source-dirs wt))
          "dot segments resolved; the root, anything outside it and an absolute path never")
      (spit (str (fs/path wt "deps.edn")) "{:paths [:alias]}")
      (is (= [] (design/source-dirs wt)) "a :paths with no string entry declares none")
      (fs/delete-if-exists (fs/path wt "deps.edn"))
      (is (= [(:src design/default-design)] (design/source-dirs wt)) "no deps.edn: the default design's")
      (finally (fs/delete-tree wt)))))

(deftest a-reading-extracts-what-the-change-and-the-scope-reach
  (let [wt (str (worktree-with {"deps.edn"           "{:paths [\"src\" \"dev\" \"resources\"]}"
                                "src/nido/a.clj"     "(ns nido.a)"
                                "src/nido/b_c.clj"   "(ns nido.b-c)"
                                "src/nido/d.cljc"    "(ns nido.d)"
                                "dev/user.clj"       "(ns user)"
                                "test/nido/a_test.clj" "(ns nido.a-test)"
                                "canvas/bands.clj"   "(ns canvas.bands)"
                                "README.md"          "hi"}))]
    (testing "changed source files that exist, then scope and held namespaces' files, each once"
      (is (= ["src/nido/a.clj" "src/nido/b_c.clj" "src/nido/d.cljc"]
             (design/reading-src wt {:changed ["src/nido/a.clj" "src/nido/gone.clj" "README.md"
                                              "canvas/bands.clj" "test/nido/a_test.clj"]
                                     :scope   ["nido.b-c" "nido.a" "nido.absent"]
                                     :held    ["nido.d" "nido.b-c"]}))))
    (testing "the roots are the ones deps.edn declares"
      (is (= ["dev/user.clj"] (design/reading-src wt {:scope ["user"]})))
      (is (= [] (design/reading-src wt {:scope ["nido.a-test"]}))))
    (testing "roots a caller names win over deps.edn"
      (is (= ["test/nido/a_test.clj"]
             (design/reading-src wt {:changed ["src/nido/a.clj" "test/nido/a_test.clj"] :roots ["test"]}))))
    (testing "nothing that is code: no code to read"
      (is (= [] (design/reading-src wt {})))
      (is (= [] (design/reading-src wt {:changed ["README.md"]}))))))

(deftest a-reading-of-a-tree-with-no-deps-edn-reads-the-default-source-root
  (let [wt (str (worktree-with {"src/main/app/x.clj" "(ns app.x)" "src/app/y.clj" "(ns app.y)"}))]
    (is (= ["src/app/y.clj"] (design/reading-src wt {:scope ["app.x" "app.y"]})))
    (is (= ["src/main/app/x.clj"] (design/reading-src wt {:scope ["app.x"] :roots ["src/main"]})))))

(deftest the-domain-readings-are-read-as-data
  (let [wt       (worktree-with {"src/shop/vocab.clj" "(ns shop.vocab)"})
        readings {:vocabularies {"shop" {:draws-on [] :shapes {"order" :entity}}}
                  :coverage {} :unspoken []}]
    (try
      (with-redefs [project/get-project (constantly {:design {:cmd (answering (pr-str readings) 0)}})]
        (testing "a vocabulary declared, read with no canvas at all"
          (is (= {:status :read :readings readings} (design/domain "p" wt)))))
      (with-redefs [project/get-project (constantly {:design {:cmd (answering (pr-str {:vocabularies {}}) 0)}})]
        (testing "the same keys, empty: the code declares no vocabulary"
          (is (= :unmodelled (:status (design/domain "p" wt))))))
      (with-redefs [project/get-project (constantly {:design {:cmd (answering "not edn {" 0)}})]
        (testing "an answer that is no reading is never read as an empty one"
          (is (= :undecidable (:status (design/domain "p" wt))))))
      (with-redefs [project/get-project (constantly {:design {:cmd (answering "" 2)}})]
        (is (= :undecidable (:status (design/domain "p" wt))) "fukan could not answer"))
      (finally (fs/delete-tree wt)))))

(deftest a-tree-with-no-source-root-has-no-domain-reading
  (let [wt (worktree-with {"canvas/bands.clj" "(ns canvas.bands)"})]
    (try
      (with-redefs [project/get-project (constantly nil)]
        (let [r (design/domain "p" wt)]
          (is (= :undecidable (:status r)))
          (is (str/includes? (:error r) "no src"))))
      (finally (fs/delete-tree wt)))))

(defn- stating
  "A `:cmd` that prints `out`, exits 0, and writes fukan's `--stats` to the file the flag names."
  [out]
  ["sh" "-c" (str "while [ $# -gt 0 ]; do if [ \"$1\" = --stats ]; then "
                  "echo '{:phases {:build 5 :laws 7 :total 12} :queries {:count 3 :rows 40} :held [{} {}]}' > \"$2\"; fi; shift; done\n"
                  "cat <<'EOF'\n" out "\nEOF\nexit 0")
   "fukan"])

(deftest every-heavy-reading-is-logged-with-what-it-cost
  (let [wt    (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        gate  (fs/create-temp-dir)
        check (fn [cmd]
                (with-redefs-fn {#'project/get-project (constantly {:design {:cmd cmd}})
                                 #'design/fukan-revision (constantly pinned-fukan)
                                 #'design/gate-dir (constantly (fs/path gate "g"))}
                  #(design/check "p" wt)))
        logged #(with-redefs-fn {#'design/gate-dir (constantly (fs/path gate "g"))} design/readings)]
    (try
      (is (= :satisfied (:status (check (stating "{:violations []}")))))
      (let [[r] (logged)]
        (is (= {:project "p" :verb "check" :fukan "abc" :src 1 :scope :whole :remembered false :exit 0
                :phases {:build 5 :laws 7 :total 12} :queries 3 :rows 40 :held [{} {}]}
               (dissoc r :at :ms :wait-ms :admission-ms))
            "the project, the verb, which fukan, and what fukan's --stats said it cost")
        (is (nat-int? (:ms r))))
      (testing "a reading answered from memory is logged as one"
        (check (stating "{:violations []}"))
        (is (= [false true] (map :remembered (logged)))))
      (testing "a fukan from before --stats is asked again without it, and still logged"
        (fs/delete-tree (fs/path gate "g" "cache"))
        (is (= :satisfied (:status (check ["sh" "-c" (str "case \" $* \" in *' --stats '*) echo 'unknown flag --stats' >&2; exit 2;; esac\n"
                                                           "echo '{:violations []}'")
                                           "fukan"]))))
        (let [r (last (logged))]
          (is (= 0 (:exit r)))
          (is (nil? (:phases r)) "it said nothing of its cost")))
      (finally (fs/delete-tree wt) (fs/delete-tree gate)))))

(deftest a-logged-reading-says-how-long-its-job-waited-to-be-admitted
  (let [wt   (worktree-with {"canvas/a.clj" "(ns canvas.a)" "src/a.clj" "(ns a)"})
        gate (fs/create-temp-dir)]
    (try
      (binding [design/*runner* (fn [_argv {:keys [on-start]}]
                                  (Thread/sleep 300)
                                  (when on-start (on-start {:enclosure "e"}))
                                  {:exit 0 :out "{:violations []}" :err ""})]
        (with-redefs-fn {#'project/get-project (constantly {:design {:cmd ["fukan"]}})
                         #'design/fukan-revision (constantly pinned-fukan)
                         #'design/gate-dir (constantly (fs/path gate "g"))}
          #(do (is (= :satisfied (:status (design/check "p" wt))))
               (let [[r] (design/readings)]
                 (is (>= (:admission-ms r) 300) "the time before its Job started, apart from the slot wait")
                 (is (>= (:ms r) (:admission-ms r)) "inside the call's whole wall clock")
                 (is (nat-int? (:wait-ms r)))))))
      (finally (fs/delete-tree wt) (fs/delete-tree gate)))))

(deftest a-report-after-a-cold-classpath-fetch-is-still-read
  ;; round 4 (decision 9): the first fabric reading on an empty cache volume printed the CLI's
  ;; fetch lines before its report, and read as undecidable
  (let [parse #'nido.design.check/parse-report]
    (is (= {:nodes []} (parse "{:nodes []}")))
    (is (= {:nodes [1]} (parse "Downloading: fukan/x/1.0/x.pom from central\nCloning: https://github.com/x/y.git\n{:nodes [1]}\n")))
    (is (nil? (parse "Downloading: a\nno report here")) "no report: nothing was decided")
    (is (nil? (parse "[:not :a :map]")))))

(deftest a-claim-written-under-another-namespace-is-read-as-moved
  ;; fukan's clauses on elements: a claim moved into its owner's form keeps its name and takes its
  ;; owner's namespace as its id's
  (let [base (fs/create-temp-dir)
        tip  (fs/create-temp-dir)
        put! (fn [root rel text] (let [f (fs/path root "canvas" rel)] (fs/create-dirs (fs/parent f)) (spit (str f) text)))]
    (try
      (put! base "claims/a.clj" (str "(ns canvas.claims.a)\n"
                                     "(Claim moves \"M.\" {:owner m :reads [m]})\n"
                                     "(Claim stays \"S.\" {:owner m :reads [m]})\n"))
      (put! base "platform/m.clj" "(ns canvas.platform.m)\n(Module m \"M.\" {})\n")
      (put! tip "claims/a.clj" "(ns canvas.claims.a)\n(Claim stays \"S.\" {:owner m :reads [m]})\n")
      (put! tip "platform/m.clj" (str "(ns canvas.platform.m)\n(Module m \"M.\" {}\n"
                                      "  (Operation op \"O.\" {}\n"
                                      "    (Guarantee moves \"M.\" {:source \"judged\"})))\n"))
      (is (= {"canvas.claims.a/moves" "canvas.platform.m/moves"}
             (design/claim-renames (str base) (str tip) ["canvas"]))
          "only the claim written elsewhere, under its name")
      (is (= {"stays" #{"canvas.claims.a/stays"} "moves" #{"canvas.platform.m/moves"}}
             (design/claim-ids (str tip) ["canvas"]))
          "a claim in an element's form is read at any depth")
      (put! tip "requirements/r.clj" "(ns canvas.requirements.r)\n(Requirement moves \"R.\" {})\n")
      (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))
          "a name two statements hold at the tip infers no move")
      (finally (fs/delete-tree base) (fs/delete-tree tip)))))

(deftest a-name-several-statements-hold-infers-no-move
  (let [base (fs/create-temp-dir)
        tip  (fs/create-temp-dir)
        put! (fn [root rel text] (let [f (fs/path root "canvas" rel)] (fs/create-dirs (fs/parent f)) (spit (str f) text)))]
    (try
      (testing "two statements in one namespace are two holders, though they share one id"
        (put! base "old.clj" (str "(ns canvas.old)\n(Claim shared \"A.\" {:owner m})\n"
                                  "(Guarantee shared \"B.\" {})\n"))
        (put! tip "new.clj" "(ns canvas.new)\n(Claim shared \"A.\" {:owner m})\n")
        (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))))
      (fs/delete-tree (fs/path base "canvas")) (fs/delete-tree (fs/path tip "canvas"))
      (testing "a statement written through an alias is a holder"
        (put! base "a.clj" "(ns canvas.a)\n(Rely x \"X.\" {})\n")
        (put! base "b.clj" "(ns canvas.b (:require [fabric.core :as fc]))\n(fc/Rely x \"Y.\" {})\n")
        (put! tip "c.clj" "(ns canvas.c)\n(Rely x \"X.\" {})\n")
        (put! tip "b.clj" "(ns canvas.b (:require [fabric.core :as fc]))\n(fc/Rely x \"Y.\" {})\n")
        (is (= #{"canvas.b/x" "canvas.c/x"} (get (design/claim-ids (str tip) ["canvas"]) "x")))
        (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))))
      (fs/delete-tree (fs/path base "canvas")) (fs/delete-tree (fs/path tip "canvas"))
      (testing "a statement inside a form that is no named instance is a holder"
        (put! base "a.clj" "(ns canvas.a)\n(Claim shared \"A.\" {:owner m})\n")
        (put! base "b.clj" "(ns canvas.b)\n(do (Rely shared \"R.\" {}))\n")
        (put! tip "c.clj" "(ns canvas.c)\n(Claim shared \"A.\" {:owner m})\n")
        (put! tip "b.clj" "(ns canvas.b)\n(do (Rely shared \"R.\" {}))\n")
        (is (= #{"canvas.b/shared" "canvas.c/shared"} (get (design/claim-ids (str tip) ["canvas"]) "shared")))
        (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))))
      (fs/delete-tree (fs/path base "canvas")) (fs/delete-tree (fs/path tip "canvas"))
      (testing "a file auto-resolving a keyword through its ns alias still reads, and holds"
        (put! base "a.clj" "(ns canvas.a)\n(Claim shared \"A.\" {:owner m})\n")
        (put! base "b.clj" (str "(ns canvas.b (:require [canvas.types :as types]))\n"
                                "(Rely shared \"R.\" {:kind ::types/K})\n"))
        (put! tip "c.clj" "(ns canvas.c)\n(Claim shared \"A.\" {:owner m})\n")
        (put! tip "b.clj" (str "(ns canvas.b (:require [canvas.types :as types]))\n"
                               "(Rely shared \"R.\" {:kind ::types/K})\n"))
        (is (= #{"canvas.b/shared" "canvas.c/shared"} (get (design/claim-ids (str tip) ["canvas"]) "shared")))
        (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))))
      (fs/delete-tree (fs/path base "canvas")) (fs/delete-tree (fs/path tip "canvas"))
      (testing "a canvas file that does not read infers no move at all"
        (put! base "a.clj" "(ns canvas.a)\n(Claim shared \"A.\" {:owner m})\n")
        (put! tip "c.clj" "(ns canvas.c)\n(Claim shared \"A.\" {:owner m})\n")
        (put! tip "b.clj" "(ns canvas.b)\n(Rely shared \"R.\" {}\n")
        (is (= {} (design/claim-renames (str base) (str tip) ["canvas"]))))
      (finally (fs/delete-tree base) (fs/delete-tree tip)))))

(deftest a-trace-is-current-at-the-digest-or-the-digest-with-the-docstring
  (let [current? (design/trace-current? {:digests {"a" "d" "b" "e"} :digests-with-doc {"a" "d-doc"}})]
    (is (current? ["a" "d"]))
    (is (current? ["a" "d-doc"]) "the digest with the docstring, where the reading names one")
    (is (not (current? ["b" "e-doc"])) "and only there")
    (is (not (current? ["c" "d"])) "a node the reading names no digest for")
    (is (not (current? ["a" nil]))))
  (is ((design/trace-current? {:digests {"a" "d"}}) ["a" "d"])
      "a reading from a fukan that prints no :digests-with-doc reads as before"))

(deftest a-reading-fukan-did-not-answer-names-its-exit
  (let [why @#'design/unanswered]
    (is (= "canvas-source: no spec root found (fukan exited 134)"
           (why {:exit 134 :err "canvas-source: no spec root found\n"})) "a warning alone never reads as the cause")
    (is (= "fukan exited 137" (why {:exit 137 :err ""})))
    (is (= "no room" (why {:exit -1 :err "no room" :not-started true})) "it never ran: it has no exit")))
