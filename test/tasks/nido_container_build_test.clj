(ns tasks.nido-container-build-test
  "Nothing nido builds is built on an image a tag names (round 5, decision 1): the runtime image's
   external bases are pinned by digest, and a build that resolved anything else is not used."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tasks.nido-container :as c]))

(def ^:private d1 (str "sha256:" (str/join (repeat 64 "a"))))
(def ^:private d2 (str "sha256:" (str/join (repeat 64 "b"))))

(deftest the-runtime-dockerfile-pins-every-external-base-by-digest
  (let [{:keys [pins unpinned]} (c/base-pins (slurp "resources/runtime/Dockerfile"))]
    (is (= [] unpinned) "no FROM names an external image by a tag alone")
    (is (= 3 (count pins)) "the docker CLI's image, the compiler's and the JDK's")))

(deftest base-pins-reads-froms
  (is (= {:pins #{d1} :unpinned ["eclipse-temurin:21"]}
         (c/base-pins (str "FROM docker:29@" d1 " AS cli\nFROM eclipse-temurin:21\nCOPY --from=cli /x /x\n"))))
  (testing "a FROM of an earlier stage is the Dockerfile's own"
    (is (= {:pins #{d1} :unpinned []}
           (c/base-pins (str "FROM x:1@" d1 " AS build\nFROM build\n")))))
  (testing "a platform flag is read past"
    (is (= {:pins #{} :unpinned ["x:1"]} (c/base-pins "FROM --platform=$BUILDPLATFORM x:1\n")))))

(deftest a-base-build-is-used-only-where-it-resolved-the-pinned-digests-alone
  (let [meta (fn [& ds] {"buildx.build.provenance" {"materials" (for [d ds] {"digest" {"sha256" (subs d 7)}})}})]
    (is (nil? (c/materials-refusal #{d1 d2} (meta d1 d2))))
    (is (re-find #"no FROM pins" (c/materials-refusal #{d1} (meta d1 d2))) "a material nothing pins")
    (is (re-find #"did not resolve" (c/materials-refusal #{d1 d2} (meta d1))) "a pin not resolved")
    (is (re-find #"no provenance" (c/materials-refusal #{d1} {})) "nothing reported: refused, never passed")
    (is (re-find #"no provenance" (c/materials-refusal #{d1} nil)))))

(deftest no-image-is-built-while-the-pinned-fukan-asks-for-another-cozo
  (let [carried (second (re-find #"(?m)^ARG COZO_VERSION=(\S+)" (slurp "resources/runtime/Dockerfile")))]
    (is (nil? (c/cozo-refusal (slurp "resources/runtime/Dockerfile") {:version carried :root "/pin"})))
    (is (nil? (c/cozo-refusal "ARG COZO_VERSION=1\n" nil)) "no pin is read here")
    (is (re-find #"carries Cozo 1's .*\(/pin\) asks for Cozo 2: set COZO_VERSION"
                 (c/cozo-refusal "ARG COZO_VERSION=1\n" {:version "2" :root "/pin"})))
    (is (re-find #"asks for Cozo 2" (c/cozo-refusal "FROM x\n" {:version "2" :root "/pin"}))
        "an image that names no version carries none")
    (fs/with-temp-dir [d {}]
      (let [pin (fs/create-dirs (fs/path d "pin")) conf (fs/create-dirs (fs/path d "conf"))]
        (spit (str (fs/path pin "deps.edn")) "{:deps {io.github.cozodb/cozo-clj {:mvn/version \"9.9\"}}}")
        (is (nil? (#'c/pinned-cozo conf)) "no configuration there")
        (spit (str (fs/path conf "deps.edn"))
              (pr-str {:aliases {:fukan {:extra-deps {'fukan/fukan {:local/root (str pin)}}}}}))
        (is (= {:version "9.9" :root (str pin)} (#'c/pinned-cozo conf)))))))

(deftest the-privileged-images-are-built-from-their-sources-never-a-cache
  ;; core I2 (round 6): BuildKit's cache is shared with CI's /grpc, so neither the base the gates and
  ;; the roles run on nor the release on it takes a cached layer
  (let [calls (atom [])
        id    (str "sha256:" (str/join (repeat 64 "c")))
        rid   (str "sha256:" (str/join (repeat 64 "d")))
        pins  (:pins (c/base-pins (slurp "resources/runtime/Dockerfile")))
        arg   (fn [argv flag] (second (drop-while #(not= flag %) argv)))]
    (with-redefs [nido.platform.launch/call!
                  (fn [argv & _]
                    (swap! calls conj argv)
                    (when-let [f (arg argv "--iidfile")] (spit f (if (some #{"buildx"} argv) id rid)))
                    (when-let [f (arg argv "--metadata-file")]
                      (spit f (cheshire.core/generate-string
                               {"buildx.build.provenance"
                                {"materials" (for [p pins] {"digest" {"sha256" (subs p (+ 7 (str/index-of p "sha256:")))}})}})))
                    {:exit 0 :out "" :err ""})
                  nido.platform.runtime/pin-image (fn [_ i] i)]
      (with-out-str (#'c/build-images! "." "0123456789ab" nil))
      (let [base    (first (filter #(some #{"buildx"} %) @calls))
            release (first (filter #(and (some #{"build"} %) (not (some #{"buildx"} %))) @calls))]
        (is (some #{"--no-cache"} base) "the base takes no cached layer")
        (is (some #{"--pull"} base))
        (is (= "nido.build=toolchain" (arg base "--label")) "what a build leaves is found by its label")
        (is (= "nido.build=0123456789ab" (arg release "--label")))
        (is (some #{"--no-cache"} release) "nor the release built on it")))))

(deftest every-file-the-runtime-image-fetches-is-checked
  (let [text  (slurp "resources/runtime/Dockerfile")
        steps (->> (str/split (str/replace text #"(?m)^#.*\n" "") #"\n(?=[A-Z]+ )") (filter #(str/starts-with? % "RUN")))
        lock  (json/parse-string (slurp "resources/runtime/npm-package-lock.json"))
        asked (get (json/parse-string (slurp "resources/runtime/npm-package.json")) "dependencies")]
    (doseq [s steps :let [n (count (re-seq #"curl -fsSL" s))]]
      (is (= n (count (re-seq #"sha256sum -c -" s))) (subs s 0 (min 200 (count s)))))
    (is (not-any? #(re-find #"npm install|/master/|\| *(ba)?sh\b" %) steps) "nothing unpinned, and nothing piped into a shell")
    (doseq [a (map second (re-seq #"ARG (\w+_SHA256)_arm64=[0-9a-f]{64}\n" text))]
      (is (re-find (re-pattern (str "ARG " a "_amd64=[0-9a-f]{64}\n")) text) a))
    (is (= asked (get-in lock ["packages" "" "dependencies"])) "the lock is of the packages asked for")
    (is (every? #(re-matches #"\d+\.\d+\.\d+" %) (vals asked)))
    (is (every? (fn [[k v]] (or (= "" k) (str/starts-with? (get v "integrity" "") "sha512-"))) (get lock "packages")))))

;; a package server that answered 503 for under a minute ended an image build on 2026-12-30: apt gives up
;; after seven seconds by itself, and curl did after eighteen
(deftest a-package-server-out-for-minutes-ends-no-image-build
  (let [code    #(str/replace (slurp %) #"(?m)^\s*#.*\n" "")
        runtime (code "resources/runtime/Dockerfile")
        brian   (code "cutover/brian/brian/session.Dockerfile")
        before? (fn [a b] (let [i (str/index-of runtime a) j (str/index-of runtime b)] (and i j (< i j))))]
    (testing "apt's retries stand before its first use, in the base every other image is built on"
      (is (before? "'Acquire::Retries \"10\";\\n' > /etc/apt/apt.conf.d/" "apt-get "))
      (is (= [] (remove #(str/includes? % "Error-Mode=any") (re-seq #"apt-get [^&|;\n]*\bupdate\b" runtime)))
          "an index that could not be fetched ends the build, and is not taken for a version that is gone")
      (is (= 2 (count (re-seq #"apt-get [^&|;\n]*\bupdate\b" runtime)))))
    (testing "git comes from a snapshot of its PPA, which keeps the version pinned, under the PPA's own key alone"
      ;; the PPA drops a version within a day of the next: every image build would fail from then on
      (is (re-find #"(?m)^ARG GIT_SNAPSHOT=\d{8}T\d{6}Z$" runtime))
      (is (= ["[signed-by=/etc/apt/keyrings/git-core-ppa.asc] https://snapshot.ppa.launchpadcontent.net/git-core/ppa/ubuntu/${GIT_SNAPSHOT}"]
             (map second (re-seq #"\"deb (\S+ \S+) noble main\"" runtime))))
      (is (not (re-find #"add-apt-repository|trusted=yes|allow-unauthenticated|//ppa\." runtime))))
    (testing "curl's stand before its first use, a refused connection among them, the waits its own doubling ones"
      (is (before? "retry-connrefused" "curl -fsSL"))
      (is (not (str/includes? runtime "retry-delay"))))
    (testing "brian's session image runs under another HOME, so its downloads say it themselves"
      (is (= 7 (count (re-seq #"\bcurl " brian))
             (count (re-seq #"\bcurl --retry 8 --retry-connrefused " brian)))))))

;; cljfmt was fetched with `|| echo` behind it: an arm64 image went without it, and only its build's output said so
(deftest brians-session-image-has-every-tool-it-names-or-is-not-built
  (let [brian (str/replace (slurp "cutover/brian/brian/session.Dockerfile") #"(?m)^\s*#.*\n" "")
        steps (filter #(str/starts-with? % "RUN") (str/split brian #"\n(?=[A-Z]+ )"))]
    (is (= [] (filter #(re-find #"\|\| *(echo|true|:)" %) steps)) "no step passes over what failed in it")
    (doseq [tool ["CLJFMT" "CLJ_KONDO" "ALLIUM" "SHELLCHECK"] arch ["arm64" "amd64"]
            :let [arg (str tool "_SHA256_" arch)]]
      (is (re-find (re-pattern (str "(?m)^ARG " arg "=[0-9a-f]{64}$")) brian) arg)
      (is (str/includes? brian (str "=$" arg)) (str arg " is what the file is held to")))
    (doseq [s steps :when (re-find #"github\.com|registry\.npmjs" s)]
      (is (str/includes? s "sha256sum -c -") (subs s 0 (min 200 (count s)))))))

(deftest the-toolchains-version-is-of-every-file-it-is-built-from
  (fs/with-temp-dir [d {}]
    (let [version #(#'c/toolchain-version (str (fs/path d "Dockerfile")))]
      (spit (str (fs/path d "Dockerfile")) "FROM x")
      (fs/create-dirs (fs/path d "keep"))
      (spit (str (fs/path d "keep" "keep.c")) "one")
      (let [v (version)]
        (spit (str (fs/path d "release.Dockerfile")) "FROM y")
        (is (= v (version)) "the release's own file is not the toolchain's")
        (spit (str (fs/path d "keep" "keep.c")) "two")
        (is (not= v (version)) "a file in a directory below is")))))

(deftest a-tree-whose-changes-cannot-be-read-names-no-image
  (let [asked (fn [diff] (with-redefs [nido.platform.launch/call!
                                       (fn [argv & _]
                                         (cond (= "jj" (first argv))               {:exit 1}
                                               (= ["git" "diff" "HEAD"] argv)      diff
                                               (= ["git" "rev-parse"] (take 2 argv)) {:exit 0 :out "abc123\n"}
                                               :else                               {:exit 0 :out ""}))
                                       c/fail! (fn [& why] (throw (ex-info (str/join " " why) {})))]
                           (#'c/commit-of "/x")))]
    (is (= "abc123" (asked {:exit 0 :out ""})))
    (is (re-matches #"abc123-d[0-9a-f]{8}" (asked {:exit 0 :out "+x"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read: refused here" (asked {:exit -1 :message "refused here"}))
        "never by its commit alone, as a tree nothing changes")))

(deftest a-tree-with-a-file-git-does-not-know-is-not-named-by-its-commit-alone
  ;; the image takes the file in, and the cutover goes on only where the release is named after its commit
  (fs/with-temp-dir [d {}]
    (let [git   (fn [& argv] (apply p/sh {:dir (str d)} "git" "-c" "user.name=t" "-c" "user.email=t@t.invalid"
                                    "-c" "commit.gpgsign=false" "-c" "core.hooksPath=/dev/null" argv))
          write (fn [f text] (spit (str (fs/path d f)) text))
          named #(with-redefs [nido.platform.launch/call!
                               (fn [argv & _] (if (= "jj" (first argv)) {:exit 1} (apply p/sh {:dir (str d)} argv)))]
                   (#'c/commit-of (str d)))
          differs #(re-matches #"[0-9a-f]{12}-d[0-9a-f]{8}" (str %))]
      (git "init" "-q" "-b" "main")
      (write ".gitignore" "ignored\n")
      (write "kept" "one")
      (git "add" "-A")
      (git "commit" "-q" "-m" "x")
      (let [clean (str/trim (:out (git "rev-parse" "--short=12" "HEAD")))]
        (is (= clean (named)))
        (write "ignored" "x")
        (is (= clean (named)) "a file git ignores is no difference")
        (write "kept" "two")
        (is (differs (named)) "a changed file is one")
        (write "kept" "one")
        (is (= clean (named)))
        (write "\u00e4dded file" "one")
        (let [one (named)]
          (is (differs one) "so is a file it does not track, alone")
          (write "\u00e4dded file" "two")
          (is (differs (named)))
          (is (not= one (named)) "and what the file holds names another tree")
          (fs/move (fs/path d "\u00e4dded file") (fs/path d "other"))
          (write "other" "one")
          (is (not= one (named)) "as its name does"))
        (fs/delete (fs/path d "other"))
        (is (= clean (named)))))))
