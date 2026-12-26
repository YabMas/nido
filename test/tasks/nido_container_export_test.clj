(ns tasks.nido-container-export-test
  "An upgrade builds its release from a clean export of a commit nido's main holds, fetched from the
   URL the release carries into the store on the control volume — never from a checkout, its
   configuration or remotes, which a Job can write (r3-core 3, r4-core 1, decision 1)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]))

(defn- sh!
  "`argv` run in `dir` through the bounded call; a git call may use a local path's transport, which
   in the runtime nido's guard refuses (`nido.platform.vcs-guard`) — this test's own repositories
   are its to trust."
  [dir & argv]
  (let [argv (if (= "git" (first argv)) (into ["git" "-c" "protocol.file.allow=always"] (rest argv)) (vec argv))
        r (launch/call! (vec argv) {:timeout-ms 60000 :dir (str dir)
                                    :env {"GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@t" "GIT_COMMITTER_NAME" "t"
                                          "GIT_COMMITTER_EMAIL" "t@t" "GIT_CONFIG_GLOBAL" "/dev/null"}})]
    (when-not (= 0 (:exit r)) (throw (ex-info (str "failed: " argv " " (:err r)) r)))
    (str/trim (str (:out r)))))

(defn- repo-with!
  "A bare repository at `dir` whose main is one commit of x.clj holding `x`: its commit id."
  [root dir x]
  (let [seed (str (fs/path root (str "seed-" (random-uuid))))]
    (fs/create-dirs seed)
    (sh! root "git" "init" "-q" "--bare" "-b" "main" dir)
    (sh! seed "git" "init" "-q" "-b" "main")
    (spit (str (fs/path seed "bb.edn")) "{:landed true}\n")
    (spit (str (fs/path seed "x.clj")) x)
    (sh! seed "git" "add" "-A")
    (sh! seed "git" "commit" "-q" "-m" x)
    (sh! seed "git" "push" "-q" dir "main")
    (sh! seed "git" "rev-parse" "HEAD")))

(deftest an-upgrade-builds-the-images-origin-and-never-a-checkouts
  (let [root   (str (fs/create-temp-dir {:prefix "export"}))
        origin (str root "/origin.git")
        evil   (str root "/evil.git")
        store  (str root "/ctl/origin.git")
        dest   (str root "/export")]
    (try
      (let [landed (repo-with! root origin "landed\n")
            planted (repo-with! root evil "written by a Job\n")
            ;; a checkout as a Job leaves it: its origin pointed at the Job's own repository
            co (str root "/co")]
        (sh! root "git" "clone" "-q" origin co)
        (sh! co "git" "remote" "set-url" "origin" evil)
        (sh! co "git" "fetch" "-q" "origin")
        (with-redefs [runtime/origin-store store
                      runtime/origin-url (constantly origin)]
          (is (nil? (runtime/fetch-origin! launch/call!)))
          (is (= landed (runtime/origin-commit launch/call! nil)) "nido's main, as the image's URL holds it")
          (is (= landed (runtime/origin-commit launch/call! landed)) "a commit main holds names itself")
          (is (nil? (runtime/origin-commit launch/call! planted)) "the checkout's origin's commit is never built")
          (is (nil? (runtime/export-origin! launch/call! landed dest)))
          (is (= "landed\n" (slurp (str (fs/path dest "x.clj")))) "the commit's content")
          (is (not (fs/exists? (fs/path dest ".git"))) "no repository in the build context")
          (is (str/blank? (:out (launch/call! ["git" (str "--git-dir=" store) "config" "--get-regexp" "^remote\\."]
                                              {:timeout-ms 30000})))
              "the store names no remote a Job could point elsewhere")
          (is (pos? (or (:succeeded (runtime/origin-fetched)) 0)) "the fetch is recorded"))
        (testing "a store with no main yet names no commit"
          (with-redefs [runtime/origin-store (str root "/none.git")]
            (is (nil? (runtime/origin-commit launch/call! nil))))))
      (finally (fs/delete-tree root)))))
