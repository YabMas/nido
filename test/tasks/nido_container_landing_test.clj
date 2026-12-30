(ns tasks.nido-container-landing-test
  "What a release says of its tree outside the dashboard, by which the upgrader itself reads whether the
   dashboard may move alone — never the asker's word (core N3, round 6) — and what an upgrade a
   landing asked for came to."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.admission :as admission]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]
            [tasks.nido-container :as c]))

(def ^:private base "0123456789abcdef0123456789abcdef01234567")

(deftest what-a-release-says-it-shares-with-the-dashboard-is-its-tree-outside-surface
  (fs/with-temp-dir [d {}]
    (let [put! (fn [f t] (fs/create-dirs (fs/parent (fs/path d f))) (spit (str (fs/path d f)) t))
          said (fn [] (c/record-outside-dashboard! (str d)) (edn/read-string (slurp (str (fs/path d "outside-dashboard.edn")))))
          _    (doseq [[f t] {"canvas/bands.clj" "(ns canvas.bands)\n(Band Surface \"ui\" {:prefix [\"app.ui.\"]})\n(Band Core \"c\" {:prefix [\"app.core.\"]})\n"
                              "src/app/ui/page.clj" "(ns app.ui.page)\n" "src/app/core/model.clj" "(ns app.core.model)\n"
                              "deps.edn" "{:deps {a/b {:mvn/version \"1\"}}}" "bb.edn" "{}"}] (put! f t))
          was  (said)]
      (is (= '#{app.core.model} (set (map (comp symbol str) (keys (:sources was))))) "no Surface namespace")
      (put! "src/app/ui/page.clj" "(ns app.ui.page)\n(def v 2)\n")
      (is (nil? (runtime/outside-difference was (said))) "a change of the dashboard's own is none")
      (put! "src/app/core/model.clj" "(ns app.core.model)\n(def v 2)\n")
      (is (= "app.core.model" (runtime/outside-difference was (said))))
      (put! "src/app/core/more.clj" "(ns app.core.more)\n")
      (is (= "app.core.model and 1 more" (runtime/outside-difference was (said))))))
  (is (= "a pinned dependency" (runtime/outside-difference {:sources {} :pins "a"} {:sources {} :pins "b"})))
  (doseq [[a b] [[nil {:sources {} :pins "a"}] [{:sources {} :pins "a"} nil] [{:sources {}} {:sources {}}]]]
    (is (string? (runtime/outside-difference a b)) "one that says nothing is not said to be the same tree")))

(deftest a-failed-image-build-is-told-by-what-its-step-said
  ;; round 14, 7: a real build's log, npm's download of claude's native package cut off
  (let [lines (str/split-lines (slurp "test/fixtures/image-build/npm-cut-off.log"))
        why   (#'c/build-refusal {:exit 1} (concat ["#18 [stage-1 12/28] COPY x y" "#18 0.1 error of another step"] lines
                                                   ["build failed: exit 1"]))]
    (is (str/includes? why "the download was cut off. Install again."))
    (is (str/ends-with? why " · exit 1"))
    (is (not (str/includes? why "another step")))
    (is (> 2000 (count why))))
  (is (= "a / b · exit 1" (#'c/build-refusal {:exit 1} ["#7 [2/3] RUN x" "#7 0.1 a" "#7 0.2 b" "#7 ERROR: process x"]))
      "a step that says no error is quoted by its last lines"))

;; 2026-12-30: Launchpad answered 503 for git's packages, and the refusal quoted apt's package names
(deftest a-failed-image-build-is-told-by-its-errors-not-by-a-name-with-error-in-it
  (let [why (#'c/build-refusal {:exit 1} (str/split-lines (slurp "test/fixtures/image-build/apt-503.log")))
        of  (fn [& said] (#'c/build-refusal {:exit 1} (concat (map #(str "#7 0.1 " %) said) ["#7 0.2 the end" "#7 ERROR: process x"])))]
    (is (str/includes? why "503  Service Unavailable"))
    (is (str/starts-with? why "E: Failed to fetch https://ppa.launchpadcontent.net/"))
    (is (not (str/includes? why "liberror-perl")))
    (testing "a tool's own word for an error, wherever it stands in its line"
      (doseq [l ["npm error code 1" "curl: (22) The requested URL returned error: 503" "ERROR: no matching distribution"
                 "keep.c:12:3: error: expected ';'" "TypeError: x is not a function" "Execution error (FileNotFoundException) at a/b."
                 "java.net.ConnectException: Connection refused" "Errors were encountered while processing:" "E: Version '1' for 'git' was not found"]]
        (is (= (str l " · exit 1") (of l)))))
    (testing "and none inside a longer word, a package's name or a path"
      (doseq [l ["git git-man liberror-perl" "Setting up libgpg-error0:amd64 (1.47) ..." "Get:3 libgpg-error-l10n all 1.47"
                 "gcc -Wall -Werror -o /nido-keep" "COPY src/error.clj" "unpacking node_modules/error/index.js" "wrote /tmp/error: 3 files"
                 "added error-stack-parser@2.1.4" "FILE: x"]]
        (is (= (str l " / the end · exit 1") (of l)))))))

(deftest npm-is-tried-again-twice-at-most
  ;; an install that failed, and one that npm calls good and that lacks a native package: npm leaves
  ;; an optional one out where its download fails, and exits 0
  (let [run (second (re-find #"(?s)RUN cd /opt/nido/tools/npm(.*?)&& npm cache clean" (slurp "resources/runtime/Dockerfile")))
        sdk "@anthropic-ai/claude-agent-sdk-linux-arm64/claude"]
    (doseq [lack [:failed ".bin/claude" ".bin/codex" sdk]
            [bad tries exit] [[0 1 0] [1 2 0] [2 3 0] [9 3 1]]]
      (fs/with-temp-dir [d {}]
        (let [npm (str "npm() { echo x >> tries; rm -rf node_modules; n=$(wc -l < tries);"
                       (when (= :failed lack) (str " [ $n -gt " bad " ] || return 1;"))
                       " for f in .bin/claude .bin/codex " sdk "; do mkdir -p node_modules/${f%/*};"
                       " printf '#!/bin/sh\\necho 1\\n' > node_modules/$f; chmod +x node_modules/$f; done;"
                       (when (string? lack) (str " [ $n -gt " bad " ] || rm node_modules/" lack ";"))
                       " }; ")
              r   (p/sh {:dir (str d) :extra-env {"TARGETARCH" "arm64"}} "sh" "-c" (str npm "true " run))]
          (is (= [tries exit] [(count (fs/read-all-lines (fs/path d "tries"))) (:exit r)])
              (str bad " installs without " lack ": " (:err r))))))))

(deftest a-landing-s-result-is-there-before-the-exit-that-says-so
  ;; A landing follows the exit file and then reads the result: an upgrade that replaced the cli
  ;; between writing the two was read as one that ended without a word.
  (is (= {:upgraded "c1"} (c/landing-result "c1" {:live "r"} false)))
  (is (= {:dashboard-moved "c1"} (c/landing-result "c1" {:live "r"} true)))
  (is (= {:failed "none stands" :held? true :unprepared? true}
         (c/landing-result "c1" {:refused "none stands" :again? true :unprepared? true} false)))
  (is (= "exit 1 · b / c / d / e" (#'c/build-refusal {:exit 1 :err ""} ["a" "b" "c " "" "d" "e"])) "what the build printed last")
  (is (= "no runtime" (#'c/build-refusal {:message "no runtime"} [])))
  (is (= {:failed "no build"} (c/landing-result "c1" {:refused "no build"} false)))
  (is (= {:failed "another tree" :wider? true} (c/landing-result "c1" {:refused "another tree" :wider? true} true)))
  (is (= {:failed "it did not serve — restored r0"} (c/landing-result "c1" {:why "it did not serve" :restored "r0"} false)))
  (is (= {:failed "it did not serve; intake wrote no heartbeat — previous r0 not restored"}
         (c/landing-result "c1" {:why "it did not serve; intake wrote no heartbeat" :unrestored "r0"} false))
      "a landing's record says so where the earlier release does not serve again")
  (is (= {:failed "one was cut off" :held? true} (c/landing-result "c1" {:refused "one was cut off" :again? true} false)))
  (let [dir (str (java.nio.file.Files/createTempDirectory "nido-verdict" (make-array java.nio.file.attribute.FileAttribute 0)))
        f   #(io/file dir (str "u1." %))]
    (with-redefs [c/upgrade-dir (constantly dir)]
      (let [spit* spit order (atom [])]
        (with-redefs [spit (fn [p & more] (swap! order conj (.getName (io/file (str p)))) (apply spit* p more))]
          (c/record-verdict! "u1" {:upgraded "c1"} true))
        (is (= ["u1.edn" "u1.exit.part"] @order) "the exit is written beside its name, and moved to it whole")
        (is (not (.exists (f "exit.part")))))
      (is (= {:upgraded "c1"} (edn/read-string (slurp (f "edn")))))
      (is (= "0" (slurp (f "exit"))))
      (c/record-verdict! "u2" nil false)
      (is (not (.exists (io/file dir "u2.edn"))) "an upgrade no landing asked for leaves no result"))))

(deftest a-build-fails-for-good-only-by-a-step-of-the-release-s-own
  (let [own? (fn [& ls] (#'c/own-step-failed? ls))
        last-step "The command '/bin/sh -c bb --config bb.edn -e '(nido.core.release/record-release-facts! \"/opt/nido/src\" x)'' returned a non-zero code: "]
    (is (own? "Step 9/9 : RUN bb" (str last-step 1)))
    (is (own? "dockerfile parse error line 3: unknown instruction: RNU"))
    (is (not (own? (str last-step 137))) "killed")
    (is (not (own? "write /x: no space left on device" (str last-step 1))))
    (is (not (own? "The command '/bin/sh -c apt-get update && apt-get install -y git' returned a non-zero code: 100")) "a download, as far as anyone can tell")
    (is (not (own?)))))

(defn- maker-says
  "The verdict of a landing's making whose steps answer as `stubs` ({var answer}) say; of another upgrade
   where they name its `:args`, with what it said. `:gate` answers every ask of the machine's gate, and
   `:held` (an atom) is told of each lease and build."
  [stubs]
  (let [dir (str (fs/create-temp-dir {:prefix "nido-maker"}))
        r   {:fetch nil :reading {:commit base} :unread nil :onto base :export nil :core "sha256:00" :build {:exit 1} :code 1
             :dashboard (constantly "sha256:00") :gate (fn [_] {:id "lease"}) :held (atom []) :args [":landed" "0123456789ab" ":make" "true" ":prepare" "true"]}
        {:keys [fetch reading unread onto export core build lines served? code gate held args pin dashboard]} (merge r stubs)]
    (try
      (spit (str (fs/path dir "u1.seen")) "")
      (with-redefs [c/upgrade-dir (constantly dir)
                    c/exit! (fn [code] (throw (ex-info "exit" {:code code})))
                    runtime/core-image (constantly core)
                    runtime/dashboard-image (fn [& _] (dashboard))
                    runtime/origin-url (constantly "url")
                    runtime/fetch-origin! (fn [_] (if (fn? fetch) (fetch) fetch))
                    runtime/follows-releases? (constantly false)
                    runtime/origin-reading (constantly reading)
                    runtime/origin-commit (constantly base)
                    runtime/landing-unread (constantly unread)
                    runtime/landing-onto (constantly onto)
                    runtime/landing-served? (constantly (boolean served?))
                    runtime/tag-naming (constantly nil)
                    runtime/export-origin! (fn [& _] (if (fn? export) (export) export))
                    runtime/pin-image (constantly pin)
                    runtime/release-target (constantly {:commit base :target "main@origin"})
                    c/room-wait-ms 0
                    c/data-wait-ms 0
                    admission/try-admit! (fn [kind o] (swap! held conj [:asked kind (:request-bytes o) (:class o)]) (gate o))
                    admission/release! (fn [_] (swap! held conj :given-back) nil)
                    launch/call! (fn [argv {:keys [on-line]}] (swap! held conj [:built (nth argv 3)]) (run! on-line lines) build)]
        (with-out-str
          (is (= {:code code} (try (apply c/upgrade-run ":id" "u1" args)
                                (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
      (if (fs/exists? (fs/path dir "u1.edn"))
        (edn/read-string (slurp (str (fs/path dir "u1.edn"))))
        (slurp (str (fs/path dir "u1.log"))))
      (finally (fs/delete-tree dir)))))

(deftest what-says-nothing-of-the-landing-is-tried-again
  ;; catchup5 M2: a passing outage was final until a newer landing
  (doseq [[what stubs] {"the fetch"                 {:fetch "git fetch timed out"}
                        "main"                      {:reading {:unread "nido's main could not be read"}}
                        "what a service runs"       {:unread "whether release x holds the landing could not be read"}
                        "what it goes onto"         {:onto nil}
                        "the export"                {:export "git archive timed out"}
                        "a fetch that threw"        {:fetch #(throw (ex-info "no space left on device" {}))}
                        "an export that threw"      {:export #(throw (ex-info "no space left on device" {}))}
                        "a built image not read"    {:build {:exit 0} :lines ["built nido:abc"]}
                        "the core's image"          {:core nil :lines ["dockerfile parse error line 1: unknown instruction: X"]}
                        "a build past its time"     {:build {:timed-out true}}
                        "a build that lost its way" {:lines ["The command 'apt-get update' returned a non-zero code: 100"]}}]
    (let [r (maker-says stubs)]
      (is (true? (:held? r)) (str what " " (pr-str r)))
      (is (string? (:failed r)))))
  (doseq [[what stubs] {"main without the landing" {:reading {:none true}}
                        "a build of its own fault" {:lines ["dockerfile parse error line 1: unknown instruction: X"]}}]
    (let [r (maker-says stubs)]
      (is (string? (:failed r)))
      (is (not (:held? r)) (str what " " (pr-str r))))))

(deftest a-release-image-is-built-only-in-room-the-machine-s-gate-gave
  ;; [jobs-by-type] [no-start-around-the-gate]
  (let [build  [:built "nido:runtime:image:build"]
        full   (fn [_] {:starved "needs 10240 MiB, 900 MiB free"})
        landed [":landed" "0123456789ab"]]
    (doseq [[what args class] [["a maker's, for a landing" (into landed [":make" "true" ":prepare" "true"]) :unit]
                               ["a dashboard's, for a landing" (into landed [":only" "dashboard"]) :unit]
                               ["a person's maker" [":make" "true"] :person]
                               ["a person's, without the data" [":without-data" "true"] :person]]
            :let [held (atom [])]]
      (maker-says {:args args :held held})
      (is (= [[:asked :readings-prepare runtime/data-memory class] build :given-back] @held) (str what ": given back before anything else is asked"))
      (reset! held [])
      (maker-says {:args args :held held :gate full})
      (is (= [:asked] (distinct (map #(if (vector? %) (first %) %) @held))) (str what ": nothing is built without it")))
    (testing "no room is no try of a landing's: it is told apart from what failed"
      (is (= {:held? true :no-room? true} (select-keys (maker-says {:gate full}) [:held? :no-room?])))
      (is (not (:no-room? (maker-says {:gate (fn [_] {:starved "x" :never-fits "it can never start here"})})))
          "what can never fit is a try, so it comes to an end")
      (is (str/includes? (maker-says {:gate (fn [_] {:starved "x" :never-fits "x"}) :args [":without-data" "true"]}) "bb nido:runtime:image:build\n")))
    (testing "nor is the data's, asked for once the build's was given back"
      (let [once (fn [] (let [n (atom 0)] (fn [_] (if (= 1 (swap! n inc)) {:id "lease"} (full nil)))))
            pin  (str "sha256:" (apply str (repeat 64 "a")))
            on   {:pin pin :build {:exit 0} :lines [(str "built nido:abc as " pin)]}]
        (is (true? (:no-room? (maker-says (assoc on :gate (once))))))
        (is (str/includes? (maker-says (assoc on :gate (once) :args [":make" "true"]))
                           (str "nido core:upgrade :image " pin " :without-data true\n"))
            "the image that stands already is named")))
    (testing "a person is refused, nothing stopped, with the two commands that need no room"
      (let [said (maker-says {:gate full :args [":without-data" "true"]})]
        (is (str/includes? said "bb nido:runtime:image:build\n"))
        (is (str/includes? said "nido core:upgrade :image sha256:<id> :without-data true\n"))
        (is (str/includes? said "core upgrade REFUSED"))
        (is (str/includes? said "nothing was stopped")))
      (is (str/includes? (maker-says {:gate full :args [":only" "dashboard"]}) "nido core:upgrade :image sha256:<id> :only dashboard\n")))))

(deftest what-the-services-ran-goes-with-an-upgrade-to-its-upgrader
  ;; [a-maker-notes-what-it-upgrades-from]
  (let [pin   (str "sha256:" (apply str (repeat 64 "a")))
        told  (atom nil)
        noted #(select-keys % [:from :from-dashboard])
        both  {:from "sha256:00" :from-dashboard "sha256:d1"}]
    (with-redefs [release/make-readings!    (fn [& _] {:ready "g"})
                  release/while-swapping    (fn [_ f] (f))
                  runtime/start-upgrader!   (fn [_ o] (reset! told [:upgrader (noted o)]) {:started "u"})
                  runtime/start-maker!      (fn [_ o] (swap! told conj [:maker (noted o)]) {:started "m"})
                  runtime/upgrade!          (fn [_ o] (reset! told [(noted o)]) {:refused "gone" :unprepared? true :again? true})]
      (testing "the maker notes both before it reads what the upgrade goes onto"
        (let [runs (atom "sha256:d1")]
          (maker-says {:args [":make" "true"] :code 0 :pin pin :build {:exit 0} :lines [(str "built nido:abc as " pin)]
                       :dashboard #(deref runs) :fetch (fn [] (reset! runs "sha256:d2") nil)})
          (is (= [:upgrader both] @told))))
      (testing "one that makes the data a second time hands on what it was told"
        (maker-says {:args [":make" "true" ":image" pin ":remade" "true" ":from" "sha256:00" ":from-dashboard" "sha256:d1"]
                     :code 0 :pin pin :core "sha256:01" :dashboard (constantly "sha256:d2")})
        (is (= [:upgrader both] @told)))
      (testing "the upgrader hands both to upgrade!, and to the second making where the data is gone"
        (maker-says {:args [":image" pin ":readings" "g" ":from" "sha256:00" ":from-dashboard" "sha256:d1"] :code 0 :pin pin})
        (is (= [both [:maker both]] @told))))
    (testing "they reach it as the words of its command"
      (let [argv (runtime/upgrader-argv {:clutch "b" :image "i" :user "1:1" :volumes {}} (assoc both :id "u1"))]
        (is (= [":from" "sha256:00" ":from-dashboard" "sha256:d1"] (take-last 4 argv)))))))

(deftest a-verdict-says-nothing-was-stopped-only-where-nothing-was
  (let [ends #(re-find #"— [^—]*$" (#'c/verdict-line %))]
    (is (= "— nothing was stopped" (ends {:refused "x"})))
    (is (= "— this upgrade itself stopped nothing" (ends {:refused "one cut off is put back now" :put-back? true})))))

(deftest an-upgrade-s-time-covers-what-it-waits-for
  (let [build (* 60 60 1000) room @#'c/room-wait-ms]
    (is (<= (+ build room) runtime/upgrade-limit-ms))
    (is (<= (+ build room @#'c/data-wait-ms (release/readings-ms)) runtime/make-limit-ms))))

(deftest a-landing-what-serves-holds-once-main-is-fetched-is-paid
  ;; [landing-upgrade-takes-no-service-back]: it was built and swapped once more
  (let [no #(throw (ex-info "asked for" {}))]
    (is (= {:already "0123456789ab"} (maker-says {:served? true :code 0 :export no :onto nil}))
        "nothing is exported, built or started")))

(deftest a-maker-is-lost-only-where-the-runtime-says-it-does-not-run
  (let [dir  (str (fs/create-temp-dir {:prefix "nido-lost"}))
        old  (- (System/currentTimeMillis) 600000)
        file #(str (fs/path dir (str "u1." %)))
        lost (fn [since says & [delegated?]]
               (with-redefs [c/upgrade-dir (constantly dir) container/delegated? (constantly (boolean delegated?))
                             client/runtime! (fn [verb arg & _] (is (= [:maker {:id "u1"}] [verb arg])) says)
                             runtime/maker-running (fn [_ id] (is (= "u1" id)) says)]
                 (c/making-lost? "u1" since)))
        now  (System/currentTimeMillis)]
    (try
      (testing "it never said a word"
        (is (true? (lost old {:running false})))
        (is (true? (lost old {:running false} true)) "asked through the core by a cli")
        (is (false? (lost now {:running false})) "not before it had time to"))
      (spit (file "log") "x")
      (is (false? (lost old {:running false})) "a log with no such file is an upgrader's")
      (spit (file "alive") "")
      (is (false? (lost old {:running false})) "it said so just now")
      (fs/set-last-modified-time (file "alive") old)
      (is (true? (lost now {:running false})))
      (testing "the age alone decides nothing: a Mac that slept"
        (is (false? (lost now {:running true})))
        (is (false? (lost now {:refused "unread"})))
        (is (false? (lost now {:unavailable {:message "no core"}} true))))
      (spit (file "exit") "0")
      (is (false? (lost now {:running false})) "it said how it went")
      (finally (fs/delete-tree dir)))))

(deftest a-swap-that-never-began-is-no-unknown-state
  (let [ps (release/paths (str (fs/create-temp-dir {:prefix "nido-swap"})))
        e  (with-redefs [release/lock-of (constantly nil)]
             (try (release/while-swapping ps #(throw (Exception. "began")) 1) (catch clojure.lang.ExceptionInfo e e)))]
    (is (= {:refused (ex-message e) :again? true} (#'c/swap-failed e "the upgrade failed: ")))
    (is (= {:unrestored "unknown" :why "the upgrade failed: torn"} (#'c/swap-failed (ex-info "torn" {}) "the upgrade failed: ")))))

(deftest data-deleted-between-its-making-and-the-upgrade-is-made-once-more
  (let [run (fn [r o]
              (let [asked (atom []) said (atom [])]
                (with-redefs [runtime/start-maker! (fn [_ opts] (swap! asked conj opts) {:started "nido-b-make-u1"})]
                  [(boolean (:started (#'c/made-again! r {:id "u1" :image "sha256:aa" :release "r2" :from "sha256:00"} o #(swap! said conj %))))
                   @asked (count @said)])))
        gone {:refused "the board's data does not stand" :again? true :unprepared? true}]
    (is (= [true [{:id "u1" :image "sha256:aa" :release "r2" :from "sha256:00" :remade true}] 1] (run gone {}))
        "of the same image, upgrading from the same one")
    (is (= [false [] 0] (run gone {:remade "true"})) "then it is refused")
    (is (= [false [] 0] (run gone {:landed "aaaaaaa"})) "a landing's is the core's to have made again")
    (is (= [false [] 0] (run {:refused "another upgrade moved the services" :again? true} {})))
    (is (= [false [] 0] (run {:live "r2"} {})))))
