(ns nido.coordinator.lane.restore
  "Bring back what a failed session start stopped.

   What a person was working in comes back up through the session verb `up`, asked by the process
   running the restore — the recovery's own turn — and never performed by the daemon itself. Where
   the session runs in nido's runtime, that `up` runs in a verb container the core starts on the
   clutch's release, as every session verb does (`nido.session.lifecycle`): the nido code that
   brings it up is the release's, whatever the recovery's worktree holds. That is sound because a
   failure whose cause is nido's own is never restored here (below), and a project defect's fix
   waits in a PR: what lets its session start meanwhile is a remedy to the session's own state (a
   reset), which any code brings up alike.

   A start kept on behalf of a Run or a reply's turn is withdrawn: the core runs every turn now,
   and a turn whose session did not come up ended failed there, so there is nothing left here to
   continue.

   A failure whose cause is a defect in nido's source is not restored: it is phoned home, and this
   is the one place a :defect is handed to phonehome — recorded on the recovery run first
   (`phone-home!`), and handed again from that record until it is (`hand-off-phoned-home!`)."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.session :as session]
   [nido.coordinator.record.session-events :as session-events]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.platform.phonehome :as phonehome]
   [nido.session.failure :as failure]
   [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  continuation
  "What continues failure `f` once its session is up, given `facts` read for it: :typed? (whether
   a person typed a prompt in the failed session within `session/worked-window-ms` before it
   failed, or :unread).

     {:kind :none}                       a person's start; bringing it up is all
     {:kind :withdrawn}                  a start made for a Run or a reply's turn, or one naming a
                                         session `up!` now refuses; there is nothing left to
                                         continue
     {:kind :unread}                     a person's start whose prompt log could not be read:
                                         nothing is decided, and the failure stays owed
     {:kind :withdrawn :why :no-person}  a start kept as a person's in a session nobody typed into
                                         in the day before it failed — restoring it would only
                                         bring up what nobody is working in

   An unnameable session predates the refusal: restoring it could only be refused again, and the
   refusal is not a failure, so it would stay owed forever."
  [f {:keys [typed?]}]
  (let [{:keys [kind]} (:origin f)]
    (cond
      (or (some-> (:session f) lifecycle/session-name-problem)
          (some-> (get-in f [:opts :branch]) lifecycle/session-name-problem)
          (#{:run :resume} kind))
      {:kind :withdrawn}

      (= :unread typed?)
      {:kind :unread}

      (not typed?)
      {:kind :withdrawn :why :no-person}

      :else
      {:kind :none})))

(defn- typed-before?
  "Whether a person typed a prompt in failure `f`'s session within `session/worked-window-ms`
   before it failed, or :unread when the prompt log could not be read — which says nothing about
   who typed. A failure whose time does not parse was typed into by no one."
  [f]
  (try
    (boolean
     (when-let [failed-at (try (java.time.Instant/parse (str (:at f))) (catch Exception _ nil))]
       ;; Compared as times, never as text: one that falls on a whole millisecond prints no
       ;; microseconds, and sorts as text after a later one of the same millisecond.
       (let [typed (->> (session-events/prompts-since (- (.toEpochMilli failed-at) session/worked-window-ms))
                         (filterv #(not (pos? (compare (java.time.Instant/parse (str (:at %))) failed-at))))
                         session/prompted-sessions)]
         (contains? typed [(name (:project f)) (str (:session f))]))))
    (catch Exception _ :unread)))

(defn- restore-one!
  "Bring failure `f` back. Returns its outcome."
  [f]
  (let [cont   (continuation f {:typed? (typed-before? f)})
        origin (assoc (:origin f) :restoring (:id f))]
    (case (:kind cont)
      :unread
      {:failure (:id f) :outcome :not-restored
       :note    "the prompt log could not be read, so whether a person was working in it is unknown; left owed"}

      :withdrawn
      (cond-> {:failure (:id f) :outcome :withdrawn}
        (:why cont) (assoc :why (:why cont)))

      (try
        ;; On the runtime of the workstream holding it now, else one of its own: a kept failure
        ;; carries no key, since who holds the session may have changed since it failed.
        (lifecycle/up! (:session f)
                       (let [held-by (cws/of-session (keyword (name (:project f))) (:session f))]
                         (cond-> (assoc (:opts f) :project (:project f) :origin origin)
                           held-by (assoc :runtime-key held-by))))
        {:failure (:id f) :outcome :restored :continuation {:kind :none}}
        (catch Throwable t
          (let [left (some #(:session-failure/id (ex-data %))
                           (take-while some? (iterate #(.getCause ^Throwable %) t)))]
            (cond-> {:failure (:id f) :outcome :not-restored
                     :note    (str/trim (str (ex-message t)))}
              left (assoc :failure-left left))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :map]}
  restore!
  "Restore every failure of recovery run `unit-of-work-key`'s cause still owed, and record one
   :session-restored on the run with each failure's outcome.

   Refuses — throws with :reason — on a run that is not a recovery (:not-a-recovery) or has
   recorded no :session-diagnosis (:undiagnosed): restoring an undiagnosed failure is repair by
   guesswork. A failure held under the release the clutch runs (start-failures' held) is not
   restored, whatever else the cause owes: what a defect in nido's source failed stays failed
   until the clutch runs another release. Refuses (:held) when every owed failure is held.

   Returns {:outcomes [...] :settled? bool}, :settled? when nothing of the cause is owed any
   more; :outcomes is empty when nothing was owed, and nothing is recorded then."
  [project unit-of-work-key]
  (let [run      (some #(when (= unit-of-work-key (:key %)) %) (records/runs project))
        payload  (-> run :run :payload)
        _        (when-not (= start-failures/adapter (:adapter payload))
                   (throw (ex-info (str unit-of-work-key " is not a session recovery") {:reason :not-a-recovery})))
        _        (when-not (some #(= :session-diagnosis (:kind %)) (:records run))
                   (throw (ex-info (str unit-of-work-key " has recorded no :session-diagnosis — diagnose before restoring")
                                   {:reason :undiagnosed})))
        cause    (str (:cause payload))
        owed-now #(->> (start-failures/owed-failures)
                       (filter (fn [f] (failure/of-cause? cause f)))
                       (sort-by :id))
        owed     (owed-now)
        held     (start-failures/held (start-failures/recoveries) (map :id owed)
                                      (start-failures/running-release))
        _        (when (and (seq owed) (= (count owed) (count held)))
                   (throw (ex-info (str unit-of-work-key " diagnosed a nido defect phoned home under the release the clutch runs"
                                        " — its sessions stay failed until the clutch runs a release that fixes it")
                                   {:reason :held})))
        outcomes (mapv restore-one! (remove #(contains? held (:id %)) owed))]
    (when (seq outcomes)
      (records/append-to-run! unit-of-work-key {:kind :session-restored :outcomes outcomes}))
    {:outcomes outcomes :settled? (empty? (owed-now))}))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  recovery-run-key
  "The core key of the run the calling turn runs in (`NIDO_CORE_WORK`) — `work:<project>/<id>` — or
   nil in a process running in no turn. Never a run a caller names: what acts for a recovery run
   is that run's own turn."
  []
  (not-empty (System/getenv "NIDO_CORE_WORK")))

(defn- project-of-key [unit-of-work-key]
  (some-> (str unit-of-work-key) (str/split #"[:/]") second keyword))

(defn- defect-id
  "The id a defect of `cause` is phoned home under while the clutch runs `release` — derived from
   the cause, the source the release was built from (`start-failures/release-source`) and the
   clutch phoning it home (`phonehome/origin`), never minted, so every attempt at one defect, a
   retry after a send that threw or a reinstall of the same code included, names the one message
   send! hands off once, while the same defect from another clutch is a message of its own."
  [cause release]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256")
                   (.getBytes (pr-str [cause (start-failures/release-source release) (phonehome/origin)])
                              "UTF-8"))]
    (str "defect-" (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 24))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  phone-home!
  "Phone the defect in nido's source that the recovery run the calling turn runs in
   (`recovery-run-key`) diagnosed home to the mothership,
   as :defect `body`: first record on the run a :session-phoned-home naming its cause's owed
   failures, the release the clutch runs and the defect with the id it is sent under, and only
   once that is written hand it to phonehome's send! under that id. Answers {:id :failures
   :release}. The id is the one this run recorded under the source of the release, else the
   cause's under the release (`defect-id`), so phoning one defect home again — a retry after a
   send that threw — writes no second record where the first names every owed failure, and hands
   off, under the one id, what the first record carries.

   Refuses — throws with :reason — in a process running in no turn (:no-run), on a run that is not
   a recovery (:not-a-recovery), one whose
   latest :session-diagnosis is not :nido-defect (:not-a-nido-defect), one whose cause owes
   nothing (:nothing-owed), and in a clutch that runs no release (:no-release): the record is what
   holds the cause, and it holds per release."
  [body]
  (let [unit-of-work-key (or (recovery-run-key)
                    (throw (ex-info "phone-home! runs in a recovery run's own turn — this process runs in none (NIDO_CORE_WORK unset)"
                                    {:reason :no-run})))
        run     (some #(when (= unit-of-work-key (:key %)) %) (records/runs (project-of-key unit-of-work-key)))
        payload (-> run :run :payload)
        _       (when-not (= start-failures/adapter (:adapter payload))
                  (throw (ex-info (str unit-of-work-key " is not a session recovery") {:reason :not-a-recovery})))
        diag    (last (filter #(= :session-diagnosis (:kind %)) (:records run)))
        _       (when-not (= :nido-defect (:verdict diag))
                  (throw (ex-info (str unit-of-work-key " has recorded no :nido-defect :session-diagnosis — diagnose before phoning home")
                                  {:reason :not-a-nido-defect})))
        cause   (str (:cause payload))
        owed-fs (filter #(failure/of-cause? cause %) (start-failures/owed-failures))
        ;; A recovery fired before causes became the clutch's names its cause by the earlier
        ;; key: the defect is phoned home under the key its failures have now.
        cause   (if-let [f (first owed-fs)] (failure/cause f) cause)
        owed    (->> owed-fs (map :id) sort vec)
        _       (when (empty? owed)
                  (throw (ex-info (str "cause " cause " owes nothing — there is nothing to phone home for")
                                  {:reason :nothing-owed})))
        release (start-failures/running-release)
        _       (when-not release
                  (throw (ex-info "this clutch runs no release — bb nido:core:install first" {:reason :no-release})))
        ;; What this run already phoned home under the release's source, by the id it recorded:
        ;; a recorded id is never derived again, so a key that changed since cannot split one
        ;; defect into two messages.
        source  (start-failures/release-source release)
        prior   (filter #(and (= :session-phoned-home (:kind %))
                              (= source (start-failures/release-source (:release %))))
                        (:records run))
        id      (or (-> prior first :defect :id) (defect-id cause release))
        ;; The message is read from its body alone in the mothership: the cause, the failures held
        ;; here and the release they are held under are said in it
        ;; [recovery-in-every-clutch-phoned-home-body-says-what-is-held]. One recorded is sent as it
        ;; was: it is reused only under the source that recorded it, so it says them too.
        body    (or (-> prior first :defect :body)
                    (str body "\n\nCause " cause ", held in the origin clutch under release " release ": "
                         (str/join ", " owed)))]
    (when-not (every? (set (mapcat :failures prior)) owed)
      (records/append-to-run! unit-of-work-key {:kind     :session-phoned-home
                                       :failures owed
                                       :release  release
                                       :defect   {:id id :body body}}))
    (phonehome/send! {:kind :defect :body body :id id})
    {:id id :failures owed :release release}))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  hand-off-phoned-home!
  "Hand to phonehome's send! again, under its recorded id, every defect a :session-phoned-home of
   the clutch's recoveries names under the release the clutch runs now — so a defect whose send a
   crash cut off after its record was written is still handed off, and one already handed off,
   which send! does not hand off twice, changes nothing. Answers the ids handed."
  []
  (if-let [release (start-failures/running-release)]
    (vec (for [r (start-failures/recoveries)
               p (get-in r [:entries :session-phoned-home])
               :when (= (start-failures/release-source release)
                        (start-failures/release-source (:release p)))
               :let [{:keys [id body]} (:defect p)]]
           (:id (phonehome/send! {:kind :defect :body body :id id}))))
    []))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:maybe :string]] :map]}
  dismiss!
  "Record that a person dismissed recovery run `run-id` of `project`, settling every failure it
   named without restoring it (report/RecoveryDismissed). Answers {:recovery run-id :settles ids},
   the failures the dismissal settled.

   Only a recovery that is over and left something owed can be dismissed. Refuses — throws with
   :reason — for an id that names no recovery (:no-such-recovery), one still queued or running
   (:in-flight), and one already settled, by its own restores, a close or an earlier dismissal
   (:settled). The check reads the journal it appends to, so two dismissals of one run record one."
  [project run-id note]
  (records/decide-and-append!
   (records/journal project start-failures/journal-name)
   (fn [_]
     (let [r (some #(when (= run-id (:ws-id %)) %) (start-failures/recoveries))
           state (-> r :runs peek :state)]
       (cond
         (nil? r)
         (throw (ex-info (str run-id " is no recovery of " (name project)) {:reason :no-such-recovery}))
         (#{:queued :running} state)
         (throw (ex-info (str run-id " is still " (name state) " — it can be dismissed once it is over")
                         {:reason :in-flight}))
         (empty? (remove (set (:settled r)) (:named r)))
         (throw (ex-info (str run-id " is settled already — nothing it named is owed")
                         {:reason :settled}))
         :else
         {:append (cond-> {:kind :recovery-dismissed :recovery run-id :by :person}
                    (not (str/blank? note)) (assoc :note note))
          :then   {:recovery run-id :settles (vec (sort (remove (set (:settled r)) (:named r))))}})))))
