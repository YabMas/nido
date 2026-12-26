(ns nido.runtime-code-out-test
  "dev/runtime/code-out.sh, run for real on repositories made in the temp dir: what the cutover's way
   back takes off a clutch's code volume, fetched into the host's own clones."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(def ^:private script (str (fs/absolutize "dev/runtime/code-out.sh")))

(defn- sh
  "Run `script-text` by sh in `dir`, answering its output; a failure throws with it."
  [dir script-text]
  (let [{:keys [exit out err]} @(p/process ["sh" "-ec" script-text]
                                           {:dir dir :out :string :err :string
                                            :extra-env {"JJ_CONFIG" (str (fs/path dir "jj.toml"))
                                                        "GIT_CONFIG_GLOBAL" (str (fs/path dir "gitconfig"))}})]
    (when-not (zero? exit) (throw (ex-info (str "exit " exit ": " out err) {:script script-text})))
    (str/trim out)))

(deftest what-a-code-volume-alone-holds-reaches-the-host-s-clones
  (let [d (str (fs/create-temp-dir {:prefix "code-out-"}))]
    (try
      (spit (str (fs/path d "jj.toml")) "[user]\nname = \"t\"\nemail = \"t@t\"\n")
      (spit (str (fs/path d "gitconfig")) "[user]\nname = t\nemail = t@t\n[init]\ndefaultBranch = main\n[protocol \"file\"]\nallow = always\n")
      (sh d "for r in app lib quiet; do
               git init -q $r.seed; echo base > $r.seed/f; echo '*.log' > $r.seed/.gitignore
               git -C $r.seed add -A; git -C $r.seed commit -qm base; git clone -q --bare $r.seed $r.origin.git
             done
             mkdir code host
             # a colocated jj repository with a session's workspace beside it, one committed change
             # and one edit no jj command has seen
             git clone -q $PWD/app.origin.git code/app; git clone -q $PWD/app.origin.git host/app
             (cd code/app && jj git init --colocate --quiet && jj bookmark track main@origin --quiet)
             mkdir -p code/app-worktrees/feat
             jj --quiet -R code/app workspace add --name s1 -r main code/app-worktrees/feat/s1
             (cd code/app-worktrees/feat/s1 && echo one > committed && jj --quiet commit -m 'a session change'
              echo two > edited && echo three > ignored.log && head -c 2000000 /dev/zero > big)
             # a plain-git repository, a worktree of it on a branch, an edit and an untracked file there
             git clone -q $PWD/lib.origin.git code/lib; git clone -q $PWD/lib.origin.git host/lib
             git -C code/lib worktree add -q $PWD/code/lib-worktrees/w1 -b topic
             (cd code/lib-worktrees/w1 && echo c > c && git add c && git commit -qm 'on topic' && echo changed > f && echo new > untracked)
             git clone -q $PWD/quiet.origin.git code/quiet")
      (let [refs #(sh d "git -C code/app for-each-ref refs/heads refs/remotes; git -C code/lib for-each-ref; git -C code/lib-worktrees/w1 status --porcelain")
            before (refs)
            out (sh d (str "sh " script " $PWD/out $PWD/code"))]
        (testing "one bundle for each repository holding what no remote's main does, none for one that holds nothing"
          (is (= ["app.bundle" "lib.bundle"] (sort (map (comp str fs/file-name) (fs/glob (fs/path d "out") "*.bundle")))) out)
          (is (str/includes? out "quiet · nothing its remotes' main does not hold") out)
          (is (str/includes? out "on topic") out))
        (is (= before (refs)) "no branch of the volume is made or moved, and the worktree's edits stay edits")
        (testing "fetched into the host's clone as the way back says, everything is there"
          (sh d "for b in out/*.bundle; do p=$(basename $b .bundle); git -C host/$p fetch -q origin
                   git -C host/$p fetch -q $PWD/$b '+refs/heads/*:refs/heads/from-runtime/*'; done")
          (let [tip (fn [p file] (sh d (str "for r in $(git -C host/" p " for-each-ref --format='%(refname)' refs/heads/from-runtime); do"
                                            " git -C host/" p " cat-file -e $r:" file " 2>/dev/null && git -C host/" p " show $r:" file " | head -c 20 && break; done; true")))]
            (is (= "one" (tip "app" "committed")) "an unpushed commit")
            (is (= "two" (tip "app" "edited")) "an edit no jj command had seen")
            (is (= "2000000" (sh d "git -C host/app cat-file -s $(git -C host/app for-each-ref --format='%(refname)' refs/heads/from-runtime | grep work- | while read r; do git -C host/app cat-file -e $r:big 2>/dev/null && echo $r:big; done | head -1)"))
                "a new file past jj's own size limit")
            (is (= "" (tip "app" "ignored.log")) "an ignored file is in neither, as the script says")
            (is (= "new" (tip "lib" "untracked")) "a git worktree's untracked file")
            (is (= "on topic" (sh d "git -C host/lib log -1 --format=%s refs/heads/from-runtime/topic")) "a branch under its own name"))))
      (testing "a workspace another one's rewrite left stale is brought up to date, its edits kept"
        (sh d "(cd code/app-worktrees/feat/s1 && echo late > late)
               jj --quiet -R code/app --ignore-working-copy describe -m 'rewritten elsewhere' $(jj -R code/app-worktrees/feat/s1 --ignore-working-copy log --no-graph -r @ -T change_id)
               rm -rf out")
        (let [out (sh d (str "sh " script " $PWD/out $PWD/code"))]
          (is (not (str/includes? out "NOT TAKEN")) out)
          (is (= "late" (sh d "git -C host/app fetch -q $PWD/out/app.bundle '+refs/heads/*:refs/heads/again/*'
                               for r in $(git -C host/app for-each-ref --format='%(refname)' refs/heads/again); do git -C host/app show $r:late 2>/dev/null && break; done; true"))
              out)))
      (testing "a checkout that cannot be read is named and exits 1, the rest still written"
        (sh d "rm -rf out; mkdir -p code/broken; echo 'gitdir: /nowhere' > code/broken/.git")
        (let [{:keys [exit out]} @(p/process ["sh" script (str d "/out") (str d "/code")] {:out :string :err :string})]
          (is (= 1 exit))
          (is (re-find #"NOT TAKEN · .*/code/broken" out))
          (is (fs/exists? (fs/path d "out" "lib.bundle")))))
      (finally (fs/delete-tree d)))))

(deftest a-branch-its-remote-has-deleted-is-taken
  (let [d (str (fs/create-temp-dir {:prefix "code-out-"}))]
    (try
      (spit (str (fs/path d "jj.toml")) "[user]\nname = \"t\"\nemail = \"t@t\"\n")
      (spit (str (fs/path d "gitconfig")) "[user]\nname = t\nemail = t@t\n[init]\ndefaultBranch = main\n[protocol \"file\"]\nallow = always\n")
      ;; each branch is pushed and then deleted at origin, which nothing here has fetched since
      (sh d "for r in gone more kept viajj; do
               git init -q $r.seed; echo base > $r.seed/f; git -C $r.seed add -A; git -C $r.seed commit -qm base
               git clone -q --bare $r.seed $r.origin.git; mkdir -p code host
               git clone -q $PWD/$r.origin.git code/$r; git clone -q $PWD/$r.origin.git host/$r
             done
             push() { (cd code/$1 && git checkout -q -b topic && echo one > one && git add one && git commit -qm one && git push -q origin topic); }
             push gone; git -C gone.origin.git branch -qD topic
             push more; git -C more.origin.git branch -qD topic
             (cd code/more && echo two > two && git add two && git commit -qm two)
             # nothing local but a stash and a branch only refs/remotes names
             push kept; (cd code/kept && git checkout -q main && git branch -qD topic && echo stashed > f && git stash -q)
             git -C kept.origin.git branch -qD topic
             (cd code/viajj && jj git init --colocate --quiet && jj bookmark track main@origin --quiet
              jj --quiet new main && echo one > one && jj --quiet commit -m one && jj --quiet bookmark create topic -r @-
              jj --quiet git push --remote origin -b topic --config 'remotes.origin.auto-track-bookmarks=\"*\"')
             git -C viajj.origin.git branch -qD topic")
      (let [out (sh d (str "sh " script " $PWD/out $PWD/code"))]
        (is (= ["gone.bundle" "kept.bundle" "more.bundle" "viajj.bundle"]
               (sort (map (comp str fs/file-name) (fs/glob (fs/path d "out") "*.bundle"))))
            out)
        (sh d "for b in out/*.bundle; do p=$(basename $b .bundle); git -C host/$p fetch -q origin
                 git -C host/$p fetch -q $PWD/$b '+refs/heads/*:refs/heads/from-runtime/*'; done")
        (let [show (fn [p ref file] (sh d (str "git -C host/" p " show refs/heads/from-runtime/" ref ":" file)))]
          (is (= "one" (show "gone" "topic" "one")) "a branch deleted at origin, unmerged")
          (is (= "one" (show "more" "topic" "one")) "the bundle needs no commit of a branch origin no longer has")
          (is (= "two" (show "more" "topic" "two")))
          (is (= "one" (show "viajj" "topic" "one")) "the same in a jj repository")
          (is (= "one" (show "kept" "remote/origin/topic" "one")) "a branch only the volume's last fetch names")
          (is (= "stashed" (show "kept" "stash-0" "f")) "a stash")
          (is (= "stashed" (sh d "cd host/kept && git stash apply -q from-runtime/stash-0 && cat f")) "which applies as one")))
      (finally (fs/delete-tree d)))))

(defn- with-dir [f]
  (let [d (str (fs/create-temp-dir {:prefix "code-out-"}))]
    (try
      (spit (str (fs/path d "jj.toml")) "[user]\nname = \"t\"\nemail = \"t@t\"\n")
      (spit (str (fs/path d "gitconfig")) "[user]\nname = t\nemail = t@t\n[init]\ndefaultBranch = main\n[protocol \"file\"]\nallow = always\n")
      (f d)
      (finally (fs/delete-tree d)))))

(defn- code-out
  "The script run for `out` over `root`, both under `d`: {:exit :out}, its two streams together."
  [d out root]
  (select-keys @(p/process ["sh" "-c" (str "exec sh " script " \"$0\" \"$1\" 2>&1") (str d "/" out) (str d "/" root)]
                           {:dir d :out :string :extra-env {"JJ_CONFIG" (str d "/jj.toml") "GIT_CONFIG_GLOBAL" (str d "/gitconfig")}})
               [:exit :out]))

(deftest a-repository-with-no-commit-yet-is-taken-with-its-files
  (with-dir
    (fn [d]
      (sh d "mkdir -p code; git init -q code/new; (cd code/new && echo staged > a && git add a && echo loose > b && echo '*.log' > .gitignore && echo x > i.log)
             git init -q code/empty
             # HEAD on a branch not begun, the work on another
             git init -q code/side; (cd code/side && echo s > s && git add s && git commit -qm side && git checkout -q --orphan next && git rm -qrf .)
             # one whose HEAD names a branch that does not read
             git init -q code/bad; (cd code/bad && echo b > b && git add b && git commit -qm b && echo broken > .git/refs/heads/main)")
      (let [{:keys [exit out]} (code-out d "out" "code")]
        (is (= 1 exit) out)
        (is (re-find #"NOT TAKEN · \S*/code/bad: " out) out)
        (is (str/includes? out "3 git checkout(s), 1 not taken") out)
        (is (fs/exists? (fs/path d "out" "new.bundle")) out)
        (is (fs/exists? (fs/path d "out" "side.bundle")) "its other branch is not lost with its unborn HEAD")
        (is (= [".gitignore" "a" "b"]
               (str/split-lines (sh d "git init -q --bare back.git && git -C back.git fetch -q $PWD/out/new.bundle '+refs/heads/*:refs/heads/*'
                                       git -C back.git ls-tree --name-only $(git -C back.git for-each-ref --format='%(refname)' refs/heads)")))
            "what was staged and what was not, never what is ignored")
        (is (= "A  a" (first (str/split-lines (sh d "git -C code/new status --porcelain | grep a$")))) "its index is untouched")))))

(deftest no-bundle-replaces-another-repository-s
  (with-dir
    (fn [d]
      (sh d "for r in foo-bar foo/bar; do mkdir -p code/$r; git init -q code/$r; (cd code/$r && echo $r > who && git add who && git commit -qm $r); done")
      (let [{:keys [exit out]} (code-out d "out" "code")
            [_ left] (re-find #"NOT TAKEN · (\S+)/\.git: .*foo-bar\.bundle is another repository's" out)
            who (fn [bundle] (sh d (str "rm -rf b.git; git init -q --bare b.git; git -C b.git fetch -q $PWD/" bundle " '+refs/heads/*:refs/heads/*'; git -C b.git show main:who")))
            taken (if (str/ends-with? (str left) "foo/bar") "foo-bar" "foo/bar")]
        (is (= 1 exit) out)
        (is (str/includes? out "1 not taken") out)
        (is (some? left) out)
        (is (= taken (who "out/foo-bar.bundle")) "the first one's is what is there")
        (testing "taken alone, as it says"
          (let [{:keys [exit out]} (code-out d "out2" (subs (str left) (inc (str/index-of (str left) "/code/"))))]
            (is (= 0 exit) out)
            (is (= #{"foo-bar" "foo/bar"} (conj #{taken} (who (str "out2/" (fs/file-name (str left)) ".bundle")))))))
        (testing "a second run into the same directory renews a repository's own"
          (sh d (str "cd code/" taken " && echo again > who && git commit -qam again"))
          (is (= 1 (:exit (code-out d "out" "code"))))
          (is (= "again" (who "out/foo-bar.bundle"))))))))

(defn- files-of
  "{path contents} of the edits commit bundle `b` holds, under `d`."
  [d b]
  (into {} (map (fn [l] (let [[f v] (str/split l #"\t")] [f v])))
        (str/split-lines (sh d (str "rm -rf r.git; git init -q --bare r.git; git --git-dir=r.git fetch -q " b " '+refs/heads/*:refs/heads/*'
                                    c=$(git --git-dir=r.git for-each-ref --format='%(refname) %(subject)' refs/heads/work-* | grep ' uncommitted edits' | cut -d' ' -f1)
                                    git --git-dir=r.git ls-tree -r --name-only $c | while read -r f; do printf '%s\\t%s\\n' \"$f\" \"$(git --git-dir=r.git show \"$c:$f\")\"; done")))))

(deftest an-edit-git-was-told-not-to-look-for-is-taken
  (with-dir
    (fn [d]
      (sh d "git init -q code/p; cd code/p; for f in a b c gone 'sp é'; do echo one > \"$f\"; done; mkdir -p in out; echo i > in/i; echo o > out/o; git add -A; git commit -qm one
             git update-index --assume-unchanged a 'sp é'; git update-index --skip-worktree b gone
             echo two > a; echo two > b; echo two > 'sp é'; rm gone
             # a sparse checkout leaves out/ out: what is not there is not deleted, and in/ was
             git init -q ../sparse; cd ../sparse; mkdir in out; echo i > in/i; echo o > out/o; echo r > r; git add -A; git commit -qm one
             git sparse-checkout set in; echo two > in/i; git update-index --skip-worktree r; rm r")
      (let [flags #(sh d "git -C code/p ls-files -v; git -C code/sparse ls-files -v")
            before (flags)
            {:keys [exit out]} (code-out d "out" "code")]
        (is (= 0 exit) out)
        (is (= {"a" "two" "b" "two" "c" "one" "in/i" "i" "out/o" "o"} (into {} (remove #(str/includes? (key %) "sp ")) (files-of d "out/p.bundle"))))
        (is (= "two" (sh d "git --git-dir=r.git show \"$(git --git-dir=r.git for-each-ref --format='%(refname) %(subject)' refs/heads/work-* | grep ' uncommitted edits' | cut -d' ' -f1):sp é\"")))
        (is (= {"in/i" "two" "out/o" "o"} (files-of d "out/sparse.bundle")) out)
        (is (= before (flags)) "the worktree's own index keeps its flags")))))

(deftest a-worktree-is-taken-however-deep-and-what-cannot-be-searched-is-named
  (with-dir
    (fn [d]
      (sh d "git init -q code/p; cd code/p; git commit -q --allow-empty -m one; mkdir -p ../p-worktrees/feat/a/b/c ../node/node_modules/x
             git worktree add -q ../p-worktrees/feat/a/b/c/s1 -b s1; echo late > ../p-worktrees/feat/a/b/c/s1/edit; git init -q ../node/node_modules/x/y")
      (let [{:keys [exit out]} (code-out d "out" "code")]
        (is (= 0 exit) out)
        (is (str/includes? out "2 git checkout(s), 0 not taken") out)
        (is (= {"edit" "late"} (files-of d "out/p.bundle"))))
      (sh d "mkdir code/shut; chmod 000 code/shut")
      (let [{:keys [exit out]} (code-out d "out2" "code")]
        (sh d "chmod 755 code/shut")
        (is (= 1 exit) out)
        (is (re-find #"NOT TAKEN · what lies where it could not be searched: .*code/shut" out) out)
        (is (fs/exists? (fs/path d "out2" "p.bundle")) "the rest is still written")))))

(deftest a-bundle-an-earlier-run-left-is-kept
  (with-dir
    (fn [d]
      (let [put! (fn [v] (sh d (str "rm -rf code; git init -q code/app; echo " v " > code/app/f")))
            kept #(sort (map str (fs/glob (fs/path d "out" "earlier") "app.*.bundle")))]
        (put! "first") (code-out d "out" "code")
        (put! "second")   ; another repository, in the same place
        (let [{:keys [exit out]} (code-out d "out" "code")]
          (is (= 0 exit) out)
          (is (re-find #"app · the bundle an earlier run left is kept" out) out))
        (is (= {"f" "second"} (files-of d "out/app.bundle")))
        (is (= [{"f" "first"}] (map #(files-of d %) (kept))))
        (code-out d "out" "code")
        (is (= 2 (count (kept))) "each of them, within one second too")
        (sh d "git init -q --bare o.git; git -C code/app add -A; git -C code/app commit -qm x; git -C code/app branch -M main; git -C code/app push -q ../../o.git main; git -C code/app remote add origin ../../o.git; git -C code/app fetch -q")
        (code-out d "out" "code")
        (is (= [false 3] [(fs/exists? (fs/path d "out" "app.bundle")) (count (kept))]) "one that no longer says what is there is not left as if it did")))))
