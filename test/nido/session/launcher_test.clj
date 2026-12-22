(ns nido.session.launcher-test
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.design.check]
   [nido.platform.project]
   [nido.session.agent-guidance]
   [nido.session.launcher :as launcher]
   [nido.session.links :as links]
   [nido.session.state :as state]))

(def ^:private base-ctx
  {:session-name "doc-room"
   :project-name "brian"
   :worktree     "/tmp/wt"
   :source-dir   "/tmp/src"
   :app-port     4794
   :app-url      "http://doc-room.brian.localhost:4794"
   :nrepl-port   65250
   :pg-port      7194
   :profile      {:services :all}
   :links        []})

(deftest read-project-briefing-returns-brian-content
  (let [briefing (launcher/read-project-briefing "brian")]
    (is (some? briefing) "brian briefing resource should be present")
    (is (str/includes? briefing "datastar-dev")
        "briefing should mention the datastar-dev subagent")
    (is (str/includes? briefing "statechart-dev")
        "briefing should mention the statechart-dev subagent")
    (is (str/includes? briefing "test-dev")
        "briefing should mention the test-dev subagent")))

(deftest read-project-briefing-returns-nil-for-unknown-projects
  (is (nil? (launcher/read-project-briefing "no-such-project-xyz"))
      "unknown projects should resolve to nil, not throw")
  (is (nil? (launcher/read-project-briefing nil))
      "nil project-name should resolve to nil"))

(deftest render-context-embeds-project-briefing-when-provided
  (let [doc (@#'launcher/render-context
              (assoc base-ctx :project-briefing "## Project: brian\n\n…rules…\n"))]
    (testing "briefing section appears in the rendered CLAUDE.md"
      (is (str/includes? doc "## Project: brian"))
      (is (str/includes? doc "…rules…")))
    (testing "ordering: briefing sits between services and link tracker"
      (let [services-idx (str/index-of doc "## Services are already running")
            briefing-idx (str/index-of doc "## Project: brian")
            tracker-idx  (str/index-of doc "## Tracking session links")]
        (is (and services-idx briefing-idx tracker-idx))
        (is (< services-idx briefing-idx tracker-idx)
            "briefing should land after services and before link tracker")))))

