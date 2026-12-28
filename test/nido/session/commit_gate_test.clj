(ns nido.session.commit-gate-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.session.commands :as commands]
   [nido.platform.launch :as launch]
   [nido.session.commit-gate :as gate]
   [nido.test.repos :as repos]))

(deftest checks-reads-what-a-command-would-publish
  (testing "a push carries its own arguments, to be asked of jj"
    (is (= [{:kind :push :dir "/s" :args ["git" "push" "-b" "feat" "-c" "@-"]}]
           (gate/checks "jj git push -b feat -c @-" "/s")))
    (is (= [["--no-pager" "git" "push"]]
           (map :args (gate/checks "FOO=1 command jj --no-pager git push" "/s")))))
  (testing "a cd earlier on the line, or -R, moves where it runs"
    (is (= ["/s/worktree" "/r"]
           (map :dir (gate/checks "cd worktree && jj git fetch && jj git push; jj -R /r git push" "/s")))))
  (testing "a titled gh pr create or edit, in either spelling"
    (is (= [{:kind :title :dir "/s" :title "Fix the thing"}]
           (gate/checks "gh pr create --title \"Fix the thing\" --body x" "/s")))
    (is (= ["fix: y"] (map :title (gate/checks "gh pr edit 12 --title='fix: y'" "/s")))))
  (testing "a short option's value joined to it, or behind short flags, as gh reads it"
    (doseq [cmd ["gh pr create -tOops" "gh pr create '-tOops'" "gh pr create -t=Oops" "gh pr create -dtOops -bx"
                 "gh pr create -dt Oops" "gh pr create -Ro/r -tOops" "gh pr edit 12 -tOops" "gh pr edit -tOops 12"
                 "gh pr create --title fix -tOops"]]
      (is (= ["Oops"] (map :title (gate/checks cmd "/s"))) cmd))
    (is (= [] (gate/checks "gh pr create -b-tOops" "/s")) "a value that looks like one is none")
    (is (= [] (gate/checks "gh pr create -t\"$T\"" "/s")) "nor one the shell decides"))
  (testing "what the gate cannot know contributes nothing"
    (is (= [] (gate/checks "gh pr create --title \"$(head -1 msg)\"" "/s")))
    (is (= [] (gate/checks "jj git push -b \"$B\"" "/s")))
    (is (= [] (gate/checks "jj git push --dry-run" "/s")))
    (is (= [] (gate/checks "gh pr create --fill" "/s")))
    (is (= [] (gate/checks "git log | grep push" "/s")))))

