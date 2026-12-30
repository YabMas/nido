(ns nido.runtime-undo-aside-test
  "dev/runtime/undo-aside.py, run for real on a jj repository made in the temp dir: what it takes out of
   the undo history, what it leaves, and that it can be put back."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(def ^:private script (str (fs/absolutize "dev/runtime/undo-aside.py")))

(defn- run
  "`script-text` by sh in `dir`: its exit and all it printed."
  [dir script-text]
  (let [{:keys [exit out]} @(p/process ["sh" "-ec" script-text]
                                       {:dir dir :out :string :err :out
                                        :extra-env {"JJ_CONFIG" (str (fs/path dir "jj.toml"))}})]
    {:exit exit :out (str/trim out)}))

(defn- sh [dir script-text]
  (let [{:keys [exit out]} (run dir script-text)]
    (when-not (zero? exit) (throw (ex-info (str "exit " exit ": " out) {:script script-text})))
    out))

(deftest old-views-go-aside-and-come-back
  (let [d    (str (fs/canonicalize (fs/create-temp-dir {:prefix "undo-aside-"})))
        store (fs/path d "r/.jj/repo/op_store")
        held #(set (map (comp str fs/file-name) (fs/list-dir (fs/path store %))))
        aside (fn [args] (run d (str "python3 " script " r $PWD/aside 2 " args)))]
    (try
      (spit (str (fs/path d "jj.toml")) "[user]\nname = \"t\"\nemail = \"t@t\"\n")
      (sh d "jj --quiet git init r; cd r; mkdir .worktrees
             jj --quiet workspace add --name inside .worktrees/inside
             jj --quiet workspace add --name outside ../outside
             jj --quiet workspace add --name removed ../removed; rm -r ../removed
             for i in 1 2 3 4 5 6; do echo $i > f; jj --quiet commit -m c$i; done
             jj --quiet git init ../other; mv ../other .worktrees/other")
      (let [old (sh d "jj -R r op log --no-graph --limit 1 -T 'id'")
            _   (sh d "find r/.jj/repo/op_store -type f -exec touch -t 202001010000 {} +
                       cd r; for i in 7 8 9; do echo $i > f; jj --quiet commit -m c$i; done")
            at-old #(run d (str "jj --ignore-working-copy -R r --at-op " old " log --no-graph -r 'all()' -T 'description'"))
            facts  #(sh d "for w in r r/.worktrees/inside outside; do (cd $w; jj st; jj log --no-graph -r 'all()' -T 'commit_id ++ \"\\n\"'); done")
            [ops views before] [(held "operations") (held "views") (facts)]]
        (is (zero? (:exit (at-old))) "the old operation reads before")
        (testing "a workspace on disk it did not read is refused by name, nothing moved"
          (let [r (aside "--go")]
            (is (not (zero? (:exit r))))
            (is (str/includes? (:out r) (str "outside: " d "/outside")) (:out r))
            (is (= views (held "views")))))
        (testing "a directory that is no workspace of the repository is refused"
          (is (str/includes? (:out (aside "outside r/.worktrees/other --go")) "is no workspace of"))
          (is (= views (held "views"))))
        (testing "without --go it counts and says which workspace is gone"
          (let [r (aside "outside")]
            (is (zero? (:exit r)) (:out r))
            (is (re-find #"workspaces 3 · views kept \d+ · to set aside [1-9]" (:out r)) (:out r))
            (is (str/includes? (:out r) "no longer there: removed") (:out r))
            (is (= views (held "views")))))
        (testing "with it, every operation stays and every workspace reads as before; the old operation does not"
          (let [r (aside "outside --go")]
            (is (zero? (:exit r)) (:out r))
            (is (= ops (held "operations")))
            (is (< (count (held "views")) (count views)))
            (is (= views (into (held "views") (map (comp str fs/file-name) (fs/list-dir (fs/path d "aside"))))) "no file is lost")
            (is (= before (facts)))
            (is (not (zero? (:exit (at-old)))))
            (is (str/includes? (:out (run d "cp -R r again; jj --ignore-working-copy -R again debug reindex")) "not found")
                "and an index is not made again without them, as cutover.md says")))
        (testing "nothing is put back from a directory that holds anything but views"
          (let [some-view (str (first (fs/list-dir (fs/path d "aside"))))
                left (held "views")]
            (doseq [[what make] {"a file of another name" "echo x > aside/notes"
                                 "a directory named as a view" (str "mkdir aside/" (str/join (repeat 128 "a")))
                                 "a link named as a view" (str "ln -s " some-view " aside/" (str/join (repeat 128 "b")))}]
              (sh d make)
              (doseq [args ["--back" "2 outside --go"]
                      :let [r (run d (str "python3 " script " r $PWD/aside " args))]]
                (is (= 1 (:exit r)) (str what " " args ": " (:out r)))
                (is (str/includes? (:out r) "holds what is no view") (:out r))
                (is (= left (held "views")) what))
              (sh d "rm -rf aside/notes aside/aaa* aside/bbb*"))
            (sh d (str "echo cut > aside/" (fs/file-name some-view) ".part"))))
        (testing "put back, the old operation reads again"
          (is (zero? (:exit (run d (str "python3 " script " r $PWD/aside --back")))))
          (is (every? (held "views") views))
          (is (= [".part"] (map (fn [f] (subs (str (fs/file-name f)) 128)) (fs/list-dir (fs/path d "aside"))))
              "all but what an earlier move left half written")
          (is (every? (fn [f] (= 128 (count f))) (held "views")))
          (is (zero? (:exit (run d "jj --ignore-working-copy -R r debug reindex"))))
          (is (= {:exit 0 :out "c6c5c4c3c2c1"} (update (at-old) :out #(str/join (re-seq #"c\d" %))))))
        (testing "a workspace whose directory jj does not know is refused, unless said to be gone"
          (sh d "rm r/.jj/repo/workspace_store/index; rm -r outside")
          (let [r (aside "")]
            (is (not (zero? (:exit r))))
            (is (str/includes? (:out r) "outside: jj does not know its directory") (:out r))
            (is (zero? (:exit (aside "gone=outside gone=removed"))) (:out (aside "gone=outside gone=removed"))))))
      (finally (fs/delete-tree d)))))

(deftest an-aside-directory-that-cannot-be-one-is-refused
  (let [d (str (fs/canonicalize (fs/create-temp-dir {:prefix "undo-aside-"})))
        tree #(sh d "find . -name working_copy -prune -o -type f -print | sort")]
    (try
      (spit (str (fs/path d "jj.toml")) "[user]\nname = \"t\"\nemail = \"t@t\"\n")
      (sh d "mkdir -p home/below; jj --quiet git init home/r; find home/r/.jj/repo/op_store -type f -exec touch -t 202001010000 {} +")
      (let [before (tree)]
        (doseq [[aside why] {"''" "an unset name" "aside" "a path of no fixed place" "/" "above everything"
                             "$PWD/home/r" "the repository" "$PWD/home/r/aside" "inside it" "$PWD/home" "the home directory"
                             "$PWD/home/below/.." "the home directory, by another way" "$PWD" "above it"}
                flag ["" "--go" "--back"]
                :let [r (run d (str "HOME=$PWD/home python3 " script " home/r " aside " " (when-not (= "--back" flag) "2 ") flag))]]
          (is (= 1 (:exit r)) (str why " " flag ": " (:out r)))
          (is (str/includes? (:out r) "cannot be the aside directory") (str why " " flag ": " (:out r))))
        (is (= before (tree)))
        (is (zero? (:exit (run d (str "HOME=$PWD/home python3 " script " home/r $PWD/home/below 2 --go"))))))
      (finally (fs/delete-tree d)))))
