(ns nido.coordinator.lane.landing
  "Land a workstream's change on its project's main by the procedure its recipe is bound to: what
   the project declared when the workstream was bound.

   HIDES which procedure a project lands by and what each one runs. Everything above asks for a
   landing — or only whether a landing names a pull request — and never names a merge strategy,
   a merge queue or a push, which is what lets the gate, the seat's one landing verb and the
   commit gate stay the same for every project. The declaration is read through the workstream's
   binding (`ws/recipe-binding`) and nowhere else; a workstream bound to none lands by no default."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.reading.pipeline :as reading]
   [nido.coordinator.record.workstream :as ws]
   [nido.github.client :as github]
   [nido.platform.clutch :as clutch]
   [nido.platform.project :as project]))

(defn- refusal [detail] {:error :refused :detail detail})

(defn ^{:malli/schema [:=> [:cat :any] [:or :boolean [:map [:error :keyword]]]]}
  lands-pr?
  "Whether landing declaration `l` lands a pull request, a refusal answered as that refusal
   (`reading/lands-pr?`)."
  [l]
  (reading/lands-pr? l))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:or :boolean [:map [:error :keyword]]]]}
  names-pr?
  "Whether workstream `ws-id` lands a pull request (`lands-pr?` of the landing its recipe is bound
   to, `ws/recipe-binding`) — what a caller must hand land! as :pr, and what it must check is the
   workstream's own. A workstream bound to no recipe answers {:error :unbound :detail …}, naming
   the backfill (`ws/unbound-why`): it lands by no default."
  [project ws-id]
  (if-let [b (ws/recipe-binding project ws-id)]
    (lands-pr? (:landing b))
    {:error :unbound :detail (str "Workstream " ws-id " " ws/unbound-why)}))

(def ^:private tail-lines
  "How many of its last output lines a :push-main run that refused before its gate answered is
   quoted in."
  20)

