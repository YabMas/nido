(ns nido.coordinator.record.session
  "What nido knows of sessions beyond the core's units: which sessions a person has prompted in
   recently (from the conversations each session's directories hold), and the stage vocabulary a
   workstream's sessions are placed in. A session itself is the core's — a unit's — and nido keeps
   no record of one in a file."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.project :as project]
   [nido.session.state :as sstate]))

;; ── whether a person is at work ─────────────────────────────────────────────

(def worked-window-ms
  "How long a person's prompt keeps the session it was submitted in worked: a day."
  (* 24 60 60 1000))

(def ^:private delivered
  "What marks a prompt no person typed: nido's tag on everything it sends, and the wrappers the
   harness puts round what another agent delivers."
  #"\[nido-send |<cross-session-message|<agent-message|<task-notification|\[Cross-session delivery notice\]")

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  person-prompt?
  "Whether recorded prompt `p` ({:prompt …}) was typed by a person: it carries neither nido's tag
   nor a harness wrapper for another agent's message."
  [p]
  (not (re-find delivered (str (:prompt p)))))

(defn- real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn- session-dirs
  "Every directory a session's conversations run in — its home, and the worktree the home links
   to — as {dir #{[project session-name] …}}. Read off the homes under sessions-root; a name may
   hold one slash (explore/x). A worktree that is a project's own checkout — what a :lite session
   links to — is no session's: every conversation in that checkout would otherwise be counted for
   whichever session linked it."
  []
  (let [root      (sstate/sessions-root)
        checkouts (into #{} (keep (comp real :directory val)) (project/list-projects))]
    (if-not (fs/directory? root)
      {}
      (apply merge-with into {}
             (for [marker (mapcat #(fs/glob root %) ["*/*/worktree" "*/*/*/worktree" "*/*/CLAUDE.md" "*/*/*/CLAUDE.md"])
                   :let   [home  (fs/parent marker)
                           [project & parts] (map str (fs/relativize root home))
                           owner [project (str/join "/" parts)]
                           wt    (real (fs/path home "worktree"))]
                   dir    (cond-> [(str home)] (and wt (not (checkouts wt))) (conj wt))]
               {dir #{owner}})))))

(defn- owner-of
  "A function from a directory to the session that runs in it, as [project session-name] — the
   session whose home, or whose worktree, holds it, the deepest such directory — or nil. A
   directory more than one session runs in (a :lite worktree is the project's own checkout) is
   no one's."
  []
  (let [dirs (session-dirs)]
    (fn [cwd]
      (let [[_ owners] (->> dirs
                            (filter (fn [[d _]] (or (= cwd d) (str/starts-with? (str cwd) (str d "/")))))
                            (sort-by (comp - count key))
                            first)]
        (when (= 1 (count owners)) (first owners))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:set [:tuple :string :string]]]}
  prompted-sessions
  "The sessions a person typed one of `prompts` ({:cwd :prompt …}) in, as #{[project
   session-name]}: a prompt counts for the session whose home, or whose worktree, holds the
   directory it was submitted in — the deepest such directory. A directory more than one session
   runs in (a :lite worktree is the project's own checkout) names no one, so a prompt there
   counts for none."
  [prompts]
  (let [typed (filter person-prompt? prompts)]
    (if (empty? typed)
      #{}
      (let [owner (owner-of)] (into #{} (keep (comp owner :cwd)) typed)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:map-of [:tuple :string :string] [:set :string]]]}
  conversation-sessions
  "The conversations of each session among `conversations` ({:id :cwd …}, as
   session-events/conversations answers them), as {[project session-name] #{id …}}: a
   conversation belongs to the session whose home, or whose worktree, holds its recorded cwd —
   the deepest such directory, as `prompted-sessions` counts a prompt. One in a directory no
   session, or more than one, runs in belongs to none."
  [conversations]
  (if (empty? conversations)
    {}
    (let [owner (owner-of)]
      (reduce (fn [m {:keys [id cwd]}]
                (if-let [o (when cwd (owner cwd))] (update m o (fnil conj #{}) id) m))
              {} conversations))))

(def lifecycle-stages
  "The stage keywords the board groups by. A stage choice — a :stage-set or :reopened entry —
   places a workstream ONLY when it names one of these (`standing/chosen-stage`); a choice of
   any other stage hands the band back to where status places the work. :incoming is the
   pre-triage queue stage (session-less, awaiting a human promote/dismiss). :shipping is the
   merge-pipeline stage (chosen by the ship handler, never derived)."
  #{:incoming :triage :ready :in-progress :shipping :done})

(def marker-stages
  "Stages a workstream may be set to that deliberately place nothing: :triaging (create!'s
   default — the workstream has been minted and its band is wherever status places it) and
   :scratch (a one-off's, though what marks one is its :scratch birth entry). Kept out of
   lifecycle-stages on purpose; kept legal to write, because both are written by nido itself."
  #{:triaging :scratch})

(def storable-stages
  "The closed vocabulary a workstream's :stage may be SET to — the union of the
   stages the board honors as an override and the markers that ride alongside
   them. Enforced by workstream/create! and workstream/advance-stage!.

   Wider than lifecycle-stages, and the difference is the whole point: a marker
   stage is legal but places nothing, so the two sets must not be conflated.
   Anything outside this set would be silently accepted and then silently ignored —
   a workstream set to, say, :implementing (a TICKET status, not a stage) would land
   back in the triage queue with no indication anything had gone wrong. :inbox — the
   pen's name before it was :incoming — is absent by design: nothing may choose it."
  (into lifecycle-stages marker-stages))

