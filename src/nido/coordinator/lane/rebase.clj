(ns nido.coordinator.lane.rebase
  "The Lane's part in a project's main moving: telling the core of it, and bringing one unit's
   working copy onto it when the core's rebase Job asks (`bring-onto!`).

   `on-main-moved!` tells every open workstream with an open unit in the project that the project's
   main moved, so the core brings the unit onto it [every-open-workstream-noted]. Which units
   already hold the new main is asked of each unit's working copy (`session-change/holds?`), never
   assumed. It reaches the core only through the functions boot hands it:
     :workstreams (fn [project]) -> [{:ws core-key :units [{:unit id :session s}]}], every open
                  core workstream with an open unit in the project, and those units
     :note!       (fn [ws event-id command]) -> the core's answer to `command` on `ws`, keyed by
                  the event and the workstream, so a run again commits nothing twice"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.session.change :as change]
            [nido.session.container :as csession]
            [nido.session.fleet :as fleet]
            [nido.session.state :as state]))

(defn- holds-commit?
  "Whether `unit`'s working copy already holds `commit`; a working copy that cannot be read holds
   nothing, so its unit is told it owes the rebase and finds out for itself."
  [project {:keys [session]} commit]
  (true? (:holds? (change/holds? project session commit))))

(defn ^{:malli/schema [:=> [:cat :project/id :map :map] :any]}
  on-main-moved!
  "Consume one main-moved `event` of `project`: for every open core workstream with an open unit in
   the project, send :note-main-moved keyed by the event and the workstream, carrying the event's
   commit and the time it was observed, and naming the units whose working copy already holds the
   commit."
  [project {:keys [id commit observed-at]} {:keys [workstreams note!]}]
  (doseq [{:keys [ws units]} (workstreams project)]
    (note! ws id {:command     :note-main-moved
                  :project     (name project)
                  :commit      commit
                  :observed-at observed-at
                  :holding     (vec (for [u units :when (holds-commit? project u commit)] (:unit u)))})))

;; ── bringing one unit onto a commit ─────────────────────────────────────────

(defn- real [p] (some-> p fs/canonicalize str))

