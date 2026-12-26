(ns tasks.nido-container-secret-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.secrets :as secrets]
   [tasks.nido-container :as nido-container]))

(deftest an-ssh-credential-keeps-its-final-newline-a-token-is-trimmed
  (let [vol (str (fs/create-temp-dir {:prefix "secrets-"}))
        put (fn [svc value] (with-out-str (with-in-str value (nido-container/secret-put svc))))]
    (try
      (with-redefs-fn {#'secrets/env (fn [k] (get {"NIDO_RUNTIME" "1" "NIDO_SECRETS" vol} k))}
        (fn []
          (testing "an OpenSSH private key refuses to load without its final newline"
            (put "nido-ssh-key" "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n\n")
            (is (= "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n"
                   (slurp (str (fs/path vol "nido-ssh-key"))))))
          (testing "the ssh config, so a host alias resolves in the runtime, is a carried credential"
            (put "nido-ssh-config" "Host devbox\n  HostName 10.0.0.2")
            (is (= "Host devbox\n  HostName 10.0.0.2\n" (slurp (str (fs/path vol "nido-ssh-config"))))))
          (testing "the name commits are made under is refused where it is no Name <email>"
            (put "nido-committer" "Ada Lovelace <ada@example.org>\n")
            (with-redefs [nido-container/fail! (fn [& why] (throw (ex-info (apply str why) {:refused true})))]
              (is (thrown-with-msg? Exception #"Name <email>" (put "nido-committer" "ada@example.org"))))
            (is (= "Ada Lovelace <ada@example.org>" (slurp (str (fs/path vol "nido-committer"))))))
          (testing "a token is kept trimmed"
            (put "nido-github" "  gho_x \n")
            (is (= "gho_x" (slurp (str (fs/path vol "nido-github"))))))))
      (finally (fs/delete-tree vol)))))