(defn- ^{:malli/schema [:=> [:cat [:sequential :string] :int] [:or [:map [:status [:= :ok]]] [:map [:error :keyword]]]]}
  push-main-answer
  "What a `bb nido:land` run that printed `lines` (its output and error output, in the order they
   came) and exited `exit` answers: ok once it printed a `land pushed · ` line, whatever its exit
   code — main took it, and a recording or upgrade that failed after the push is no refusal — or
   exit zero; else a refusal in the words it reported: its `land REFUSED · ` line with every
   line that continues it, and the way out it printed after it, or — a run that failed before the
   gate answered — its last lines, never the exit code alone."
  [lines exit]
  (let [lines (vec lines)]
    (cond
      (or (zero? exit) (some #(str/starts-with? % "land pushed · ") lines))
      {:status :ok :via :push}

      :else
      (let [at (last (keep-indexed #(when (str/starts-with? %2 "land REFUSED · ") %1) lines))]
        (refusal
         (if at
           ;; The refusal whole — its continuation lines, such as the stderr a failed fetch carries,
           ;; included — then the way out under "How to clear it:", every line of it.
           (let [after (subvec lines (inc at))
                 how   (first (keep-indexed #(when (= "How to clear it:" (str/trim %2)) %1) after))
                 words (->> (if how (subvec after 0 how) after)
                            (cons (nth lines at))
                            reverse (drop-while str/blank?) reverse)
                 way   (when how (map str/trim (remove str/blank? (subvec after (inc how)))))]
             (str/join "\n" (cond-> (vec words)
                               (seq way) (into (cons "How to clear it:" way)))))
           (let [tail (take-last tail-lines (remove str/blank? lines))]
             (str "bb nido:land exited " exit " before its gate answered"
                  (if (seq tail)
                    (str ". Its last lines:\n" (str/join "\n" tail))
                    ", printing nothing")))))))))

(def ^:private landing-budget
  "How long a :push-main landing may run as its Job: a fetch, the whole suite and the design check,
   a push and a core upgrade."
  "2h")

(defn- push-main!
  "Run `bb nido:land` in `dir` — the worktree's own verb, so the gate that runs is the one the
   change carries — as a :landing Job opened through the job-client under the calling Job, else
   its clutch's operator, with this process as its Launcher, answering its result
   (`push-main-answer`). Its output is passed through as it prints and its error output once it
   ends, and both are kept, so a refusal is answered in the words it reported. It acts for this
   process's clutch: the worktree lies outside the home, so it would resolve none from its cwd."
  [dir]
  (if (str/blank? (str dir))
    (refusal "a :push-main landing needs the workstream's worktree, and none was given")
    (let [tmp (fs/create-temp-dir {:prefix "nido-landing-"})
          out (str (fs/path tmp "out"))
          err (str (fs/path tmp "err"))]
      (try
        (let [a    (agent/launch! {:argv ["bb" "nido:land"] :cwd (str dir)
                                   ;; This launch IS the landing's Job: tell the verb so, or it
                                   ;; opens a second :landing Job that Starves on the merge lane
                                   ;; this one holds [kept-verb-outlives-starter].
                                   :env (assoc (clutch/child-env) "NIDO_LANDING_JOB" "1")
                                   :job-type :landing :or-operator? true :fresh-log? true
                                   :out-file out :err-file err :budget landing-budget})
              text (fn [f] (try (slurp f) (catch Exception _ "")))
              e    (text err)
              _    (when (seq e) (binding [*out* *err*] (print e) (flush)))
              kept (vec (concat (str/split-lines (text out)) (when (seq e) (str/split-lines e))))
              exit (case (:answer a)
                     :succeeded 0
                     :ended     (if (= :exited (get-in a [:outcome :ended])) (get-in a [:outcome :exit]) -1)
                     -1)]
          (push-main-answer (cond-> kept
                              (not (#{:succeeded :ended} (:answer a)))
                              (conj (str "the landing's Job did not run: " (name (:answer a)) " "
                                         (or (some-> (:reason a) name) (:cause a) (:because a) ""))))
                            exit))
        (finally (try (fs/delete-tree tmp) (catch Exception _ nil)))))))

(defn- parse-ref
  "A :github ref `owner/repo#n` as {:id :repo :n}, or nil when it is not one. :id is the ref as
   recorded; :repo is the slug lower-cased, since GitHub reads slugs without regard to case (as
   workstream/own-pr does), so :repo is the repository's whole identity wherever it is compared."
  [id]
  (when-let [[_ repo n] (some->> id str (re-find #"^(.+)#(\d+)$"))]
    {:id (str id) :repo (str/lower-case repo) :n (parse-long n)}))

(defn- distinct-by
  "A transducer keeping the first of the inputs `f` maps to each value."
  [f]
  (fn [rf]
    (let [seen (volatile! #{})]
      (fn
        ([] (rf))
        ([acc] (rf acc))
        ([acc x] (let [k (f x)]
                   (if (@seen k) acc (do (vswap! seen conj k) (rf acc x)))))))))

(defn- head-of
  "The branch a PR's head is, as one identity: [repository branch] — a fork's `main` is not its
   base repository's `main`. Every head and base comparison reads this and `base-of`."
  [{:keys [branches]}]
  [(:head-repo branches) (:head branches)])

(defn- base-of
  "The branch a PR is based on, as `head-of` names a head."
  [{:keys [branches]}]
  [(:base-repo branches) (:base branches)])

(defn- based-on?
  "Whether PR `q` is based on the head of another PR `t` ({:pr :branches} each) — never on itself."
  [q t]
  (and (not= ((juxt :repo :n) (:pr q)) ((juxt :repo :n) (:pr t))) (= (base-of q) (head-of t))))

(defn- ids [prs] (str/join ", " (map :id prs)))

(def ^:private again "then press Land again")

(defn- reach [repo] (str "Check that gh can reach " repo " (`gh auth status`), " again "."))

(defn- words
  "What the PR procedure's refusal `r` for `pr` ({:id :repo}) says to the person: what blocked the
   landing and what they do next. GitHub's own words are not here — land! keeps them beside it."
  [{:keys [id repo]} {:keys [error reason stack top base collapsed]}]
  (let [collapsed (when collapsed (str "Its stack #" collapsed " was collapsed into it, but "))]
    (if (= :auth error)
      (str "gh is not signed in to GitHub with access to " repo ", so the landing of " id
           " stopped there. Run `gh auth login` on this machine, " again ".")
      (case reason
        :stack-read (str "nido could not read whether " id " is in a GitHub stack, so it changed nothing. " (reach repo))
        :pr-read    (str "nido could not read " id " on GitHub, so it changed nothing. " (reach repo))
        :compare    (str "nido could not compare the branches of " id " on GitHub, so it changed nothing. " (reach repo))
        :route-read (str (or collapsed "") "nido could not read how " repo " merges " id ", so nothing was merged. " (reach repo))
        :not-top    (str id " is in GitHub stack #" stack " but is not its top, " repo "#" top
                         ", and landing it would merge only part of the arc, so nothing was changed. "
                         "Land the stack from its top: record " repo "#" top " on the workstream if it "
                         "is not there (bb nido:workstream:ref:add), " again ".")
        :unstack    (str "GitHub refused to remove stack #" stack ", which " id " tops, so nothing was merged. "
                         "GitHub keeps a stack while a PR in it is queued or set to auto-merge: take it off "
                         "the queue or turn its auto-merge off on GitHub, " again ".")
        :retarget   (str "GitHub refused to move the base of " id " onto " base
                         (when stack (str " after its stack #" stack " was removed"))
                         ", so nothing was merged. Press Land again: nido finishes the move from where it stopped.")
        :ready      (str (or collapsed "") "GitHub refused to mark the draft " id " ready, so nothing was merged. "
                         "Fix what GitHub's words name, or mark it ready on GitHub, " again ".")
        :no-route   (str repo " has no merge queue, disables auto-merge and disallows squash merges, so nido "
                         "has no merge it can run for " id ". Merge it on GitHub yourself, or allow one of those "
                         "in the repository's settings and press Land again.")
        (str (or collapsed "") "GitHub refused to merge " id ". Fix what GitHub's words name — failing "
             "checks, a missing review, a conflict — " again ".")))))

(defn- refused-by-github
  "The PR procedure's refusal `r` for `pr` as land! answers it: :detail the person's sentence,
   :github GitHub's own words beside it when they are GitHub's."
  [pr r]
  (cond-> (assoc (select-keys r [:error :reason :collapsed]) :detail (words pr r))
    (and (not (#{:not-top :no-route} (:reason r))) (not (str/blank? (str (:detail r)))))
    (assoc :github (:detail r))))

(defn- read-all
  "`f` over each of `prs`, answering {:ok [[pr answer] …]} or {:failed [pr answer]} at the first
   answer that is not :ok."
  [f prs]
  (reduce (fn [acc p]
            (let [r (f p)]
              (if (= :ok (:status r)) (update acc :ok conj [p r]) (reduced {:failed [p r]}))))
          {:ok []} prs))

(defn- settle
  "The PR a landing with no :pr lands, from the workstream's own PRs `prs` ({:id :repo :n}): with
   any open one in an open GitHub stack, the top of the one stack that holds every open one, when
   that top is one of them; with none stacked, the open one no other open one is based on — of
   several, the one whose head contains every other open one's head; the one PR when there is one.
   {:pr {:id :repo :n} :stacked? bool :branches <pr-branches> :open [{:pr :branches} …]}, or a
   refusal naming the refs that asks the person for no PR. Reads only; writes nothing."
  [prs]
  (let [branches (read-all #(github/pr-branches (:repo %) (:n %)) prs)]
    (if-let [[p r] (:failed branches)]
      (refused-by-github p r)
      (let [open (vec (for [[p b] (:ok branches) :when (or (= 1 (count prs)) (= "open" (:state b)))]
                        {:pr p :branches b}))
            stacks (read-all #(github/pr-stack (:repo %) (:n %)) (map :pr open))]
        (cond
          (empty? open)
          (refusal (str "None of this workstream's pull requests (" (ids prs) ") is open, so there is "
                        "nothing to land. If the change has merged on GitHub, close the workstream; "
                        "otherwise reopen its PR on GitHub, " again "."))

          (< 1 (count (distinct (map (comp :repo :pr) open))))
          (refusal (str "This workstream's open pull requests (" (ids (map :pr open)) ") are in more "
                        "than one repository, and one Land lands one merge. Close the ones that are "
                        "not this change on GitHub, " again "."))

          (:failed stacks)
          (let [[p r] (:failed stacks)] (refused-by-github p r))

          :else
          (let [in-stack (for [[p r] (:ok stacks) :when (:stack r)] [p (:stack r)])
                open-ids (set (map (comp :n :pr) open))
                by-n     (into {} (map (juxt (comp :n :pr) identity)) open)]
            (if (seq in-stack)
              (let [numbers (distinct (map (comp :number second) in-stack))
                    top     (peek (:prs (second (first in-stack))))]
                (cond
                  (< (count in-stack) (count open))
                  (refusal (str "Some of this workstream's open pull requests are in a GitHub stack ("
                                (ids (map first in-stack)) ") and others are not ("
                                (ids (remove (set (map first in-stack)) (map :pr open)))
                                "), so nido cannot tell which one is the whole change, and changed nothing. "
                                "Unstack the stack on GitHub, or add the others to it, " again "."))

                  (< 1 (count numbers))
                  (refusal (str "This workstream's open pull requests (" (ids (map :pr open)) ") are in "
                                (count numbers) " GitHub stacks (#" (str/join ", #" numbers) "), and one Land "
                                "lands one stack, so nothing was changed. Put them in one stack on GitHub, "
                                again "."))

                  (not (open-ids top))
                  (refusal (str "The top of GitHub stack #" (first numbers) ", "
                                (:repo (ffirst in-stack)) "#" top ", is not one of this workstream's open "
                                "pull requests (" (ids (map :pr open)) "), so nothing was changed. Record it "
                                "on the workstream (bb nido:workstream:ref:add), " again "."))

                  :else (assoc (by-n top) :stacked? true :open open)))
              (let [tips     (if (= 1 (count open))
                               open
                               (vec (remove (fn [t] (some #(based-on? % t) open)) open)))
                    contains-all? (fn [t]
                                    (let [others (remove #(= ((juxt :repo :n) (:pr t)) ((juxt :repo :n) (:pr %))) open)
                                          r      (read-all #(github/head-contains? (:repo %) (:n (:pr t)) (:n %))
                                                           (map :pr others))]
                                      (if (:failed r)
                                        r
                                        {:contains? (every? (comp :contains? second) (:ok r))})))]
                (cond
                  (= 1 (count tips)) (assoc (first tips) :stacked? false :open open)

                  (empty? tips)
                  (refusal (str "Every open pull request of this workstream (" (ids (map :pr open)) ") has "
                                "another based on it, so none is the top of the change and nothing was "
                                "changed. Fix their bases on GitHub, " again "."))

                  :else
                  (let [checked (map (fn [t] [t (contains-all? t)]) tips)
                        failed  (some (fn [[_ r]] (:failed r)) checked)
                        winners (vec (for [[t r] checked :when (:contains? r)] t))]
                    (cond
                      failed (let [[p r] failed] (refused-by-github p r))
                      (= 1 (count winners)) (assoc (first winners) :stacked? false :open open)
                      :else
                      (refusal (str "No one of this workstream's open pull requests ("
                                    (ids (map :pr tips)) ") has every other's commits on its branch, so nido "
                                    "cannot tell which one is the whole change, and changed nothing. Close the "
                                    "ones that are not part of it on GitHub, " again ".")))))))))))))

(defn- onto-default!
  "The one gate every settled PR `s` passes before it is handed to GitHub, stacked or not: refuse,
   writing nothing, when it or any other open PR of the workstream is based on a branch that is
   neither its own repository's default branch nor the head of one of the workstream's open PRs in
   that repository; otherwise, for a PR in no stack, move its base to its default branch when it is
   not there yet (a stacked one is collapsed onto its stack's base by github/land-pr!).
   {:status :ok} or the refusal."
  [{:keys [pr branches open stacked?]}]
  (let [default (:default-branch branches)
        foreign (remove (fn [q] (or (= (get-in q [:branches :default-branch]) (get-in q [:branches :base]))
                                    (some #(based-on? q %) open)))
                        (cons {:pr pr :branches branches} open))]
    (cond
      (seq foreign)
      (refusal (str (ids (distinct (map :pr foreign))) " " (if (next (distinct (map :pr foreign))) "are" "is")
                    " based on a branch that is neither its repository's default branch"
                    " nor another of this workstream's pull requests, so nido cannot tell what landing "
                    "it would merge, and changed nothing. Move "
                    (if (next (distinct (map :pr foreign))) "their bases" "its base")
                    " onto the default branch or onto this change's own branch on GitHub, "
                    again "."))

      (or stacked? (= default (:base branches))) {:status :ok}

      :else
      (let [r (github/retarget-pr! (:repo pr) (:n pr) default)]
        (if (= :ok (:status r)) r (refused-by-github pr (assoc r :base default)))))))

(defn- holds-finished
  "{:status :ok} when the settled PR `s` holds `commit`, the change's finished commit in the working
   copy the landing runs from, or when `commit` is nil; else the refusal: GitHub merges what the PR
   holds, so a commit never pushed to it would be left behind. Reads only; writes nothing."
  [{:keys [pr branches]} commit]
  (if (nil? commit)
    {:status :ok}
    (let [head (:head-sha branches)
          r    (github/commit-contains? (:repo pr) head commit)]
      (cond
        (not= :ok (:status r)) (refused-by-github pr r)
        (:contains? r)         {:status :ok}
        :else
        (refusal (str (:id pr) " holds commit " head ", not this working copy's finished commit " commit
                      ", so landing it would leave that commit behind, and nothing was changed. Push "
                      commit " to the PR's branch, then land again; the push alone needs no new rebase "
                      "or review. Never push while the PR is in the merge queue."))))))

(defn- settle-named
  "The PR `p` ({:id :repo :n}) a landing names, read as `settle` answers one: {:pr :stacked?
   :branches :open}, :open the workstream's own open PRs among `own`, or the refusal of a read
   that failed. Reads only; writes nothing."
  [p own]
  (let [branches (read-all #(github/pr-branches (:repo %) (:n %))
                           (cons p (remove #(= ((juxt :repo :n) p) ((juxt :repo :n) %)) own)))]
    (if-let [[q r] (:failed branches)]
      (refused-by-github q r)
      (let [stack (github/pr-stack (:repo p) (:n p))]
        (if (not= :ok (:status stack))
          (refused-by-github p stack)
          {:pr       p
           :stacked? (some? (:stack stack))
           :branches (second (first (:ok branches)))
           :open     (vec (for [[q b] (:ok branches) :when (= "open" (:state b))]
                            {:pr q :branches b}))})))))

(defn- submitted-pr
  "The PR ({:id :repo :n}) the record of workstream `ws-id`'s current landing says was handed to
   GitHub and is still there: the one its newest :submitted names, written after the newest entry
   that ends a landing, with no refusal of any PR and no ejection of this one written after it. nil
   when the record says otherwise. With `pr`, only that PR."
  [project ws-id pr]
  (let [cut       (->> (:entries (ws/read-ws project ws-id))
                       (filter #(reading/landing-boundary-kinds (:kind %))) (map :seq) (reduce max 0))
        steps     (filter #(> (:seq %) cut) (ws/entries-of project ws-id :landing))
        same?     (fn [a b] (and a b (= ((juxt :repo :n) a) ((juxt :repo :n) b))))
        submitted (->> steps
                       (filter #(= :submitted (:step %)))
                       (filter #(or (nil? pr) (same? pr (parse-ref (:pr %)))))
                       last)
        handed    (parse-ref (:pr submitted))]
    (when (and handed
               (not-any? #(and (> (:seq %) (:seq submitted))
                               (or (= :refused (:step %))
                                   (and (= :ejected (:step %)) (same? handed (parse-ref (:pr %))))))
                         steps))
      handed)))

(defn- finished-in
  "Whether the PR `p`, its branch at `head`, holds the finished commit `tip` answers when called:
   {:holds? true} — there being none included — {:holds? false :commit …}, or {:unread <why>}."
  [p head tip]
  (try
    (let [commit (when tip (tip))
          r      (when commit (github/commit-contains? (:repo p) head commit))]
      (cond
        (nil? commit)          {:holds? true}
        (not= :ok (:status r)) {:unread (str "GitHub said: " (:detail r))}
        :else                  {:holds? (boolean (:contains? r)) :commit commit}))
    (catch Exception e {:unread (or (ex-message e) (str (class e)))})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] [:maybe :map]]}
  on-its-way
  "Whether the landing asked of workstream `ws-id` was handed to GitHub already and is still on its
   way, or nil when there is a landing to make. The record is asked first (`submitted-pr`), and
   where it says so GitHub is asked too, since a PR can leave the queue before nido has recorded it:
     {:status :ok :already :queued|:auto|:merged :pr …}  GitHub holds it, or has merged it
     nil                                                GitHub holds it no more: land it anew
     {:status :undecided :pr … :detail …}               nothing was done, and :detail says what to do
   `:tip`, called only once GitHub holds the PR, answers the working copy's finished commit or nil
   for none. A PR in the queue or merged without it is still on its way, with :left-out that
   commit, or :unread why that could not be told: nothing may be pushed to it now. One only set to
   auto-merge can still take it, so there the answer is :undecided until it does.
   `:pr` is the PR the landing names, one of the workstream's own `:prs`. With none named, a
   submitted PR already merged answers for the workstream only when it is its one PR: another may
   be what is to land. Reads only; writes nothing."
  [project ws-id {:keys [pr prs tip]}]
  (when-let [{:keys [id repo n] :as p} (submitted-pr project ws-id (some-> pr parse-ref))]
    (let [r (try (github/merge-state repo n)
                 (catch Exception e {:error :gh :detail (or (ex-message e) (str (class e)))}))
          undecided (fn [& words] {:status :undecided :pr id :detail (apply str words)})]
      (cond
        (not= :ok (:status r))
        (undecided "nido handed " id " to GitHub to merge, and could not read whether it is still on its way, "
                   "so nothing was done: it is neither landed again nor refused. Push nothing to it. "
                   "Run this again once gh can reach " repo " (`gh auth status`)."
                   (when-not (str/blank? (str (:detail r))) (str " GitHub said: " (:detail r))))

        (= :none (:merge r)) nil

        (and (= :merged (:merge r)) (nil? pr)
             (next (distinct (map (juxt :repo :n) (keep parse-ref prs)))))
        nil

        :else
        (let [{:keys [holds? commit unread]} (finished-in p (:head r) tip)
              already {:status :ok :already (:merge r) :pr id}]
          (cond
            holds?                    already
            (not= :auto (:merge r))   (merge already (if unread {:unread unread} {:left-out commit}))
            unread
            (undecided id " is set to merge once its checks allow, and whether it holds this working copy's finished "
                       "commit could not be read, so nothing was done. Clear that, then run this again. " unread)
            :else
            (undecided id " is set to merge once its checks allow, but lacks this working copy's finished commit "
                       commit ", which would be left behind; nothing was done. Push " commit " to the PR's branch, "
                       "then run this again — unless the PR has entered the merge queue by then: never push to it "
                       "there. A commit that is more than a rebase is reviewed first (`bb nido:review:loop`).")))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :map]}
  land!
  "Land workstream `ws-id` of `project` by the procedure its recipe is bound to — the landing
   `project/landing` declared when the workstream was bound (`ws/recipe-binding`), so a project
   that changes its declaration later moves no workstream already bound:
   :pr-auto lands the PR as one merge — collapsing the GitHub stack it tops, then auto-merge, its
   merge queue, or a squash-merge where its repository has neither (github/land-pr!) — :pr-squash
   squash-merges it now the same way (github/squash-pr!), :push-main runs `bb nido:land` in :dir.

   The PR is :pr (`owner/repo#n`, which the caller has already checked is the workstream's own),
   or with no :pr the one `settle` finds among :prs, the workstream's own :github refs. Either is
   refused before anything is written when one of the workstream's open PRs sits on a foreign
   base (`onto-default!`); one in no stack is first moved onto its repository's default branch
   when it is based on another of the workstream's PRs, so a collapse cut short is finished by
   the next landing.

   With :commit, the finished commit of the working copy the landing runs from, a PR that does not
   hold it is refused before anything is written (`holds-finished`).

   A PR procedure with no PR to settle on, a bound declaration `project/landing` refused, and a
   workstream bound to no recipe ({:error :unbound}, naming the backfill) are refused before
   anything runs. {:status :ok :procedure … :via … :pr …}, or {:error … :detail …} where for
   a PR procedure :detail says what blocked the landing and what the person does next, and :github
   carries GitHub's own words beside it."
  [project ws-id {:keys [pr prs dir commit]}]
  (let [b (ws/recipe-binding project ws-id)
        l (:landing b)]
    (cond
      (nil? b)
      {:error :unbound :detail (str "Workstream " ws-id " " ws/unbound-why)}

      (map? l)
      (refusal (str "project " (name project) " declared :landing " (pr-str (:value l))
                    " when workstream " ws-id " was bound, which is none of :pr-auto, :pr-squash or :push-main"))

      :else
      (let [run  (fn [{:keys [repo n] :as p}]
                   (let [r (if (= :pr-squash l) (github/squash-pr! repo n) (github/land-pr! repo n))]
                     (if (= :ok (:status r)) r (refused-by-github p r))))
            ;; One entry per PR: refs spelled differently but naming one (repo, n) are one PR,
            ;; kept under the first spelling recorded, so nothing below counts a PR twice.
            own  (into [] (comp (keep parse-ref) (distinct-by (juxt :repo :n))) prs)
            [landed r]
            (cond
              (= :push-main l) [nil (push-main! dir)]

              (and (some? pr) (nil? (parse-ref pr)))
              [nil (refusal (str "a " (name l) " landing needs the workstream's own PR as owner/repo#n, and got "
                                 (pr-str pr) ", so nothing was changed. Name it as owner/repo#n, " again "."))]

              ;; A named PR lands only when it is one of the workstream's own, which :prs names.
              (and (some? pr) (not-any? #(= ((juxt :repo :n) (parse-ref pr)) ((juxt :repo :n) %)) own))
              [nil (refusal (str "PR " pr " is not one this workstream records as its own ("
                                 (if (seq own) (str/join ", " (map :id own)) "it records none")
                                 "), so nothing was changed. Name one of its own, " again "."))]

              (and (nil? pr) (empty? own))
              [nil (refusal (str "This workstream records no pull request, so a " (name l) " landing has "
                                 "nothing to land. Publish its change as a PR (/prepare-draft-pr), " again "."))]

              :else
              (let [s (if (some? pr) (settle-named (parse-ref pr) own) (settle own))]
                (if (:error s)
                  [(some-> pr parse-ref) s]
                  (let [h (holds-finished s commit)
                        m (if (= :ok (:status h)) (onto-default! s) h)]
                    [(:pr s) (if (= :ok (:status m)) (run (:pr s)) m)]))))]
        (cond-> (assoc r :procedure l) landed (assoc :pr (:id landed)))))))