(defn- nrepl-ports
  "The ports the sessions registered as working at `path` have their nREPL on in their container, []
   where they declare none; nil where one's record of its services is not there. A session's record
   is kept under its own key, as its up writes it, and not under the runtime its workstream shares."
  [path]
  (let [records (for [e (vals (state/read-registry)) :when (= path (real (:project-dir e)))]
                  (when (and (:project-name e) (:session-name e))
                    (csession/read-services
                     (str (state/instance-state-dir (state/session-key (:project-name e) (:session-name e)))))))]
    (when (and (seq records) (every? some? records))
      (into [] (comp (keep #(get-in % [:repl :port])) (distinct)) records))))

(defn- bar
  "Why the working copy at `path` may not be moved, {:outcome :words} — :occupied where somebody is in
   it, :failed where that could not be told, which is nido's to mend and no person's to end — or nil
   when nobody is, as `occupancy` answers. `home` is its session's home where the caller knows
   it, else the one whose worktree link leads to `path`."
  [path home occupancy]
  (let [path (real path)
        home (or home (some (fn [[wt h]] (when (= path (real wt)) h)) (fleet/session-homes)))
        {:keys [seen why]} (when occupancy
                             (occupancy {:worktree path :home home :nrepl-ports (nrepl-ports path)}))
        because (when why (str ": " why))]
    (case seen
      :vacant   nil
      :occupied {:outcome :occupied :words (str "somebody is in " path because)}
      {:outcome :failed :words (str "whether somebody is in " path " could not be told" because)})))

(defn- marker-path
  "Where the commit a try of the core's is rebasing the working copy at `path` onto is kept while the
   try runs. One still there was left by a try that was cut off."
  [project path]
  (fs/path (core/nido-root) "rebases" (name project) "core"
           (str (java.util.UUID/nameUUIDFromBytes (.getBytes ^String (real path) "UTF-8")) ".edn")))

(defn- stranded
  "What an earlier try of the core's left unfinished — {:onto commit :paths conflicted}, a rebase
   onto `:onto` with conflicts in the arc, or under way in git — or nil. Only while that rebase is the session's last and not abandoned,
   told by the token the try handed it, kept in its marker: the rebase an agent made is never one,
   even onto the same commit after that try's was abandoned [stranded-is-the-core-try-s-own]."
  [project session marker]
  (when-let [{:keys [onto token]} (when (fs/exists? marker) (edn/read-string (slurp (str marker))))]
    (let [standing (change/rebase-standing project session)]
      (when (and onto token (= onto (:onto standing)) (= token (:token standing)))
        ;; a rebase onto a commit the copy holds only reads the conflicts left
        (let [paths (when (:holds? (change/holds? project session onto {:fetch? false}))
                      (:conflicts (change/rebase-onto! project session onto)))]
          (when (or (:under-way standing) (seq paths))
            {:onto onto :paths (vec paths)}))))))

(defn- workspaces-bar
  "Why the other workspaces `read` names ({:carried} or {:failed}) may not be moved, as an outcome
   onto `commit`, or nil when they may."
  [{:keys [carried failed]} commit occupancy]
  (if failed
    {:outcome :failed :onto commit :words failed}
    (some (fn [{:keys [name path]}]
            (some-> (if path
                      (bar path nil occupancy)
                      {:outcome :failed
                       :words   (str "the directory of workspace " name ", which the rebase would move, could not be read")})
                    (assoc :onto commit)))
          carried)))

(defn- carried-bar
  "Why a rebase of `session` onto `commit` may not move the other workspaces it would carry along, as
   an outcome, or nil when it may."
  [project session commit occupancy]
  (workspaces-bar (change/carried project session commit) commit occupancy))

(defn- carried-back-bar
  "Why putting back the rebase `session` stands in, to rebase again, may not move the other
   workspaces it would: those the undo puts back, and those standing on the arc it brings back, which
   the rebase made again would rewrite — as an outcome onto `commit`, or nil when it may
   [carried-workspace-occupied-is-not-moved]. Read before the undo, so an answer that bars it has
   changed nothing."
  [project session commit occupancy]
  (let [{:keys [carried standing failed]} (change/carried-back project session)]
    (workspaces-bar (if failed {:failed failed} {:carried (into (vec carried) standing)})
                    commit occupancy)))

(defn- drop-marker!
  "Take away the marker at `marker`. One that cannot be is left: it marks a try only while the
   rebase it names stands unfinished, so a leftover on a finished rebase is read as no try's, and
   the outcome already made stands."
  [marker]
  (try (fs/delete-if-exists marker) (catch Exception _ nil)))

(defn- bring
  "`bring-onto!`'s work, in a session nobody is in."
  [project {:keys [session base occupancy]} commit]
  (let [failed  (fn [& words] {:outcome :failed :onto commit :words (apply str words)})
        ;; the base it moved from: the one recorded, else the one the working copy sat on before the
        ;; rebase — so a moved base is never one nobody can name [moved-base-is-told-to-the-next-turn]
        done    (fn [& [before]]
                  (let [from (or base before)]
                    (cond-> {:outcome :rebased :onto commit} from (assoc :from from))))
        marker  (marker-path project (:path session))
        ;; a failure that leaves a rebase onto `commit` standing names what it conflicts in
        ;; [a-conflict-not-put-back-is-named]
        naming  (fn [outcome paths]
                  (cond-> outcome
                    (and (= :failed (:outcome outcome)) (seq paths)) (assoc :paths (vec paths))))
        back    (fn [onto paths]
                  ;; the marker goes only with the rebase it marks: one that could not be put back
                  ;; is put back by the next try
                  (let [{:keys [restored] why :failed} (change/abandon-rebase! project session)]
                    (if restored
                      (do (drop-marker! marker) nil)
                      (naming (failed "the rebase onto " onto
                                      (if (seq paths) (str " left conflicts in " (str/join ", " paths)) " was left unfinished")
                                      " and could not be put back: " why)
                              ;; those of a rebase onto an older main say nothing of this one's
                              (when (= onto commit) paths)))))
        rebase! (fn []
                  (let [before (when-not base (change/fork-point project session commit))
                        token  (str (java.util.UUID/randomUUID))]
                    (if-not (or base before)
                      ;; a move from a commit nobody can name could be told to nobody: make none
                      ;; [moved-base-is-told-to-the-next-turn]
                      (failed "the commit the working copy sits on could not be read, so a rebase onto "
                              commit " could not say what it moved from")
                    (do
                    (fs/create-dirs (fs/parent marker))
                    (spit (str marker) (pr-str {:onto commit :token token}))
                    (let [{:keys [conflicts put-back left] why :failed} (change/rebase-onto! project session commit {:token token})]
                      (cond
                        ;; a git rebase that stopped on a conflict while it held the working copy's
                        ;; edits aside is undone by rebase-onto! itself: a conflict, put back
                        (seq put-back)  (do (drop-marker! marker)
                                            {:outcome :conflicted :onto commit :paths (vec put-back)})
                        ;; cut off part-way, and undone by rebase-onto! [cut-off-rebase-answers-failed]
                        why             (do (when-not (= commit (:onto (change/rebase-standing project session)))
                                              (drop-marker! marker))
                                            (naming (failed why) left))
                        (seq conflicts) (or (back commit conflicts)
                                            {:outcome :conflicted :onto commit :paths (vec conflicts)})
                        ;; a rebase that answered no conflict holds the commit: it rebased onto it
                        :else           (do (drop-marker! marker)
                                            (done before))))))))
        carried #(carried-bar project session commit occupancy)]
    (or (carried)
        (when-let [{:keys [onto paths]} (stranded project session marker)]
          (or (some-> (carried-back-bar project session commit occupancy)
                      (naming (when (= onto commit) paths)))
              (back onto paths)
              (carried)))
        (let [{:keys [holds?] why :failed} (change/holds? project session commit)]
          (cond
            why    (failed why)
            ;; on it already: nothing is rebased, so conflicts there are somebody else's to resolve,
            ;; never this try's to put back
            holds? (let [{:keys [conflicts] why :failed} (change/rebase-onto! project session commit)]
                     (cond why             (failed why)
                           (seq conflicts) (failed "the working copy is on " commit
                                                   " already, with conflicts left in " (str/join ", " conflicts))
                           :else           (done)))
            :else  (rebase!))))))

(defn ^{:malli/schema [:=> [:cat :project/id :map :string] :RebaseOutcome]}
  bring-onto!
  "Bring `unit`'s working copy onto `commit` and say how it ended, never throwing. `unit` is
   {:session {:name :path} :base :occupancy}: its session and working copy, the commit it was last
   brought onto, and the core's answer to who is in a session (`nido.platform.occupancy/occupancy`),
   (fn [{:worktree :home :nrepl-ports}]) — without which nobody's absence can be told.

   Nothing is moved unless the session, and every other workspace the rebase would carry along, is
   vacant [occupied-session-is-not-moved] [carried-workspace-occupied-is-not-moved]: :occupied where
   somebody is there, :failed where that could not be told. A rebase an
   earlier try was cut off in is put back first [stranded-rebase-is-put-back-first], and one that
   conflicts is put back before it is answered [conflict-is-put-back]."
  [project {:keys [session occupancy] :as unit} commit]
  (try
    (let [{:keys [name path]} session
          why (when (fs/directory? path)
                (bar path (state/session-home-dir (clojure.core/name project) name) occupancy))]
      (cond
        why                        (assoc why :onto commit)
        (not (fs/directory? path)) {:outcome :failed :onto commit :words (str "the working copy " path " is not there")}
        :else                      (bring project unit commit)))
    (catch Throwable e
      {:outcome :failed :onto commit :words (or (ex-message e) (str (class e)))})))
