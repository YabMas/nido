(ns nido.session.engine-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.session.engine :as engine]
   [nido.session.state :as state]))

(deftest profile-persists-across-read
  ;; A profile is kept under the session's own key, whatever runtime it is on.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (engine/write-profile-for-session! "p" "test-session" p)
          (is (= p (engine/read-profile-for-session "p" "test-session")))))
      (finally (fs/delete-tree tmp)))))

(deftest read-profile-returns-nil-when-absent
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (is (nil? (engine/read-profile-for-session "p" "no-profile-session"))))
      (finally (fs/delete-tree tmp)))))

(deftest an-instance-id-is-the-whole-key
  (is (= "p--ws-1" (engine/instance-id-for-key "p" "ws-1")))
  (is (= "p--feat~x" (engine/instance-id-for-key "p" "feat/x"))
      "a slashed key keeps its whole name, as one path segment")
  (is (not= (engine/instance-id-for-key "p" "a/x") (engine/instance-id-for-key "p" "b/x"))
      "two sessions that share a leaf do not share a runtime"))

(deftest a-profile-kept-before-sessions-had-their-own-is-still-read
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (fs/create-dirs (state/instance-state-dir "p--old"))
          (spit (str (fs/path (state/instance-state-dir "p--old") "profile.edn")) (pr-str p))
          (is (= p (engine/read-profile-for-session "p" "old"))
              "a lite session restarted onto its workstream does not come back full")
          (fs/delete-tree (state/instance-state-dir "p--old"))
          (is (= p (engine/read-profile-for-session "p" "old"))
              "the profile outlives the runtime directory it was kept in, once reclaim takes it")))
      (finally (fs/delete-tree tmp)))))

(deftest a-slash-named-sessions-old-profile-is-read-under-its-worktree-leaf
  ;; Before runtimes were keyed by session, `feat/x`'s worktree leaf `x` keyed its state.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (fs/create-dirs (state/instance-state-dir "p--x"))
          (spit (str (fs/path (state/instance-state-dir "p--x") "profile.edn")) (pr-str p))
          (is (= p (engine/read-profile-for-session "p" "feat/x"))
              "a lite session named with a slash does not come back full")
          (is (fs/exists? (state/session-profile-path "p" "feat/x")) "and is copied to its own key")))
      (finally (fs/delete-tree tmp)))))
