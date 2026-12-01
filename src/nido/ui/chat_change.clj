(ns nido.ui.chat-change
  "A chat's unlanded change as the dashboard holds it: the protocol by which an editing chat's
   change is shown, published or thrown away, kept per session so every chat that edits a worktree
   of its own — the catalog's design chat, each UI-specialist side chat — runs the same one.

   HIDES, per session: the worktree lock that orders a send's acceptance, a close, a seal, a
   rejoin and a preview's refresh, and which thread holds it, so a guard on that thread runs inside
   the hold rather than waiting on itself; the sealed revision a publish holds from its seal until the worktree is back on main;
   that a rejoin found the lock held and is owed to whoever releases it; and which conflicted paths
   were last said in the conversation. Across sessions: that a publish runs, so publishes run one at
   a time and no two of them set and push main at once. And when things follow: a turn's end
   rejoins and refreshes the session's preview; a publish's or a revert's end refreshes it unless a
   turn runs (the turn's own end will); and every move of the change redraws the bar. How a
   landing's printed lines become the bar's step, its landing or its refusal is here too.

   A caller names its session in a desk — `{:project :session :chat :on-change :on-preview :open?}`: the
   conversation (`:chat`, a `nido.session.chat` chat) notes go to and whose turn is read as running,
   what to call whenever the change or how its publish went moved (`:on-change`, no arguments —
   redraw the bar), and what to call once the preview was refreshed (`:on-preview`, optional), and
   whether the caller still acts on the session (`:open?`, no arguments, optional — open without
   it), asked under the worktree lock, so nothing is accepted, sealed or thrown away there once a
   close decided under it was taken. The page around the bar is the caller's own.

   The lock is a semaphore, not a monitor: a Publish takes it on one thread and its landing
   releases it from another, as soon as the landing verb has loaded its code from the sealed tree.
   State lives in this process: a dashboard restart forgets a sealed revision, after which the bar
   shows one pending change until the next rejoin."
  (:require [clojure.string :as str]
            [nido.coordinator.control :as control]
            [nido.session.change :as change]
            [nido.session.chat :as chat]
            [nido.session.preview :as preview]))

(defn- k-of [{:keys [project session]}] [(name project) session])

(defonce ^:private locks
  ;; [project session] -> the worktree's Semaphore.
  (atom {}))

(defonce ^:private publishing
  ;; [project session] -> what the change bar says beside the change: {:running? :step :sealed},
  ;; {:landed :sealed}, {:refused}, {:reverted? true} or {} — see nido.ui.components.chat/change-bar.
  ;; :sealed is the revision a publish fixed, held from its seal until the worktree is back on main.
  (atom {}))

(defonce ^:private noted-conflicts
  ;; [project session] -> the conflicted paths last said in the conversation, so a rejoin checked
  ;; again on every stream opening says them once.
  (atom {}))

(defonce ^:private rejoin-deferred
  ;; [project session] -> a rejoin that found the worktree lock held, owed to whoever releases it.
  (atom {}))

(defn- lock-of ^java.util.concurrent.Semaphore [desk]
  (let [k (k-of desk)]
    (get (swap! locks update k #(or % (java.util.concurrent.Semaphore. 1))) k)))

(defonce ^:private holders
  ;; [project session] -> the thread that took the worktree lock, until it is released — from
  ;; whichever thread releases it.
  (atom {}))

(defn- acquire!
  "Take the session's worktree lock, waiting for it, as the current thread's."
  [desk]
  (.acquire (lock-of desk))
  (swap! holders assoc (k-of desk) (Thread/currentThread)))

(defn- try-acquire!
  "Take the session's worktree lock as the current thread's if it is free; true when taken."
  [desk]
  (when (.tryAcquire (lock-of desk))
    (swap! holders assoc (k-of desk) (Thread/currentThread))
    true))

(defn- holding?
  "Whether the current thread took the session's worktree lock and has not released it."
  [desk]
  (identical? (Thread/currentThread) (get @holders (k-of desk))))

(defn- state-of [desk] (get @publishing (k-of desk) {}))
(defn- set-state! [desk v] (swap! publishing assoc (k-of desk) v))

(defn- settle!
  "Say `v` beside the session's change unless a publish of it is reserved or runs — decided in the
   one swap that writes it, so no publish claimed meanwhile is erased. True when it was said."
  [desk v]
  (let [k (k-of desk)
        [before] (swap-vals! publishing (fn [m] (if (get-in m [k :running?]) m (assoc m k v))))]
    (not (get-in before [k :running?]))))

(defn- open?
  "Whether the desk's caller still acts on its session: what its `:open?` says, open without one."
  [{f :open?}]
  (if f (boolean (f)) true))

(defn- busy? [{c :chat}] (boolean (:busy? (chat/transcript c))))

(defn- changed! [{:keys [on-change]}] (when on-change (on-change)))

(declare rejoin!)

(defn- release-worktree!
  "Release the session's worktree lock, then make a rejoin that found it held."
  [desk]
  (swap! holders dissoc (k-of desk))
  (.release (lock-of desk))
  (let [k (k-of desk)
        [before] (swap-vals! rejoin-deferred assoc k false)]
    (when (get before k) (rejoin! desk))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  guard
  "Run `f` holding the session's worktree lock, waiting for it: what a send's acceptance, a UI
   chat's close and a preview's start or refresh run inside, so none falls between a seal and its
   landing or inside a rejoin.
   Nil, `f` not run, when the desk's `:open?` says its caller no longer acts on the session. A
   thread that already holds the lock — a guard, a rejoin or a seal on it — runs `f` inside that
   hold rather than waiting on itself."
  [desk f]
  (if (holding? desk)
    (when (open? desk) (f))
    (do (acquire! desk)
        (try (when (open? desk) (f)) (finally (release-worktree! desk))))))

(defn- onto-main!
  "Holding the worktree lock, with no turn running: bring the worktree onto origin's main if it is
   not already there, forget the sealed revision once it is, and say in the conversation which
   paths a rebase left conflicted — once for each set of them. A worktree that cannot be read is
   left as it is."
  [{:keys [project session] c :chat :as desk}]
  (when-let [paths (try (change/onto-main! project session) (catch Exception _ nil))]
    (swap! publishing update (k-of desk) dissoc :sealed)
    (when (and (seq paths) (not= paths (get @noted-conflicts (k-of desk))))
      (chat/note! c (str "Bringing the newer edits onto main left conflicts in "
                         (str/join ", " paths) "; resolve them before publishing.")))
    (swap! noted-conflicts assoc (k-of desk) (not-empty paths))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  rejoin!
  "Bring the session's worktree onto main when neither a turn nor a publish runs. When something
   holds the worktree now — a send, a close, a seal or a rejoin — it is made when that releases
   the lock. Never waits for the lock, so a caller already holding it cannot deadlock on it."
  [desk]
  (let [k (k-of desk)]
    ;; Owed before the attempt: a holder releasing between a failed attempt and the mark would miss it.
    (swap! rejoin-deferred assoc k true)
    (when (try-acquire! desk)
      (swap! rejoin-deferred assoc k false)
      (try (when-not (or (busy? desk) (:running? (state-of desk)))
             (onto-main! desk))
           (finally (release-worktree! desk))))))

(defn- refresh-preview!
  "Bring the session's preview to what its worktree holds now and tell the caller; a refresh that
   fails is said in the conversation, prefixed by `why`, and the preview is left as it was. Under
   the worktree lock, and only while the caller still acts on the session, so no preview is
   started after a close decided under it."
  [{:keys [project session on-preview] c :chat :as desk} why]
  (guard desk
         #(try (preview/refresh! project session)
               (when on-preview (on-preview))
               (catch Exception e
                 (chat/note-error! c (str why (ex-message e)))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  after-turn!
  "After a turn on the session: bring the worktree onto main if a landing left it behind, refresh
   the session's preview with what the agent changed, and tell the caller the change and the
   preview moved. When the sync refuses or the preview will not start, the conversation says why,
   under the turn: the edit is in the worktree but not on screen, and a person must not read the
   old preview as the new code."
  [desk]
  (rejoin! desk)
  (refresh-preview! desk "The preview was not refreshed, so it still shows the code before this turn: ")
  (changed! desk))

(defn- after-change!
  "Bring the preview to what the worktree holds now, and say so in the bar. While a turn runs only
   the bar: the turn's own end refreshes the preview."
  [desk]
  (when-not (busy? desk)
    (refresh-preview! desk "The preview was not refreshed: "))
  (changed! desk))

(def ^:private step-line #"^land · (.+)$")
(def ^:private refused-line #"^(?:land|land:record) REFUSED · (.+)$")
(def ^:private pushed-line #"^land pushed · ([0-9a-f]+)$")
(def ^:private failed-line #"^land · coordinator no restart owed · FAILED · (.+)$")

(defn- land!
  "Land the sealed revision `sealed` — the worktree lock held, and released here as soon as the
   landing verb prints its first `land · ` line, by which it has loaded its code from the sealed
   tree. The bar follows its steps; a push origin's main took is a landing, whatever went wrong
   after it, and anything before it is a refusal that leaves every edit where it was."
  [{:keys [project session] c :chat :as desk} sealed]
  (let [seen     (atom {})
        released (atom false)
        release! #(when (compare-and-set! released false true) (release-worktree! desk))
        exit     (try (change/publish! project session sealed
                                       (fn [line]
                                         (when-let [[_ st] (re-find step-line line)]
                                           (release!)
                                           (swap! publishing update (k-of desk) assoc :step st)
                                           (changed! desk))
                                         (when-let [[_ why] (re-find refused-line line)]
                                           (swap! seen update :refused #(or % why)))
                                         (when-let [[_ why] (re-find failed-line line)]
                                           (swap! seen assoc :failed why))
                                         (when-let [[_ c] (re-find pushed-line line)]
                                           (swap! seen assoc :landed c))))
                      (catch Exception e (swap! seen assoc :refused (ex-message e)) -1)
                      (finally (release!)))
        {:keys [landed refused failed]} @seen]
    (if landed
      (do (set-state! desk {:landed landed :sealed sealed})
          (chat/note! c (str "Published to main as " landed "."
                             (when-not (zero? exit)
                               (str " What followed the push did not complete: "
                                    (or failed refused (str "bb nido:land exited " exit)) ".")))))
      (let [why (or refused (str "bb nido:land exited " exit))]
        (set-state! desk {:refused why})
        (chat/note! c (str "Not published: " why ". Nothing was pushed, and every edit, "
                           "the ones made since Publish included, is still in the worktree."))))
    (rejoin! desk)
    (after-change! desk)))

(defn- claim-publish!
  "Mark the session's publish as running, unless a publish of any session already runs; true when
   it was marked. One swap over every session, so two Publishes cannot both see none running."
  [desk]
  (let [k (k-of desk)
        [before] (swap-vals! publishing
                             (fn [m] (if (some :running? (vals m))
                                       m
                                       (update m k assoc :running? true))))]
    (not (some :running? (vals before)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :any]}
  publish!
  "Publish the change the bar showed as `rev`: under the worktree lock, unless a turn on the
   session runs, bring the worktree onto main if a landing left it behind, then seal `rev` and land
   it through the landing verb, refreshing the preview once it ends unless a turn runs. Refused —
   nil, nothing sealed — while a turn on the session runs; and while a publish of any session runs,
   which the bar then says, keeping the change for a Publish once that one has ended. A change that
   is no longer `rev` by then — the agent changed it, or the rejoin moved it — is not sealed, and
   the bar is redrawn to show what it is now. True when it started."
  [desk rev]
  (when (and rev (not (busy? desk)))
    (if-not (claim-publish! desk)
      (do (when (settle! desk {:refused (str "another chat's change is being published; publish this "
                                             "one once that has ended — nothing here was touched")})
            (changed! desk))
          nil)
      (do
        (future
          (acquire! desk)
          (let [{:keys [project session] c :chat} desk
                sealed (try (when (and (open? desk) (not (busy? desk)))
                              (onto-main! desk)
                              (change/seal! project session rev))
                            (catch Exception e
                              (chat/note-error! c (str "The change could not be sealed: " (ex-message e)))
                              nil))]
            (if sealed
              (do (set-state! desk {:running? true :sealed sealed})
                  (changed! desk)
                  (land! desk sealed))
              (do (swap! publishing update (k-of desk) dissoc :running?)
                  (release-worktree! desk)
                  (changed! desk)))))
        true))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  revert!
  "Throw the session's unlanded change away, unless a turn or a publish of it runs, then refresh
   the session's preview unless a turn runs. True when it was thrown away."
  [{:keys [project session] c :chat :as desk}]
  (when (guard desk
               #(when-not (or (busy? desk) (:running? (state-of desk)))
                  (try (change/revert! project session)
                       (settle! desk {:reverted? true})
                       (chat/note! c "The person threw away every unlanded edit; the worktree is on main.")
                       (catch Exception e
                         (settle! desk {:refused (str "the edits could not be thrown away: " (ex-message e))})))
                  true))
    (after-change! desk)
    true))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  bar
  "What the session's change bar renders — `{:change :publishing}`, see
   `nido.ui.components.chat/change-bar`: its unlanded change (only what the worktree holds above a
   sealed revision while one is held), how its last publish went, the change a held seal lands,
   and the latest landing as Control reports it at this read — asked each time, because the
   daemon restarting onto a landing is what erases this process's state, and the record is what
   survives it. A worktree that cannot be read — there is none yet, or jj refuses — shows no
   change and says why under `:unreadable`."
  [{:keys [project session] :as desk}]
  (let [{:keys [sealed] :as p} (state-of desk)
        [change unreadable] (try [(change/pending project session sealed) nil]
                                 (catch Exception e [nil (or (ex-message e) (str e))]))]
    (cond-> {:change     change
             :publishing (cond-> (assoc (dissoc p :sealed) :restart (control/latest-landing))
                           ;; As long as the sealed revision is held — after it lands too, until
                           ;; the worktree rejoins.
                           sealed (assoc :landing (try (change/landing project session sealed)
                                                       (catch Exception _ nil))))}
      unreadable (assoc :unreadable unreadable))))
