(ns nido.session.run-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.config :as config]
   [nido.platform.core]
   [nido.platform.vcs-guard :as vcs-guard]
   [nido.session.commands :as commands]
   [nido.session.run :as run]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]
   [nido.test.repos :as repos]))

(deftest session-context-shape
  (is (= {:project {:name "brian" :dir "/x"}
          :session {:name "feat" :worktree "/x/.worktrees/feat"}}
         (run/session-context "brian" "/x" "feat" "/x/.worktrees/feat"))))

(deftest runs-command-in-worktree
  (let [tmp  (fs/create-temp-dir)
        pdir (str (fs/path tmp "proj"))
        wt   (str (fs/path tmp "wt" "feat"))]
    (fs/create-dirs pdir)
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects   (constantly {"p" {:directory pdir}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly
                                             {:project-commands
                                              {:marker {:cwd "{{session.worktree}}"
                                                        :cmd "touch ran-here.txt"}}})]
        (let [result (run/run-command-in-session! "p" "feat" :marker)]
          (testing "command exits zero"
            (is (zero? (:exit result))))
          (testing "command ran in the worktree (cwd = {{session.worktree}})"
            (is (fs/exists? (fs/path wt "ran-here.txt"))))))
      (finally (fs/delete-tree tmp)))))

(deftest hands-the-command-an-environment-to-add
  ;; What the caller passes reaches the command's shell over the command's own :env; without it
  ;; the command runs as it always did.
  (let [tmp  (fs/create-temp-dir)
        pdir (str (fs/path tmp "proj"))
        wt   (str (fs/path tmp "wt" "feat"))]
    (fs/create-dirs pdir)
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects   (constantly {"p" {:directory pdir}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly
                                             {:project-commands
                                              {:env-probe {:cwd "{{session.worktree}}"
                                                           :env {"HANDED" "own" "OWN" "kept"}
                                                           :cmd "printf '%s %s' \"$HANDED\" \"$OWN\" > env.txt"}}})]
        (is (zero? (:exit (run/run-command-in-session! "p" "feat" :env-probe {"HANDED" "given"}))))
        (is (= "given kept" (slurp (str (fs/path wt "env.txt")))))
        (is (zero? (:exit (run/run-command-in-session! "p" "feat" :env-probe))))
        (is (= "own kept" (slurp (str (fs/path wt "env.txt"))))))
      (finally (fs/delete-tree tmp)))))

(deftest unknown-ref-throws
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/path tmp "wt" "feat"))]
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects    (constantly {"p" {:directory (str tmp)}})
                    lifecycle/worktree-path  (constantly wt)
                    engine/load-session-edn  (constantly {:project-commands {:ci {:cmd "true"}}})]
        (is (thrown-with-msg? Exception #"Unknown project-command"
              (run/run-command-in-session! "p" "feat" :nope))))
      (finally (fs/delete-tree tmp)))))

(deftest missing-worktree-throws
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/path tmp "does-not-exist"))]
    (try
      (with-redefs [config/read-projects    (constantly {"p" {:directory (str tmp)}})
                    lifecycle/worktree-path  (constantly wt)
                    engine/load-session-edn  (constantly {:project-commands {}})]
        (is (thrown-with-msg? Exception #"Worktree not found"
              (run/run-command-in-session! "p" "feat" :ci))))
      (finally (fs/delete-tree tmp)))))

;; ---------------------------------------------------------------------------
;; :checkout :committed
;; ---------------------------------------------------------------------------

(defn- sh [dir & args]
  (apply babashka.process/shell {:dir (str dir) :out :string :err :string} args))

(defn- build-nested-workspace!
  "In `tmp`: a colocated jj repo `src` holding committed `f.txt`, and a jj workspace of it nested
   at src/.worktrees/feat — the shape of a nido session worktree, where bare git binds to `src`."
  [tmp]
  (let [src (fs/path tmp "src")
        wt  (str (fs/path src ".worktrees" "feat"))]
    (fs/create-dirs src)
    (sh src "jj" "git" "init" "--colocate")
    (spit (str (fs/path src ".gitignore")) ".worktrees/\n")
    (spit (str (fs/path src "f.txt")) "base\n")
    (sh src "jj" "commit" "-m" "base")
    (fs/create-dirs (fs/parent wt))
    (sh src "jj" "workspace" "add" "--name" "feat" wt)))

(defn- with-nested-workspace
  "Call (f src worktree) with a copy of the namespace's starting repo (`build-nested-workspace!`):
   a colocated jj repo `src` holding committed `f.txt`, a jj workspace of it nested at
   src/.worktrees/feat — the shape of a nido session worktree, where bare git binds to `src` —
   and the nido home in the same temp dir."
  [f]
  (let [tmp (fs/canonicalize (repos/copy! ::nested-workspace build-nested-workspace!))
        src (fs/path tmp "src")
        wt  (str (fs/path src ".worktrees" "feat"))]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly (str (fs/path tmp "home")))]
        (f (str src) wt))
      (finally (fs/delete-tree tmp)))))

