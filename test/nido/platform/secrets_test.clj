(ns nido.platform.secrets-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.secrets :as secrets]))

(defn- keeper
  "What stands for `nido-keep` over the credentials in atom `kept`: it answers as the program does, by
   its exits, and `says` answers in its place where it answers anything."
  [kept & [says]]
  (fn [[verb service bytes :as args] in]
    (or (when says (says args))
        (cond
          (not (re-matches #"[A-Za-z0-9_@+][A-Za-z0-9._@+-]*" (str service))) {:exit 4 :out "" :err "nido-keep: that is no name of a credential\n"}
          (= "get" verb)    (if-let [v (get @kept service)] {:exit 0 :out v :err ""} {:exit 3 :out "" :err ""})
          (= "put" verb)    (if (= bytes (str (alength (.getBytes ^String in "UTF-8"))))
                              (do (swap! kept assoc service in) {:exit 0 :out "" :err ""})
                              {:exit 4 :out "" :err "nido-keep: not whole\n"})
          (= "forget" verb) (if (contains? @kept service) (do (swap! kept dissoc service) {:exit 0 :out "" :err ""}) {:exit 3 :out "" :err ""})))))

(defn- in-the-runtime
  "Run `f` as a process of the clutch whose home is `home` that mounts the secrets volume, where
   `keep` answers for `nido-keep`."
  [home keep f]
  (with-redefs [core/nido-root (constantly home)]
    (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1" "NIDO_SECRETS" "/nido/secrets"} #'secrets/run-keep keep} f)))

(defn- with-home [f]
  (let [home (str (fs/create-temp-dir))] (try (f home) (finally (fs/delete-tree home)))))

(deftest each-secret-is-an-owner-only-file-under-the-clutchs-home
  (let [home (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-root (constantly home)]
        (testing "nothing stored reads as nil"
          (is (nil? (secrets/read-secret "nido-notion"))))
        (is (zero? (:exit (secrets/store-secret! "nido-notion" "tok-1"))))
        (is (= "tok-1" (secrets/read-secret "nido-notion")))
        (testing "a second store replaces the first"
          (secrets/store-secret! "nido-notion" "tok-2\n")
          (is (= "tok-2" (secrets/read-secret "nido-notion"))))
        (testing "a blank value reads as none"
          (secrets/store-secret! "nido-github" "  \n")
          (is (nil? (secrets/read-secret "nido-github"))))
        (testing "readable by its owner alone"
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions (fs/path home "secrets")))))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions (fs/path home "secrets" "nido-notion")))))))
      (finally (fs/delete-tree home)))))

(deftest another-clutchs-home-holds-another-clutchs-secret
  (let [a (str (fs/create-temp-dir)) b (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-root (constantly a)] (secrets/store-secret! "nido-slack" "a's"))
      (with-redefs [core/nido-root (constantly b)]
        (is (nil? (secrets/read-secret "nido-slack")))
        (secrets/store-secret! "nido-slack" "b's"))
      (with-redefs [core/nido-root (constantly a)] (is (= "a's" (secrets/read-secret "nido-slack"))))
      (finally (fs/delete-tree a) (fs/delete-tree b)))))

