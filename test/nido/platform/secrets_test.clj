(ns nido.platform.secrets-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.secrets :as secrets]))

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

(deftest in-the-runtime-only-the-secrets-volume-holds-them
  (let [home (str (fs/create-temp-dir)) vol (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-root (constantly home)]
        (testing "a container that mounts no secrets volume reads none, not even its home's"
          (fs/create-dirs (fs/path home "secrets"))
          (spit (str (fs/path home "secrets" "nido-github")) "leaked")
          (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1"}}
            #(do (is (nil? (secrets/read-secret "nido-github")))
                 (is (= 1 (:exit (secrets/store-secret! "nido-github" "x")))))))
        (testing "the roles that mount it read and write it there"
          (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1" "NIDO_SECRETS" vol}}
            #(do (is (zero? (:exit (secrets/store-secret! "nido-github" "tok"))))
                 (is (= "tok" (secrets/read-secret "nido-github")))
                 (is (fs/exists? (fs/path vol "nido-github")))))))
      (finally (fs/delete-tree home) (fs/delete-tree vol)))))

(deftest secret-path-names-the-file-only-where-the-secrets-are-reached
  (with-redefs-fn {#'secrets/env (fn [k] (get {"NIDO_SECRETS" "/nido/secrets" "NIDO_RUNTIME" "1"} k))}
    #(is (= "/nido/secrets/nido-ssh-key" (secrets/secret-path "nido-ssh-key"))))
  (with-redefs-fn {#'secrets/env (fn [k] (get {"NIDO_RUNTIME" "1"} k))}
    #(is (nil? (secrets/secret-path "nido-ssh-key")) "a Job or a session: no secrets volume")))

(deftest a-credential-says-when-it-last-changed-and-nothing-of-what-it-is
  (let [home (str (fs/create-temp-dir)) vol (str (fs/create-temp-dir))
        stamp #(slurp (str (fs/path home "credential-changes" "nido-github")))]
    (try
      (with-redefs [core/nido-root (constantly home)]
        (is (nil? (secrets/changed-at "nido-github")) "never stored")
        (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1" "NIDO_SECRETS" vol}}
          #(secrets/store-secret! "nido-github" "tok-1"))
        (testing "a container that reaches no secrets reads it"
          (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1"}}
            #(is (<= (- (System/currentTimeMillis) 60000) (secrets/changed-at "nido-github") (System/currentTimeMillis)))))
        (is (some? (java.time.Instant/parse (stamp))) "it holds a time alone")
        (let [first-at (stamp)]
          (Thread/sleep 5)
          (with-redefs-fn {#'secrets/env {"NIDO_RUNTIME" "1" "NIDO_SECRETS" vol}}
            #(do (secrets/store-secret! "nido-github" "tok-1\n")
                 (is (= first-at (stamp)) "the same value stored again changes nothing")
                 (secrets/store-secret! "nido-github" "tok-2")
                 (is (not= first-at (stamp)))
                 (let [second-at (stamp)]
                   (Thread/sleep 5)
                   (secrets/delete-secret! "nido-github")
                   (is (not= second-at (stamp)) "a removal is a change"))))))
      (finally (fs/delete-tree home) (fs/delete-tree vol)))))
