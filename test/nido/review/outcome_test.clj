(ns nido.review.outcome-test
  "Which review's outcome stands for a change once main has moved under it, on real jj repositories:
   a conflict-free move keeps the review, any edit to the change loses it, and asking leaves nothing
   in the repository."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.record.fabric :as rf]
            [nido.review.implementation :as impl]
            [nido.session.change :as change]
            [nido.test.repos :as repos]))

(defn- jj [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} "jj" args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) ": " err) {})))
    (str/trim out)))

(defn- rev [dir r] (jj dir "log" "--no-graph" "-r" r "-T" "commit_id"))

(defn- at ^java.io.File [wt path] (fs/file wt path))

(def ^:private lines-of-main (mapv #(str "line " %) (range 1 21)))

(defn- text [lines] (str (str/join "\n" lines) "\n"))

(defn- bytes-of [& xs] (byte-array (map unchecked-byte xs)))

(defn- build!
  "In `root`: `wt`, a jj repository whose main holds one commit, and a reviewed-to-be change of two
   commits over it — one layer committed, and edits nobody has committed."
  [root]
  (let [wt (str (fs/path root "wt"))]
    (jj root "git" "init" wt)
    (spit (at wt "code.clj") (text lines-of-main))
    (spit (at wt "gone.txt") "to go\n")
    (spit (at wt "run.sh") "echo hi\n")
    (fs/create-sym-link (at wt "link") "code.clj")
    (fs/write-bytes (at wt "blob.bin") (bytes-of 0 1 2 255 0))
    (jj wt "commit" "-m" "base")
    (jj wt "bookmark" "create" "main" "-r" "@-")
    (spit (at wt "code.clj") (text (assoc lines-of-main 14 "the change")))
    (jj wt "commit" "-m" "layer one")
    (spit (at wt "gone.txt") "")
    (spit (at wt "run.sh") "echo changed\n")
    (fs/delete (at wt "link"))
    (fs/create-sym-link (at wt "link") "run.sh")
    (fs/write-bytes (at wt "blob.bin") (bytes-of 0 1 2 254 0))
    (jj wt "status")))

(def ^:private ^:dynamic *root* nil)

(defn- worktree [] (str (fs/path *root* "wt")))

(defn- in-a-copy
  "Call `t` over a fresh copy of the starting repository, with a fabric and a rebase record of its
   own."
  [t]
  (let [root (repos/copy! ::repo build!)]
    (try (binding [*root* root]
           (with-redefs [rf/project-fabric-dir     (constantly (str (fs/path root "fabric")))
                         change/worktree           (constantly (worktree))
                         change/rebase-record-path (fn [& _] (fs/path root "rebases" "r.edn"))]
             (t)))
         (finally (fs/delete-tree root)))))

(use-fixtures :each in-a-copy)

(defn- review!
  "Review the change in `wt` as run `run`, nothing at stake and the lens answering `lens`."
  [wt run & [lens]]
  (with-redefs [impl/read-change! (fn [_] {:tip {:status :read :nodes [] :digests {} :flags {}}
                                           :change (impl/change wt)
                                           :agenda {:claims [] :unaccounted []}})
                rf/read-project-records (constantly [])
                rf/write-project-records! (fn [_ _ rs] rs)]
    (impl/review! {:project "p" :worktree wt :run run :lens (or lens (fn [& _] []))})))

(defn- stands [wt] (impl/outcome-of "p" wt (impl/change wt)))

(defn- main-gains!
  "A commit on main that `(f dir)` writes, made away from `wt`'s working copy. Answers it."
  [wt f]
  (let [nm (str "other-" (random-uuid)) other (str (fs/path *root* nm))]
    (jj wt "workspace" "add" "--name" nm "-r" "main" other)
    (f other)
    (jj other "describe" "-m" "main moves")
    (jj other "bookmark" "set" "main" "-r" "@")
    (let [c (rev other "@")]
      (jj wt "workspace" "forget" nm)
      c)))

(defn- rewrite [path f] (fn [dir] (spit (at dir path) (text (f lines-of-main)))))

(defn- rebase!
  "nido's rebase verb, bringing `wt`'s change onto `onto`; checked to have moved it there."
  [wt onto]
  (let [r (change/rebase-onto! "p" "s" onto)]
    (is (nil? (:failed r)))
    (is (= onto (:base (impl/change wt))) "the change sits on the newer main")
    r))

(deftest a-review-keeps-its-outcome-with-the-commits-it-read
  (let [wt (worktree)
        r  (review! wt "r1")
        o  (stands wt)]
    (is (= :clean (:status r)) (pr-str r))
    (is (= [(rev wt "main") (rev wt "@")] [(:base o) (:tip o)]))
    (is (= :answered (:lens o)))
    (is (= ["blob.bin" "code.clj" "gone.txt" "link" "run.sh"] (:files o)))
    (testing "committing what was reviewed changes nothing it does"
      (jj wt "commit" "-m" "layer two")
      (is (= "r1" (:run (stands wt)))))))

(deftest a-change-names-both-ends-of-a-rename-and-a-path-exactly
  (let [wt (worktree)]
    (fs/move (at wt "run.sh") (at wt " moved "))
    (is (= [" moved " "blob.bin" "code.clj" "gone.txt" "link" "run.sh"] (:files (impl/change wt))))))

(deftest a-lens-searches-the-tree-its-outcome-names-whatever-the-worktree-does-meanwhile
  (let [wt     (worktree)
        base   (rev wt "main")
        before (jj wt "log" "--no-graph" "-r" "all()" "-T" "commit_id ++ \"\\n\"")
        saw    (atom nil)]
    (testing "an edit made and undone while the lens looks is never what it searched"
      (review! wt "r1" (fn [ctx _ _]
                         (let [dir (:worktree ctx)]
                           (spit (at wt "run.sh") "edited meanwhile\n")
                           (jj wt "status")
                           (reset! saw {:dir dir :run (slurp (at dir "run.sh")) :code (slurp (at dir "code.clj"))
                                        :diff (jj dir "diff" "--name-only" "--from" base)})
                           (spit (at wt "run.sh") "echo changed\n")
                           [])))
      (is (not= wt (:dir @saw)))
      (is (= "echo changed\n" (:run @saw)))
      (is (str/includes? (:code @saw) "the change"))
      (is (= ["blob.bin" "code.clj" "gone.txt" "link" "run.sh"] (str/split-lines (:diff @saw)))
          "and the lens's copy reads as the whole change over its base")
      (is (= :answered (:lens (stands wt)))))
    (testing "the copy is gone once it answered"
      (is (not (fs/exists? (:dir @saw))))
      (is (= 1 (count (str/split-lines (jj wt "workspace" "list")))))
      (is (= (count (str/split-lines before))
             (count (str/split-lines (jj wt "log" "--no-graph" "-r" "all()" "-T" "commit_id ++ \"\\n\""))))))
    (testing "an edit that stays is another change, which the lens never answered for"
      (review! wt "r2" (fn [& _] (spit (at wt "run.sh") "edited meanwhile\n") []))
      (is (nil? (stands wt))))))

(deftest a-conflict-free-rebase-keeps-the-review
  (let [wt (worktree)]
    (review! wt "r1")
    (testing "main edits the very file the change touches, near it and far from it"
      (let [onto (main-gains! wt (rewrite "code.clj" #(into ["new first line"] (assoc % 11 "two lines away"))))]
        (is (= {:conflicts []} (rebase! wt onto)))
        (is (str/includes? (slurp (at wt "code.clj")) "new first line"))
        (is (= "r1" (:run (stands wt))))))
    (testing "and an edit on top of the moved change loses it"
      (spit (at wt "code.clj") (str (slurp (at wt "code.clj")) "more\n"))
      (is (nil? (stands wt))))))

(deftest a-path-the-change-put-back-itself-still-replays
  ;; one layer writes a file and the next restores it: the change's ends agree on it, and main's
  ;; taking the first layer's text has the replay — and the rebase — put main's edit back too
  (let [wt (worktree)]
    (jj wt "commit" "-m" "layer two")
    (spit (at wt "extra.txt") "x\n") (jj wt "commit" "-m" "adds it")
    (fs/delete (at wt "extra.txt")) (jj wt "commit" "-m" "takes it out")
    (review! wt "r1")
    (is (not-any? #{"extra.txt"} (:files (impl/change wt))))
    (is (= {:conflicts []} (rebase! wt (main-gains! wt #(spit (at % "extra.txt") "x\n")))))
    (is (some #{"extra.txt"} (:files (impl/change wt))))
    (is (= "r1" (:run (stands wt))))))

(deftest an-edited-change-loses-its-review
  (doseq [[what edit]
          {"content"        #(spit (at % "run.sh") "echo other\n")
           "whitespace"     #(spit (at % "run.sh") "echo  changed\n")
           "trailing space" #(spit (at % "run.sh") "echo changed\n\n")
           "position"       (rewrite "code.clj" #(assoc % 4 "the change"))
           "deletion where it was emptied" #(fs/delete (at % "gone.txt"))
           "mode"           #(fs/set-posix-file-permissions (at % "run.sh") "rwxr-xr-x")
           "link target"    #(do (fs/delete (at % "link")) (fs/create-sym-link (at % "link") "blob.bin"))
           "a file in place of the link" #(do (fs/delete (at % "link")) (spit (at % "link") "run.sh"))
           "binary content" #(fs/write-bytes (at % "blob.bin") (bytes-of 0 1 3 254 0))
           "a new file"     #(spit (at % "new.txt") "")}
          moved? [false true]]
    (testing (str what (when moved? ", after main moved"))
      (in-a-copy
       (fn []
         (let [wt (worktree)]
           (review! wt "r1")
           (when moved? (rebase! wt (main-gains! wt #(spit (at % "other.txt") "elsewhere\n"))))
           (is (= "r1" (:run (stands wt))))
           (edit wt)
           (is (nil? (stands wt)))))))))

(deftest the-same-lines-between-alike-neighbours-are-still-another-place
  (let [wt    (worktree)
        alike (vec (repeat 20 "same"))]
    (jj wt "new" "main")
    (spit (at wt "code.clj") (text alike))
    (jj wt "commit" "-m" "alike") (jj wt "bookmark" "set" "main" "-r" "@-")
    (spit (at wt "code.clj") (text (assoc alike 5 "the change")))
    (review! wt "r1")
    (is (= "r1" (:run (stands wt))))
    (spit (at wt "code.clj") (text (assoc alike 12 "the change")))
    (is (nil? (stands wt)))))

(deftest a-change-that-reverts-mains-edit-loses-its-review
  ;; put back to the very bytes reviewed, the files undo what main did
  (let [wt (worktree)
        reviewed (slurp (at wt "code.clj"))]
    (review! wt "r1")
    (rebase! wt (main-gains! wt (rewrite "code.clj" #(assoc % 1 "main's edit"))))
    (is (= "r1" (:run (stands wt))))
    (spit (at wt "code.clj") reviewed)
    (is (nil? (stands wt)))))

(deftest a-resolved-conflict-stands-only-where-it-is-shown-the-same-edit
  (let [wt (worktree)
        reviewed (slurp (at wt "code.clj"))]
    (review! wt "r1")
    (is (= {:conflicts ["code.clj"]}
           (rebase! wt (main-gains! wt (rewrite "code.clj" #(assoc % 14 "main's line"))))))
    (is (nil? (stands wt)) "unresolved")
    (spit (at wt "code.clj") reviewed)
    (is (nil? (stands wt)) "resolved by somebody: no replay shows it is the same edit")
    (jj wt "squash") ; into the layer that conflicted
    (is (nil? (stands wt)))
    (testing "resolved to the very tree the reviewed commits replay to: main took its line back, so
              the resolution conflicts with it and the reviewed edit does not"
      (is (= {:conflicts ["code.clj"]} (rebase! wt (main-gains! wt (rewrite "code.clj" identity)))))
      (is (nil? (stands wt)) "unresolved")
      (spit (at wt "code.clj") reviewed)
      (is (= "r1" (:run (stands wt)))))))

(deftest the-newest-review-that-stands-answers
  (let [wt (worktree)]
    (review! wt "r1") (Thread/sleep 5)
    (review! wt "r2") (Thread/sleep 5)
    (is (= "r2" (:run (stands wt))))
    (spit (at wt "run.sh") "echo other\n")
    (review! wt "r3")
    (is (= "r3" (:run (stands wt))))
    (spit (at wt "run.sh") "echo changed\n")
    (is (= "r2" (:run (stands wt))) "a newer review of another state of it is not skipped to, nor in the way")))

(defn- outcome! [run o]
  (let [p (fs/path *root* "fabric" "review" run "outcome.edn")]
    (fs/create-dirs (fs/parent p))
    (spit (str p) (if (string? o) o (pr-str o)))
    (str p)))

(deftest an-outcome-that-may-be-newer-is-never-skipped
  (let [wt     (worktree)
        absent (apply str (repeat 40 "e"))
        _      (review! wt "r1")
        mine   (stands wt)
        later  (+ 60000 (System/currentTimeMillis))
        own    (#'impl/content-key wt (impl/change wt))
        drop!  #(fs/delete-tree (fs/path *root* "fabric" "review" %))]
    (doseq [[what o blocks?]
            [["torn" "{:base \"b\" :gaps [{:statement" true]
             ["recorded under the change's own digest, naming no commits" {:key own :lens :answered :gaps [] :at later} true]
             ["recorded under another change's digest, naming no commits" {:key "k" :lens :answered :gaps [] :at later} false]
             ["naming neither commits nor a digest" {:lens :answered :gaps [] :at later} true]
             ["of commits jj no longer holds" (assoc mine :run "r2" :tip absent :at later) true]
             ["of such commits, touching more than the change" (-> mine (assoc :tip absent :at later) (update :files conj "z")) true]
             ["of such commits, leaving a path of the change alone" (assoc mine :tip absent :at later :files ["run.sh"]) false]
             ["of such commits, but older" (assoc mine :tip absent :at 1) false]
             ["naming no commits, but older" {:key "k" :lens :answered :at 1} false]]]
      (testing what
        (let [path (outcome! "r2" o)]
          ;; a torn file's age is its file's
          (when (string? o) (fs/set-last-modified-time path (java.nio.file.attribute.FileTime/fromMillis later)))
          (if blocks?
            (is (= {:status :unreadable :unreadable [path] :lens nil :gaps [] :raised []} (stands wt)))
            (is (= mine (stands wt))))
          (drop! "r2"))))
    (testing "with none that stands, an older one still blocks"
      (drop! "r1")
      (outcome! "r0" {:key own :lens :answered :gaps [] :at 1})
      (is (= :unreadable (:status (stands wt))))
      (testing "until the change is reviewed"
        (review! wt "r3")
        (is (= "r3" (:run (stands wt))))))))

(deftest a-jj-that-fails-over-commits-it-holds-answers-nothing
  (let [wt     (worktree)
        _      (review! wt "r1")
        mine   (stands wt)
        path   (str (fs/path *root* "fabric" "review" "r1" "outcome.edn"))
        jj!    nido.platform.jj/jj!
        ;; every jj call `failing?` holds for exits non-zero, as one does whose store is locked
        asked  (fn [failing?]
                 (let [chg (impl/change wt)]
                   (with-redefs [nido.platform.jj/jj! (fn [dir & args]
                                                        (if (failing? args)
                                                          {:exit 255 :out "" :err "Internal error: the store is locked"}
                                                          (apply jj! dir args)))]
                     (impl/outcome-of "p" wt chg))))
        replay? #(= "duplicate" (first %))]
    (doseq [[what failing?] {"the replay failed"                      replay?
                             "nothing jj was asked had an answer" (constantly true)}]
      (testing what
        (let [o (asked failing?)]
          (is (= {:status :unreadable :unreadable [path] :lens nil} (select-keys o [:status :unreadable :lens])))
          (is (str/includes? (str (:unanswered o)) "the store is locked"))
          (is (str/includes? (impl/unsearched o) "could not be told"))
          (is (not (str/includes? (impl/unsearched o) "review the change again"))))))
    (is (= mine (stands wt)) "asked again, it answers")
    (testing "beside an outcome no asking again makes readable, the change is reviewed again"
      (let [torn (outcome! "r2" {:lens :answered :gaps [] :at (:at mine)})
            o    (asked replay?)]
        (is (= [path torn] (:unreadable o)))
        (is (nil? (:unanswered o)))))
    (testing "commits jj no longer holds stay gone, whatever else jj fails at"
      (fs/delete-tree (fs/path *root* "fabric" "review" "r2"))
      (outcome! "r1" (assoc mine :tip (apply str (repeat 40 "e"))))
      (let [o (asked replay?)]
        (is (= :unreadable (:status o)))
        (is (nil? (:unanswered o)))
        (is (str/includes? (impl/unsearched o) "review the change again"))))))

(deftest nobody-sees-the-replay
  (let [wt    (worktree)
        other (str (fs/path *root* "beside"))
        _     (review! wt "r1")
        _     (rebase! wt (main-gains! wt #(spit (at % "other.txt") "elsewhere\n")))
        _     (jj wt "workspace" "add" "--name" "beside" "-r" "main" other)
        chg   (impl/change wt)
        seen  (fn []
                (let [q (fn [& args] (apply jj wt "--ignore-working-copy" args))]
                  {:ops       (q "op" "log" "--no-graph" "-T" "id ++ \"\\n\"")
                   :heads     (set (map (comp str fs/file-name) (fs/list-dir (fs/path wt ".jj" "repo" "op_heads" "heads"))))
                   :commits   (q "log" "--no-graph" "-r" "all()" "-T" "commit_id ++ \"\\n\"")
                   :bookmarks (q "bookmark" "list" "--all-remotes")
                   :copies    (q "workspace" "list")
                   :files     (into {} (for [d [wt other], f (fs/glob d "*") :when (fs/regular-file? f)]
                                         [(str f) (slurp (str f))]))}))
        ;; an edit nobody has snapshotted, in each workspace: asking must not take either in
        _     (spit (at wt "late.txt") "late\n")
        _     (spit (at other "late.txt") "late\n")
        was   (seen)]
    (is (= "r1" (:run (impl/outcome-of "p" wt chg))))
    (is (= was (seen)))))
