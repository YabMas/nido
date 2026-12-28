(ns nido.session.state-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.platform.io :as io]
   [nido.session.state :as state]))

(deftest remove-from-registry-also-prunes-legacy-files
  ;; read-registry merges the .codex registries UNDER the canonical file, but
  ;; write-registry! only rewrites the canonical one — so without pruning the
  ;; legacy file too, a legacy-only key comes straight back on the next read.
  (let [tmp    (fs/create-temp-dir)
        legacy (str (fs/path tmp "legacy.edn"))
        canon  (str (fs/path tmp "sessions.edn"))
        k      "/gone/worktree"]
    (try
      (io/write-edn! legacy {k {:instance-id "ghost" :app-port 4938}})
      (io/write-edn! canon {"/live/worktree" {:instance-id "real" :app-port 3000}})
      ;; Fully-qualified symbols, not the `state` alias and not #'— with-redefs
      ;; wraps each name in (var …), which reaches these private vars fine.
      (with-redefs [nido.session.state/legacy-registry-paths (constantly [legacy])
                    nido.session.state/registry-file-path    (delay canon)]
        (is (contains? (state/read-registry) k) "precondition: the legacy key reads back")
        (state/remove-from-registry! k)
        (is (not (contains? (state/read-registry) k))
            "the legacy key is gone and stays gone across a re-read")
        (is (contains? (state/read-registry) "/live/worktree")
            "unrelated canonical entries survive"))
      (finally (fs/delete-tree tmp)))))

(deftest the-worktree-record-outlives-the-session-record
  ;; A down session's state dir must still say whose it is, or the reclaim cannot tell a down
  ;; session from a gone one.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [state/state-dir (constantly (str tmp))]
        (state/write-session! "p--a" {:project-dir "/w/a"})
        (is (= ["/w/a"] (state/read-instance-worktrees "p--a")))
        (state/write-session! "p--a" {:project-dir "/w/b"})
        (is (= ["/w/a" "/w/b"] (state/read-instance-worktrees "p--a")) "a later writing adds to it")
        (fs/delete (state/session-state-file "p--a"))
        (is (= ["/w/a" "/w/b"] (state/read-instance-worktrees "p--a")) "and it stands without the session record")
        (fs/create-dirs (fs/path tmp "p--legacy"))
        (io/write-edn! (state/session-state-file "p--legacy") {:project-dir "/w/legacy"})
        (is (= ["/w/legacy"] (state/read-instance-worktrees "p--legacy"))
            "a dir from before the record existed is read from its session record")
        (fs/create-dirs (fs/path tmp "p--single"))
        (io/write-edn! (str (fs/path tmp "p--single" "worktree.edn")) {:worktree "/w/old"})
        (state/write-session! "p--single" {:project-dir "/w/new"})
        (is (= ["/w/new" "/w/old"] (state/read-instance-worktrees "p--single"))
            "a record of the one worktree it once held is added to, not written over")
        (is (= [] (state/read-instance-worktrees "p--none"))))
      (finally (fs/delete-tree tmp)))))

(deftest distinct-keys-keep-distinct-ids
  (is (not= (state/keyed-id "p" "a/b") (state/keyed-id "p" "a~b")))
  (is (not= (state/keyed-id "p" "a~b") (state/keyed-id "p" "a%7Eb")))
  (is (= "p--feat~x" (state/keyed-id "p" "feat/x")) "a session name is spelled as it always was")
  (is (= "p--ws-1" (state/keyed-id "p" "ws-1"))))

(deftest a-session-container-is-up-while-its-heartbeat-is-fresh
  ;; review2 #5: an entry naming a container read up whatever the container did — a `docker stop`,
  ;; a crash, a reboot left it "running" on every surface.
  (let [tmp (fs/create-temp-dir)
        e   {:instance-id "i" :project-name "p" :session-name "s" :container "nido-c-p-s"}
        alive (fs/path tmp "alive")]
    (try
      (with-redefs [state/instance-state-dir (constantly (str tmp))]
        (is (= :serving (state/entry-phase e)))
        (is (false? (state/session-live? e)) "no heartbeat: down")
        (spit (str alive) "")
        (is (true? (state/session-live? e)) "a fresh heartbeat: up")
        (.setLastModified (fs/file alive) (- (System/currentTimeMillis) 120000))
        (is (false? (state/session-live? e)) "a heartbeat past its lease: down"))
      (finally (fs/delete-tree tmp)))))

(deftest a-session-is-of-the-boot-its-entry-names-whatever-the-clock-says
  ;; a clock set forward after a sleep moves the instant the kernel says it booted at
  (with-redefs [state/boot-id    (delay "B1")
                state/boot-began (delay (java.time.Instant/parse "2026-12-26T12:00:00Z"))]
    (let [before? #(state/registered-before-boot? (merge {:created-at "2026-12-26T10:00:00Z"} %))]
      (is (false? (before? {:host-boot "B1"})))
      (is (true? (before? {:host-boot "B0" :created-at "2026-12-26T13:00:00Z"})))
      (is (true? (before? {})) "one that names none, by the instant"))))

(deftest a-placeholder-names-the-bring-up-still-starting-it
  (is (= :booting (state/entry-phase {:instance-id "i" :boot-verb "0123456789ab"})))
  (is (= :booting (state/entry-phase {:instance-id "i" :boot-pid 4321})))
  (with-redefs [nido.platform.runtime/verb-running? #(= "0123456789ab" %)]
    (is (true? (state/boot-live? {:boot-verb "0123456789ab"})))
    (is (false? (state/boot-live? {:boot-verb "fedcba987654"})))))