(deftest acts-reads-what-a-command-would-do
  (testing "a gh pr verb"
    (is (= [{:kind :gh-pr :verb "merge"}] (gate/acts "gh pr merge 12 --squash" "/s")))
    (doseq [cmd ["gh pr --repo o/r merge 12 --squash" "gh --repo o/r pr merge 12" "gh -R o/r pr merge 12"
                 "gh pr -R o/r merge 12" "gh pr --repo=o/r merge 12"]]
      (is (= [{:kind :gh-pr :verb "merge"}] (gate/acts cmd "/s")) (str "an inherited option where gh takes it: " cmd)))
    (is (= [{:kind :gh-pr :verb :unread :part "$V"}] (gate/acts "gh pr \"$V\" 12" "/s")) "a verb the gate cannot read")
    (is (= [{:kind :gh-pr :verb "api"}] (gate/acts "gh --repo o/r api -X PUT repos/o/r/pulls/1/merge" "/s")))
    (is (= [{:kind :gh-pr :verb "create"}] (gate/acts "gh pr create --draft --title t" "/s"))))
  (testing "a gh api write that may merge a pull request, and no other"
    (doseq [cmd ["gh api -X PUT repos/o/r/pulls/1/merge"
                 "gh api graphql -f query='mutation { mergePullRequest(input: {}) { clientMutationId } }'"
                 "gh api graphql -f query='mutation($id:ID!){enqueuePullRequest(input:{pullRequestId:$id}){clientMutationId}}' -f id=PR_x"
                 "gh api graphql -F query=@q.graphql"
                 "gh api graphql --input /tmp/request.json"
                 "gh api graphql --input -"
                 "gh api graphql --input=/tmp/request.json"
                 "gh api /graphql --input /tmp/request.json"
                 "gh api https://api.github.com/graphql --input req.json"
                 "gh api -XPUT repos/o/r/pulls/1/merge"
                 "gh api graphql -Fquery=@q.graphql"
                 "gh api \"$ENDPOINT\" -X POST"]]
      (is (= [{:kind :gh-pr :verb "api"}] (map #(dissoc % :unread? :part) (gate/acts cmd "/s"))) cmd))
    (testing "one it cannot read says so, and one it can does not"
      (is (= [true] (map :unread? (gate/acts "gh api graphql -F query=@q.graphql" "/s"))))
      (is (= [true] (map :unread? (gate/acts "gh api graphql -f query=\"$q\"" "/s"))))
      (is (= [nil] (map :unread? (gate/acts "gh api -X PUT repos/o/r/pulls/1/merge" "/s")))))
    (testing "a word it can read in part is read that far"
      (doseq [cmd ["gh api -X PUT \"repos/o/r/pulls/$n/merge\""
                   "gh api graphql -f query=\"mutation{mergePullRequest(input:{pullRequestId:\\\"$ID\\\"}){clientMutationId}}\""
                   "gh api graphql -f query=\"{viewer{login}} $MORE\" -f operationName=M"
                   "gh api \"$FLAGS\" graphql -f query='{viewer{login}}'"
                   "gh api repos/o/r/pulls/1/merge -X \"$METHOD\""]]
        (is (= ["api"] (map :verb (gate/acts cmd "/s"))) cmd))
      (doseq [cmd ["gh api graphql -f query='{repository(owner:\"o\",name:\"r\"){mergeQueue(branch:\"main\"){entries{totalCount}}}}'"
                   "gh api graphql -f query='query($n:Int!){repository(owner:\"o\",name:\"r\"){pullRequest(number:$n){merged}}}' -F n=\"$n\" --jq \"$filter\""
                   "gh api graphql -f query=\"{repository(owner:\\\"o\\\",name:\\\"r\\\"){pullRequest(number:$n){isInMergeQueue}}}\""
                   "gh api \"repos/o/r/actions/runs/$id/jobs?per_page=100\" --jq '.jobs[]'"
                   "gh api -X PATCH repos/o/r/pulls/7 -F body=@$D/body.md"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (testing "with a variable the command itself sets, filled in and split as the shell does"
      (doseq [cmd ["REQUEST='o/r/pulls/1/merge -X PUT'; gh api repos/$REQUEST"
                   "R=x; R='o/r/pulls/1/merge -X PUT'\ngh api repos/${R}"
                   "for R in 7 'o/r/pulls/1/merge -X PUT'; do gh api repos/$R; done"
                   "R=o/r/pulls/1/merge; R+=' -X PUT'; gh api repos/$R"
                   "A='-X PUT'; B=\"o/r/pulls/1/merge $A\"; gh api repos/$B"
                   "export M='-X PUT'; nice gh api repos/o/r/pulls/1/merge $M"]]
        (is (= ["api"] (map :verb (gate/acts cmd "/s"))) cmd))
      (doseq [cmd ["REQUEST='o/r/pulls/1/merge -X PUT'; gh api \"repos/$REQUEST\""
                   "REQUEST='o/r/pulls/1/merge -X PUT'; gh api repos/o/r --jq '$REQUEST'"
                   "R=o/r; for n in 1 2; do gh api repos/$R/pulls/$n --jq .state; done"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (testing "wherever in a gh command the variable stands, an option's value included"
      (doseq [cmd ["REQUEST='o/r pr merge 7'; gh -R $REQUEST" "R='o/r pr merge 7 --squash'; gh --repo $R"
                   "V='merge 7'; gh pr $V" "R='o/r merge 7'; gh pr -R $R"]]
        (is (some #{"merge"} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (= ["api"] (map :verb (gate/acts "H='X-A:b repos/o/r/pulls/1/merge -X PUT'; gh api -H $H" "/s"))))
      (is (= ["view"] (map :verb (gate/acts "R=o/r; gh pr view 7 -R $R" "/s"))))
      (is (= [] (gate/acts "gh -R $REQUEST" "/s")) "one set outside the command is not seen"))
    (testing "a command line nested in a word is filled in as the command is"
      (doseq [cmd ["sh -c 'R=\"o/r/pulls/1/merge -X PUT\"; gh api repos/$R'"
                   "sh -c \"R='o/r/pulls/1/merge -X PUT'; gh api repos/\\$R\""
                   "R='o/r/pulls/1/merge -X PUT'; sh -c \"gh api repos/$R\""
                   "export R='o/r/pulls/1/merge -X PUT'; bash -c 'gh api repos/$R'"
                   "A='-X PUT'; export R=\"o/r/pulls/1/merge $A\"; bash -c 'gh api repos/$R'"
                   "R='o/r/pulls/1/merge -X PUT'; out=\"$(gh api repos/$R)\""
                   "out=\"$(R='o/r/pulls/1/merge -X PUT'; gh api repos/$R)\""
                   "eval \"R='o/r/pulls/1/merge -X PUT'\"; gh api repos/$R"
                   "sh -c \"sh -c 'gh api -X PUT repos/o/r/pulls/$N/merge'\""]]
        (is (some #{"api"} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (= ["merge"] (map :verb (gate/acts "sh -c \"gh pr merge $N\"" "/s"))))
      (is (= [] (gate/acts "R=o/r; out=\"$(gh api repos/$R/pulls/7)\"" "/s"))))
    (testing "in every form of expansion, by the variable's value or the word the expansion names"
      (doseq [cmd ["R='o/r/pulls/1/merge -X PUT'; gh api repos/${R:-}"
                   "R='o/r/pulls/1/merge -X PUT'; gh api repos/${R:-o/r}"
                   "R='o/r/pulls/1/merge -X PUT'; gh api repos/${R%/}"
                   "gh api repos/${R:-o/r/pulls/1/merge -X PUT}"
                   "gh api repos/${R:-${S-o/r/pulls/1/merge -X PUT}}"
                   ": ${R:=o/r/pulls/1/merge -X PUT}; gh api repos/$R"
                   "R=${R:-o/r/pulls/1/merge -X PUT}; gh api repos/$R"
                   "R=\"${R:-\"o/r/pulls/1/merge -X PUT\"}\"; gh api repos/$R"
                   "A='o/r/pulls/1/merge -X PUT'; B=${X:-$A}; gh api repos/$B"
                   "M=PUT; gh api repos/o/r/pulls/1/merge${M:+ -X $M}"
                   "R='o/r/pulls/1/merge -X PUT'; sh -c 'gh api repos/${R:-}'"]]
        (is (some #{"api"} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (some #{"merge"} (map :verb (gate/acts "R='o/r pr merge 7'; gh -R ${R:-o/r}" "/s"))))
      (doseq [cmd ["gh api repos/${REQUEST:-}" "gh -R ${REQUEST:-o/r}" "R=o/r; gh api repos/${R:-x/y}/pulls/7"
                   "gh api \"repos/${R:-o/r/pulls/1/merge -X PUT}\""
                   "R=${R:-o/r}; for n in 1 2; do gh api \"repos/${R}/pulls/${n:?it's unset}\" --jq .state; done"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (testing "an assignment keeps the whole value it is given, a program's argument does not"
      (doseq [cmd ["A='o/r/pulls/1/merge -X PUT'; B=$A; gh api repos/$B"
                   "A='o/r/pulls/1/merge -X PUT'; B=$A C=$B; gh api repos/$C"
                   "A='o/r/pulls/1/merge -X PUT'; export B=$A; gh api repos/$B"
                   "A='o/r/pulls/1/merge -X PUT'; for n in 1; do B=$A; gh api repos/$B; done"
                   "A='o/r/pulls/1/merge -X PUT'; out=\"$(B=$A; gh api repos/$B)\""
                   "A='x -X PUT'; gh api repos/o/r/pulls/1/merge --jq q=$A"]]
        (is (some #{"api"} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (= [] (gate/acts "A='o/r/pulls/1/merge -X PUT'; B=$A; gh api \"repos/$B\"" "/s"))))
    (testing "a value written with another, or with itself, is filled in whole"
      (doseq [cmd ["A='o/r/pulls/1/merge -X PUT'; for R in 7 $A; do gh api repos/$R -X$R; done"
                   "R=o/r/pulls/1/merge; R=\"$R -X PUT\"; gh api repos/$R"
                   "A='-X PUT'; B=1; B=\"o/r/pulls/1/merge $A\"; gh api repos/$B --jq $A"]]
        (is (= ["api"] (map :verb (gate/acts cmd "/s"))) cmd)))
    (testing "in a form the gate reads, a list, a split value or a function's arguments, as the shell has it"
      (doseq [cmd ["V=(gh pr merge 7); \"${V[@]}\"" "V='gh pr merge'; ${=V} 7" "g(){ gh pr \"$@\"; }; g merge 7"
                   "g(){ local n=$1; shift; \"$@\" > $n.log; }; g x gh pr merge 7" "g(){ gh pr $1 $2; }; g view 7; g merge 8"
                   "f(){ g \"$@\"; }; g(){ gh pr \"$@\"; }; f merge 7" "gh pr \\\nmerge 7" "gh pr $'merge' 7"
                   "cat <<E | sh\ngh pr merge 7\nE"]]
        (is (some #{"merge"} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (= [] (gate/acts "f(){ gh api \"repos/$1\"; }; f 'o/r/pulls/1/merge -X PUT'; f o/r" "/s")))
      (doseq [line ["cat > f <<'E'" "cat > /tmp/merge.sh <<'E'" "cat <<'E' > /tmp/merge.sh" "cat <<'E' >> bash"
                    "tee /tmp/merge.sh <<'E'" "> x.sh cat <<'E'" "grep bash <<'E'"
                    "cat <<'E' | tee /tmp/merge.sh" "cat <<'E' | grep merge | tee f"]]
        (is (= [] (gate/acts (str line "\ngh pr merge 7\nE") "/s")) (str "text only written or searched is not read: " line)))
      (doseq [line ["sh > out.sh <<'E'" "/bin/bash <<'E'" "cat <<'E' | sh > x" "tee x.sh <<'E' | bash" "tee >(sh) <<'E'"
                    "cat <<'E' > >(sh)" "ssh h 'bash -s' <<'E'" "while read l; do sh -c \"$l\"; done <<'E'"
                    "{ cat \"$(sh)\"; } <<'E'" "./run.sh <<'E'" "python3 <<'E'"
                    "cat <<'E' | python3" "cat <<'E' | tee f | python3" "cat <<'E' | tee >(python3)" "(cat <<'E') | python3"
                    "(cat <<'E' | tee f) | python3" "cat <<'E' | cat \"$(python3)\"" "cat <<'E' > >(python3)"
                    "cat <<'E' | for i in 1; do python3; done"]]
        (is (seq (gate/acts (str line "\ngh pr merge 7\nE") "/s")) (str "text a program may run: " line)))
      (is (= [] (gate/acts "echo 'gh pr merge 7' | tee f" "/s")) "a pipe to a program that only writes runs nothing")
      (doseq [cmd ["echo 'gh pr merge 7' | tee f | python3" "echo 'gh pr merge 7' | cat | sh" "{ echo 'gh pr merge 7' | cat; } | python3"
                   "echo 'gh pr merge 7' | cat \"$(python3)\"" "python3 -c \"$(echo 'gh pr merge 7' | cat)\""]]
        (is (seq (gate/acts cmd "/s")) cmd)))
    (testing "and in any other form, a variable the command sets is said to be unread, never guessed at"
      (doseq [cmd ["R='o/r/pulls/1/merge -X PUT-XGET'; gh api repos/${R%-XGET}" "R='o/r/x y'; gh api repos/${R/x y/pulls/1/merge -X PUT}"
                   "R='o/r/pulls/1/merge -X PUT'; gh api repos/${R:0:99}" "R=o/r; gh api repos/${R/o/p}/pulls/7"
                   "read R <<< 'o/r/pulls/1/merge -X PUT'; gh api repos/$R" "printf -v R '%s' x; gh api repos/$R"
                   "gh api repos/o/r/pulls/1/{merge,x} -XPUT" "set -- 'o/r/pulls/1/merge -X PUT'; gh api repos/$1"]]
        (is (some :unread? (gate/acts cmd "/s")) cmd))
      (doseq [cmd ["V=xmerge; gh pr ${V#x} 7" "V=MERGE; gh pr ${V:l} 7" "N=merge; V=N; gh pr ${!V} 7" "gh pr $'\\x6derge' 7"
                   "gh pr {merge,} 7" "{gh,pr,merge,7}" "L=(gh pr); L+=(merge 7); \"${L[@]}\""]]
        (is (some #{:unread} (map :verb (gate/acts cmd "/s"))) cmd))
      (is (= [:unread] (map :task (gate/acts "T=nido:landx; bb ${T%x}" "/s"))))
      (is (= [:unread] (map :task (gate/acts "T=(nido:); T+=(land); bb \"${T[@]}\"" "/s")))))
    (testing "where the form cannot decide what the command does, nothing is made of it"
      (doseq [cmd ["R=o/r; gh api \"repos/${R%/*}/x\"" "R=o/r; gh api graphql -f query='{viewer{login}}' -f o=${R%/*} -f n=${R#*/}"
                   "gh api repos/${R/o/p}/pulls/7" "j=u:7; gh api \"repos/o/r/jobs/${j#*:}\" > /tmp/${j%%:*}.log"
                   "a=(); for n in x y; do a+=(--focus $n); done; bb ci:unit \"${a[@]}\"" "p=a/b; p=${p%/*}; bb lint"
                   "for n in 1 2; do gh api repos/o/r/pulls -X GET -F n=$n; done"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (testing "every literal of a list is read, and a list too long to read is not read in part"
      (let [each (fn [vs cmd] (gate/acts (str "for R in " (str/join " " (map #(str "'" % "'") vs)) "; do " cmd "; done") "/s"))
            word (fn [i] (apply str (map #(char (+ 97 (mod (quot i %) 26))) [26 1])))]
        (is (= ["view" "merge"] (map :verb (each (conj (mapv #(str "o/r pr view " %) (range 64)) "o/r pr merge 1") "gh -R $R"))))
        (is (= [] (each (range 200) "gh api repos/o/r/pulls/$R")) "numbers read alike")
        (is (= [] (each (map word (range 60)) "gh api repos/o/$R")))
        (is (= [{:kind :gh-pr :verb :unread :unread? true :part "$R, which may be more than the gate goes through"}]
               (each (conj (mapv #(str "o/" (word %)) (range 420)) "o/r/pulls/7/merge -X PUT") "gh api repos/$R")
               (each (conj (mapv #(str "o/" (word %)) (range 420)) "o/r/pulls/7/merge -X PUT") "sh -c \"gh api repos/$R\"")))))
    (testing "what another program or the environment puts into a call is not seen"
      (doseq [cmd ["J=$(gh api repos/o/r/actions/runs/1/jobs); gh api repos/o/r/actions/jobs/$J/logs"
                   "gh api repos/$REQUEST" "read id; gh api repos/o/r/actions/jobs/$id/logs"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (doseq [cmd ["gh api repos/o/r/pulls/1" "gh api repos/o/r/pulls -f draft=false -f title=t"
                 "gh api -X POST repos/o/r/issues/1/comments -f body=x"
                 "gh api graphql -f query='{ viewer { login } }'"]]
      (is (= [] (gate/acts cmd "/s")) cmd)))
  (testing "a nido task, by bb or by the shell wrapper, with its arguments"
    (is (= [{:kind :nido-task :task "nido:design:approve" :args [":design-seq" "4"] :dir "/s"}]
           (gate/acts "bb --config /n/bb.edn nido:design:approve :design-seq 4" "/s")))
    (is (= ["/t/b" nil] (map :dir (gate/acts "cd ../b && bb nido:workstream:pr:land :pr 7; cd \"$D\" && nido workstream:pr:land :pr 7" "/t/a")))
        "in the directory it runs in — nil when a `cd` left it unknown")
    (is (= ["/t/b" "/t/c" "/t/b"]
           (map :dir (gate/acts (str "cd ../b && bb nido:workstream:show; (cd ../c; bb nido:workstream:show); "
                                     "D=$(cd /x && date); bb nido:workstream:pr:land :pr 7")
                                "/t/a")))
        "a `cd` in a subshell or a substitution moves only what runs inside it")
    (is (= [nil] (map :dir (gate/acts "pushd ../b && bb nido:workstream:pr:land :pr 7" "/t/a"))))
    (doseq [cd ["f(){ cd ../b; };" "function f { cd ../b; };" "false && cd ../b;" "true || cd ../b;" "if false; then cd ../b; fi;"
                "[ -d x ] && { cd ../b; };" "for i in 1; do cd ../b; done;" "cd ../b | cat;" "cd ../b &" "cd ../b &\n" "D=cd; $D ../b;"
                "eval 'cd ../b';" "builtin cd ../b;" "! cd ../b;" "cd(){ :; }; cd ../b;" "CDPATH=/x; cd b;" "cd ../b || true;"]]
      (is (= [nil] (distinct (map :dir (filter :task (gate/acts (str cd " bb nido:workstream:pr:land :pr 7") "/t/a")))))
          (str cd " may not run, or not here, so where the next command runs is not told")))
    (doseq [cd ["cd ../b;" "cd ../b &&" "cd ../b || exit 1;" "X=1 cd ../b\n" "cd ../b; for i in 1 2; do sleep 1; done;" "cd ../b; [ -d x ] || { echo no; exit 1; };"]]
      (is (= ["/t/b"] (map :dir (gate/acts (str cd " bb nido:workstream:pr:land :pr 7") "/t/a")))
          (str cd " runs wherever the next command does")))
    (is (= [nil] (distinct (map :dir (gate/acts "cd ../b; for i in 1 2; do bb nido:workstream:pr:land; cd /x; done" "/t/a"))))
        "a `cd` later in a loop comes before its second round")
    (is (= ["nido:workstream:close"] (map :task (gate/acts "nido workstream:close" "/s"))))
    (testing "the runtime's `nido` command: a verb with no `:`, and one spelled with its `nido:`"
      (is (= ["nido:land" "nido:ship" "nido:activate" "nido:deactivate" "nido:workstream:close"]
             (map :task (gate/acts "nido land; nido ship; nido activate; nido deactivate; nido nido:workstream:close" "/s"))))))
  (testing "a redirection is no word of the command it stands in"
    (doseq [r [" 2>&1" " > \"$L\" 2>&1" " >$L 2>&1" " </dev/null &> /tmp/l" " >>/tmp/l 2>>\"$E\"" " 2>&1 | tee \"$L\""]]
      (is (= [{:kind :nido-task :task "nido:workstream:pr:land" :args [":pr" "7"] :dir "/s"}]
             (gate/acts (str "bb nido:workstream:pr:land :pr 7" r) "/s"))
          r))
    (is (= [{:kind :gh-pr :verb "merge"}] (gate/acts "gh pr > /tmp/l merge 12" "/s")) "and hides none that follows it")
    (is (= [{:kind :push :dir "/s" :args ["git" "push" "-b" "x"]}] (gate/checks "jj git push -b x 2>&1 | tail -3" "/s"))
        "so a push whose output is redirected is still judged"))
  (testing "a command substituted inside a quoted word, or in backticks, is run"
    (doseq [cmd ["out=\"$(gh pr merge 12 2>&1)\"" "echo \"done: $(echo \")\"; gh pr merge 12)\"" "out=`gh pr merge 12`"]]
      (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts cmd "/s")) cmd))
    (is (not-any? #{{:kind :gh-pr :verb "merge"}}
                  (gate/acts "cat > n.md <<'EOF'\nrun `gh pr merge 12`\nEOF" "/s"))
        "and one a quoted heredoc only writes down is not"))
  (testing "so is one substituted inside an arithmetic expression, or in a heredoc the shell expands"
    (doseq [cmd ["echo $(( $(gh pr merge 7; echo 0) + 1 ))"
                 "echo \"$(( $(gh pr merge 7; echo 0) + 1 ))\""
                 "echo $(( 1 + $(( $(gh pr merge 7) )) ))"
                 "echo $(( `gh pr merge 7` ))"
                 "echo $(( \"$(\"gh\" pr merge 7)\" ))"
                 "echo $(( ${n:-$(gh pr merge 7)} << 2 ))"
                 "N=$(( $(M=merge; gh pr $M 7) )); echo $N"
                 "cat <<EOF\nit's $(\"gh\" pr merge 7)\nEOF"]]
      (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts cmd "/s")) cmd))
    (doseq [cmd ["echo $(( 1 + 2 )); gh pr view 7" "echo $(( $(gh pr list | wc -l) + 1 ))"]]
      (is (not-any? #(#{"merge" :unread} (:verb %)) (gate/acts cmd "/s")) cmd)))
  (testing "a push is no act"
    (is (= [] (gate/acts "jj git push -b main" "/s")))
    (is (= [] (gate/acts "git push origin HEAD:main" "/s"))))
  (testing "a command line handed to a shell is read as one; what it cannot read, it says so"
    (is (= [{:kind :gh-pr :verb "merge"}] (gate/acts "sh -c 'gh pr merge 1'" "/s")))
    (is (= [] (gate/acts "echo 'gh pr merge 1'" "/s")) "one a program only writes out is none")
    (testing "nor are the words of such a program, whatever wraps it"
      (doseq [cmd ["echo gh pr merge 7" "printf %s gh pr merge 7" "/bin/echo gh pr merge 7" "command echo gh pr merge 7"
                   "env A=1 echo gh pr merge 7" "echo bb nido:land" "echo sh -c 'gh pr merge 7'" "echo gh pr $V 7" "V=merge; echo gh pr $V 7"
                   "E=echo; echo gh pr merge 7" "grep gh pr merge | head" "echo gh pr merge 7 | tee f" "[[ gh == gh ]] && echo gh pr merge 7"
                   "f(){ echo gh pr merge 7; }; f"]]
        (is (= [] (gate/acts cmd "/s")) cmd)))
    (testing "nor past the options of what wraps it"
      (doseq [cmd ["nice -n 10 echo 'gh pr merge 7'" "nice -n10 echo 'gh pr merge 7'" "nice -10 echo 'gh pr merge 7'"
                   "nice --adjustment=10 /bin/echo gh pr merge 7" "/usr/bin/nice -n 10 echo gh pr merge 7"
                   "env -i -u X A=1 echo 'gh pr merge 7'" "env -iu X echo 'gh pr merge 7'" "command -p echo 'gh pr merge 7'"
                   "timeout -k 5 30s echo 'gh pr merge 7'" "timeout 30 nice -n 5 grep 'gh pr merge' f" "time -p echo 'gh pr merge 7'"
                   "nohup -- echo 'bb nido:land'" "stdbuf -oL echo 'gh pr merge 7'" "! nice -n 1 grep 'gh pr merge' f"
                   "if nice -n 1 grep 'gh pr merge' f; then ls; fi" "echo 'gh pr merge 7' | nice -n 10 cat"
                   "echo f | xargs -n 1 grep 'gh pr merge'"]]
        (is (= [] (gate/acts cmd "/s")) cmd))
      (doseq [cmd ["nice -n 10 python3 -c 'gh pr merge 7'" "nice -n 10 gh pr merge 7" "nice -n 10 sh -c 'gh pr merge 7'"
                   "nice -n echo python3 -c 'gh pr merge 7'" "env -u echo python3 -c 'gh pr merge 7'"
                   "timeout echo python3 -c 'gh pr merge 7'" "env -S 'python3 -c' echo 'gh pr merge 7'"
                   "N='5 python3 -c'; nice -n $N echo 'gh pr merge 7'" "nice -n 10 echo 'gh pr merge 7' | nice -n 10 python3"
                   "nice(){ python3 -c \"$4\"; }; nice -n 10 echo 'gh pr merge 7'"]]
        (is (seq (gate/acts cmd "/s")) cmd)))
    (testing "but they are where they may run after all"
      (doseq [cmd ["echo gh pr merge 7 | sh" "echo gh pr merge 7 | python3" "echo gh pr merge 7 > >(sh)" "$(echo gh pr merge 7)"
                   "echo \"$(gh pr merge 7)\"" "echo x; gh pr merge 7" "echo(){ \"$@\"; }; echo gh pr merge 7"
                   "alias echo=env; echo gh pr merge 7" "f(){ echo gh pr merge 7; }; f | sh" "exec > >(sh); echo gh pr merge 7"
                   "if [[ -n x ]] gh pr merge 7" "for i in 1; do gh pr merge 7; done" "printf -v C '%s ' gh pr merge 7; $C"]]
        (is (seq (gate/acts cmd "/s")) cmd)))
    (is (= [:unread] (map :kind (gate/acts "python3 -c 'run(\"gh pr merge 1\")'" "/s"))))
    (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts "sh -c 'gh pr merge 12 --squash' gh pr view" "/s"))
        "a shell's command line is read even when another of its words reads as an act")))

(deftest publications-name-what-the-gate-cannot-read
  ;; `checks` drops these, failing open; a seat's gate refuses on them, so each is named.
  (let [unread? (fn [cmd] (let [ks (map :kind (gate/publications cmd "/s"))]
                         (and (seq ks) (every? #{:unread} ks))))]
    (is (unread? "gh pr create --title \"$title\""))
    (is (unread? "gh pr create --fill"))
    (is (unread? "jj git push -b \"$B\""))
    (is (unread? "jj $FLAGS git push"))
    (is (unread? "cd \"$D\" && jj git push"))
    (is (unread? "command git push origin HEAD"))
    (is (unread? "gh api repos/o/r/pulls -f title=x"))
    (is (unread? "gh pr edit 3 $ARGS"))
    (is (unread? "env jj git push"))
    (is (unread? "nohup gh pr create --fill"))
    (is (unread? "bash -c 'jj git push -b x'"))
    (is (unread? "$(which jj) git push"))
    (is (unread? "env gh pr edit 7 --title 'Oops'"))
    (is (unread? "gh api repos/o/r/pulls/7 -X PATCH -f title=Oops"))
    (is (unread? "git push --dry-run --no-dry-run origin main") "a dry run a later option undoes publishes")
    (is (= [:push] (map :kind (gate/publications "jj git push --dry-run --dry-run=false" "/s")))))
  (testing "and nothing that publishes nothing"
    (is (= [] (gate/publications "jj git push --dry-run" "/s")))
    (is (= [] (gate/publications "git log | grep push" "/s")))
    (is (= [] (gate/publications "jj describe -m \"$(cat msg)\"" "/s")))
    (is (= [] (gate/publications "gh pr edit 3 --body \"$b\"" "/s")))
    (is (= [] (gate/publications "jj describe -m 'make jj git push safe'" "/s")))
    (is (= [] (gate/publications "bash -c 'bb nido:test'" "/s")))
    (is (= [] (gate/publications "gh api repos/o/r/pulls" "/s")))
    (is (= [] (gate/publications "git push -n origin main" "/s")))
    (is (= [] (gate/publications "grep -r 'gh pr create' src" "/s"))))
  (testing "what it can read, it reads as `checks` does"
    (is (= (gate/checks "cd worktree && jj git push; gh pr edit 1 --title x" "/s")
           (gate/publications "cd worktree && jj git push; gh pr edit 1 --title x" "/s")))))

(def ^:private publishing
  "Commands naming a publication, read or not."
  ["jj git push -b x" "jj -R /r git push" "gh pr create --title t" "gh pr edit 7 --title 'Oops'"
   "jj -R/r git push" "gh pr create -tOops" "gh pr edit 7 -tOops"
   "env gh pr edit 7 --title 'Oops'" "nohup gh pr create --fill" "bash -c 'jj git push'"
   "command git push origin HEAD" "gh api repos/o/r/pulls/7 -X PATCH -f title=Oops"
   "gh api repos/o/r/pulls -f title=x" "jj $F git push" "xargs sh -c 'gh pr edit 1 --title x'"])

(deftest the-installed-hook-reaches-every-publication-the-gate-reads
  ;; The hook starts the gate behind a shell `case`; a command it lets past is never judged, so
  ;; every command `publications` names must reach it.
  (let [hook (str/replace (#'gate/gate-command) #"printf '%s' \"\$i\" \| [^|]*bb .* nido:commit:gate"
                          "echo reached")
        reached? (fn [cmd] (= "reached\n"
                              (:out (p/sh {:in (json/generate-string
                                                {:tool_name "Bash" :tool_input {:command cmd}})}
                                          "sh" "-c" hook))))]
    (is (str/includes? hook "echo reached") "the stand-in replaced the gate's start")
    (doseq [cmd publishing]
      (is (seq (gate/publications cmd "/s")) (str "a publication: " cmd))
      (is (reached? cmd) (str "the hook starts the gate for: " cmd)))
    (doseq [cmd ["ls -la" "grep -rn foo src | head" "echo \"$(date)\"" "cd ../b && ls"]]
      (is (not (reached? cmd)) (str "and starts nothing for a command naming none: " cmd)))
    (doseq [cmd ["nido  design:approve" "nido\tdesign:approve" "bb nido:design:approve" "gh pr merge 7"
                 "nido land" "nido ship" "nido activate" "nido deactivate"
                 ;; Quoting splices a word the parse reads whole, so the prefilter must too.
                 "bb ni''do:design:approve" "n\\ido design:approve" "ni\"\"do design:approve"
                 "g''h pr merge 7"
                 "gh api graphql -f query='mutation { mergePullRequest(input: {}) { clientMutationId } }'"
                 ;; a subcommand the parse cannot read may be any
                 "gh \"$SUB\" merge 12 --squash" "gh `echo pr` merge 12" "gh -R o/r $SUB merge 12"
                 "gh p{r,} merge 7" "A=ni; bb ${A}do:land" "bb ni{do,}:land" "A=g; ${A}h pr merge 7; : gh pr"
                 ;; and so may the program, put together from what the command sets or spells out
                 "A=g; B=h; $A$B pr merge 7" "A=g; B=h; P=p; $A$B ${P}r merge 7" "for A in g; do ${A}h pr merge 7; done"
                 "f(){ $1$2 pr merge 7; }; f g h" "${A:-g}h pr merge 7" "$'\\x67h' pr merge 7" "{g..g}h pr merge 7"
                 "A=b; X=ni; $A$A ${X}do:land" "A=ni; ${A}do land"
                 ;; the wrapper's verb needs no colon, whatever separates it
                 "nido land" "nido ship" "nido\tland" "nido 2>&1 land" "\"nido\" 'land'"
                 ;; a continued line splits a word the parse reads whole
                 "ni\\\ndo land" "g\\\nh pr merge 7"]]
      (is (seq (gate/acts cmd "/s")) (str "an act: " cmd))
      (is (reached? cmd) (str "the hook starts the gate for every act acts reads: " cmd)))))

(def ^:private conventional-hook
  "#!/bin/sh\ngrep -qE '^(feat|fix)(\\([a-z-]+\\))?: .+' \"$1\" || { echo \"Expected: type(scope): message\"; exit 1; }\n")

(defn- sh! [dir & cmd]
  (let [r (apply p/sh {:dir (str dir)} cmd)]
    (when-not (zero? (:exit r)) (throw (ex-info (str cmd " failed: " (:err r)) r)))
    (:out r)))

(defn- build-repo!
  "At `tmp`: a jj repo `repo` backed by a git repo with a bare `origin`. `main` holds a pushed
   commit whose description NO hook accepts — so a check that reached past the remote would
   always block — and the tracked bookmark `b` an unpushed commit described `description`."
  [tmp description]
  (let [dir    (fs/path tmp "repo")
        remote (fs/path tmp "origin.git")]
    (fs/create-dirs dir)
    (sh! tmp "git" "init" "-q" "--bare" (str remote))
    (sh! dir "git" "init" "-q")
    (sh! dir "jj" "git" "init" "--colocate")
    (sh! dir "jj" "git" "remote" "add" "origin" (str remote))
    (spit (str (fs/path dir "a")) "a")
    (sh! dir "jj" "describe" "-m" "already pushed, never judged")
    (sh! dir "jj" "bookmark" "create" "main" "-r" "@")
    (sh! dir "jj" "git" "push" "-b" "main")
    (sh! dir "jj" "new" "main")
    (spit (str (fs/path dir "b")) "b")
    (sh! dir "jj" "describe" "-m" description)
    (sh! dir "jj" "bookmark" "create" "b" "-r" "@")
    (sh! dir "jj" "bookmark" "track" "b@origin")
    (sh! dir "jj" "new")))

(defn- repo-copy!
  "A directory of the caller's own holding a copy of the starting repo `build-repo!` makes for
   `description`, built once per description. The caller removes it."
  [description]
  (repos/copy! [::repo description] #(build-repo! % description)))

(defn- repo!
  "The repo in `tmp`, a `repo-copy!`. When `hook`, that text is its executable commit-msg hook."
  [tmp hook]
  (let [dir (fs/path tmp "repo")]
    (when hook
      (let [h (fs/path dir ".git" "hooks" "commit-msg")]
        (fs/create-dirs (fs/parent h))
        (spit (str h) hook)
        (fs/set-posix-file-permissions h "rwxr-xr-x")))
    (str dir)))

(defn- bash [cwd command]
  {:tool_name "Bash" :cwd cwd :tool_input {:command command}})

(deftest verdict-borrows-the-projects-commit-msg-hook
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (let [dir (repo! tmp conventional-hook)]
        (testing "a push whose range holds a description the hook rejects is blocked with the hook's output"
          (let [v (gate/verdict (bash dir "jj git push -b b"))]
            (is (str/includes? v "Remove the note"))
            (is (str/includes? v "Expected: type(scope): message"))))
        (testing "from the parent directory, through a cd"
          (is (some? (gate/verdict (bash (str tmp) "cd repo && jj git push")))))
        (testing "a PR title is judged by the same hook"
          (is (some? (gate/verdict (bash dir "gh pr create --title 'Remove the note'"))))
          (is (some? (gate/verdict (bash dir "gh pr edit 12 -t'Remove the note'"))))
          (is (nil? (gate/verdict (bash dir "gh pr create -t'fix: remove the note'"))))
          (is (nil? (gate/verdict (bash dir "gh pr create --title 'fix: remove the note'")))))
        (testing "every way a push selects bookmarks is jj's to decide"
          (is (some? (gate/verdict (bash dir "jj git push --all"))))
          (is (some? (gate/verdict (bash dir "jj git push -c b")))))
        (testing "a conforming description passes"
          (sh! dir "jj" "describe" "-r" "b" "-m" "fix: remove the note")
          (is (nil? (gate/verdict (bash dir "jj git push -b b")))))
        (testing "commands it does not gate pass untouched"
          (is (nil? (gate/verdict (bash dir "jj log"))))
          (is (nil? (gate/verdict {:tool_name "Edit" :cwd dir :tool_input {}})))))
      (finally (fs/delete-tree tmp)))))

(deftest a-gate-that-cannot-run-blocks-only-a-core-turn
  (let [hook (-> (gate/with-gate {}) :hooks :PreToolUse first :hooks first :command)]
    (fs/with-temp-dir [d {}]
      (let [bin (str (fs/create-dirs (fs/path d "bin")))
            run (fn [bb-exit env command]
                  (spit (str (fs/path bin "bb")) (str "#!/bin/sh\ncat >/dev/null\nexit " bb-exit "\n"))
                  (fs/set-posix-file-permissions (fs/path bin "bb") "rwxr-xr-x")
                  (:exit (p/sh {:in (json/generate-string {:tool_input {:command command}})
                                :extra-env (merge {"NIDO_CORE_WS" "" "NIDO_CORE_WORK" "" "PATH" (str bin ":" (System/getenv "PATH"))} env)}
                               "sh" "-c" hook)))]
        (doseq [env [{"NIDO_CORE_WS" "p/ws"} {"NIDO_CORE_WORK" "work:p/r"}]]
          (is (= 2 (run 1 env "gh pr merge 1")) "a gate that crashed")
          (is (= 2 (run 2 env "gh pr merge 1")) "a gate that refused")
          (is (= 0 (run 0 env "gh pr merge 1")) "a gate that admitted")
          (is (= 0 (run 1 env "ls")) "a command it is not started for"))
        (is (= 1 (run 1 {} "gh pr merge 1")) "in a person's session it fails open")))))

(deftest verdict-fails-open
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (testing "a project with no commit-msg hook is unaffected"
        (let [dir (repo! tmp nil)]
          (is (nil? (gate/commit-msg-hook dir)))
          (is (nil? (gate/verdict (bash dir "jj git push -b b"))))))
      (testing "a directory that is no repository"
        (is (nil? (gate/verdict (bash (str tmp) "jj git push")))))
      (testing "a cwd that does not exist"
        (is (nil? (gate/verdict (bash "/no/such/dir" "jj git push")))))
      (finally (fs/delete-tree tmp)))))

(deftest with-gate-keeps-every-hook-already-declared
  (let [s (gate/with-gate {:hooks {:Stop [{:hooks [{:type "command" :command "x"}]}]}
                           :permissions {:allow ["Read"]}})]
    (is (= "x" (get-in s [:hooks :Stop 0 :hooks 0 :command])))
    (is (= {:allow ["Read"]} (:permissions s)))
    (is (= "Bash" (get-in s [:hooks :PreToolUse 0 :matcher])))))

(defn- plain-src!
  "Put the test's own copy of a plain git repository of one empty commit at `src`."
  [src]
  (let [copy (repos/copy! ::plain-src
                          (fn [dir]
                            (let [repo (fs/create-dirs (fs/path dir "src"))]
                              (sh! repo "git" "init" "-q")
                              (sh! repo "git" "-c" "user.email=t@t" "-c" "user.name=t" "commit" "-q" "--allow-empty" "--no-verify" "-m" "init"))))]
    (fs/move (fs/path copy "src") src)
    (fs/delete-tree copy)))

(deftest commit-msg-hook-is-found-in-a-plain-git-worktree
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [src (fs/path tmp "src")
            wt  (fs/path tmp "wt")
            h   (fs/path src ".git" "hooks" "commit-msg")]
        (plain-src! src)
        (sh! src "git" "worktree" "add" "-q" (str wt))
        (spit (str h) conventional-hook)
        (fs/set-posix-file-permissions h "rwxr-xr-x")
        (is (= (str (fs/canonicalize h)) (gate/commit-msg-hook (str wt))))
        (is (some? (gate/verdict (bash (str wt) "gh pr create --title 'Bad title'")))))
      (finally (fs/delete-tree tmp)))))

(deftest a-relative-hooks-path-is-read-from-the-working-trees-top
  ;; git runs its hooks from the top of the working tree, so a relative core.hooksPath names a
  ;; directory there — never one under the repository's own git directory.
  (let [tmp   (repo-copy! "Remove the note")
        hook! (fn [root]
                (let [h (fs/path root ".githooks" "commit-msg")]
                  (fs/create-dirs (fs/parent h))
                  (spit (str h) conventional-hook)
                  (fs/set-posix-file-permissions h "rwxr-xr-x")
                  (str (fs/canonicalize h))))]
    (try
      (testing "in a jj workspace, from a directory below its top too"
        (let [dir (repo! tmp nil)
              h   (hook! dir)
              sub (str (fs/create-dirs (fs/path dir "sub")))]
          (sh! dir "git" (str "--git-dir=" (str/trim (:out (p/sh {:dir dir} "jj" "git" "root"))))
               "config" "core.hooksPath" ".githooks")
          (is (= h (some-> (gate/commit-msg-hook dir) fs/canonicalize str)))
          (is (= h (some-> (gate/commit-msg-hook sub) fs/canonicalize str)))
          (is (some? (gate/verdict (bash dir "jj git push -b b"))))))
      (testing "in a plain git worktree"
        (let [src (fs/path tmp "src") wt (fs/path tmp "wt")]
          (plain-src! src)
          (sh! src "git" "worktree" "add" "-q" (str wt))
          (sh! src "git" "config" "core.hooksPath" ".githooks")
          (is (= (hook! wt) (some-> (gate/commit-msg-hook (str wt)) fs/canonicalize str)))))
      (finally (fs/delete-tree tmp)))))

(deftest a-push-naming-its-repository-relatively-is-asked-of-it-once
  (testing "the -R that moved :dir is not left to be resolved from there again"
    (doseq [cmd ["jj -R repo git push -b b" "jj git push -b b --repository repo" "jj git push --repository=repo -b b"
                 "jj -Rrepo git push -b b" "jj git push -b b -Rrepo" "jj -R=repo git push -b b"]]
      (is (= [{:kind :push :dir "/s/repo" :args ["git" "push" "-b" "b"]}] (gate/checks cmd "/s")) cmd)))
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (repo! tmp conventional-hook)
      (doseq [cmd ["jj -R repo git push -b b" "jj -Rrepo git push -b b" "jj -R=repo git push -b b" "jj -Rrepo git push -bb"
                   "jj -Rrepo git push -b=b" "jj -Rrepo git push -cb"]]
        (is (some? (gate/verdict (bash (str tmp) cmd))) cmd))
      (finally (fs/delete-tree tmp)))))

(deftest a-program-is-known-by-the-end-of-its-path
  (doseq [cmd ["/opt/homebrew/bin/gh pr merge 7" "~/bin/gh pr merge 7" "\"$HOME/bin/gh\" pr merge 7" "nice /usr/local/bin/gh pr merge 7"
               "G=/opt/homebrew/bin/gh; $G pr merge 7" "/bin/bash -c '/opt/homebrew/bin/gh pr merge 7'" "env -C ~/Code/nido gh pr merge 7"]]
    (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts cmd "/s")) cmd))
  (is (= [{:kind :gh-pr :verb "api"}] (gate/acts "/opt/homebrew/bin/gh api -X PUT repos/o/r/pulls/7/merge" "/s")))
  (doseq [cmd ["/usr/local/bin/bb nido:land" "./nido land" "nice ~/bin/bb --config x/bb.edn nido:land"]]
    (is (= ["nido:land"] (keep :task (gate/acts cmd "/s"))) cmd))
  (is (= [:unread] (map :verb (gate/acts "X=ghz; /opt/homebrew/bin/${X%z} pr merge 7" "/s"))) "a part of the path it cannot read")
  (testing "a directory of that name is no program"
    (doseq [cmd ["cd ~/Code/nido && ls" "grep -rn gh /x/gh" "ls ~/Code/nido"]]
      (is (= [] (gate/acts cmd "/s")) cmd))))

(deftest a-merge-is-read-whatever-options-stand-before-it
  (doseq [cmd ["gh pr --body x merge 7" "gh --body x pr merge 7" "gh pr -t x -b y merge 7" "gh -R o/r -R o/r pr --repo o/r merge 7" "GH pr merge 7"]]
    (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts cmd "/s")) cmd))
  (doseq [cmd ["gh api -iXPUT repos/o/r/pulls/7/merge" "gh api -iX PUT repos/o/r/pulls/7/merge" "gh --input f api repos/o/r/pulls/7/merge"
               "gh api -X PUT repos/o/r/pulls//7/Merge"]]
    (is (some #(= "api" (:verb %)) (gate/acts cmd "/s")) cmd))
  (doseq [cmd ["gh pr view 7 --json x -q merge" "gh pr list --search merge" "gh pr create --title pr --body merge" "gh api -i repos/o/r/pulls/7"]]
    (is (not-any? #(#{"merge" "api" :unread} (:verb %)) (gate/acts cmd "/s")) cmd)))

(deftest a-command-find-runs-elsewhere-has-no-known-directory
  (doseq [flag ["-execdir" "-okdir"]]
    (is (= [nil] (map :dir (gate/acts (str "find /other/unit -name bb.edn " flag " bb nido:workstream:pr:land \\;") "/s"))) flag)
    (is (= ["/s" nil] (map :dir (gate/acts (str "find . -exec bb nido:a \\; " flag " bb nido:b \\;") "/s"))) flag))
  (is (= ["/s"] (map :dir (gate/acts "find . -exec bb nido:workstream:pr:land \\;" "/s"))) "-exec runs where find does"))

(deftest every-act-of-a-command-is-read
  (doseq [cmd ["find . -maxdepth 0 -exec gh pr view 7 \\; -exec gh pr merge 7 \\;" "find . -exec sh -c 'gh pr view 7' \\; -exec gh pr merge 7 +"
               "parallel gh pr view 7 ::: gh pr merge 7" "gh -R o/r -R o/r --repo o/r pr -R o/r merge 7"]]
    (is (some #{{:kind :gh-pr :verb "merge"}} (gate/acts cmd "/s")) cmd)))

(deftest a-command-run-by-an-alias-is-unread
  (doseq [cmd ["alias g=gh; g pr merge 7" "alias g=gh\ng pr merge 7" "alias g=/opt/homebrew/bin/gh\nnice g pr merge 7" "alias h=gh g=h; g pr merge 7"
               "X=gh; alias g=$X; g pr merge 7" "bash -c 'alias g=gh\ng pr merge 7'" "alias n=nido; n land" "eval 'alias g=gh'; g pr merge 7"]]
    (is (some #(and (= :unread (:verb %)) (#{"g" "n"} (:part %))) (gate/acts cmd "/s")) cmd))
  (testing "or by a function that hands on what it is called with, or by gh's own alias"
    (doseq [cmd ["g(){ gh \"$@\"; }; g pr merge 7" "gh(){ command gh \"$@\"; }; gh pr merge 7" "function g { gh $*; }; g pr merge 7"
                 "gh alias set m 'pr merge'; gh m 7"]]
      (is (some :unread? (map #(assoc % :unread? (or (:unread? %) (= :unread (:verb %)))) (gate/acts cmd "/s"))) cmd)))
  (testing "an alias of another program, one never used, and a listing are none"
    (doseq [cmd ["alias ll='ls -l'; ll" "alias g=git; g status" "alias g=gh" "gh alias list"]]
      (is (= [] (gate/acts cmd "/s")) cmd))))

(def ^:private failing-hook "#!/bin/sh\necho \"always refused\"\nexit 1\n")

(defn- gate-run
  "`bb nido:commit:gate` on `input` as Claude Code runs it, in a container of nido's runtime — one
   holding the clutch's credentials where `secrets` names their directory."
  [input & [secrets]]
  (p/sh {:in (json/generate-string input) :extra-env (cond-> {"NIDO_RUNTIME" "1" "NIDO_CORE_WS" "" "NIDO_CORE_WORK" ""}
                                                       true (assoc "NIDO_SECRETS" (or secrets "")))}
        "bb" "--config" (str (fs/absolutize "bb.edn")) "nido:commit:gate"))

(deftest in-the-runtime-the-projects-hook-is-found-and-run
  ;; There every git nido runs is told core.hooksPath=/dev/null, so git's own hooks never run.
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (let [dir  (repo! tmp failing-hook)
            push (bash dir "jj git push -b b")]
        (testing "in the repository's own hooks directory"
          (let [r (gate-run push)]
            (is (= 2 (:exit r)) (str (:out r) (:err r)))
            (is (str/includes? (:err r) "always refused"))))
        (testing "where core.hooksPath puts it"
          (fs/move (fs/path dir ".git" "hooks") (fs/path dir ".git" "own-hooks"))
          (sh! dir "git" "config" "core.hooksPath" (str (fs/path dir ".git" "own-hooks")))
          (is (= 2 (:exit (gate-run push)))))
        (testing "a hooks directory that is configured and not there is said, never passed in silence"
          (sh! dir "git" "config" "core.hooksPath" "/nowhere/hooks")
          (let [r (gate-run push)
                o (json/parse-string (:out r) true)]
            (is (= 0 (:exit r)))
            (is (str/includes? (str (:systemMessage o)) "/nowhere/hooks"))
            (is (str/includes? (get-in o [:hookSpecificOutput :additionalContext]) "did not check"))
            (is (= "" (:out (gate-run (bash dir "jj log")))) "and only of a command that publishes")))
        (testing "a container holding the clutch's credentials runs no program of the repository's"
          (sh! dir "git" "config" "core.hooksPath" (str (fs/path dir ".git" "own-hooks")))
          (spit (str (fs/path dir ".git" "own-hooks" "commit-msg")) (str "#!/bin/sh\ntouch " tmp "/ran\nexit 1\n"))
          (let [r (gate-run push (str tmp))]
            (is (= 0 (:exit r)))
            (is (str/includes? (:out r) "holds the clutch's credentials"))
            (is (not (fs/exists? (fs/path tmp "ran")))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hook-that-cannot-be-run-is-said
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (let [dir (repo! tmp conventional-hook)]
        (fs/set-posix-file-permissions (fs/path dir ".git" "hooks" "commit-msg") "rw-r--r--")
        (is (nil? (gate/verdict (bash dir "jj git push -b b"))))
        (is (str/includes? (:unheld (gate/judgement (bash dir "jj git push -b b"))) "cannot be read and run"))
        (testing "nor one whose interpreter is not there: that is no rejection"
          (spit (str (fs/path dir ".git" "hooks" "commit-msg")) "#!/nowhere/sh\nexit 0\n")
          (fs/set-posix-file-permissions (fs/path dir ".git" "hooks" "commit-msg") "rwxr-xr-x")
          (is (nil? (gate/verdict (bash dir "jj git push -b b"))))
          (is (str/includes? (str (:unheld (gate/judgement (bash dir "jj git push -b b")))) "gave no answer"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-gate-that-could-not-ask-the-hook-says-so
  ;; r11-sessions N4: it let the command through in silence
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (let [dir  (repo! tmp conventional-hook)
            push (bash dir "jj git push -b b")]
        (testing "what the push would publish cannot be read"
          (with-redefs [gate/push-range (constantly nil)]
            (is (str/includes? (str (:unheld (gate/judgement push))) "could not be read"))))
        (testing "the gate itself fails"
          (with-redefs [gate/push-range (fn [& _] (throw (ex-info "torn" {})))]
            (is (str/includes? (str (:unheld (gate/judgement push))) "torn"))
            (fs/delete (fs/path dir ".git" "hooks" "commit-msg"))
            (is (nil? (gate/judgement push)) "a project with no hook has nothing to be told"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-push-is-refused-while-it-is-not-known-whether-there-is-a-hook
  ;; catchup5: a question git or jj left unanswered read as "this project has no hook", in silence
  (let [tmp (repo-copy! "Remove the note")]
    (try
      (let [dir   (repo! tmp failing-hook)
            push  (bash dir "jj git push -b b")
            call! launch/call!
            asked (fn [part answer]
                    (with-redefs [launch/call! (fn [argv opts] (if (some #{part} argv) answer (call! argv opts)))]
                      (gate/judgement push)))]
        (doseq [[part answer why] [["root" {:not-started true :message "the configuration the repository holds could not be read"} "could not be read"]
                                   ["core.hooksPath" {:timed-out true} "ran out of time"]
                                   ["core.hooksPath" {:exit 128 :out "" :err "fatal: bad config line 3"} "bad config line 3"]
                                   ["--git-common-dir" {:exit 128 :out "" :err "fatal: torn"} "torn"]]]
          (let [{:keys [blocked]} (asked part answer)]
            (is (str/includes? (str blocked) why) part)
            (is (str/includes? (str blocked) "is not known") part)))
        (testing "a configuration git cannot parse, for real, as the hook of a session runs"
          (spit (str (fs/path dir ".git" "config")) "[core\n" :append true)
          (let [r (gate-run push)]
            (is (= 2 (:exit r)) (str (:out r) (:err r)))
            (is (str/includes? (:err r) "is not known"))))
        (is (nil? (gate/judgement (bash dir "ls"))) "and only of a command that publishes"))
      (finally (fs/delete-tree tmp)))))

(deftest brians-session-setup-installs-the-hooks-its-checkout-carries
  ;; The step as brian's session.edn declares it, run in a jj workspace of a clone with no hooks.
  (let [tmp     (repo-copy! "Remove the note")
        command (->> (slurp "cutover/brian/brian/session.edn") edn/read-string :setup
                     (some #(when (= "git-hooks" (:name %)) (:command %))))]
    (try
      (let [dir  (repo! tmp nil)
            ws   (str (fs/path tmp "ws"))
            step #(sh! ws "sh" "-c" command)]
        (sh! dir "jj" "workspace" "add" "-r" "b" ws)
        (testing "a checkout that carries none is left alone"
          (step)
          (is (nil? (gate/commit-msg-hook ws))))
        (fs/create-dirs (fs/path ws "hooks" "git"))
        (spit (str (fs/path ws "hooks" "git" "commit-msg")) failing-hook)
        (step)
        (is (some? (gate/commit-msg-hook ws)))
        (is (= 2 (:exit (gate-run (bash ws "gh pr create --title 'Remove the note'")))))
        (testing "run again after the project changed it, it is the new one"
          (spit (str (fs/path ws "hooks" "git" "commit-msg")) "#!/bin/sh\nexit 0\n")
          (step)
          (is (= 0 (:exit (gate-run (bash ws "gh pr create --title 'Remove the note'")))))
          (is (= ["commit-msg"] (map fs/file-name (remove #(str/ends-with? (str %) ".sample")
                                                          (fs/list-dir (fs/path dir ".git" "hooks"))))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-command-nido-runs-as-a-job-is-refused-when-run-directly
  (let [tmp (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path tmp "projects" "p"))
      (spit (str (fs/path tmp "projects" "p" "session.edn"))
            (pr-str {:project-commands {:unit-tests {:cmd "bb ci:unit" :memory "8g"}
                                        :odd        {:cmd "x=1; bb odd" :memory "1g"}
                                        :script     {:cmd "./ci.sh" :memory "2g"}
                                        :spaced     {:cmd " make  test@all,x " :memory "2g"}
                                        :ci/slow    {:cmd "bb ci:slow" :memory "2g"}
                                        :light      {:cmd "bb lint"}}}))
      (with-redefs [core/nido-home (constantly (str tmp))
                    config/read-projects (constantly {"p" {:directory "/p"} "q" {:directory "/q"}})]
        (let [home    (fn [dir] (cond (str/starts-with? dir "/s") "p" (str/starts-with? dir "/q") "q"))
              refusal (fn [cmd & [cwd]] (gate/job-refusal {:tool_name "Bash" :cwd (or cwd "/s") :tool_input {:command cmd}} home))
              hook    (str/replace (#'gate/gate-command) #"printf '%s' \"\$i\" \| [^|]*bb .* nido:commit:gate" "echo reached")
              reached? (fn [cmd] (= "reached\n" (:out (p/sh {:in (json/generate-string {:tool_name "Bash" :tool_input {:command cmd}})}
                                                            "sh" "-c" hook))))]
          (is (= {:unit-tests ["bb" "ci:unit"] :script ["./ci.sh"] :spaced ["make" "test@all,x"] :ci/slow ["bb" "ci:slow"]}
                 (into {} (map (juxt :ref :words)) (get (commands/jobs) "p"))))
          (doseq [cmd ["bb ci:unit" "bb ci:unit --focus a.b-test --focus c" "timeout 500 bb ci:unit --focus x"
                       "cd sub && FOO=1 bb ci:unit 2>&1 | tail" "(sleep 1 && bb  ci:unit --focus x) > out"
                       "bash -c 'bb ci:unit --focus x'" "r=$(bb ci:unit --focus x)" "time nice -n 5 bb ci:unit"
                       "time -p bb ci:unit" "timeout $T bb ci:unit" "env A=1 bb ci:unit" "if bb ci:unit; then echo ok; fi"
                       "bash -c \"bb ci:unit --focus $X\"" "timeout 9 bash -lc 'cd sub && bb ci:unit'"
                       "jj desc -m \"$(cat <<'EOF'\nDon't x\nEOF\n)\" && bb ci:unit"
                       "jj desc -m \"$(cat <<-A <<B\nit's (\n\tA\na \"b\nB\n)\" && bb ci:unit --focus x"
                       "jj desc -m \"$(printf '%s' \"$(cat <<'E'\na \"b (it's\nE\n)\")\" && bb ci:unit"
                       "x=$(ls # don't\n) && bb ci:unit" "x=$(cat <<< \"it's\") && bb ci:unit"
                       "echo \"$((1<<3))\" && bb ci:unit" "x=$(((1 <<\n3) + 1)) && bb ci:unit"
                       "(cd /q/w && bb ci:unit); bb ci:unit" "cd /elsewhere && bash -c 'cd /s && bb ci:unit'"]]
            (is (str/includes? (str (refusal cmd)) "nido:run unit-tests -- <the same arguments>") cmd)
            (is (reached? cmd) (str "the hook starts the gate for: " cmd)))
          (doseq [cmd ["./ci.sh" "./ci.sh --fast" "cd sub && A=1 ./ci.sh" "nice timeout -k 5 500 ./ci.sh" "bash -c './ci.sh x'"]]
            (is (str/includes? (str (refusal cmd)) "nido:run script -- ") cmd)
            (is (reached? cmd) (str "the hook starts the gate for: " cmd)))
          (is (str/includes? (str (refusal "make test@all,x")) "nido:run spaced -- "))
          (is (str/includes? (str (refusal "bb ci:slow")) "nido:run ci/slow -- ") "a ref is named whole, as nido:run reads it")
          (doseq [cmd ["cat ./ci.sh" "grep x ./ci.sh" "timeout 5 grep -e bb ci:unit f" "time echo bb ci:unit"
                       "for i in 1 2; do echo bb ci:unit $i; done" "command -v ./ci.sh" "git add ./ci.sh"
                       "bb --config n/bb.edn nido:run unit-tests -- bb ci:unit" "bash run.sh ./ci.sh"
                       "bash -c 'cd /q/w && bb ci:unit'"
                       "bb ci:unit:list" "bb lint" "bb odd" "grep -rn 'bb ci:unit' docs" "echo bb ci:unit"
                       "bb --config n/bb.edn nido:run unit-tests -- --focus x"
                       "cat > notes.md <<'E'\nrun bb ci:unit first\nE" "jj desc -m \"$(cat <<'EOF'\nDon't\nbb ci:unit\nEOF\n)\""
                       "jj desc -m 'say bb ci:unit less'"]]
            (is (nil? (refusal cmd)) cmd))
          (is (nil? (refusal "bb ci:unit" "/elsewhere")) "outside every session")
          (is (nil? (refusal "cd /q/w && bb ci:unit")) "in another project's session")
          (is (nil? (gate/job-refusal {:tool_name "Bash" :cwd "/s" :tool_input {:command "bb ci:unit"}}
                                      (fn [_] (throw (ex-info "down" {})))))
              "it fails open")))
      (finally (fs/delete-tree tmp)))))
