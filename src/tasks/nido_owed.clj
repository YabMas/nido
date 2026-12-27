;; src/tasks/nido_owed.clj
(ns tasks.nido-owed
  "bb-task entrypoint: what does this workstream owe, and does a person owe it.

   THE NON-ACTING FORM OF `bb nido:attach`. Attach asks this same question and
   then does something about the answer — follows a live run, fires a stage,
   prints what is owed. This only answers, which is what makes it safe to ask
   somewhere doing something would be the last thing anybody wants: at a turn
   boundary, on every turn, in a session a person is working in.

   It decides nothing the pipeline has not decided already. The mode is the
   whole of the answer, and who owes it comes from `work/awaiting-human` rather
   than from a test written here — the same function that puts a workstream in
   the needs-you inbox. Asking it means the inbox and the turn boundary can
   never disagree about whether a person is holding something up, which is a
   stronger property than either of them checking for itself."
  (:require
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.view.activity :as act]
   [nido.coordinator.work :as work]
   [nido.platform.task-args :as task-args]
   [nido.review.cwd :as rcwd]
   [nido.session.lifecycle :as lifecycle]))

(defn- move
  "Where `position` stands and whose move is next, with at :landing-refused the refusal that placed it,
   and where a review is owed again the assumptions the last one left the person, where it ended owing them."
  [position]
  (cond-> {:at     (:at position)
           :stage  (:stage (:next position))
           :mode   (:mode (:next position))
           :person (work/awaiting-human position)}
    (:refusal position)     (assoc :refusal (:refusal position))
    (:review-asks position) (assoc :review-asks (:review-asks position))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  owed
  "What `ws-id` owes: the position, the stage and mode due, the stage a PERSON
   owes if one does, whoever holds the activity claim, and whether the recipe was
   activated on it — the position is what the recipe would owe, which nothing
   owes before activation, save what is owed regardless (`act/owed-regardless?`),
   for which it says whether it is a drain.

   `:refusal` rides along at :landing-refused: the refusal that placed it, its words and how many
   stand in a row (`pipeline/of`'s). `:review-asks` does where a review is owed again: the
   assumptions the last one left the person. `:beneath` does where a person settled the ticket in Notion: the
   same of the place the workstream's own records leave it, which a landing granted on it still owes. The position is the one the board places (`work/position`).

   `:person` is a stage rather than a boolean because the two callers want
   different halves of it — a boundary wants to know THAT somebody does, a
   person wants to know WHAT — and nil is already the answer to the first.

   The claim is read here rather than left to the caller because it is part of
   the same answer: a workstream somebody else is already advancing owes this
   caller nothing, whatever its position says."
  [project ws-id]
  (let [position (work/position project ws-id)
        w        (ws/read-ws project ws-id)]
    (cond-> (assoc (move position)
                   :held-by (:run-id (activity/read-live project ws-id))
                   :activated? (boolean (some-> w standing/activated?))
                   :drain?  (boolean (some-> w drain/drain?)))
      (:beneath position) (assoc :beneath (move (:beneath position))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  owed-line
  "One line saying what is owed, for a person and for a model alike.

   Both read it, which is why it names the command as well as the stage: a
   person needs to know what to type and a model needs to know what it may run,
   and neither is served by a keyword on its own."
  [{:keys [at stage mode person held-by activated? drain?]}]
  (cond
    held-by      (str "held by " held-by " — something is already advancing this"
                      " workstream; nothing is owed to you until it lets go")
    (not (or activated? (act/owed-regardless? {:at at :person? person :drain? drain?})))
                 (str "not activated — a plain session: nothing is owed and nothing drives it."
                      " `nido activate` hands it nido's recipe"
                      (when stage (str ", which would start at " (name stage)))
                      " — at " (name at))
    (nil? stage) (str "nothing owed — at " (name at) ", and this arc is over")
    person       (str "a person owes " (name person) " — at " (name at)
                      ". Nothing runs until they answer, at the gate"
                      " (it is already in the needs-you inbox: bb nido:ui)")
    :else        (str "owed: " (name stage) " (" (name mode) ") — at " (name at)
                      ". `bb nido:attach` runs whatever the ledger chooses")))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  owed-at
  "The answer for wherever the caller is standing, or nil when that is no
   workstream; throws when whose it is could not be read (`rcwd/known-owner`).

   Through the home-aware union, for the reason every cwd-based verb here takes
   it: a session HOME is a place an agent legitimately stands, and
   its owner is resolved only inside the worktree."
  [given]
  (let [here (or (lifecycle/worktree-from-cwd given) given)]
    (when-let [[project ws-id] (rcwd/known-owner here)]
      (assoc (owed project ws-id) :project project :ws-id ws-id))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  owed-cmd*
  "Print what is owed. A READING: whatever it finds it exits zero, the same
   contract `bb nido:reentry:report` and `bb nido:design:diff` hold. What it could
   not read is no finding: when the core does not say whose directory this is, why
   goes to stderr and the answer is :unread, which `owed-cmd` exits 1 on — an agent
   acts on what this prints, and \"nothing owed\" would be wrong.

   `:project` with `:ws-id` names the workstream instead of the cwd: the core asks
   this way, from no worktree, to tell a conductor what the recipe owes. `:edn
   true` prints the answer as one EDN map rather than the line."
  [{:keys [cwd project ws-id edn]}]
  (let [given  (or cwd (System/getProperty "user.dir"))
        unread (fn [why] (binding [*out* *err*] (println (str "owed: unknown — " why))) :unread)
        answer (if (and project ws-id)
                 (assoc (owed (keyword (name project)) (str ws-id))
                        :project (keyword (name project)) :ws-id (str ws-id))
                 (rcwd/refusing-unread unread #(owed-at given)))]
    (cond
      (= :unread answer) nil
      (and answer edn) (prn answer)
      answer           (println (owed-line answer))
      edn              (prn nil)
      :else            (println (str given " resolves to no workstream — nothing owes anything here")))
    answer))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  owed-cmd [& args]
  (let [[_ opts] (task-args/split-args args)]
    (when (= :unread (owed-cmd* opts)) (System/exit 1))))