(deftest render-context-pins-the-project-briefings-commands-to-the-sessions-clutch
  (let [doc (@#'launcher/render-context
              (assoc base-ctx :project-briefing (launcher/read-project-briefing "brian")))
        pinned (str (@#'launcher/clutch-env) "bb --config '")]
    (is (not (str/includes? doc "{{nido}}")) "no placeholder is left")
    (is (str/includes? doc (str pinned)) "the briefing's commands carry the session's clutch")
    (doseq [task ["nido:session:sync" "nido:session:down :project brian" "nido:session:status :project brian"]]
      (is (re-find (re-pattern (str (java.util.regex.Pattern/quote pinned) "[^']*bb\\.edn' "
                                    (java.util.regex.Pattern/quote task)))
                   doc)
          task))
    (is (not (re-find #"`bb (--config ~/Code/nido/bb\.edn )?nido:" doc))
        "no bare nido command is left in the briefing")))

(deftest agent-guidance-pins-its-lifecycle-commands-to-the-sessions-clutch
  (let [doc (#'nido.session.agent-guidance/render {:instance-id "brian--x" :worktree "/tmp/wt"})]
    (is (str/includes? doc (str (@#'launcher/clutch-env) "bb --config '")))
    (is (not (str/includes? doc "`bb nido:")) "no bare nido command")))

(deftest render-context-includes-shipping-doctrine
  (let [doc (@#'launcher/render-context base-ctx)]
    (testing "the condensed doctrine is present"
      (is (str/includes? doc "## Shipping doctrine"))
      (is (str/includes? doc "one claim")
          "should state the unit a batch asserts")
      (is (str/includes? doc "Layer:")
          "should name the trailer so commits carry it"))
    (testing "both axes point at their skill"
      (is (str/includes? doc "/stack")
          "vertical axis should cite /stack")
      (is (str/includes? doc "/spin-out")
          "horizontal axis should cite /spin-out"))
    (testing "the trailer vocabulary is spelled out"
      (is (str/includes? doc "mechanical"))
      (is (str/includes? doc "structural"))
      (is (str/includes? doc "behavioral")))
    (testing "layers are cut by level of abstraction, not sized to a reviewer"
      (is (str/includes? doc "level of abstraction"))
      (is (str/includes? doc "The level test")
          "a boundary has to name what the layer below provides")
      (is (str/includes? doc "does NOT decide how a change is layered")
          "reviewer attention is not the vertical cut's objective")
      (doseq [boundary ["Introduce, then remove"
                        "Refactor before change"
                        "Mechanical sweep apart"]]
        (is (str/includes? doc boundary)
            (str "a boundary that is not a level is named: " boundary))))
    (testing "the cut is drawn from the design's strata at stack time, never stated in the design"
      (is (str/includes? doc "The design names the **strata** a change touches"))
      (is (str/includes? doc "one layer per stratum the change writes in, floor first"))
      (is (str/includes? doc "the design states no cut"))
      (is (str/includes? doc "| **stratum** |")
          "the surviving word has its row beside the cut, which does not survive")
      (is (not (str/includes? doc "the intended layer cut"))
          "a design record is no longer told to carry the cut"))
    (testing "all four destinations are named"
      (is (str/includes? doc "this layer"))
      (is (str/includes? doc "another layer"))
      (is (str/includes? doc "spun out"))
      (is (str/includes? doc "declined")))
    (testing "ordering: doctrine sits before the lifecycle section"
      (let [doctrine-idx  (str/index-of doc "## Shipping doctrine")
            lifecycle-idx (str/index-of doc "## Lifecycle")]
        (is (and doctrine-idx lifecycle-idx))
        (is (< doctrine-idx lifecycle-idx)
            "doctrine must precede lifecycle")))))

(deftest render-context-separates-boundaries-that-survive-a-landing
  ;; Four things were all called a seam — a module boundary, a change's declared
  ;; incompleteness, a layer division and a landing — and two of them die at
  ;; /land while two survive it. A reviewer holding the wrong sense reads a
  ;; question about packaging as a question about the architecture, which is how
  ;; a note about where a module belongs became a park nobody could act on.
  (let [doc (@#'launcher/render-context base-ctx)]
    (testing "each boundary has its own word"
      (is (str/includes? doc "**boundary**"))
      (is (str/includes? doc "**seam**"))
      (is (str/includes? doc "**cut**"))
      (is (str/includes? doc "**phase**")))
    (testing "the rule that generates the table is stated, not just the table"
      (is (str/includes? doc "may never be the")
          "a word for something that dies at land time cannot name one that survives"))
    (testing "the fact the rule rests on is stated"
      (is (str/includes? doc "no layer boundary is ever a")
          "the collapse is why a cut costs only the review it is read in"))
    (testing "the injection-seam sense is named, not ignored"
      ;; The commonest use of the word in this codebase, and not the same thing
      ;; as a design record's :seams. Both survive a landing, so the rule above
      ;; permits the overlap — but a reader who is not told finds two meanings
      ;; and no notice that they are two.
      (is (str/includes? doc "**injection seam**")))
    (testing "and what follows for both review stages"
      (is (str/includes? doc "never blocks")
          "a concern about the cut alone must not gate a design round or a review"))))

(deftest render-context-includes-comment-doctrine
  (let [doc (@#'launcher/render-context base-ctx)]
    (testing "the summary states what a comment must CARRY, not only what it must not say"
      (is (str/includes? doc "## Comments"))
      (is (str/includes? doc "carrying what the code cannot"))
      (is (str/includes? doc "precision"))
      (is (str/includes? doc "intuition")))
    (testing "the abstraction test is present — the one rule that changes the code"
      (is (str/includes? doc "the abstraction is wrong")
          "an awkward interface comment must indict the abstraction, not the prose"))
    (testing "the repair scope is bounded in both directions"
      (is (str/includes? doc "What you touch, you own")
          "a change must fix the comments on the code it changed")
      (is (str/includes? doc "stop at the edge")
          "and must not sweep past it — the bound is what makes the rule safe"))
    (testing "the pointer resolves from any session, and names what reviews against it"
      (is (str/includes? doc "~/Code/nido/docs/reference/comments.md")
          "the doctrine lives in the root checkout, which is already on --add-dir")
      (is (str/includes? doc "lane-comments")))
    (testing "spelling stays the project's"
      (is (str/includes? doc "owns the spelling")))
    (testing "the briefing carries the summary, never the whole doctrine"
      ;; A regression here is silent and expensive: it inflates EVERY session's
      ;; context. The doctrine is ~200 lines; anything near that has been pasted.
      ;; The span ends at the NEXT doctrine section, not at "## Lifecycle" — a
      ;; sibling landing in between would otherwise be measured as this one.
      (let [start (str/index-of doc "## Comments")
            end   (str/index-of doc "## Commit messages and PR descriptions")]
        (is (and start end (< start end)))
        (is (< (count (str/split-lines (subs doc start end))) 45)
            "the comment section should be a pointer plus a summary")))))

(deftest render-context-includes-description-doctrine
  (let [doc (@#'launcher/render-context base-ctx)]
    (testing "the reachability test is stated, with the artifact that inverts it"
      (is (str/includes? doc "## Commit messages and PR descriptions"))
      (is (str/includes? doc "cannot get that")
          "the rule is about what a reader can reach, not about length")
      (is (str/includes? doc "one laptop's state directory")
          "the ledger is machine-local, so the body is the only durable copy —
           this is what stops 'do not repeat yourself' being applied to it"))
    (testing "the subject-line rules a writer cannot recover afterwards"
      (is (str/includes? doc "If applied, this commit will"))
      (is (str/includes? doc "never past 72")))
    (testing "the subject's form defers to the project's convention"
      (is (str/includes? doc "The subject's form is the project's"))
      (is (str/includes? doc "commit gate")))
    (testing "narration is evicted, but a rejected alternative is not"
      (is (str/includes? doc "never your route to it"))
      (is (str/includes? doc "MERITS")
          "an alternative rejected on the merits is design, not history"))
    (testing "the budget is a smell, and an overrun can indict the batch"
      (is (str/includes? doc "never truncate")
          "the budget is a smell — an overrun is re-read, not cut to fit")
      (is (str/includes? doc "too big")
          "an undescribable change is a /stack finding, not a prose finding"))
    (testing "the pointer resolves from any session, and the gap is stated"
      (is (str/includes? doc "~/Code/nido/docs/reference/descriptions.md")
          "the doctrine lives in the root checkout, which is already on --add-dir")
      (is (str/includes? doc "Nothing\nchecks it")
          "no lane and no gate — the briefing must say so rather than imply cover"))
    (testing "the briefing carries the summary, never the whole doctrine"
      (let [start (str/index-of doc "## Commit messages and PR descriptions")
            end   (str/index-of doc "## Lifecycle")]
        (is (and start end (< start end)))
        (is (< (count (str/split-lines (subs doc start end))) 45)
            "the description section should be a pointer plus a summary")))))

(deftest render-context-names-the-test-verb
  (doseq [ctx [base-ctx (assoc base-ctx :profile {:services :none} :app-port nil :nrepl-port nil :pg-port nil)]]
    (let [doc (@#'launcher/render-context ctx)]
      (is (str/includes? doc "Run a full test suite through nido's test verb — `")
          "every session is told to run full suites through the slot")
      (is (str/includes? doc (str "`" (@#'launcher/nido-task "nido:test") " -- <command>`"))
          "pinned to the session's clutch, as every command the briefing gives [session-home-names-its-clutch]")
      (is (not (str/includes? doc "`nido test")) "never the bare wrapper, which reads the agent's NIDO_HOME"))))

(deftest render-context-says-what-memory-a-job-may-hold
  ;; Reported from clutch brian: two slices each lost a job to its cap by running checks in parallel.
  (with-redefs [admission/job-cap-bytes (constantly (* 12 1024 1024 1024))]
    (let [doc (@#'launcher/render-context base-ctx)]
      (is (str/includes? doc "share one memory cap of 12 GiB"))
      (is (str/includes? doc "one at a time, never in parallel"))))
  (with-redefs [admission/job-cap-bytes (constantly nil)]
    (is (not (str/includes? (@#'launcher/render-context base-ctx) "## Memory"))
        "a host that caps no job is not said to")))

(deftest render-context-omits-section-when-briefing-absent
  (let [doc (@#'launcher/render-context (assoc base-ctx :project-briefing nil))]
    (is (not (str/includes? doc "## Project: brian"))
        "no project section header when briefing is nil")
    (is (str/includes? doc "## Tracking session links")
        "the link tracker should still render")))

(deftest render-context-omits-section-when-briefing-blank
  (let [doc (@#'launcher/render-context (assoc base-ctx :project-briefing "   "))]
    (is (not (str/includes? doc "## Project:"))
        "whitespace-only briefing should be treated like nil")))

(deftest render-context-services-active-for-various-profile-shapes
  (testing ":all profile renders full-services briefing"
    (let [doc (@#'launcher/render-context (assoc base-ctx :profile {:services :all}))]
      (is (str/includes? doc "## Services are already running"))
      (is (not (str/includes? doc "## Lite session")))))
  (testing "vector allowlist with entries renders full-services briefing"
    (let [doc (@#'launcher/render-context
                (assoc base-ctx :profile {:services [:postgresql :process]}))]
      (is (str/includes? doc "## Services are already running"))
      (is (not (str/includes? doc "## Lite session")))))
  (testing "nil profile (legacy session pre-profile.edn) is treated as active"
    (let [doc (@#'launcher/render-context (assoc base-ctx :profile nil))]
      (is (str/includes? doc "## Services are already running"))
      (is (not (str/includes? doc "## Lite session")))))
  (testing "empty vector is a lite session"
    (let [doc (@#'launcher/render-context (assoc base-ctx :profile {:services []}))]
      (is (str/includes? doc "## Lite session"))
      (is (not (str/includes? doc "## Services are already running"))))))

;; ---------------------------------------------------------------------------
;; Session-home .claude composition (project entries + nido native skills/agents)
;; ---------------------------------------------------------------------------

(defn- fake-session-home!
  "A session home with the `worktree` symlink the launcher relies on, plus a
   worktree `.claude` holding one skill, one agent and one plain settings file.
   Returns the {:home :wt} paths."
  [tmp]
  (let [home (fs/path tmp "home")
        wt   (fs/path tmp "wt")]
    (spit (str (fs/path (doto (fs/path wt ".claude") fs/create-dirs) "settings.json")) "{}")
    (fs/create-dirs (fs/path wt ".claude" "skills" "e2e"))
    (spit (str (fs/path wt ".claude" "skills" "e2e" "SKILL.md")) "project e2e")
    (fs/create-dirs (fs/path wt ".claude" "agents"))
    (spit (str (fs/path wt ".claude" "agents" "lane-malli.md")) "project lane-malli")
    (fs/create-dirs home)
    (fs/create-sym-link (fs/path home "worktree") (str wt))
    {:home home :wt wt}))

(defn- native-skill! [tmp nm body]
  (let [d (fs/path tmp "nido" "skills" nm)]
    (fs/create-dirs d)
    (spit (str (fs/path d "SKILL.md")) body)
    (str d)))

(defn- native-agent! [tmp nm body]
  (let [d (fs/path tmp "nido" "agents")]
    (fs/create-dirs d)
    (spit (str (fs/path d nm)) body)
    (str (fs/path d nm))))

(deftest compose-claude-dir-merges-project-and-nido-entries
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [{:keys [home]} (fake-session-home! tmp)
            skill (native-skill! tmp "local-ci" "nido local-ci")
            agent (native-agent! tmp "lane-comments.md" "nido lane-comments")]
        (@#'launcher/compose-claude-dir! (str home) {"skills" [skill] "agents" [agent]})

        (testing ".claude is a real directory, not a symlink"
          (is (fs/directory? (fs/path home ".claude")))
          (is (not (fs/sym-link? (fs/path home ".claude")))))
        (testing "unmerged entries link straight through and resolve"
          (is (= "{}" (slurp (str (fs/path home ".claude" "settings.json"))))))
        (testing "skills/ merges the project's with nido's natives"
          (is (= "project e2e"
                 (slurp (str (fs/path home ".claude" "skills" "e2e" "SKILL.md")))))
          (is (= "nido local-ci"
                 (slurp (str (fs/path home ".claude" "skills" "local-ci" "SKILL.md"))))))
        (testing "agents/ is merged the same way, not re-exposed as one symlink"
          (is (fs/directory? (fs/path home ".claude" "agents")))
          (is (not (fs/sym-link? (fs/path home ".claude" "agents"))))
          (is (= "project lane-malli"
                 (slurp (str (fs/path home ".claude" "agents" "lane-malli.md")))))
          (is (= "nido lane-comments"
                 (slurp (str (fs/path home ".claude" "agents" "lane-comments.md")))))))
      (finally (fs/delete-tree tmp)))))

(deftest compose-claude-dir-injects-agents-into-a-project-with-none
  ;; The claim the merge exists for: a nido-owned reviewer reaches a project
  ;; that ships no agents of its own (babel, fukan) without that project
  ;; carrying a copy of it.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [home  (fs/path tmp "home")
            wt    (fs/path tmp "wt")
            agent (native-agent! tmp "lane-comments.md" "nido lane-comments")]
        (fs/create-dirs (fs/path wt ".claude"))          ; a .claude with no agents/ at all
        (fs/create-dirs home)
        (fs/create-sym-link (fs/path home "worktree") (str wt))

        (@#'launcher/compose-claude-dir! (str home) {"agents" [agent]})

        (is (= "nido lane-comments"
               (slurp (str (fs/path home ".claude" "agents" "lane-comments.md")))))
        (testing "the project's tree gains nothing — the injection is composition-only"
          (is (not (fs/exists? (fs/path wt ".claude" "agents"))))))
      (finally (fs/delete-tree tmp)))))

(deftest compose-claude-dir-rebuild-preserves-project-source
  ;; CRITICAL: a rebuild must NEVER follow a symlink into the worktree and
  ;; destroy the project's real .claude. Two shapes can point there — `.claude`
  ;; itself, when a session home still carries the single-symlink form, and
  ;; every entry of a merged subdir. So this composes from that form, composes
  ;; again, and asserts the project's own skills AND agents survived both.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [{:keys [home wt]} (fake-session-home! tmp)
            skill   (native-skill! tmp "local-ci" "nido")
            agent   (native-agent! tmp "lane-comments.md" "nido")
            natives {"skills" [skill] "agents" [agent]}]
        ;; old form: .claude is a single symlink into the worktree
        (fs/delete-tree (fs/path home ".claude"))
        (fs/create-sym-link (fs/path home ".claude") "worktree/.claude")

        (@#'launcher/compose-claude-dir! (str home) natives)   ; convert
        (@#'launcher/compose-claude-dir! (str home) natives)   ; rebuild

        (testing "the worktree's real .claude survived both rebuilds"
          (is (= "project e2e"
                 (slurp (str (fs/path wt ".claude" "skills" "e2e" "SKILL.md")))))
          (is (= "project lane-malli"
                 (slurp (str (fs/path wt ".claude" "agents" "lane-malli.md"))))))
        (testing "composed entries still resolve after the rebuild"
          (is (fs/exists? (fs/path home ".claude" "skills" "local-ci" "SKILL.md")))
          (is (fs/exists? (fs/path home ".claude" "agents" "lane-comments.md")))
          (is (= "project lane-malli"
                 (slurp (str (fs/path home ".claude" "agents" "lane-malli.md")))))))
      (finally (fs/delete-tree tmp)))))

(deftest boundary-hook-lands-in-the-home-not-the-worktree
  ;; A worktree that is a symlink to its source checkout carries the checkout's
  ;; own settings.local.json, and compose links it into the home. Written
  ;; through that link, the hook would run for every agent started in the
  ;; checkout and the checkout's own settings would be gone.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [{:keys [home wt]} (fake-session-home! tmp)
            own-path (str (fs/path wt ".claude" "settings.local.json"))
            own      {:permissions {:allow ["Bash(bb nido:test)"]}}
            composed (fs/path home ".claude" "settings.local.json")]
        (spit own-path (json/generate-string own))
        (@#'launcher/compose-claude-dir! (str home) {})
        (is (fs/sym-link? composed) "precondition: compose linked the checkout's file")

        (@#'launcher/ensure-session-hooks! (str home))

        (testing "the checkout's file is untouched"
          (is (= own (json/parse-string (slurp own-path) true))))
        (testing "the home holds a real file carrying the checkout's settings and the hook"
          (let [s (json/parse-string (slurp (str composed)) true)]
            (is (not (fs/sym-link? composed)))
            (is (= (get-in own [:permissions :allow]) (get-in s [:permissions :allow]))
                "the checkout's own permissions stay; the baseline adds its mode beside them")
            (is (some #{(str "cd '" home "' 2>/dev/null || exit 0; " (#'launcher/clutch-env) "bb nido:boundary")}
                      (map #(get-in % [:hooks 0 :command]) (get-in s [:hooks :Stop])))))))
      (finally (fs/delete-tree tmp)))))

(deftest boundary-hook-gives-a-fresh-home-a-file-of-its-own
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [{:keys [home]} (fake-session-home! tmp)]
        (@#'launcher/compose-claude-dir! (str home) {})
        (@#'launcher/ensure-session-hooks! (str home))
        (let [s (json/parse-string
                 (slurp (str (fs/path home ".claude" "settings.local.json"))) true)]
          (testing "the home carries the launch baseline"
            (is (= "auto" (get-in s [:permissions :defaultMode])))
            (is (= "none" (get-in s [:worktree :bgIsolation])))
            (is (= "accept" (:crossSessionInbound s))))
          (is (= [(str "cd '" home "' 2>/dev/null || exit 0; " (#'launcher/clutch-env) "bb nido:session:hook Stop")
                  (str "cd '" home "' 2>/dev/null || exit 0; " (#'launcher/clutch-env) "bb nido:boundary")]
                 (map #(get-in % [:hooks 0 :command]) (get-in s [:hooks :Stop])))
              "the session hook and the boundary hook, once each")
          (testing "the commit gate runs on every Bash call an agent in the home makes"
            (is (= ["Bash"] (map :matcher (get-in s [:hooks :PreToolUse]))))
            (is (str/includes? (get-in s [:hooks :PreToolUse 0 :hooks 0 :command])
                               "nido:commit:gate")))))
      (finally (fs/delete-tree tmp)))))

(deftest nido-native-entries-skips-mirrored-symlinks-and-wrong-shapes
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [src   (fs/path tmp "nido")
            other (fs/path tmp "elsewhere")]
        (fs/create-dirs other)
        (spit (str (fs/path other "mirrored.md")) "project agent")
        ;; skills/: a native dir, a mirrored symlink, and a stray loose file
        (fs/create-dirs (fs/path src ".claude" "skills" "local-ci"))
        (fs/create-sym-link (fs/path src ".claude" "skills" "mirrored") (str other))
        (spit (str (fs/path src ".claude" "skills" "README.md")) "not a skill")
        ;; agents/: a native file, a mirrored symlink, and a stray directory
        (fs/create-dirs (fs/path src ".claude" "agents"))
        (spit (str (fs/path src ".claude" "agents" "lane-comments.md")) "nido")
        (fs/create-sym-link (fs/path src ".claude" "agents" "mirrored.md")
                            (str (fs/path other "mirrored.md")))
        (fs/create-dirs (fs/path src ".claude" "agents" "scratch"))

        (with-redefs [core/nido-source-dir (constantly (str src))]
          (testing "a skill is a real directory — mirrors and loose files are skipped"
            (let [dirs (@#'launcher/nido-native-entries "skills" fs/directory?)]
              (is (= 1 (count dirs)))
              (is (str/includes? (first dirs) "local-ci"))))
          (testing "an agent is a real file — mirrors and stray dirs are skipped"
            (let [files (@#'launcher/nido-native-entries "agents" fs/regular-file?)]
              (is (= 1 (count files)))
              (is (str/includes? (first files) "lane-comments.md"))))
          (testing "a subdir nido does not have yields no natives, not a throw"
            (is (= [] (@#'launcher/nido-native-entries "commands" fs/regular-file?))))))
      (finally (fs/delete-tree tmp)))))

(deftest agent-definition-requires-frontmatter-that-names-an-agent
  ;; nido/.claude/agents holds `architect.md`, a prompt with no frontmatter at
  ;; all. Injecting it would put an entry in every project's composed roster
  ;; that no session can dispatch, so "is a file" is not the selection rule —
  ;; "defines an agent" is.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [dir (fs/path tmp "agents")]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "defines.md"))
              "---\nname: lane-x\ndescription: \"x\"\n---\n\n# Lane\n")
        (spit (str (fs/path dir "prose.md")) "# Architect\n\nYou are an architect.\n")
        (spit (str (fs/path dir "unnamed.md")) "---\ndescription: \"no name key\"\n---\n")
        (spit (str (fs/path dir "unterminated.md")) "---\nname: lane-y\n")
        (fs/create-dirs (fs/path dir "a-directory"))

        (is (@#'launcher/agent-definition? (fs/path dir "defines.md")))
        (testing "a prose document with no frontmatter defines nothing"
          (is (not (@#'launcher/agent-definition? (fs/path dir "prose.md")))))
        (testing "frontmatter without a name registers nothing"
          (is (not (@#'launcher/agent-definition? (fs/path dir "unnamed.md")))))
        (testing "an unterminated block is not frontmatter"
          (is (not (@#'launcher/agent-definition? (fs/path dir "unterminated.md")))))
        (testing "a directory is never an agent"
          (is (not (@#'launcher/agent-definition? (fs/path dir "a-directory"))))))
      (finally (fs/delete-tree tmp)))))

(deftest nido-native-entries-injects-only-files-that-define-an-agent
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [src (fs/path tmp "nido")]
        (fs/create-dirs (fs/path src ".claude" "agents"))
        (spit (str (fs/path src ".claude" "agents" "lane-comments.md"))
              "---\nname: lane-comments\ndescription: \"c\"\n---\n")
        (spit (str (fs/path src ".claude" "agents" "architect.md"))
              "# Architect\n\nYou are a systems architect.\n")
        (with-redefs [core/nido-source-dir (constantly (str src))]
          (let [files (@#'launcher/nido-native-entries
                       "agents" @#'launcher/agent-definition?)]
            (is (= 1 (count files)))
            (is (str/includes? (first files) "lane-comments.md")))))
      (finally (fs/delete-tree tmp)))))

(deftest compose-claude-dir-native-wins-on-name-clash
  ;; A nido native sharing a name with one of the project's: the native wins and
  ;; compose must NOT throw (a throw would be swallowed by write-artifacts! and
  ;; leave the session with no composed .claude at all).
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [{:keys [home wt]} (fake-session-home! tmp)
            skill (native-skill! tmp "e2e" "nido e2e")
            agent (native-agent! tmp "lane-malli.md" "nido lane-malli")]
        (is (nil? (@#'launcher/compose-claude-dir!
                   (str home) {"skills" [skill] "agents" [agent]}))
            "compose returns without throwing on a name clash")
        (testing "the nido native wins the shared name, in both merged subdirs"
          (is (= "nido e2e"
                 (slurp (str (fs/path home ".claude" "skills" "e2e" "SKILL.md")))))
          (is (= "nido lane-malli"
                 (slurp (str (fs/path home ".claude" "agents" "lane-malli.md"))))))
        (testing "the project's own sources are untouched"
          (is (= "project e2e"
                 (slurp (str (fs/path wt ".claude" "skills" "e2e" "SKILL.md")))))
          (is (= "project lane-malli"
                 (slurp (str (fs/path wt ".claude" "agents" "lane-malli.md")))))))
      (finally (fs/delete-tree tmp)))))

;; ---------------------------------------------------------------------------
;; Workstream line in the briefing
;; ---------------------------------------------------------------------------

(deftest render-context-includes-workstream-line-when-present
  (let [doc (@#'launcher/render-context
              (assoc base-ctx
                     :workstream-id "ws-2026-06-08-brian-impl-br-4659-abc123"
                     :br-id "BR-4659"))]
    (testing "workstream line appears in the rendered CLAUDE.md"
      (is (str/includes? doc "ws-2026-06-08-brian-impl-br-4659-abc123")
          "workstream-id should appear in the briefing"))
    (testing "br-id is rendered in parentheses after the workstream-id"
      (is (str/includes? doc "BR-4659")
          "br-id should appear in the briefing"))
    (testing "workstream line format matches expected pattern"
      (is (str/includes? doc "- workstream: ws-2026-06-08-brian-impl-br-4659-abc123 (BR-4659)")
          "line should be '- workstream: <ws-id> (<br-id>)'"))))

(deftest render-context-includes-workstream-line-without-br-id
  (let [doc (@#'launcher/render-context
              (assoc base-ctx
                     :workstream-id "ws-2026-06-08-brian-impl-abc123"))]
    (testing "workstream line appears even without br-id"
      (is (str/includes? doc "- workstream: ws-2026-06-08-brian-impl-abc123")
          "workstream-id should appear without a br suffix"))))

(deftest render-context-omits-workstream-line-when-absent
  (let [doc (@#'launcher/render-context base-ctx)]
    (testing "no workstream line for human/non-run sessions"
      (is (not (str/includes? doc "workstream:"))
          "no workstream line should appear when workstream-id is nil"))))

;; ---------------------------------------------------------------------------
;; .mcp.json composition: repo-declared + registry-declared + session postgres
;; ---------------------------------------------------------------------------

(defn- write-worktree-mcp!
  "Materialise a `<worktree>/.mcp.json` and return the worktree path."
  [wt servers]
  (fs/create-dirs wt)
  (spit (str (fs/path wt ".mcp.json"))
        (json/generate-string {:mcpServers servers}))
  (str wt))

(def ^:private chiasmus-entry
  {:chiasmus {:type "stdio" :command "npx" :args ["-y" "chiasmus"]}})

(defn- with-registry
  "Run f with projects.edn stubbed to a single project carrying `extra`."
  [extra f]
  (with-redefs [config/read-projects
                (constantly {"brian" (merge {:directory "/tmp/src"} extra)})]
    (f)))

(deftest mcp-config-merges-repo-registry-and-session-postgres
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt (write-worktree-mcp!
                (fs/path tmp "wt")
                {:chrome-devtools {:command "npx" :args ["-y" "chrome-devtools-mcp@latest"]}
                 ;; the repo's postgres points at the shared template port
                 :postgres        {:command "npx" :args ["-y" "pg" "postgresql://u:p@localhost:5433/brian"]}})]
        (with-registry
          {:mcp-servers chiasmus-entry}
          (fn []
            (let [servers (:mcpServers (@#'launcher/mcp-config
                                        "brian" wt
                                        {:db-name "d" :db-user "u" :db-password "p"} 6145))]
              (testing "servers the repo commits pass through"
                (is (= "npx" (get-in servers [:chrome-devtools :command]))))
              (testing "servers the nido registry declares are added"
                (is (= ["-y" "chiasmus"] (get-in servers [:chiasmus :args]))))
              (testing "the repo's stale postgres is replaced by this session's"
                (is (re-find #"localhost:6145/d"
                             (last (get-in servers [:postgres :args])))))))))
      (finally (fs/delete-tree tmp)))))

(deftest mcp-config-keeps-other-servers-when-session-has-no-postgres
  ;; A lite/no-DB session used to get no .mcp.json at all, losing every server.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt (write-worktree-mcp! (fs/path tmp "wt")
                                    {:chrome-devtools {:command "npx"}})]
        (with-registry
          {:mcp-servers chiasmus-entry}
          (fn []
            (let [servers (:mcpServers (@#'launcher/mcp-config "brian" wt nil nil))]
              (is (contains? servers :chiasmus))
              (is (contains? servers :chrome-devtools))
              (testing "no postgres entry is invented without a port"
                (is (not (contains? servers :postgres))))))))
      (finally (fs/delete-tree tmp)))))

(deftest mcp-config-nil-when-no-server-is-declared
  (let [tmp (fs/create-temp-dir)]
    (try
      (fs/create-dirs (fs/path tmp "wt"))
      (with-registry {} (fn []
                          (is (nil? (@#'launcher/mcp-config
                                     "brian" (str (fs/path tmp "wt")) nil nil)))))
      (finally (fs/delete-tree tmp)))))

(deftest mcp-config-survives-a-malformed-repo-mcp-json
  ;; session:up must not die because the project repo shipped broken JSON.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt (fs/path tmp "wt")]
        (fs/create-dirs wt)
        (spit (str (fs/path wt ".mcp.json")) "{not json")
        (with-registry
          {:mcp-servers chiasmus-entry}
          (fn []
            (let [servers (:mcpServers (@#'launcher/mcp-config "brian" (str wt) nil nil))]
              (is (= #{:chiasmus} (set (keys servers))))))))
      (finally (fs/delete-tree tmp)))))

(deftest mcp-config-registry-wins-over-repo-on-name-clash
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt (write-worktree-mcp! (fs/path tmp "wt")
                                    {:chiasmus {:command "stale"}})]
        (with-registry
          {:mcp-servers chiasmus-entry}
          (fn []
            (let [servers (:mcpServers (@#'launcher/mcp-config "brian" wt nil nil))]
              (is (= "npx" (get-in servers [:chiasmus :command])))))))
      (finally (fs/delete-tree tmp)))))

(deftest write-session-mcp-writes-to-the-sessions-own-path
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-home (constantly tmp)]
        (with-registry
          {}
          (fn []
            (let [path (launcher/write-session-mcp!
                        "brian" "sess" "/nonexistent-wt"
                        {:db-name "d" :db-user "u" :db-password "p"} 5599)]
              (is (= (launcher/session-mcp-path "brian" "sess") path))
              (is (fs/exists? path))
              (let [cfg  (json/parse-string (slurp path) keyword)
                    conn (-> cfg :mcpServers :postgres :args last)]
                (is (re-find #"localhost:5599/d" conn)))))))
      (finally (fs/delete-tree tmp)))))

(deftest sessions-sharing-a-runtime-keep-their-own-mcp-config
  ;; Two sessions on one runtime share its database, but each worktree commits
  ;; its own servers: neither session's launch input may overwrite the other's.
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt-a (write-worktree-mcp! (fs/path tmp "a") {:only-a {:command "a"}})
            wt-b (write-worktree-mcp! (fs/path tmp "b") {:only-b {:command "b"}})
            pg   {:db-name "d" :db-user "u" :db-password "p"}]
        (with-redefs [core/nido-home (constantly (str tmp))]
          (with-registry
            {}
            (fn []
              (let [pa (launcher/write-session-mcp! "brian" "a" wt-a pg 5599)
                    pb (launcher/write-session-mcp! "brian" "b" wt-b pg 5599)
                    servers #(set (keys (:mcpServers (json/parse-string (slurp %) keyword))))]
                (is (not= pa pb))
                (is (= #{:only-a :postgres} (servers pa)))
                (is (= #{:only-b :postgres} (servers pb))))))))
      (finally (fs/delete-tree tmp)))))

(deftest write-session-mcp-writes-registry-servers-without-pg
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-home (constantly tmp)]
        (with-registry
          {:mcp-servers chiasmus-entry}
          (fn []
            (let [path (launcher/write-session-mcp!
                        "brian" "sess" "/nonexistent-wt" nil nil)]
              (is (some? path) "a DB-less session still needs its other servers")
              (let [cfg (json/parse-string (slurp path) keyword)]
                (is (contains? (:mcpServers cfg) :chiasmus)))))))
      (finally (fs/delete-tree tmp)))))

(deftest write-session-mcp-noop-when-nothing-to-write
  (with-redefs [core/nido-home (constantly "/never")]
    (with-registry
      {}
      (fn []
        (is (nil? (launcher/write-session-mcp!
                   "brian" "y" "/nonexistent-wt" nil nil)))
        (is (nil? (launcher/write-session-mcp!
                   "brian" "y" "/nonexistent-wt" {:db-name "d"} nil)))))))

(deftest a-session-left-with-no-server-keeps-no-mcp-config
  ;; Written while its runtime had a database; restarted lite, it names no server. The config the
  ;; launches read must go, not keep the database the runtime no longer provides.
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-home (constantly tmp)]
        (with-registry
          {}
          (fn []
            (let [path (launcher/write-session-mcp! "brian" "s" "/nonexistent-wt"
                                                    {:db-name "d" :db-user "u" :db-password "p"} 5599)]
              (is (fs/exists? path))
              (is (nil? (launcher/write-session-mcp! "brian" "s" "/nonexistent-wt" nil nil)))
              (is (not (fs/exists? path)))))))
      (finally (fs/delete-tree tmp)))))

;; ---------------------------------------------------------------------------
;; Worktree-native briefing prose + session-briefing extraction
;; ---------------------------------------------------------------------------

(deftest briefing-prose-is-worktree-native
  (let [s (#'launcher/render-context
           {:project-name "brian" :session-name "fix/x"
            :worktree "/wt" :source-dir "/wt"
            :nrepl-port 5000 :app-port 6000 :pg-port 5599
            :profile {:services :all} :links [] :project-briefing nil})]
    (is (re-find #"Services are already running" s))   ; services note kept
    (is (re-find #"session:status" s))                 ; lifecycle folded in
    (is (not (re-find #"session.home" s)))             ; matches "session home" & "session-home"
    (is (not (re-find #"cd worktree" s)))))

(deftest jj-workspace-briefing-warns-off-bare-git-and-maps-to-jj
  (let [s (@#'launcher/render-edit-location :jj-workspace "/wt")]
    (testing "tells the agent bare git is wrong here"
      (is (re-find #"(?i)do not use bare `?git`?" s))
      (is (re-find #"parent source repo" s)))
    (testing "gives the jj file show mapping that was missing"
      (is (re-find #"jj file show -r <rev> <path>" s))
      (is (re-find #"NOT `git show <rev>:<path>`" s)))))

(deftest jj-workspace-briefing-warns-off-bare-gh-and-derives-the-slug
  ;; Bare `gh` fails from a non-colocated jj workspace the same way bare `git`
  ;; does, and nido has no env-injection point for a spawned agent — so the
  ;; briefing is where an ad-hoc `gh` call gets taught to pass -R.
  (let [s (@#'launcher/render-edit-location :jj-workspace "/wt")]
    (testing "names the failure mode"
      (is (re-find #"(?i)bare `?gh`?" s))
      (is (re-find #"not a git repository" s)))
    (testing "gives the slug derivation and the -R rule"
      (is (re-find #"jj git remote list" s))
      (is (str/includes? s "-R \"$SLUG\"")))
    (testing "warns that PR-resolving subcommands also need an explicit number"
      (is (re-find #"view.*edit.*ready.*merge" s))
      (is (re-find #"argument required when using the --repo flag" s)))
    (testing "repeats that shell variables do not persist between commands"
      (is (re-find #"(?i)do not persist between commands" s)))))

(deftest session-briefing-returns-rendered-string
  ;; session-briefing wires persisted state -> render-context. Stub the reads
  ;; it actually uses, matched to the real session.edn structure that
  ;; rerender-briefing! reads: {:context {:session {:project-dir …}
  ;;                                      :repl {:port …} :app {:port …}
  ;;                                      :pg {:port …}}}.
  (with-redefs [state/read-session        (fn [_id] {:context {:session {:project-dir "/wt"}
                                                               :repl {:port 5000}
                                                               :app  {:port 6000}
                                                               :pg   {:port 5599}}})
                links/read-links          (fn [_id] [])
                launcher/read-project-briefing (fn [_] nil)]
    (is (string? (launcher/session-briefing "brian" "fix/x" "brian--x")))))

(deftest a-joiner-is-told-to-load-its-changes-from-its-own-working-copy
  ;; b joined the runtime a started: the JVM's classpath is a's working copy, so a `:reload` would
  ;; load a's file. b's briefing says how to load its own; a's, whose copy the JVM runs, does not.
  (let [rt {:project-dir "/wt-a" :members {"/wt-a" "a" "/wt-b" "b"}
            :context {:session {:project-dir "/wt-a"} :repl {:port 5000}}}]
    (with-redefs [state/read-session             (fn [_id] rt)
                  links/read-links               (fn [_id] [])
                  launcher/read-project-briefing (fn [_] nil)]
      (let [b (launcher/session-briefing "brian" "b" "brian--ws")
            a (launcher/session-briefing "brian" "a" "brian--ws")]
        (is (str/includes? b "(load-file \"/wt-b/"))
        (is (str/includes? b "started in /wt-a"))
        (is (not (str/includes? a "Loading your changes"))))
      (testing "a worktree-cwd launch on the shared runtime is told too"
        (is (str/includes? (launcher/live-services-prompt "brian--ws" nil) "(load-file"))
        (is (str/includes? (launcher/live-services-prompt "brian--ws" "/wt-b") "(load-file \"/wt-b/")
            "by its own working copy's path when it is given")
        (is (not (str/includes? (launcher/live-services-prompt "brian--ws" "/wt-a") "load-file"))
            "and not at all when its copy is the one the JVM runs out of")))
    (with-redefs [state/read-session (fn [_id] (assoc rt :members {"/wt-a" "a"}))]
      (is (not (str/includes? (launcher/live-services-prompt "brian--ws" nil) "load-file"))
          "nothing to say while the JVM's own working copy is the only one on it"))))

(defn- nido-task
  "A nido task run under nido's own bb.edn — the one form that resolves from a working copy of
   any project, whose own bb.edn has no nido tasks."
  [task]
  (str "bb --config '" (fs/path (core/nido-source-dir) "bb.edn") "' " task))

(deftest a-session-on-a-checkout-runtime-is-told-to-sync
  ;; The runtime runs out of its own checkout, the merge of every member's working copy: every
  ;; member, the one that started it included, is told to sync, and nobody to load-file.
  (let [rt {:project-dir "/state/rt/checkout" :checkout "/state/rt/checkout"
            :members {"/wt-a" "a" "/wt-b" "b"}
            :context {:session {:project-dir "/state/rt/checkout"} :repl {:port 5000}}}]
    (with-redefs [state/read-session             (fn [_id] rt)
                  links/read-links               (fn [_id] [])
                  launcher/read-project-briefing (fn [_] nil)]
      (doseq [who ["a" "b"]]
        (let [b (launcher/session-briefing "brian" who "brian--ws")]
          (is (str/includes? b (nido-task "nido:session:sync")))
          (is (not (str/includes? b "load-file")))))
      (is (str/includes? (launcher/live-services-prompt "brian--ws" "/wt-a")
                         (nido-task "nido:session:sync")))
      (is (not (str/includes? (launcher/live-services-prompt "brian--ws" "/wt-a") "load-file")))
      (testing "the link and lifecycle verbs it hands the session resolve without nido's shell function"
        (let [b (launcher/session-briefing "brian" "a" "brian--ws")]
          (doseq [task ["nido:session:link:add" "nido:session:link:list" "nido:session:status"
                        "nido:session:destroy"]]
            (is (str/includes? b (nido-task task)) task))
          (is (not (re-find #"`nido session:" b))))))))

(deftest rerender-briefing-writes-claude-and-agents-files
  (let [tmp  (fs/create-temp-dir)
        home (fs/path tmp "home")
        wt   (fs/path tmp "wt")]
    (try
      (fs/create-dirs home)
      (fs/create-dirs wt)
      (with-redefs [state/session-home-dir       (fn [_project _session] (str home))
                    state/read-session           (fn [_id] {:context {:session {:project-dir (str wt)}
                                                                      :repl    {:port 5000}
                                                                      :app     {:port 6000}
                                                                      :pg      {:port 5599}}})
                    links/read-links             (fn [_id] [])
                    launcher/read-project-briefing (fn [_] nil)]
        (launcher/rerender-briefing! "brian" "fix/x" "brian--x")
        (let [claude (slurp (str (fs/path home "CLAUDE.md")))
              agents (slurp (str (fs/path home "AGENTS.md")))]
          (is (= claude agents)
              "Codex and Claude briefing files should stay byte-identical")
          (is (str/includes? agents "Active nido session")
              "AGENTS.md should contain the rendered session briefing")
          (let [override (slurp (str (fs/path wt "AGENTS.override.md")))]
            (is (str/starts-with? override "<!-- nido-managed:")
                "worktree Codex override should be nido-owned")
            (is (str/includes? override "Active nido session")
                "worktree Codex override should contain the rendered session briefing"))))
      (finally
        (fs/delete-tree tmp)))))

(deftest nido-add-dirs-returns-source-dir
  (with-redefs [nido.platform.core/nido-source-dir (fn [] "/opt/nido")]
    (is (= ["/opt/nido"] (launcher/nido-add-dirs)))))

(deftest shipping-doctrine-tells-a-session-to-baseline-first
  ;; The doctrine text is the only part of this that reaches a session that never
  ;; invokes /design. If the baseline step is not stated here, nothing asks for
  ;; one and the schema requirement lands as an error at the moment of filing —
  ;; too late to have changed how the work was done.
  (let [d @#'launcher/shipping-doctrine-instructions]
    (is (str/includes? d "Baseline before you decide"))
    (is (str/includes? d "BEFORE the design and independent of it"))
    (is (str/includes? d "fillable without knowing the\n  change")
        "the test for what belongs in a baseline, not just its name")
    (is (str/includes? d "load-bearing"))
    (is (str/includes? d "extension point"))
    (is (str/includes? d ":revisit` must name what it breaks"))
    (is (str/includes? d "re-survey, not to supersede")
        "a wrong premise and a wrong design have different remedies")
    (is (str/includes? d "`/design` §4"))))

(deftest render-context-carries-the-declared-design
  (testing "a project that declares a design gets it verbatim in the briefing, because the
            declaration is already written to be read and a summary could drift from it"
    (let [wt (fs/create-temp-dir)]
      (try
        (fs/create-dirs (fs/path wt "canvas"))
        (with-redefs [nido.design.check/describe
                      (constantly {:status :described
                                   :document "(Band Platform \"the floor, depends on nothing\" {:prefix [\"p.\"]})"})
                      nido.design.check/check
                      (fn [& _] (throw (ex-info "the briefing must not run the checker" {})))]
          (let [doc (@#'launcher/render-context (assoc base-ctx :worktree (str wt)))]
            (is (str/includes? doc "## The design this project declares"))
            (is (str/includes? doc "the floor, depends on nothing")
                "verbatim — the docstrings are the half a reader most needs")
            (is (str/includes? doc (nido-task "nido:design:check"))
                "the section says how to ask, since it carries no count of its own")))
        (finally (fs/delete-tree wt))))))

(deftest render-context-omits-the-design-section-when-none-is-declared
  (let [wt (fs/create-temp-dir)]
    (try
      (with-redefs [nido.design.check/describe (constantly {:status :unmodelled})]
        (let [doc (@#'launcher/render-context (assoc base-ctx :worktree (str wt)))]
          (is (not (str/includes? doc "## The design this project declares"))
              "most projects nido drives declare nothing, and get a clean briefing")))
      (finally (fs/delete-tree wt)))))

(deftest render-context-truncates-an-oversized-declaration-out-loud
  (testing "the budget is the briefing's, and it is spent out loud — a design that ends
            mid-sentence reads as a design that ends there, and the note names scoping rather
            than a bigger cap because a whole answer to a narrower question is what fits"
    (let [wt (fs/create-temp-dir)]
      (try
        (with-redefs [nido.design.check/describe
                      (constantly {:status :described
                                   :document (str/join (repeat 20000 "x"))})]
          (let [doc (@#'launcher/render-context (assoc base-ctx :worktree (str wt)))]
            (is (str/includes? doc "truncated at 16000 of 20000")
                "never silently, and it says how much there was")
            (is (str/includes? doc "should be SCOPED rather than cut"))
            (is (str/includes? doc ":select")
                "naming the remedy is the difference between a warning and a fix")))
        (finally (fs/delete-tree wt))))))

(deftest render-context-says-so-when-the-design-could-not-be-rendered
  (testing "a render that failed gets a section of its own, because omitting it briefs a
            modelled project exactly like an unmodelled one — and the landing gate still
            refuses on a declaration the agent was never shown"
    (let [wt (fs/create-temp-dir)]
      (try
        (with-redefs [nido.design.check/describe
                      (constantly {:status :undecidable
                                   :error "the design did not render within 60s, and nothing narrowed it."})]
          (let [doc (@#'launcher/render-context (assoc base-ctx :worktree (str wt)))]
            (is (str/includes? doc "NOT SHOWN"))
            (is (str/includes? doc "did not render within 60s")
                "the reason is carried, not summarised — it names the way out")
            (is (str/includes? doc "still refuses the landing")
                "the danger is that a gate checks what the briefing could not show")))
        (finally (fs/delete-tree wt))))))

(deftest the-worktree-carries-the-launch-baseline-beside-its-own-settings
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt   (str (fs/path tmp "wt"))
            path (str (fs/path wt ".claude" "settings.local.json"))
            own  {:permissions {:allow ["Bash(ls)"]}
                  :hooks {:Stop [{:hooks [{:type "command" :command "say done"}]}]}}]
        (fs/create-dirs (fs/parent path))
        (spit path (json/generate-string own))
        (launcher/ensure-worktree-baseline! wt "/home/s")
        (let [once (json/parse-string (slurp path) true)]
          (testing "the person's own settings stay"
            (is (= ["Bash(ls)"] (get-in once [:permissions :allow])))
            (is (some #{"say done"} (map #(get-in % [:hooks 0 :command]) (get-in once [:hooks :Stop])))))
          (testing "the baseline is there"
            (is (= "auto" (get-in once [:permissions :defaultMode])))
            (is (= "none" (get-in once [:worktree :bgIsolation])))
            (is (= "accept" (:crossSessionInbound once)))
            (is (every? #(seq (get-in once [:hooks %]))
                        [:SessionStart :UserPromptSubmit :Stop :PermissionDenied :Notification :SessionEnd
                         :PreToolUse])))
          (testing "writing it again changes nothing"
            (launcher/ensure-worktree-baseline! wt "/home/s")
            (is (= once (json/parse-string (slurp path) true))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-worktree-with-no-settings-gets-a-file
  (let [tmp (fs/create-temp-dir)]
    (try
      (launcher/ensure-worktree-baseline! (str tmp) "/home/s")
      (is (= "auto" (get-in (json/parse-string (slurp (str (fs/path tmp ".claude" "settings.local.json"))) true)
                            [:permissions :defaultMode])))
      (finally (fs/delete-tree tmp)))))

(deftest render-context-says-services-are-starting-until-a-port-is-known
  (let [booting (@#'launcher/render-context
                  (dissoc base-ctx :app-port :app-url :nrepl-port :pg-port))
        running (@#'launcher/render-context base-ctx)
        lite    (@#'launcher/render-context
                  (-> base-ctx
                      (dissoc :app-port :app-url :nrepl-port :pg-port)
                      (assoc :profile {:services []})))]
    (is (str/includes? booting "## Services are starting"))
    (is (not (str/includes? booting "already running"))
        "a briefing with no known port never claims the services are up")
    (is (str/includes? booting (str (@#'launcher/clutch-env) "bb --config '"
                                    (fs/path (core/nido-source-dir) "bb.edn")
                                    "' nido:session:status :project brian doc-room"))
        "and names the command that shows them once they are, run against the session's clutch")
    (is (not (str/includes? booting "`nido session:")))
    (is (str/includes? running "## Services are already running"))
    (is (str/includes? lite "## Lite session"))))

(deftest a-hook-whose-home-is-gone-lets-the-turn-through
  ;; Claude Code reads exit 2 as "block", and a failed `cd` exits 2 under `sh`. A leftover hook in a
  ;; checkout's settings would otherwise refuse every prompt in every linked worktree.
  (let [gone "/nonexistent/nido-session-home"
        cmd  (@#'launcher/from-home gone "nido:session:hook UserPromptSubmit")
        r    (babashka.process/sh ["sh" "-c" cmd])]
    (is (zero? (:exit r)))
    (is (= "" (:out r)))))

(deftest removing-a-session-takes-its-hooks-out-of-the-worktree
  (let [tmp (fs/create-temp-dir)]
    (try
      (let [wt     (str (fs/path tmp "wt"))
            path   (str (fs/path wt ".claude" "settings.local.json"))
            other  {:type "command" :command "cd '/home/other' 2>/dev/null || exit 0; bb nido:session:hook Stop"}
            own    {:permissions {:allow ["Bash(ls)"]}
                    :hooks {:Stop [{:hooks [{:type "command" :command "say done"}]}]}}
            hooked (fn [s] (set (for [[_ es] (:hooks s) e es h (:hooks e)] (:command h))))]
        (fs/create-dirs (fs/parent path))
        (spit path (json/generate-string own))
        (launcher/ensure-worktree-baseline! wt "/home/s")
        (let [installed (update-in (json/parse-string (slurp path) true) [:hooks :Stop] conj {:hooks [other]})]
          (spit path (json/generate-string installed))
          (launcher/release-worktree-baseline! wt "/home/s")
          (let [after (json/parse-string (slurp path) true)]
            (testing "nothing that runs from the removed home is left"
              (is (not-any? #(str/includes? % "'/home/s'") (hooked after))))
            (testing "every other hook and setting the file declared stays"
              (is (= (set (remove #(str/includes? % "'/home/s'") (hooked installed))) (hooked after)))
              (is (contains? (hooked after) "say done"))
              (is (contains? (hooked after) (:command other)))
              (is (= (dissoc installed :hooks) (dissoc after :hooks)))))
          (testing "a file without the home's hooks is not rewritten"
            (let [before (slurp path)
                  t0     (fs/last-modified-time path)]
              (Thread/sleep 20)
              (launcher/release-worktree-baseline! wt "/home/s")
              (is (= before (slurp path)))
              (is (= t0 (fs/last-modified-time path)))))))
      (finally (fs/delete-tree tmp)))))

(deftest loading-the-launcher-resolves-no-clutch
  ;; nido:clutch:list loads it to list the clutches when none resolves: a briefing's commands name
  ;; the clutch when one is rendered, never when the namespace loads.
  (with-redefs [nido.platform.clutch/current (constantly [:refused {:why "no clutch resolved" :clutches []}])]
    (is (nil? (require 'nido.session.launcher :reload)))))