(deftest a-host-s-credential-is-read-through-no-link-and-one-out-of-reach-is-not-none
  ;; [credentials-per-clutch] [none-is-not-unreadable]
  (with-home
    (fn [homes]
      (let [a (str homes "/a") b (str homes "/b") at #(str (apply fs/path %&))
            as    (fn [home f] (with-redefs [core/nido-root (constantly home)] (f)))
            asked (fn [] (as a #(try (secrets/read-secret "nido-github")
                                     (catch clojure.lang.ExceptionInfo e [(:credential (ex-data e)) (ex-message e)]))))]
        (as b #(secrets/store-secret! "nido-github" "b's"))
        (testing "a link in the credential's place"
          (fs/create-dirs (at a "secrets"))
          (fs/create-sym-link (at a "secrets" "nido-github") (at b "secrets" "nido-github"))
          (let [[kind why] (asked)] (is (= :unreadable kind)) (is (re-find #"is a link" (str why))))
          (is (= 0 (:exit (as a #(secrets/store-secret! "nido-github" "a's")))) "is replaced by a store")
          (is (= "a's" (asked)))
          (is (= "b's" (as b #(secrets/read-secret "nido-github")))))
        (testing "a link put there once the file was looked at"
          (doseq [looks [#'fs/read-attributes #'fs/regular-file?]
                  :let [look @looks f (at a "secrets" "nido-github")]]
            (with-redefs-fn {looks (fn [& args]
                                     (let [r (apply look args)]
                                       (when (= f (str (first args)))
                                         (fs/delete f) (fs/create-sym-link f (at b "secrets" "nido-github")))
                                       r))}
              #(is (= :unreadable (first (asked))) (str looks)))
            (is (fs/sym-link? f) (str looks " was asked"))
            (as a #(secrets/store-secret! "nido-github" "a's"))))
        (testing "a directory that may not be searched, and a file that may not be read"
          (doseq [[p mode] [[(at a "secrets") "rw-------"] [(at a "secrets" "nido-github") "-w-------"]]
                  :let [was (fs/posix-file-permissions p)]]
            (fs/set-posix-file-permissions p mode)
            (try (is (= :unreadable (first (asked))) p)
                 (finally (fs/set-posix-file-permissions p was)))))
        (testing "a link in the directory's place"
          (fs/delete-tree (at a "secrets"))
          (is (nil? (asked)) "no directory is no credential")
          (fs/create-sym-link (at a "secrets") (at b "secrets"))
          (is (= :unreadable (first (asked))))
          (doseq [r [(as a #(secrets/store-secret! "nido-github" "x")) (as a #(secrets/delete-secret! "nido-github"))]]
            (is (= 1 (:exit r)))
            (is (re-find #"is a link" (str (:err r)))))
          (is (= "b's" (as b #(secrets/read-secret "nido-github")))))))))

(deftest a-name-no-credential-can-have-is-refused-wherever-it-is-kept
  (with-home
    (fn [homes]
      (let [a (str homes "/a") b (str homes "/b") kept (atom {})
            refused (fn [f] (try (f) (catch clojure.lang.ExceptionInfo e [(:credential (ex-data e)) (ex-message e)])))
            asks (fn []
                   (doseq [n ["../../b/secrets/nido-github" "../../b/credential-changes/nido-github" "../invalid" "a/b" "/etc/passwd" ".." "." "" "-x"
                              ".hidden" "a b" "a\n" "a\u0000" "\u00e9" (apply str (repeat 129 "a"))]]
                     (testing (pr-str n)
                       (doseq [ask [secrets/read-secret secrets/changed-at]
                               :let [[kind said] (refused #(ask n))]]
                         (is (= :refused kind))
                         (is (= (str "credential " (pr-str n) " was refused: that is no name of a credential") said)))
                       (doseq [r [(secrets/store-secret! n "x") (secrets/delete-secret! n)]]
                         (is (= 1 (:exit r)))
                         (is (re-find #"was refused: that is no name of a credential" (str (:err r))))))))]
        (with-redefs [core/nido-root (constantly b)] (secrets/store-secret! "nido-github" "b's"))
        (with-redefs [core/nido-root (constantly a)]
          (secrets/store-secret! "nido-github" "a's")
          (testing "on a host" (asks))
          (is (= "a's" (secrets/read-secret "nido-github"))))
        (with-redefs [core/nido-root (constantly b)]
          (is (= "b's" (secrets/read-secret "nido-github")) "another clutch's is neither read, replaced nor removed"))
        (testing "in the runtime, before nido-keep is asked"
          (in-the-runtime a (fn [args _] (throw (ex-info "asked" {:args args}))) asks))
        (doseq [n ["nido-github" "claude-token-a.b_c" "x@y" "ui-key" (apply str (repeat 128 "a"))]]
          (in-the-runtime a (keeper kept) #(is (= 0 (:exit (secrets/store-secret! n "v"))) n)))))))

(deftest in-the-runtime-a-credential-is-its-keepers-and-never-the-homes
  (with-home
    (fn [home]
      (let [kept (atom {})]
        (fs/create-dirs (fs/path home "secrets"))
        (spit (str (fs/path home "secrets" "nido-github")) "leaked")
        (testing "a container that mounts no secrets volume reads none, not even its home's"
          (with-redefs [core/nido-root (constantly home)]
            (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1"} #'secrets/run-keep (fn [& _] (throw (ex-info "asked" {})))}
              #(do (is (nil? (secrets/read-secret "nido-github")))
                   (is (= 1 (:exit (secrets/store-secret! "nido-github" "x"))))
                   (is (= 1 (:exit (secrets/delete-secret! "nido-github"))))))))
        (in-the-runtime home (keeper kept)
          #(do (is (nil? (secrets/read-secret "nido-github")) "none kept, whatever the home holds")
               (is (= 0 (:exit (secrets/store-secret! "nido-github" "t\u00f6k\n"))))
               (is (= {"nido-github" "t\u00f6k\n"} @kept) "as it was given, its length told in bytes")
               (is (= "t\u00f6k" (secrets/read-secret "nido-github")))
               (is (= 0 (:exit (secrets/store-secret! "nido-github" " "))))
               (is (nil? (secrets/read-secret "nido-github")) "a blank value reads as none")
               (is (= 0 (:exit (secrets/delete-secret! "nido-github"))))
               (is (= 0 (:exit (secrets/delete-secret! "nido-github"))) "none to forget")
               (is (= {} @kept))))
        (is (= "leaked" (slurp (str (fs/path home "secrets" "nido-github")))))))))

(deftest none-refused-and-unreadable-are-three-answers
  (with-home
    (fn [home]
      (let [thrown (fn [says] (in-the-runtime home (keeper (atom {"nido-github" "t"}) (constantly says))
                                #(try (secrets/read-secret "nido-github") (catch clojure.lang.ExceptionInfo e [(:credential (ex-data e)) (ex-message e)]))))]
        (is (nil? (thrown {:exit 3 :out "" :err ""})))
        (is (= [:refused "credential nido-github was refused: nido-keep: no"] (thrown {:exit 4 :out "" :err "nido-keep: no\n"})))
        (doseq [[says why] [[{:exit 5 :out "" :err "nido-keep: no-new-privileges\n"} "no-new-privileges"]
                            [{:exit 126 :out "" :err ""} "exited 126"]
                            [{:timed-out true} "did not end within"]
                            [{:not-started true :message "no such executable"} "no such executable"]]
                :let [[kind said] (thrown says)]]
          (is (= :unreadable kind))
          (is (re-find (re-pattern why) (str said))))
        (testing "a store or a removal it does not make says so, and is not taken for made"
          (in-the-runtime home (keeper (atom {}) (constantly {:exit 5 :out "" :err "nido-keep: disk full\n"}))
            #(doseq [r [(secrets/store-secret! "nido-github" "x") (secrets/delete-secret! "nido-github")]]
               (is (= 1 (:exit r)))
               (is (re-find #"disk full" (:err r))))))
        (testing "one that cannot be read can still be replaced"
          (let [kept (atom {"nido-github" "old"})]
            (in-the-runtime home (keeper kept (fn [[verb]] (when (= "get" verb) {:exit 5 :out "" :err "nido-keep: no file\n"})))
              #(is (= 0 (:exit (secrets/store-secret! "nido-github" "new")))))
            (is (= {"nido-github" "new"} @kept))))))))

(deftest a-credential-says-when-it-last-changed-and-nothing-of-what-it-is
  (with-home
    (fn [home]
      (let [stamp #(slurp (str (fs/path home "credential-changes" "nido-github")))
            keep  (keeper (atom {}))
            run   #(in-the-runtime home keep %)]
        (with-redefs [core/nido-root (constantly home)]
          (is (nil? (secrets/changed-at "nido-github")) "never stored")
          (run #(secrets/store-secret! "nido-github" "tok-1"))
          (testing "a container that reaches no secrets reads it"
            (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1"}}
              #(is (<= (- (System/currentTimeMillis) 60000) (secrets/changed-at "nido-github") (System/currentTimeMillis)))))
          (is (some? (java.time.Instant/parse (stamp))) "it holds a time alone")
          (let [first-at (stamp)]
            (Thread/sleep 5)
            (run #(secrets/store-secret! "nido-github" "tok-1\n"))
            (is (= first-at (stamp)) "the same value stored again changes nothing")
            (run #(secrets/store-secret! "nido-github" "tok-2"))
            (is (not= first-at (stamp)))
            (let [second-at (stamp)]
              (Thread/sleep 5)
              (run #(secrets/delete-secret! "nido-github"))
              (is (not= second-at (stamp)) "a removal is a change"))))))))

(deftest a-link-left-where-the-change-is-recorded-leads-nothing-astray
  ;; codex finding 2: a Job writes the clutch's home, and runs as the same user as who stores
  (testing "the record itself a link: replaced, not followed"
    (with-home
      (fn [home]
        (in-the-runtime home (keeper (atom {}))
          #(do (secrets/store-secret! "nido-github" "gh-1")
               (let [rec (fs/path home "credential-changes" "nido-github") other (fs/path home "other")]
                 (spit (str other) "as it was")
                 (fs/delete rec)
                 (fs/create-sym-link rec other)
                 (is (= 0 (:exit (secrets/store-secret! "nido-github" "gh-2"))))
                 (is (= "as it was" (slurp (str other))))
                 (is (not (fs/sym-link? rec)))
                 (is (some? (secrets/changed-at "nido-github")))))))))
  (testing "its directory a link: the store is refused, saying so, and nothing changes"
    (with-home
      (fn [home]
        (let [kept (atom {}) other (fs/path home "other")]
          (in-the-runtime home (keeper kept)
            #(do (secrets/store-secret! "nido-github" "gh-1")
                 (fs/delete-tree (fs/path home "credential-changes"))
                 (fs/create-dirs other)
                 (fs/create-sym-link (fs/path home "credential-changes") other)
                 (let [r (secrets/store-secret! "nido-github" "gh-2")]
                   (is (= 1 (:exit r)))
                   (is (re-find #"credential-changes is a link" (:err r))))
                 (is (= 1 (:exit (secrets/delete-secret! "nido-github"))))
                 (is (= {"nido-github" "gh-1"} @kept))
                 (is (empty? (fs/list-dir other))))))))))

(deftest what-a-job-left-where-a-change-is-recorded-holds-up-nobody
  (with-home
    (fn [home]
      (let [rec (fs/path home "credential-changes" "nido-github") other (fs/path home "other")
            ask #(deref (future (secrets/changed-at "nido-github")) 5000 :held-up)]
        (fs/create-dirs (fs/parent rec))
        (with-redefs [core/nido-root (constantly home)]
          (testing "a pipe nobody writes"
            (is (= 0 (.waitFor (.start (ProcessBuilder. ["mkfifo" (str rec)])))))
            (is (nil? (ask))))
          (testing "a link"
            (fs/delete rec)
            (spit (str other) "2026-12-27T10:00:00Z")
            (fs/create-sym-link rec other)
            (is (nil? (ask)))))))))
