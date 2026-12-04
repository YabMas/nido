(ns nido.platform.io-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.io :as io]))

(deftest write-edn!-round-trip
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "foo.edn"))]
        (io/write-edn! p {:x 1 :y :ok})
        (is (= {:x 1 :y :ok} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest write-edn!-overwrites-cleanly
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "foo.edn"))]
        (io/write-edn! p {:v 1})
        (io/write-edn! p {:v 2})
        (is (= {:v 2} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest write-edn!-leaves-no-tmp-trail
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "foo.edn"))]
        (io/write-edn! p {:v 1})
        (is (false? (fs/exists? (str p ".tmp")))
            "atomic rename should remove the tmp sibling"))
      (finally (fs/delete-tree tmp)))))

(deftest write-edn-roundtrips
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "a.edn"))]
        (io/write-edn! p {:x 1 :y [2 3]})
        (is (= {:x 1 :y [2 3]} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest write-edn-concurrent-same-path-no-rename-race
  ;; Many threads hammering the SAME path must not throw on the rename, and the
  ;; final file must be valid EDN. With a fixed <path>.tmp this races and throws;
  ;; with a unique temp name it is safe.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p      (str (fs/path tmp "reg.edn"))
            errors (atom [])
            tasks  (mapv (fn [i]
                           (future
                             (try (dotimes [_ 25] (io/write-edn! p {:w i}))
                                  (catch Throwable t (swap! errors conj t)))))
                         (range 40))]
        (run! deref tasks)
        (is (empty? @errors) (str "concurrent writes raced: "
                                  (mapv #(.getMessage ^Throwable %) @errors)))
        (is (map? (io/read-edn p)) "final file is valid EDN"))
      (finally (fs/delete-tree tmp)))))

;; ── update-edn! ─────────────────────────────────────────────────────────────

(deftest update-edn!-applies-and-returns
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "m.edn"))]
        (io/write-edn! p {:n 1})
        (is (= {:n 2} (io/update-edn! p #(update % :n inc))))
        (is (= {:n 2} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest update-edn!-sees-nil-for-a-missing-file
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "absent.edn"))]
        (is (= {:seeded true} (io/update-edn! p #(or % {:seeded true}))))
        (is (= {:seeded true} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest update-edn!-leaves-an-unchanged-file-alone
  ;; The coordinator rewrote session records with their own value every tick, so
  ;; their mtimes moved every two seconds and no mtime-polling reader could tell
  ;; an idle ~/.nido from a busy one.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p    (str (fs/path tmp "m.edn"))
            then (java.nio.file.attribute.FileTime/fromMillis 1000000)]
        (io/write-edn! p {:n 1})
        (fs/set-last-modified-time p then)
        (is (= {:n 1} (io/update-edn! p identity)))
        (is (= then (fs/last-modified-time p)) "an equal value is not written")
        (io/update-edn! p #(update % :n inc))
        (is (not= then (fs/last-modified-time p)) "a changed one is"))
      (finally (fs/delete-tree tmp)))))

(deftest update-edn!-throwing-f-writes-nothing
  ;; A refusal expressed by throwing INSIDE the update must leave the file as it
  ;; was, not rewrite it with what it already held.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p (str (fs/path tmp "m.edn"))]
        (io/write-edn! p {:n 1})
        (is (thrown? Exception (io/update-edn! p (fn [_] (throw (ex-info "no" {}))))))
        (is (= {:n 1} (io/read-edn p))))
      (finally (fs/delete-tree tmp)))))

(deftest update-edn!-concurrent-updaters-lose-nothing
  ;; The lost update, which is what this exists to prevent: 40 writers each
  ;; adding one distinct key to the same map. Read-then-write drops most of
  ;; them and leaves a perfectly well-formed file behind; every one must
  ;; survive here.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [p     (str (fs/path tmp "reg.edn"))
            tasks (mapv (fn [i]
                          (future (io/update-edn! p #(assoc (or % {}) i true))))
                        (range 40))]
        (run! deref tasks)
        (is (= (set (range 40)) (set (keys (io/read-edn p))))))
      (finally (fs/delete-tree tmp)))))

(deftest lock-path-for-is-a-hidden-sibling
  ;; Same file, same lock name, from any process — and out of the way of anything
  ;; listing the directory.
  (is (= "/a/b/.links.edn.lock" (io/lock-path-for "/a/b/links.edn")))
  (is (= (io/lock-path-for "/a/b/links.edn") (io/lock-path-for "/a/b/links.edn"))))

(deftest a-full-cache-keeps-what-was-read-last
  (let [!c (atom {})]
    (doseq [k (range 7)] (io/cache-store !c 3 k (* 10 k)))
    (testing "two turnovers: the oldest half is gone, the last two halves are kept"
      (is (= [nil nil nil 30 40 50 60] (mapv #(io/cache-lookup !c %) (range 7)))))
    (testing "a hit on the older half survives the next turnover; what was not hit does not"
      (let [!c (atom {})]
        (doseq [k (range 7)] (io/cache-store !c 3 k (* 10 k)))
        (io/cache-lookup !c 3)
        (doseq [k [100 101]] (io/cache-store !c 3 k k))
        (is (= 30 (io/cache-lookup !c 3)))
        (is (nil? (io/cache-lookup !c 4)))))
    (testing "bounded at twice the cap"
      (doseq [k (range 1000)] (io/cache-store !c 3 k k))
      (is (<= (+ (count (:young @!c)) (count (:old @!c))) 6)))))

(deftest a-file-that-cannot-be-looked-at-is-never-read-as-absent
  ;; fs/exists? answers false behind an ancestor that denies search: the projects registry read
  ;; that way would be no projects, and every reader of it would say nothing of it.
  (let [tmp (fs/create-temp-dir)
        d (str (fs/path tmp "d"))]
    (try
      (fs/create-dirs d)
      (io/write-edn! (str d "/p.edn") {:x 1})
      (spit (str d "/p.json") "{}")
      (spit (str d "/p.txt") "t")
      (is (nil? (io/read-edn (str d "/none.edn"))) "a file known absent reads as nil")
      (fs/set-posix-file-permissions d "rw-------")
      (try
        (is (thrown? java.io.IOException (io/read-edn (str d "/p.edn"))))
        (is (thrown? java.io.IOException (io/read-json (str d "/p.json"))))
        (is (thrown? java.io.IOException (io/read-text (str d "/p.txt"))))
        (finally (fs/set-posix-file-permissions d "rwx------")))
      (finally (fs/delete-tree tmp)))))
