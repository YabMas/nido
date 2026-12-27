(ns tasks.nido-container-secret-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.secrets :as secrets]
   [tasks.nido-container :as nido-container]))

(deftest an-ssh-credential-keeps-its-final-newline-a-token-is-trimmed
  (let [home (str (fs/create-temp-dir {:prefix "secrets-"}))
        kept (atom {})
        ;; what stands for nido-keep, whose own test is the image build's
        keep (fn [[verb svc] in]
               (case verb
                 "put" (do (swap! kept assoc svc in) {:exit 0 :out "" :err ""})
                 "get" (if-let [v (get @kept svc)] {:exit 0 :out v :err ""} {:exit 3 :out "" :err ""})))
        put (fn [svc value] (with-out-str (with-in-str value (nido-container/secret-put svc))))]
    (try
      (with-redefs-fn {#'core/nido-root (constantly home)
                       #'secrets/run-keep keep
                       #'secrets/env (fn [k] (get {"NIDO_RUNTIME" "1" "NIDO_SECRETS" "/nido/secrets"} k))}
        (fn []
          (testing "an OpenSSH private key refuses to load without its final newline"
            (put "nido-ssh-key" "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n\n")
            (is (= "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n"
                   (get @kept "nido-ssh-key"))))
          (testing "the ssh config, so a host alias resolves in the runtime, is a carried credential"
            (put "nido-ssh-config" "Host devbox\n  HostName 10.0.0.2")
            (is (= "Host devbox\n  HostName 10.0.0.2\n" (get @kept "nido-ssh-config"))))
          (testing "the name commits are made under is refused where it is no Name <email>"
            (put "nido-committer" "Ada Lovelace <ada@example.org>\n")
            (with-redefs [nido-container/fail! (fn [& why] (throw (ex-info (apply str why) {:refused true})))]
              (is (thrown-with-msg? Exception #"Name <email>" (put "nido-committer" "ada@example.org"))))
            (is (= "Ada Lovelace <ada@example.org>" (get @kept "nido-committer"))))
          (testing "a token is kept trimmed"
            (put "nido-github" "  gho_x \n")
            (is (= "gho_x" (get @kept "nido-github"))))))
      (finally (fs/delete-tree home)))))