(deftest a-committed-checkout-is-a-git-checkout-of-its-own
  (with-nested-workspace
    (fn [src wt]
      (spit (str (fs/path wt "g.txt")) "feat\n")
      (sh wt "jj" "commit" "-m" "feat")
      (let [seen (atom nil)
            res  (run/with-committed-checkout* "p" "feat" wt []
                   (fn [dir]
                     (is (nido.platform.lock/holder (nido.platform.enclosure.container/checkout-lock
                                                     (str (fs/file-name (fs/parent dir)))))
                         "held while it is read, so no CI Job's end removes it")
                     (reset! seen {:dir      dir
                                   :toplevel (str/trim (:out (sh dir "git" "rev-parse" "--show-toplevel")))
                                   :files    (set (str/split-lines (:out (sh dir "git" "ls-files"))))})
                     :ran))]
        (is (= :ran res))
        (testing "git's toplevel there is the checkout itself"
          (is (= (str (fs/canonicalize (:dir @seen))) (:toplevel @seen))))
        (testing "it holds the session's committed files"
          (is (= #{".gitignore" "f.txt" "g.txt"} (:files @seen))))
        (testing "named after the worktree, so names derived from it do not change"
          (is (= "feat" (str (fs/file-name (:dir @seen))))))
        (testing "it is gone afterwards, from disk and from git's worktree list"
          (is (not (fs/exists? (:dir @seen))))
          (is (not (str/includes? (:out (sh src "git" "worktree" "list")) (:dir @seen)))))))))

(deftest a-committed-checkout-is-removed-when-the-command-throws
  (with-nested-workspace
    (fn [src wt]
      (let [seen      (atom nil)
            worktrees #(set (str/split-lines (:out (sh src "git" "worktree" "list" "--porcelain"))))
            before    (worktrees)]
        (is (thrown? Exception
              (run/with-committed-checkout* "p" "feat" wt []
                (fn [dir] (reset! seen dir) (throw (ex-info "boom" {}))))))
        (is (not (fs/exists? @seen)))
        (is (= before (worktrees)) "git's worktree list is as it was before the run")))))

(deftest a-dirty-working-copy-is-refused
  (with-nested-workspace
    (fn [_ wt]
      (spit (str (fs/path wt "uncommitted.txt")) "x\n")
      (let [called (atom false)
            res    (binding [*err* (java.io.StringWriter.)]
                     (run/with-committed-checkout* "p" "feat" wt []
                       (fn [_] (reset! called true))))]
        (is (= {:exit 1} res))
        (is (false? @called))))))

(deftest run-command-binds-the-checkout-for-a-committed-command
  (with-nested-workspace
    (fn [src wt]
      (with-redefs [config/read-projects    (constantly {"p" {:directory src}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly
                                             {:project-commands
                                              {:probe {:checkout :committed
                                                       :cwd "{{session.checkout}}"
                                                       :cmd "test \"$(git rev-parse --show-toplevel)\" = \"$(pwd -P)\" && test -f f.txt && test \"{{session.worktree}}\" != \"$(pwd)\""}}})]
        (is (zero? (:exit (run/run-command-in-session! "p" "feat" :probe))))))))

(deftest kept-outputs-reach-the-worktree
  (with-nested-workspace
    (fn [_ wt]
      (spit (str (fs/path wt ".gitignore")) ".worktrees/\nresults/\n")
      (sh wt "jj" "commit" "-m" "ignore results")
      (fs/create-dirs (fs/path wt "results"))
      (spit (str (fs/path wt "results" "stale.txt")) "old\n")
      (run/with-committed-checkout* "p" "feat" wt ["results" "never-written"]
        (fn [dir]
          (fs/create-dirs (fs/path dir "results" "shard-1"))
          (spit (str (fs/path dir "results" "shard-1" "junit.xml")) "<ok/>")))
      (is (= "<ok/>" (slurp (str (fs/path wt "results" "shard-1" "junit.xml")))))
      (is (not (fs/exists? (fs/path wt "results" "stale.txt"))) "replaced, not merged")
      (is (not (fs/exists? (fs/path wt "never-written"))))
      (is (= "" (str/trim (:out (sh wt "jj" "diff" "-s")))) "ignored, so the next run is not gated"))))

(deftest a-projects-command-does-not-run-beside-the-credentials
  ;; `nido run` typed in the cli started the project's own program in the container that mounts the
  ;; clutch's credentials, where it can ask nido-keep for them as nido does
  (let [tmp (fs/create-temp-dir) ran (atom [])]
    (try
      (with-redefs [config/read-projects    (constantly {"p" {:directory (str tmp) :test-command {:project-command :suite}}})
                    lifecycle/worktree-path (constantly (str tmp))
                    vcs-guard/holds-secrets? (constantly true)
                    run/with-committed-checkout* (fn [& _] (swap! ran conj :checkout) {:exit 0})
                    commands/run-command!   (fn [_ ref _ _] (swap! ran conj ref) {:exit 0})
                    engine/load-session-edn (constantly {:project-commands {:suite {:cmd "true"} :other {:cmd "true"}
                                                                            :tip {:cmd "true" :checkout :committed}
                                                                            :ci {:cmd "true" :ci-gate true}}})]
        (binding [service-job/*port* {:runner (fn [_] (fn [_ _] {:exit 0}))}]
          (doseq [ref [:other :tip]]
            (let [e (try (run/run-command-in-session! "p" "feat" ref) nil (catch Exception e e))]
              (is (= :beside-credentials (:reason (ex-data e))))
              (is (re-find #"nido shell :project p feat" (str (ex-message e))) "it names the session to run it in")))
          (is (= [] @ran) "nothing of it ran, nor was a checkout made for it")
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :suite))))
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :ci))))
          (is (= [:suite :ci] @ran) "the declared suite and the CI run as the Jobs they are, in containers of their own")))
      (finally (fs/delete-tree tmp)))))

(deftest the-declared-test-suite-runs-as-its-job
  (let [tmp  (fs/create-temp-dir)
        pdir (str (fs/path tmp "proj"))
        wt   (str (fs/path tmp "wt" "feat"))
        seen (atom [])]
    (fs/create-dirs pdir)
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects   (constantly {"p" {:directory pdir :test-command {:project-command :suite}}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly {:project-commands {:suite {:cmd "true"} :other {:cmd "true"}}})]
        (binding [service-job/*port* {:runner (fn [t] (fn [argv _] (swap! seen conj [t (last argv)])
                                                       {:exit 0 :out "" :err ""}))}]
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :suite))))
          (is (= [[:test-suite "true"]] @seen) "the project's declared suite runs as a :test-suite Job")
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :other))))
          (is (= 1 (count @seen)) "any other command as it always did")))
      (finally (fs/delete-tree tmp)))))

(deftest a-ci-command-runs-as-a-ci-job-in-the-sessions-worktree
  ;; r3-sessions B2: a CI Job was opened with no caps, so it never reached the CI gate, and — its
  ;; directory a committed checkout outside the worktree — ran in the release image, not the session's
  (testing "the argv and options a CI command's Job is opened with"
    (let [[argv opts] (run/ci-job ["brian" :ci] "/nido/code/brian/.worktrees/s" ["bash" "-lc" "bb ci"]
                                  {:dir "/nido/code/.ci-tmp/k/s" :echo? true :caps {:memory 1}})]
      (is (= "/nido/code/brian/.worktrees/s" (:dir opts)) "it works in the worktree: the session's image, the gate's scope")
      (is (= {:memory 1 :ci true :ci-command ["brian" :ci]} (:caps opts)) "opened with :ci caps, naming its command")
      (is (true? (:echo? opts)))
      (is (= ["bash" "-lc" "bb ci"] (take-last 3 argv))))
    (let [[argv _] (run/ci-job ["brian" :ci] "/nido/code/w" ["pwd"] {:dir "/"})]
      (is (= "/" (str/trim (:out (apply babashka.process/shell {:out :string :dir "/tmp"} argv))))
          "it changes into the command's own directory as it starts")))
  (let [tmp  (fs/create-temp-dir)
        pdir (str (fs/path tmp "proj"))
        wt   (str (fs/path tmp "wt" "feat"))
        seen (atom [])]
    (fs/create-dirs pdir)
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects   (constantly {"p" {:directory pdir :test-command {:project-command :ci}}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly {:project-commands {:ci {:cmd "true" :ci-gate true}
                                                                            :ci-light {:cmd "true" :ci-gate true :cwd "/"}
                                                                            :other {:cmd "true"}}})]
        (binding [service-job/*port* {:runner (fn [t] (fn [argv opts] (swap! seen conj [t (:caps opts) (:dir opts) (nth argv 4)])
                                                       {:exit 0 :out "" :err ""}))}]
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :ci))))
          (is (= [:test-suite {:ci true :ci-command ["p" :ci]} wt wt] (first @seen))
              "`nido test` of a project whose :test-command is its CI runs a CI Job")
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :ci-light))))
          (is (= [:test-suite {:ci true :ci-command ["p" :ci-light]} wt "/"] (second @seen))
              "any command declared :ci-gate runs as a CI Job, changing into its own directory")
          (is (zero? (:exit (run/run-command-in-session! "p" "feat" :other))))
          (is (= 2 (count @seen)) "any other command as it always did")))
      (finally (fs/delete-tree tmp)))))

(deftest a-command-with-memory-of-its-own-starts-once-it-is-reserved
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/path tmp "wt"))
        asked (atom [])]
    (fs/create-dirs wt)
    (try
      (with-redefs [config/read-projects    (constantly {"p" {:directory (str tmp)}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly
                                             {:project-commands
                                              {:tests {:cwd "{{session.worktree}}" :memory "8g" :cmd "touch ran"}
                                               :ci    {:cwd "{{session.worktree}}" :memory "8g" :cmd "true" :ci-gate true}
                                               :plain {:cwd "{{session.worktree}}" :cmd "true"}
                                               :bad   {:cwd "{{session.worktree}}" :memory "lots" :cmd "touch bad"}}})
                    admission/reserve-container!
                    (fn [opts] (swap! asked conj (assoc (dissoc opts :on-wait) :ran? (fs/exists? (fs/path wt "ran")))))]
        (is (zero? (:exit (run/run-command-in-session! "p" "s" :plain))))
        (is (= [] @asked) "one that declares no memory waits for none")
        (is (zero? (:exit (run/run-command-in-session! "p" "s" :tests))))
        (is (= [{:memory-bytes (* 8 1073741824) :ran? false}] @asked) "before the command runs")
        (testing "a project's CI: its Job requests that memory, once, and nothing waits for it a second time"
          (reset! asked [])
          (let [jobs (atom [])]
            (binding [service-job/*port* {:runner (fn [t] (fn [_ opts] (swap! jobs conj [t (:memory opts) (:ci (:caps opts))])
                                                            {:exit 0 :out "" :err ""}))}]
              (is (zero? (:exit (run/run-command-in-session! "p" "s" :ci)))))
            (is (= [[:test-suite (* 8 1073741824) true]] @jobs))
            (is (= [] @asked))))
        (is (fs/exists? (fs/path wt "ran")))
        (is (thrown-with-msg? Exception #"is no size" (run/run-command-in-session! "p" "s" :bad)))
        (is (not (fs/exists? (fs/path wt "bad"))) "a size it cannot read starts nothing"))
      (with-redefs [config/read-projects    (constantly {"p" {:directory (str tmp)}})
                    lifecycle/worktree-path (constantly wt)
                    engine/load-session-edn (constantly {:project-commands {:tests {:memory "8g" :cmd (str "touch " wt "/late")}}})
                    admission/reserve-container! (fn [_] (throw (ex-info "never fits" {})))]
        (is (thrown-with-msg? Exception #"never fits" (run/run-command-in-session! "p" "s" :tests)))
        (is (not (fs/exists? (fs/path wt "late"))) "nor does one whose memory it did not get"))
      (finally (fs/delete-tree tmp)))))

(deftest the-session-a-directory-is-in-is-found-running-or-stopped
  (fs/with-temp-dir [tmp {}]
    (let [tmp   (fs/canonicalize tmp)
          mk    (fn [& p] (str (fs/create-dirs (apply fs/path tmp p))))
          proj  (mk "p")
          home  (mk "sessions" "p" "feat" "x")
          lite  (mk "sessions" "p" "lite")]
      (mk "p" ".git")
      (mk "p" "src")
      (mk "p-worktrees" "feat" "x" ".jj")
      (mk "p-worktrees" "feat" "x" "src")
      (mk "sessions" "p" "feat" "x" ".claude")
      (fs/create-sym-link (fs/path home "worktree") (fs/path tmp "p-worktrees" "feat" "x"))
      (fs/create-sym-link (fs/path lite "worktree") proj)
      (with-redefs [config/read-projects        (constantly {"p" {:directory proj}})
                    engine/read-session-edn     (constantly {})
                    state/sessions-root         (constantly (str (fs/path tmp "sessions")))
                    state/read-registry         (constantly {})]
        (doseq [d [["p-worktrees" "feat" "x"] ["p-worktrees" "feat" "x" "src"] ["sessions" "p" "feat" "x"]
                   ["sessions" "p" "feat" "x" ".claude"] ["sessions" "p" "feat" "x" "worktree" "src"]]]
          (is (= ["p" "feat/x"] (#'run/session-at (str (apply fs/path tmp d)))) (str d)))
        (is (= ["p" "lite"] (#'run/session-at (str (fs/path lite "worktree" "src")))))
        (doseq [d [["p"] ["p" "src"] ["p-worktrees"] ["sessions" "p"]]]
          (is (nil? (#'run/session-at (str (apply fs/path tmp d)))) (str d)))))))
