(ns nido.core.reconcile-test
  "The reaper (nido.core.reconcile/reap!): it commits nothing resting on an Enclosure until its
   reading has answered and its end is confirmed [reap-converges], and every outcome it commits
   carries the Enclosure's meter [every-attempt-is-metered]."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.buffer :as buffer]
            [nido.core.domain :as d]
            [nido.core.reconcile :as reconcile]
            [nido.platform.container-jobs-test]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(def ^:private launcher {:host "elsewhere-but-asked" :pid 1 :process-started 0})

(defn- launched
  "A workstream whose Job j's Attempt is recorded in Enclosure e1, bound to `launcher`."
  []
  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
      (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
              :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
      (step! {:command :admit-job :job "j" :now 110})
      (step! {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"
              :bound {:launcher launcher} :now 120})))

(deftest a-launcher-s-death-is-committed-only-once-its-enclosure-is-ended
  (let [log      (atom [])
        lives    (atom [{:unavailable true :why "ps did not answer"} {:live #{"e1"}}])
        ends     (atom [{:ended false :why "members still live"} {:ended true}])
        next!    (fn [a] (let [x (first @a)] (when (next @a) (swap! a rest)) x))]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! log conj [:submit e]) nil)
                      :alive?   (constantly false)
                      :live     (fn [] (let [r (next! lives)] (swap! log conj [:live r]) r))
                      :end!     (fn [id] (let [r (next! ends)] (swap! log conj [:end id r]) r))
                      :sample   (fn [_] {:usage {:cpu-usec {:value 42 :partial false}}})
                      :retry-ms 1})
    (let [kinds (mapv first @log)
          submit-at (.indexOf kinds :submit)]
      (is (= [:live :live :end :end :submit] (take 5 kinds))
          "read again until answered, ended again until confirmed, and only then committed")
      (is (pos? submit-at))
      (let [[_ {:keys [command]}] (nth @log submit-at)]
        (is (= [:record-outcome "j" :failed :launcher-gone]
               [(:command command) (:job command) (:outcome command) (get-in command [:detail :reason])]))
        (is (= {:cpu-usec {:value 42 :partial false}} (get-in command [:measured :usage]))
            "its Enclosure's meter rides on the outcome")))))

(deftest an-enclosure-started-after-the-listing-is-ended-before-its-job-is-failed
  ;; The listing answers, the container starts, and only then does its Launcher die: the pass reads
  ;; the Launcher gone and holds a listing that never named the container.
  (let [log     (atom [])
        running (atom #{})
        ends    (atom [{:ended false :why "the runtime did not answer"} {:ended true}])]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [{:keys [command]}] (swap! log conj [(:outcome command) @running]) nil)
                      :alive?   (constantly false)
                      :live     (fn [] (let [r {:live @running}] (swap! running conj "e1") r))
                      :end!     (fn [id] (let [r (first @ends)]
                                           (swap! ends rest)
                                           (when (:ended r) (swap! running disj id))
                                           r))
                      :exited   (constantly {:exited #{}})
                      :retry-ms 1})
    (is (= [[:failed #{}]] @log) "nothing of it runs by the time its Job is failed")
    (is (empty? @ends) "an end that is not confirmed is made again")))

(deftest a-pass-that-waits-on-a-reading-says-what-it-waits-on
  ;; A core whose runtime refuses it makes its first pass for ever, before it serves: without this
  ;; its log is empty.
  (let [lives (atom [{:unavailable true :why "the gate refused"} {:unavailable true :why "the gate refused"}
                     {:unavailable true :why "no daemon"} {:live #{}}])
        err   (java.io.StringWriter.)]
    (binding [*err* err]
      (reconcile/reap! {:states (constantly {}) :submit (constantly nil) :alive? (constantly true)
                        :live   (fn [] (let [r (first @lives)] (swap! lives rest) r))
                        :exited (constantly {:exited #{}})
                        :retry-ms 1}))
    (is (= ["the gate refused" "no daemon"]
           (map second (re-seq #"waiting on the reading of the live Enclosures, asked again until it answers: (.*)"
                               (str err))))
        "each reason once, as it changes")))

(deftest nothing-is-committed-while-the-reading-never-answers
  (let [submitted (atom [])
        n (atom 0)]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! submitted conj e) nil)
                      :alive?   (constantly false)
                      :live     (fn [] {:unavailable true :why "no"})
                      :end!     (fn [_] {:ended true})
                      :retry-ms 1
                      :stop?    #(> (swap! n inc) 3)})
    (is (empty? @submitted) "the Job stays awaited: its processes may still run")))

(deftest a-client-job-whose-opener-is-gone-before-its-attempt-is-recorded-is-cancelled
  (let [opened   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                     (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
                             :budget-ms 60000 :spec {} :now 100 :stream "p/ws" :launcher launcher}))
        admitted (step! opened {:command :admit-job :job "j" :now 110})]
    (doseq [[what st] [["Pending" opened] ["admitted, nothing started" admitted]]]
      (testing what
        (let [submitted (atom [])]
          (reconcile/reap! {:states   (constantly {"p/ws" st})
                            :submit   (fn [e] (swap! submitted conj e) nil)
                            :alive?   (constantly false)
                            :live     (constantly {:live #{}})
                            :retry-ms 1})
          (is (= [["outcome/p/ws/j/1" :record-outcome :cancelled :opener-gone]]
                 (mapv (fn [{:keys [key command]}] [key (:command command) (:outcome command)
                                                    (get-in command [:detail :reason])])
                       @submitted)))
          (let [[s' _ refused] (d/step st (assoc (:command (first @submitted)) :now 200))]
            (is (nil? refused) "the core takes it")
            (is (= :cancelled (get-in s' [:jobs "j" :status])))))))
    (testing "an opener still running leaves it waiting"
      (let [submitted (atom [])]
        (reconcile/reap! {:states (constantly {"p/ws" opened}) :submit #(swap! submitted conj %)
                          :alive? (constantly true) :live (constantly {:live #{}}) :retry-ms 1})
        (is (empty? @submitted))))))

(deftest a-reaped-attempt-is-classified-and-metered-from-what-its-launcher-kept
  (let [submitted (atom [])
        reads     (atom [])
        kept      {:stderr "fork: retry: Resource temporarily unavailable\n" :forks-refused 2
                   :usage {:cpu-usec {:value 7 :partial false}}}]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! submitted conj e) nil)
                      :alive?   (constantly false)
                      :live     (constantly {:live #{}})
                      :sample   (fn [_] (throw (ex-info "its process is gone" {})))
                      :kept     (fn [id n] (swap! reads conj [id n]) kept)
                      :now      (constantly 5000)
                      :retry-ms 1})
    (is (= [["p/ws/j" 1]] @reads) "read under the launch id its executor started it with")
    (let [{:keys [command]} (first @submitted)]
      (is (= :failed (:outcome command)))
      (is (= {:reason :resource-exhausted :at 5000 :was {:reason :launcher-gone} :pid-refusals 2}
             (dissoc (:detail command) :message))
          "the host's refusal, kept in its run directory, classifies it as a watched end would")
      (is (= {:cpu-usec {:value 7 :partial false}} (get-in command [:measured :usage]))
          "the usage its launcher kept, no pass having sampled it")
      (let [[s' _ refused] (d/step (launched) (assoc command :now 5000))]
        (is (nil? refused))
        (is (= :failed (get-in s' [:jobs "j" :status])))))
    (testing "nothing kept of it: an ordinary launcher-gone failure"
      (reset! submitted [])
      (reconcile/reap! {:states (constantly {"p/ws" (launched)}) :submit #(swap! submitted conj %)
                        :alive? (constantly false) :live (constantly {:live #{}})
                        :kept (fn [_ _] {:usage {}}) :retry-ms 1})
      (is (= {:reason :launcher-gone} (get-in (first @submitted) [:command :detail])))
      (is (true? (get-in (first @submitted) [:command :actions-unknown?]))
          "nothing watched it to its end, so what it did is unknown"))))

(deftest a-unit-turn-whose-launcher-died-leaves-an-unknown
  ;; [effects-recorded-before-attempted-unknown-on-recovery] and nothing starts on its unit until
  ;; that unknown settles
  (let [submitted (atom [])
        st (assoc-in (launched) [:jobs "j" :unit] "u1")
        st (assoc-in st [:units "u1"] {:id "u1" :project "p" :status :open :unknowns #{}})]
    (reconcile/reap! {:states (constantly {"p/ws" st}) :submit #(swap! submitted conj %)
                      :alive? (constantly false) :live (constantly {:live #{}})
                      :kept (fn [_ _] nil) :retry-ms 1})
    (let [[s' _ refused] (d/step st (assoc (:command (first @submitted)) :now 5000))]
      (is (nil? refused))
      (is (= 1 (count (get-in s' [:units "u1" :unknowns])))))))

(deftest a-unit-turn-the-core-s-restart-cut-off-is-settled-by-its-conductor-not-the-person
  ;; [effects-recorded-before-attempted-conductor-settles] every landing restarts the core, so the
  ;; conductor has to be woken for the cut-off turn, told what to settle and with what, and able to
  (let [submitted (atom [])
        ws  "p/ws"
        st  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                (step! {:command :open-unit :unit "u1" :project "p" :goal "g"})
                (update-in [:units "u1" :session] merge {:status :ready :cwd "/w/u1"})
                (step! {:command :start-job :job "j" :unit "u1" :spec {:instructions "build it"}})
                (step! {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"
                        :bound {:launcher launcher} :now 120}))
        _   (reconcile/reap! {:states (constantly {ws st}) :submit #(swap! submitted conj %)
                              :alive? (constantly false) :live (constantly {:live #{}})
                              :kept (fn [_ _] nil) :retry-ms 1})
        [cut _ refused] (d/step st (assoc (:command (first @submitted)) :now 5000))
        key "job j attempt 1"
        opts {:max-failures 3 :spec-fn (fn [w _job s items] {:instructions (buffer/brief w s items)})}
        [wake :as due] (buffer/decisions opts ws cut 7)
        told (get-in wake [:command :spec :instructions])]
    (is (nil? refused))
    (testing "the conductor alone is woken for it, by the rule that wakes it for any ended turn"
      (is (= [:start-job] (map (comp :command :command) due)))
      (is (nil? (get-in wake [:command :unit])))
      (is (empty? (:operator-asks cut)) "no question is put to the person"))
    (testing "it is told what to settle, with the key its tool takes, and where to look"
      (is (str/includes? told (str "settle it (settle_unknown, key " (pr-str key) ")")))
      (is (str/includes? told (str "UNKNOWN, to settle: " (pr-str key) "; its worktree is /w/u1"))))
    (testing "its tool settles it with that key, and the unit's next turn starts"
      (let [start {:command :start-job :job "j2" :unit "u1" :spec {:instructions "go on"}}
            cmd   ((get-in @#'buffer/tools ["settle_unknown" :command])
                   {:unit "u1" :key key :how "read its log"})
            [settled _ no] (d/step cut cmd)]
        (is (= :unit-has-unknowns (:reason (nth (d/step cut start) 2))))
        (is (nil? no))
        (is (nil? (nth (d/step settled start) 2)))))
    (testing "a conductor that heard it and settled nothing is told again whenever it is next woken"
      (is (str/includes? (buffer/brief ws cut []) (pr-str key))))))

(def ^:private session-k "session:nido/inst-1")

(deftest a-discarded-workstreams-enclosure-is-still-ended
  ;; [owner-ends-enclosure-ends] a discard hides a workstream from its readers and drops no record
  ;; of its Jobs, so an Enclosure one of them left live is still found and ended
  (let [ended (atom [])
        over  (step! (launched) {:command :record-outcome :job "j" :attempt 1 :outcome :failed :now 200})
        gone  (step! over {:command :discard-workstream})]
    (is (= :work-in-flight (:reason (nth (d/step (launched) {:command :discard-workstream}) 2)))
        "one whose Job still runs is not discarded")
    (is (:discarded? gone))
    (reconcile/reap! {:states (constantly {"p/ws" gone}) :submit (constantly nil)
                      :alive? (constantly true) :live (constantly {:live #{"e1"}})
                      :end! (fn [id] (swap! ended conj id) {:ended true}) :retry-ms 1})
    (is (= ["e1"] @ended))))

(deftest a-service-job-whose-attempt-was-never-recorded-is-cancelled-once-its-session-is-down
  (let [opened (-> d/empty-state
                   (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                   (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                           :spec {} :now 1000}))
        reap   (fn [st] (let [submitted (atom [])]
                          (reconcile/reap! {:states (constantly {session-k st}) :submit #(swap! submitted conj %)
                                            :alive? (constantly false) :live (constantly {:live #{}}) :retry-ms 1})
                          @submitted))]
    (is (empty? (reap opened)) "while its Session is up, its starter may still record it")
    (let [down (step! opened {:command :commit-session-down :now 2000})
          [{:keys [key command]} :as all] (reap down)]
      (is (= 1 (count all)))
      (is (= [(str "outcome/" session-k "/pg/1") :record-outcome :cancelled :session-down]
             [key (:command command) (:outcome command) (get-in command [:detail :reason])]))
      (let [[s' _ refused] (d/step down (assoc command :now 2100))]
        (is (nil? refused) "the core takes it")
        (is (= :cancelled (get-in s' [:jobs "pg" :status])) "its one terminal state")
        (is (empty? (reap s')) "and nothing more is owed")))))

(deftest a-downed-sessions-service-is-ended-though-no-listing-showed-it
  ;; [service-launch-unawaited] a listing can miss an Enclosure it raced: it is ended all the same,
  ;; and the Job ended only once that end is confirmed
  (let [st (-> d/empty-state
               (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
               (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                       :spec {} :now 1000})
               (step! {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                       :bound {:launcher launcher :session session-k} :now 1020})
               (step! {:command :commit-session-down :now 2000}))
        ended (atom []) submitted (atom [])]
    (reconcile/reap! {:states (constantly {session-k st})
                      :submit (fn [e] (swap! submitted conj [(count @ended) (get-in e [:command :outcome])]) nil)
                      :alive? (constantly true) :live (constantly {:live #{}})
                      :sample (constantly nil) :kept (constantly nil)
                      :end! (fn [id] (swap! ended conj id) {:ended (< 1 (count @ended))})
                      :retry-ms 1})
    (is (= ["e-pg" "e-pg"] @ended) "ended, and again until the end is confirmed")
    (is (= [[2 :completed]] @submitted))))

(deftest an-exit-that-could-not-be-read-ends-no-service
  ;; [observations-expire] [service-launch-unawaited] a reading that failed is no evidence that the
  ;; wrapper is gone: the Job stays as it is, and the next pass reads again
  (let [st   (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                         :spec {} :now 1000})
                 (step! {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                         :bound {:launcher launcher :session session-k} :now 1020}))
        reap (fn [exit-of & [state]]
               (let [submitted (atom [])]
                 (reconcile/reap! {:states (constantly {session-k (or state st)})
                                   :end! (constantly {:ended true})
                                   :submit (fn [e] (swap! submitted conj e) nil)
                                   :alive? (constantly true) :live (constantly {:live #{}})
                                   :members (constantly {:members []}) :sample (constantly nil)
                                   :kept (constantly nil) :exit-of exit-of
                                   :start-grace-ms 10 :now (constantly 900000) :retry-ms 1})
                 (mapv #(get-in % [:command :outcome]) @submitted)))]
    (is (= [] (reap (fn [& _] (throw (java.io.IOException. "Too many open files")))))
        "past its start grace, still nothing is committed on a reading that failed")
    (is (= [] (reap (constantly {:running true}))) "nor while its wrapper runs")
    (is (= [:failed] (reap (constantly {:unrecorded true}))) "one read as gone with no exit kept is failed")
    (is (= [:failed] (reap (constantly {:exit 3}))) "and so is one whose exit is read")
    (is (= [:completed] (reap (fn [& _] (throw (java.io.IOException. "Permission denied")))
                              (step! st {:command :commit-session-down :now 2000})))
        "one whose exit can never be read is still ended by its Session's down, which reads none")))

(deftest an-exit-that-cannot-be-read-is-told-once-per-job
  ;; [observations-expire] a Job left open on it is shown nowhere else; the memory of it goes with the Job
  (let [st   (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-job :job "pg-told" :type :service/pg :owner {:kind :session :id session-k}
                         :spec {} :now 1000})
                 (step! {:command :record-attempt :job "pg-told" :attempt 1 :enclosure "e-pg"
                         :bound {:launcher launcher :session session-k} :now 1020}))
        pass (fn [state]
               (let [err (java.io.StringWriter.)]
                 (binding [*err* err]
                   (reconcile/reap! {:states (constantly {session-k state}) :submit (constantly nil)
                                     :alive? (constantly true) :live (constantly {:live #{}})
                                     :members (constantly {:members []}) :sample (constantly nil)
                                     :end! (constantly {:ended true}) :kept (constantly nil)
                                     :exit-of (fn [& _] (throw (java.io.IOException. "Permission denied")))
                                     :start-grace-ms 10 :now (constantly 900000) :retry-ms 1}))
                 (filterv #(str/includes? % "pg-told") (str/split-lines (str err)))))
        told (pass st)]
    (is (= 1 (count told)))
    (is (every? #(str/includes? (str (first told)) %) ["service/pg" session-k "Permission denied"])
        "it names the service, its Session and why")
    (is (= [] (pass st)) "a second pass writes no second line")
    (pass (step! st {:command :record-outcome :job "pg-told" :attempt 1 :outcome :completed
                     :detail {:reason :session-down} :now 2000}))
    (is (not-any? #(= "pg-told" (second %)) (some-> (ns-resolve 'nido.core.reconcile 'unread-exits) deref deref)) "once the Job closed, it is forgotten")))

(defn- chat-enc [id]
  {:id id :owner {:kind :session :id session-k} :class :session :driver :process-group :caps {} :capabilities {}})

(deftest a-sessions-chat-enclosure-is-ended-once-a-down-of-its-session-is-committed
  ;; A Session's chat runs in the Enclosure recorded on the Session, ended by the reaper from
  ;; committed state once a down of the Session is committed [session-enclosure] [reap-converges].
  (let [up   (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-chat-enclosure :enclosure (chat-enc "chat-a") :now 1000}))
        reap (fn [st ends]
               (let [ended (atom []) n (atom 0)]
                 (reconcile/reap! {:states (constantly {session-k st}) :submit (fn [_] nil)
                                   :alive? (constantly false) :live (constantly {:live #{"chat-a" "chat-b"}})
                                   :end! (fn [id] (swap! ended conj id) (nth ends (min (dec (count ends)) (dec (swap! n inc)))))
                                   :retry-ms 1})
                 @ended))]
    (testing "while the Session is up its chat runs, and it is the one the Session runs its chat in"
      (is (empty? (reap up [{:ended true}])))
      (is (= "chat-a" (:id (d/session-chat-enclosure up))))
      (is (= :chat-enclosure-open (:reason (nth (d/step up {:command :open-chat-enclosure
                                                             :enclosure (chat-enc "chat-x") :now 1100}) 2)))
          "a second one is refused while it stands"))
    (let [down  (step! up {:command :commit-session-down :now 2000})
          again (step! down {:command :open-chat-enclosure :enclosure (chat-enc "chat-b") :now 3000})]
      (is (nil? (d/session-chat-enclosure down)) "a down leaves the Session no chat Enclosure")
      (is (= ["chat-a" "chat-a"] (reap down [{:ended false :why "members still live"} {:ended true}]))
          "ended, and ended again until the end is confirmed")
      (is (= ["chat-a"] (reap again [{:ended true}]))
          "only the one opened before the down: the next bring-up's chat runs on")
      (is (= "chat-b" (:id (d/session-chat-enclosure again)))))))

(deftest a-chat-no-reading-lists-is-ended-by-its-members-and-then-read-no-more
  ;; A chat in a container that runs on past it (`nido work` in a session's container) is listed
  ;; by no reading: after its Session's down its members are read, it is ended while any is left,
  ;; and once none is it is settled for this process [session-enclosure] [reap-converges].
  (let [id   (str "chat-unlisted-" (random-uuid))
        down (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-chat-enclosure :enclosure (chat-enc id) :now 1000})
                 (step! {:command :commit-session-down :now 2000}))
        reap (fn [held]
               (let [calls (atom [])]
                 (reconcile/reap! {:states (constantly {session-k down}) :submit (fn [_] nil)
                                   :alive? (constantly false) :live (constantly {:live #{}})
                                   :members (fn [i] (swap! calls conj [:members i]) held)
                                   :end! (fn [i] (swap! calls conj [:end i]) {:ended true})
                                   :retry-ms 1})
                 @calls))]
    (is (= [[:members id] [:end id]] (reap {:members [41]})) "its processes still run: ended")
    (is (empty? (reap {:members [41]})) "confirmed ended: read no more")
    (testing "a reading that fails finds nothing out: it is asked again, and the chat is ended"
      (let [id2 (str "chat-unread-" (random-uuid)) calls (atom [])
            st  (-> d/empty-state
                    (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                    (step! {:command :open-chat-enclosure :enclosure (chat-enc id2) :now 1000})
                    (step! {:command :commit-session-down :now 2000}))]
        (reconcile/reap! {:states (constantly {session-k st}) :submit (fn [_] nil)
                          :alive? (constantly false) :live (constantly {:live #{}})
                          :members (fn [_] (when (= 1 (count (swap! calls conj :members)))
                                             (throw (ex-info "the runtime did not answer" {})))
                                     {:members [41]})
                          :end! (fn [_] (swap! calls conj :end) {:ended true})
                          :retry-ms 1})
        (is (= [:members :members :end] @calls))))))

(deftest a-chats-enclosure-is-the-sessions-own
  (let [st (step! d/empty-state {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})]
    (is (= :chat-enclosure-not-the-sessions
           (:reason (nth (d/step st {:command :open-chat-enclosure
                                     :enclosure (assoc (chat-enc "e") :owner {:kind :operator :id "op"}) :now 1})
                         2))))
    (is (= :not-a-session
           (:reason (nth (d/step d/empty-state {:command :open-chat-enclosure :enclosure (chat-enc "e") :now 1}) 2))))))

;; ── an ended Owner's state ───────────────────────────────────────────────────

(defn- closed-with-a-job
  "A closed workstream whose unit's session came up at /wt/u, and whose Job j's Attempt, recorded
   in Enclosure e1, has ended."
  []
  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
      (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
      (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done :cwd "/wt/u"})
      (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
              :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
      (step! {:command :admit-job :job "j" :now 110})
      (step! {:command :record-attempt :job "j" :attempt 1 :enclosure "e1" :bound {:launcher launcher} :now 120})
      (step! {:command :record-outcome :job "j" :attempt 1 :outcome :completed :now 130})
      (step! {:command :record-merge :unit "u"})
      (step! {:command :close-workstream})))

(defn- control
  "A provisioner's control as the reaper shares it: the attempts being made, and what failed of
   them, kept in `:kept`."
  []
  (let [kept (atom {})]
    {:in-flight (atom #{})
     :attempt   (fn [ws unit] (get @kept [ws unit]))
     :attempt!  (fn [ws unit a] (if a (swap! kept assoc [ws unit] a) (swap! kept dissoc [ws unit])))
     :kept      kept}))

(defn- reap-removing!
  "One pass over `st` (an atom of the workstream's state) that steps every command it submits into
   it, the Enclosure port answering `live` and `end!`; the attempts the removal port was handed.
   `outcome` is what a removal reports (default :done), `submitted` collects the provision
   outcomes submitted."
  [st live end! & {:keys [stop? control now outcome submitted alive?]
                   :or {now 5000 alive? (constantly true) outcome {:outcome :done}}}]
  (let [removed (atom [])]
    (reconcile/reap! {:states   #(hash-map "p/ws" @st)
                      :submit   (fn [{:keys [command]}]
                                  (when (= :record-provision-outcome (:command command))
                                    (some-> submitted (swap! conj command)))
                                  (swap! st step! (assoc command :now 200))
                                  ;; answered as the writer answers a commit
                                  (doto (promise) (deliver {:events []})))
                      :alive?   alive?
                      :live     live
                      :end!     end!
                      :control  control
                      :remove!  (fn [a] (swap! removed conj a)
                                  {:key (str "provision/" (:ws a) "/" (:unit a) "/" (:attempt a)) :ws (:ws a)
                                   :command (merge {:command :record-provision-outcome :unit (:unit a)
                                                    :attempt (:attempt a) :want (:want a)}
                                                   outcome)})
                      ;; the verb names a Session this store holds no stream of
                      :stop!    (fn [_] {:stopped true :session "session:p/gone"})
                      :retry-ms 1
                      :stop?    (or stop? (constantly false))
                      :now      (constantly now)})
    @removed))

(deftest an-ended-owners-sessions-are-removed-only-once-its-enclosures-are-ended
  ;; [owner-ends-state-ends] [reap-converges]
  (testing "an Enclosure of it the pass could not confirm ended keeps its state"
    (let [st (atom (closed-with-a-job)) n (atom 0)]
      (is (empty? (reap-removing! st (constantly {:live #{"e1"}})
                                  (fn [_] {:ended false :why "members still live"})
                                  :stop? #(> (swap! n inc) 3))))
      (is (= :ready (get-in @st [:units "u" :session :status])) "nothing recorded of a removal")))
  (testing "a reading that never answers removes nothing"
    (let [st (atom (closed-with-a-job)) n (atom 0)]
      (is (empty? (reap-removing! st (constantly {:unavailable true}) (fn [_] {:ended true})
                                  :stop? #(> (swap! n inc) 3))))
      (is (= :ready (get-in @st [:units "u" :session :status])))))
  (testing "once its Enclosure is confirmed ended, its session is removed, and recorded so"
    (let [st    (atom (closed-with-a-job))
          log   (atom [])
          ends  (atom [{:ended false} {:ended true}])
          end!  (fn [id] (swap! log conj [:end id]) (let [r (first @ends)] (swap! ends #(or (next %) %)) r))
          [a :as removed] (reap-removing! st (constantly {:live #{"e1"}}) end!)]
      (is (= [[:end "e1"] [:end "e1"]] @log) "ended until confirmed, before anything is removed")
      (is (= 1 (count removed)))
      (is (= ["p/ws" "u" :destroyed "/wt/u" "p"] ((juxt :ws :unit :want :cwd :project) a))
          "the port is handed the unit's session, where it came up")
      (is (= :destroyed (get-in @st [:units "u" :session :status])))
      (testing "and a second pass is a no-op"
        (is (empty? (reap-removing! st (constantly {:live #{}}) (fn [_] {:ended true}))))
        (is (= :destroyed (get-in @st [:units "u" :session :status]))))))
  (testing "a removal a kill cut short left nothing written: it is still owed, and made again"
    (let [st (atom (closed-with-a-job))
          removed (reap-removing! st (constantly {:live #{}}) (fn [_] {:ended true}) :now 7000)]
      (is (= ["u destroyed 7000"] (map :attempt removed)) "under an attempt of the pass that makes it")
      (is (= :destroyed (get-in @st [:units "u" :session :status])))))
  (testing "a unit an attempt is being made at is left to that attempt"
    (let [st (atom (closed-with-a-job))
          c  (control)]
      (swap! (:in-flight c) conj ["p/ws" "u"])
      (is (empty? (reap-removing! st (constantly {:live #{}}) (fn [_] {:ended true}) :control c)))
      (is (= :ready (get-in @st [:units "u" :session :status])))
      (is (= #{["p/ws" "u"]} @(:in-flight c)) "and its claim is not the reaper's to release")))
  (testing "a Job its close ended has its Enclosure ended before its session is removed"
    (let [running (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                      (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                      (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done :cwd "/wt/u"})
                      (step! {:command :record-merge :unit "u"})
                      (step! {:command :open-job :job "j" :type :review-judge :owner {:kind :workstream :id "p/ws"}
                              :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
                      (step! {:command :admit-job :job "j" :now 110})
                      (step! {:command :record-attempt :job "j" :attempt 1 :enclosure "e1"
                              :bound {:launcher launcher} :now 120}))
          st      (atom (step! running {:command :close-workstream}))
          log     (atom [])
          removed (reap-removing! st (constantly {:live #{"e1"}})
                                  (fn [id] (swap! log conj [:end id]) {:ended true}))]
      (swap! log into (map (fn [a] [:remove (:unit a)])) removed)
      (is (= :cancelled (get-in @st [:jobs "j" :status])) "the close ended the Job it owned")
      (is (= [[:end "e1"] [:remove "u"]] @log))
      (is (= :destroyed (get-in @st [:units "u" :session :status]))))))

(deftest a-cancel-before-an-attempts-record-leaves-nothing-to-end
  ;; [owner-ends-state-ends] A Job admitted holds no process until its Attempt's record commits, so
  ;; whichever of the cancel and the record commits first decides whether an end is awaited.
  (let [record   {:command :record-attempt :job "t" :attempt 1 :enclosure "e1" :bound {:launcher launcher} :now 130}
        admitted (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                     (step! {:command :open-unit :unit "u" :project "p" :goal "g"
                             :limits {:budget-ms 1000}})
                     (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done :cwd "/wt/u"})
                     (step! {:command :start-job :job "t" :unit "u" :spec {:instructions "go"} :now 100})
                     (step! {:command :admit-job :job "t" :now 110}))
        cancels  {"a close told to stop"    {:command :close-workstream :stop? true :now 120}
                  "a close after its merge" [{:command :record-merge :unit "u"} {:command :close-workstream :stop? true :now 120}]
                  "a hold"                  {:command :hold-unit :unit "u" :now 120}
                  "its budget"              {:command :expire-job :job "t" :clock :budget :now 999999}
                  "a question to the person that holds its unit"
                  [{:command :start-job :job "k" :unit nil :spec {:instructions "conduct"} :now 112}
                   {:command :record-outcome :job "k" :outcome :asked :call {:id "c" :question "Go?"} :now 114}
                   {:command :raise-operator-ask :ask "a" :binds ["k"] :concerns "u" :now 120
                    :content {:question "Go?" :explored "x" :options [{:option "y" :consequence "It goes."}]}}]}
        cancel   (fn [s c] (reduce step! s (if (map? c) [c] c)))
        job      #(get-in % [:jobs "t"])]
    (is (d/attempt-awaited? (job admitted)) "admitted, it is the runner's to start")
    (doseq [[what c] cancels]
      (testing what
        (testing "cancelled first: nothing is awaited, and the start under way is refused its record"
          (let [s (cancel admitted c)]
            (is (= :cancelled (:status (job s))))
            (is (not (d/attempt-awaited? (job s))))
            (is (d/job-settled? (job s)))
            (is (= :job-not-running (:reason (nth (d/step s record) 2))))
            (is (empty? (d/violations s)))))
        (testing "recorded first: its process may run, so its end is awaited until it is recorded"
          (let [s (cancel (step! admitted record) c)]
            (is (= :cancelled (:status (job s))))
            (is (d/attempt-awaited? (job s)))
            (is (not (d/attempt-awaited? (job (step! s {:command :record-outcome :job "t" :attempt 1
                                                        :outcome :cancelled :now 1000000})))))))))
    (testing "a core that starts again after the close removes its session either way"
      (doseq [[what before ends] [["never recorded" admitted []] ["recorded" (step! admitted record) ["e1"]]]]
        (testing what
          (let [st      (atom (cancel before (cancels "a close told to stop")))
                log     (atom [])
                removed (reap-removing! st (constantly {:live (set ends)})
                                        (fn [id] (swap! log conj id) {:ended true})
                                        ;; the core that launched it is gone
                                        :alive? (constantly false))]
            (is (= ends (vec (distinct @log))))
            (is (= ["u"] (map :unit removed)))
            (is (= :destroyed (get-in @st [:units "u" :session :status])))))))))

(deftest a-dropped-drain-leaves-no-session-behind
  ;; [owner-ends-state-ends] A drop closes the drain without stopping the conductor's turn it finds
  ;; under way, which runs out; the Jobs opened on the drain end with it, their Enclosures ended by
  ;; the reaper before the session goes.
  (let [record  (fn [j e] {:command :record-attempt :job j :attempt 1 :enclosure e :bound {:launcher launcher} :now 130})
        drain   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                    (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                    (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done :cwd "/wt/u"})
                    (step! {:command :retract-unit-goal :unit "u"})
                    (step! {:command :start-job :job "k" :unit nil :spec {:instructions "conduct"} :now 100})
                    (step! {:command :admit-job :job "k" :now 110})
                    (step! {:command :open-job :job "r" :type :review-judge :owner {:kind :workstream :id "p/ws"}
                            :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
                    (step! {:command :admit-job :job "r" :now 110}))
        drop!   #(step! % {:command :close-workstream :outcome :dropped :now 140})
        reap!   (fn [st live & [confirmed?]]
                  (let [passes (atom 0)]
                    (reap-removing! st (constantly {:live live}) (fn [_] {:ended (not (false? confirmed?))})
                                    :stop? #(> (swap! passes inc) 3))))]
    (doseq [[what before live] [["dropped before either Attempt's record" drain #{}]
                                ["dropped after both" (-> drain (step! (record "k" "ek")) (step! (record "r" "er"))) #{"ek" "er"}]]]
      (testing what
        (let [st (atom (drop! before))]
          (is (= {"k" :running "r" :cancelled} (update-vals (:jobs @st) :status)))
          (is (not (d/attempt-awaited? (get-in @st [:jobs "r"]))))
          (is (empty? (reap! st live)) "the turn under way still holds the session")
          (when (empty? live)
            (is (= :job-not-running (:reason (nth (d/step @st (record "r" "er")) 2))) "the opened Job never starts")
            (swap! st step! (record "k" "ek")))
          (swap! st step! {:command :record-outcome :job "k" :attempt 1 :outcome :completed :now 150})
          (when (seq live)
            (is (empty? (reap! st live false)) "nor is it removed while an Enclosure is not confirmed ended"))
          (is (= ["u"] (map :unit (reap! st live))))
          (is (= :destroyed (get-in @st [:units "u" :session :status]))))))))

(deftest a-failed-removal-is-made-again-after-its-backoff-and-written-only-when-it-adds-something
  (let [st        (atom (closed-with-a-job))
        c         (control)
        submitted (atom [])
        fail      {:outcome :failed :detail "jj lock"}
        pass      (fn [now & {:as more}]
                    (apply reap-removing! st (constantly {:live #{}}) (fn [_] {:ended true})
                           (mapcat identity (merge {:control c :now now :outcome fail :submitted submitted} more))))
        kept      #(get @(:kept c) ["p/ws" "u"])]
    (testing "the first failure is written, and control keeps it"
      (is (= 1 (count (pass 1000))))
      (is (= [:failed] (map :outcome @submitted)))
      (is (= :failed (get-in @st [:units "u" :session :status])))
      (is (= {:want :destroyed :n 1 :reason "jj lock" :next-at 31000} (kept)))
      (is (empty? @(:in-flight c)) "its claim released once it is made"))
    (testing "nothing is made while its backoff runs"
      (is (empty? (pass 30999))))
    (testing "made again after it; the same failure writes nothing"
      (is (= 1 (count (pass 31000))))
      (is (= 1 (count @submitted)))
      (is (= 2 (:n (kept)))))
    (testing "a failure for another reason is written"
      (is (= 1 (count (pass 100000 :outcome {:outcome :failed :detail "disk full"}))))
      (is (= ["jj lock" "disk full"] (map :detail @submitted)))
      (is (= 3 (:n (kept)))))
    (testing "at the policy's cap it is given up on, and nothing more is owed for it"
      (doseq [t (range 1 5)] (pass (* t 10000000) :outcome {:outcome :failed :detail "disk full"}))
      (is (= 7 (:n (kept))) "the same reason, written nothing")
      (is (= 2 (count @submitted)))
      (pass 100000000 :outcome {:outcome :failed :detail "disk full"})
      (is (= [nil nil true] (map :gave-up? @submitted)))
      (is (= :destroyed (get-in @st [:units "u" :session :gave-up])))
      (is (empty? (d/sessions-owed @st)))
      (is (empty? (pass 200000000)) "so the reaper makes no further removal"))
    (testing "a removal that succeeds forgets what failed"
      (let [st2 (atom (closed-with-a-job))
            c2  (control)]
        ((:attempt! c2) "p/ws" "u" {:want :destroyed :n 2 :reason "x" :next-at 0})
        (reap-removing! st2 (constantly {:live #{}}) (fn [_] {:ended true}) :control c2)
        (is (= :destroyed (get-in @st2 [:units "u" :session :status])))
        (is (nil? (get @(:kept c2) ["p/ws" "u"])))))))

(deftest an-ended-owners-session-is-removed-only-once-its-session-is-down-and-its-chat-ended
  ;; The Session the unit's session came up on holds a chat Enclosure: it is brought down first,
  ;; its chat ended by the pass that finds that down, and only then is the session removed
  ;; [owner-ends-state-ends] [reap-converges].
  (let [ws  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done
                        :cwd "/wt/u" :session session-k})
                (step! {:command :record-merge :unit "u"})
                (step! {:command :close-workstream}))
        sess (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-chat-enclosure :enclosure (chat-enc "chat-a") :now 1000}))
        sts  (atom {"p/ws" ws session-k sess})
        live (atom #{"chat-a"})
        log  (atom [])
        pass! #(reconcile/reap! {:states   (fn [] @sts)
                                 :submit   (fn [{:keys [ws command]}] (swap! sts update ws step! (assoc command :now 200)) nil)
                                 :alive?   (constantly true)
                                 :live     (fn [] {:live @live})
                                 :end!     (fn [id] (swap! log conj [:end id]) (swap! live disj id) {:ended true})
                                 :stop!    (fn [a] (swap! log conj [:stop (:unit a)])
                                             (swap! sts update session-k step! {:command :commit-session-down :now 2000})
                                             {:stopped true :session session-k})
                                 :remove!  (fn [a] (swap! log conj [:remove (:unit a)])
                                             {:key (str "provision/" (:ws a) "/" (:unit a) "/" (:attempt a)) :ws (:ws a)
                                              :command {:command :record-provision-outcome :unit (:unit a)
                                                        :attempt (:attempt a) :want (:want a) :outcome :done}})
                                 :retry-ms 1
                                 :now      (constantly 5000)})]
    (is (= session-k (get-in ws [:units "u" :session :runtime])) "the up records the Session it came up on")
    (pass!)
    (is (= [[:stop "u"]] @log) "a Session still up is brought down, and nothing is removed while its chat runs")
    (pass!)
    (is (= [[:stop "u"] [:end "chat-a"] [:remove "u"]] @log)
        "the next pass ends its chat, and only then removes the session")))

(deftest an-ended-owners-session-is-removed-only-once-its-failed-service-is-confirmed-ended
  ;; [owner-ends-state-ends] a service that failed was committed so without its Enclosure being
  ;; ended, and a listing that does not show it is no confirmation that it is
  (let [ws   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                 (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                 (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done
                         :cwd "/wt/u" :session session-k})
                 (step! {:command :record-merge :unit "u"})
                 (step! {:command :close-workstream}))
        sess (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                         :spec {} :now 1000})
                 (step! {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                         :bound {:launcher launcher :session session-k} :now 1020})
                 (step! {:command :record-outcome :job "pg" :attempt 1 :outcome :failed
                         :detail {:reason :service-exited} :now 1500})
                 (step! {:command :commit-session-down :now 2000}))
        log  (atom [])
        pass! (fn [end! stop?]
                (reconcile/reap! {:states (constantly {"p/ws" ws session-k sess}) :submit (constantly nil)
                                  :alive? (constantly true) :live (constantly {:live #{}})
                                  :end! end! :stop? stop?
                                  :remove! (fn [a] (swap! log conj [:remove (:unit a)])
                                             {:key "k" :ws (:ws a)
                                              :command {:command :record-provision-outcome :unit (:unit a)
                                                        :attempt (:attempt a) :want (:want a) :outcome :done}})
                                  :retry-ms 1 :now (constantly 5000)}))]
    (pass! (fn [id] (swap! log conj [:end id]) {:ended false}) #(< 1 (count @log)))
    (is (= [[:end "e-pg"] [:end "e-pg"]] @log) "asked until the pass is stopped, and never removed unanswered")
    (reset! log [])
    (pass! (fn [id] (swap! log conj [:end id]) {:ended (< 1 (count @log))}) (constantly false))
    (is (= [[:end "e-pg"] [:end "e-pg"] [:remove "u"]] @log) "removed once its end is confirmed")))

(defn- beside-another
  "One pass at a time over an ended unit `u` whose Session another session's service and chat run on,
   `members` ([name worktree] pairs) being whom the Session carries: {:sts :log :pass!}, `stop!` the
   verb's answer to the reaper's stop. `up` is what the unit's start recorded, one that came up unless given."
  [members stop! & [up]]
  (let [ws   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                 (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                 (step! (merge {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up}
                               (or up {:outcome :done :cwd "/wt/u" :session session-k})))
                 (step! {:command :record-merge :unit "u"})
                 (step! {:command :close-workstream}))
        sess (reduce (fn [st [nm wt]] (step! st {:command :record-session-member :name nm :member {:worktree wt} :now 1100}))
                     (-> d/empty-state
                         (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                         (step! {:command :open-job :job "pg" :type :service/pg :owner {:kind :session :id session-k}
                                 :spec {} :now 1000})
                         (step! {:command :record-attempt :job "pg" :attempt 1 :enclosure "e-pg"
                                 :bound {:launcher launcher :session session-k} :now 1020})
                         (step! {:command :open-chat-enclosure :enclosure (chat-enc "chat-mine") :now 1030}))
                     members)
        sts  (atom {"p/ws" ws session-k sess})
        log  (atom [])]
    {:sts sts :log log
     :pass! #(reconcile/reap! {:states   (fn [] @sts)
                               :submit   (fn [{:keys [ws command]}] (swap! sts update ws step! (assoc command :now 200)) nil)
                               :alive?   (constantly true)
                               :live     (constantly {:live #{"e-pg" "chat-mine"}})
                               :members  (constantly {:members [{:pid 1}]})
                               :sample   (constantly {:usage {}})
                               :end!     (fn [id] (swap! log conj [:end id]) {:ended true})
                               :stop!    (fn [a] (swap! log conj [:stop (:unit a)]) (stop!))
                               :remove!  (fn [a] (swap! log conj [:remove (:unit a)])
                                           {:key (str "provision/" (:ws a) "/" (:unit a) "/" (:attempt a)) :ws (:ws a)
                                            :command {:command :record-provision-outcome :unit (:unit a)
                                                      :attempt (:attempt a) :want (:want a) :outcome :done}})
                               :retry-ms 1
                               :now      (constantly 5000)})}))

(deftest an-ended-owners-session-is-removed-while-another-stays-up-on-its-runtime
  ;; The workstream's sessions share one Session. The unit's is stopped and gone from it; the person's
  ;; own is still up, its chat and its service running, so no down is committed: nothing the Session
  ;; holds is the unit's session's, and it is removed without ending any of it [owner-ends-state-ends].
  (let [{:keys [sts log pass!]} (beside-another [["u" "/wt/u"] ["mine" "/wt/mine"]]
                                                (constantly {:stopped true :session session-k}))]
    (pass!)
    (is (= [[:stop "u"]] @log) "stopped, but still among those the Session carries")
    ;; as the watcher of the registry records it, some seconds after the stop
    (swap! sts update session-k step! {:command :record-session-member-left :name "u" :now 2000})
    (reset! log [])
    (pass!)
    (is (= [[:stop "u"] [:remove "u"]] @log) "then it goes, and what runs for the other session is left running")
    (reset! log [])
    (pass!)
    (is (= [] @log) "and nothing is asked again")))

(deftest a-session-that-never-came-up-is-removed-while-another-stays-up-on-its-runtime
  ;; Its failed start recorded no worktree and no Session: the stop names the Session, and that it is
  ;; none of those the Session carries is told by its name.
  (let [failed {:outcome :failed :detail "no image" :session-name "u-1"}
        stops  (constantly {:stopped true :session session-k})
        {:keys [log pass!]} (beside-another [["mine" "/wt/mine"]] stops failed)]
    (pass!)
    (is (= [[:stop "u"] [:remove "u"]] @log))
    (testing "but not while the Session carries one of its name"
      (let [{:keys [log pass!]} (beside-another [["u-1" "/wt/elsewhere"] ["mine" "/wt/mine"]] stops failed)]
        (pass!)
        (is (= [[:stop "u"]] @log))))
    (testing "another project's session of its name is on another Session, and holds nothing back"
      (let [{:keys [sts log pass!]} (beside-another [["mine" "/wt/mine"]] stops failed)
            k "session:other/inst-1"]
        (swap! sts assoc k (-> d/empty-state
                               (step! {:command :open-session :session {:id k :project "other" :instance-id "inst-1"}})
                               (step! {:command :record-session-member :name "u-1" :member {:worktree "/other/u-1"} :now 1100})))
        (pass!)
        (is (= [[:stop "u"] [:remove "u"]] @log))
        (is (= ["u-1"] (keys (get-in @sts [k :members]))) "and is left as it was")))))

(deftest a-session-that-only-looks-gone-beside-another-is-not-removed
  ;; Whom the Session carries is read off a registry a crash can leave short, so it shows no session
  ;; stopped: only a stop that answered does. And nothing of the other's is ended meanwhile.
  (doseq [[how members stop!]
          [["its stop was cut off half way"      [["mine" "/wt/mine"]] (constantly nil)]
           ["its stop failed"                    [["mine" "/wt/mine"]] (constantly {:stopped false :session session-k})]
           ["its stop threw"                     [["mine" "/wt/mine"]] #(throw (ex-info "no docker" {}))]
           ["a record from before members"       [] (constantly {:stopped true :session session-k})]
           ["the Session carries it still"       [["u" "/wt/u"] ["mine" "/wt/mine"]] (constantly {:stopped true :session session-k})]
           ["nobody else is on it: it owes its down" [["u" "/wt/u"]] (constantly {:stopped true :session session-k})]]]
    (testing how
      (let [{:keys [log pass!]} (beside-another members stop!)]
        (pass!)
        (is (= [[:stop "u"]] @log)))))
  (testing "never recorded, or its registry entry lost: removed only behind a stop that answered"
    (let [answer (atom {:stopped false})
          {:keys [log pass!]} (beside-another [["mine" "/wt/mine"]] #(deref answer))]
      (pass!)
      (is (= [[:stop "u"]] @log))
      (reset! answer {:stopped true :session session-k})
      (reset! log [])
      (pass!)
      (is (= [[:stop "u"] [:remove "u"]] @log)))))

(deftest a-refused-destroy-is-made-again-only-while-its-refusal-is-not-committed
  ;; [refused-is-terminal-refused-destroy-attempted-once]
  (let [st    (atom (step! (closed-with-a-job)
                           {:command :record-session-runtime :unit "u" :session "session:p/gone"}))
        made  (atom 0)
        pass! (fn [submit]
                (reconcile/reap! {:states (fn [] {"p/ws" @st}) :submit submit
                                  :alive? (constantly true) :live (constantly {:live #{}})
                                  :end! (constantly {:ended true})
                                  :remove! (fn [a] (swap! made inc)
                                             {:key (str "k" @made) :ws (:ws a)
                                              :command {:command :record-provision-outcome :unit (:unit a)
                                                        :attempt (:attempt a) :want (:want a) :outcome :refused}})
                                  :retry-ms 1 :now (constantly 5000)}))]
    (pass! (constantly nil))
    (is (= 1 @made))
    (pass! (fn [{:keys [command]}] (swap! st step! (assoc command :now 5000)) nil))
    (is (= [2 :refused] [@made (get-in @st [:units "u" :session :status])])
        "a refusal lost before its commit leaves the destroy owed, and it is made again")
    (pass! (constantly nil))
    (is (= 2 @made) "and once committed, never")))

(deftest a-session-no-session-is-named-for-is-held-until-its-session-is-named
  ;; An :up recorded before Sessions were named on it — or one that never came up — holds its
  ;; removal: the verb's down names the Session, which is recorded, and its chat is ended before
  ;; the removal [owner-ends-state-ends].
  (let [ws   (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                 (step! {:command :open-unit :unit "u" :project "p" :goal "g"})
                 (step! {:command :record-provision-outcome :unit "u" :attempt "up-u" :want :up :outcome :done :cwd "/wt/u"})
                 (step! {:command :record-merge :unit "u"})
                 (step! {:command :close-workstream}))
        sess (-> d/empty-state
                 (step! {:command :open-session :session {:id session-k :project "nido" :instance-id "inst-1"}})
                 (step! {:command :open-chat-enclosure :enclosure (chat-enc "chat-a") :now 1000}))
        sts  (atom {"p/ws" ws session-k sess})
        live (atom #{"chat-a"})
        log  (atom [])
        stop (atom (fn [_] nil))
        pass! #(reconcile/reap! {:states   (fn [] @sts)
                                 :submit   (fn [{:keys [ws command]}] (swap! sts update ws step! (assoc command :now 200)) nil)
                                 :alive?   (constantly true)
                                 :live     (fn [] {:live @live})
                                 :end!     (fn [id] (swap! log conj [:end id]) (swap! live disj id) {:ended true})
                                 :stop!    (fn [a] (@stop a))
                                 :remove!  (fn [a] (swap! log conj [:remove (:unit a)])
                                             {:key (str "provision/" (:ws a) "/" (:unit a) "/" (:attempt a)) :ws (:ws a)
                                              :command {:command :record-provision-outcome :unit (:unit a)
                                                        :attempt (:attempt a) :want (:want a) :outcome :done}})
                                 :retry-ms 1
                                 :now      (constantly 5000)})]
    (pass!)
    (is (empty? @log) "a verb that names no Session leaves it held, never removed")
    (reset! stop (fn [a] (swap! log conj [:stop (:unit a)])
                   (swap! sts update session-k step! {:command :commit-session-down :now 2000})
                   {:stopped true :session session-k}))
    (pass!)
    (is (= session-k (get-in @sts ["p/ws" :units "u" :session :runtime])) "the Session the verb named is recorded")
    (is (= [[:stop "u"]] @log) "and nothing is removed while its chat runs")
    (pass!)
    (is (= [[:stop "u"] [:end "chat-a"] [:remove "u"]] @log))))

;; ── review-claim lapses ─────────────────────────────────────────────────────

(deftest a-lease-passed-by-more-than-the-grace-is-lapsed-keyed-by-the-lease
  (let [leases {"p/b" {:loop "r2" :until 1000}
                "p/a" {:loop "r1" :until 900}
                "p/c" {:loop "r3" :until 1050}}]
    (is (= [{:key "lapse-claim/p/a/r1/900" :ws "p/a"
             :command {:command :lapse-review-claim :loop "r1" :until 900}}]
           (d/claims-lapsing leases 1000 50))
        "a lease that passed within the grace, or has not passed, is left alone")
    (is (= ["p/a" "p/b"] (map :ws (d/claims-lapsing leases 1051 50))) "every one past the grace, by stream")
    (is (= ["p/a"] (map :ws (d/claims-lapsing leases 1050 50))) "at exactly the grace's end, not yet")
    (is (= [] (d/claims-lapsing {} 5000 0)))
    (testing "a renewed lease is another lease, posted under another key"
      (is (= ["lapse-claim/p/a/r1/2000"]
             (map :key (d/claims-lapsing {"p/a" {:loop "r1" :until 2000}} 3000 50)))))))

(deftest lapse-claims-posts-each-passed-lease-and-waits-for-none
  (let [sent (atom [])]
    (is (nil? (reconcile/lapse-claims! {:leases (constantly {"p/a" {:loop "r1" :until 900}
                                                             "p/b" {:loop "r2" :until 5000}})
                                        :submit #(swap! sent conj %) :now (constantly 1000) :grace 50})))
    (is (= ["lapse-claim/p/a/r1/900"] (map :key @sent)))))

(deftest nothing-lapses-in-the-grace-after-control-starts-or-wakes
  ;; a holder that could not renew while the core was stopped or the host slept renews first
  (let [posted (atom [])
        look! (fn [floor now]
                (reset! posted [])
                (reconcile/lapse-claims! {:leases (constantly {"p/a" {:loop "r1" :until 1000}
                                                               "p/b" {:loop "r2" :until nil}})
                                          :submit #(swap! posted conj (:key %))
                                          :now (constantly now) :grace 50 :floor floor})
                @posted)]
    (is (= ["lapse-claim/p/a/r1/1000"] (look! 0 2000)) "long passed, no floor: lapsed")
    (is (= [] (look! 1980 2000)) "passed long ago, but control woke 20ms ago")
    (is (= ["lapse-claim/p/a/r1/1000"] (look! 1900 2000)) "the grace after the wake is over")
    (is (= [] (look! 0 1040)) "within the grace of the lease itself; a lease naming no time is skipped")))

(deftest a-session-that-only-records-its-members-owes-no-down
  ;; A runtime that runs no service opens a Session only to record which sessions it carries:
  ;; nothing it started needs a down, so its unit is cleared as one with no Session was.
  (let [hold #(#'nido.core.reconcile/session-hold % "session:p/p--a" (constantly false))]
    (is (= :clear (hold {"session:p/p--a" {:session-stream {:id "session:p/p--a"}
                                           :members {"a" {:worktree "/wt/a" :lite? true}}}})))
    (is (= :owes-down (hold {"session:p/p--a" {:session-stream {:id "session:p/p--a"}
                                               :jobs {"j" {:machine {:opened-at 5}}}}}))
        "one that ran a service still owes its down")))

(deftest a-job-taken-back-by-this-process-is-not-failed
  ;; Its Attempt ran in a container of its own, detached, and outlived its Launcher: the core that
  ;; started next awaits it now, so its Launcher being gone fails nothing.
  (let [submitted (atom [])
        asked (atom [])]
    (reconcile/reap! {:states   (constantly {"p/ws" (launched)})
                      :submit   (fn [e] (swap! submitted conj e) nil)
                      :alive?   (constantly false)
                      :adopt    (fn [ws t] (swap! asked conj [ws (:id t)]) true)
                      :live     (constantly {:live #{"e1"}})
                      :end!     (fn [_] (throw (ex-info "never ended" {})))
                      :exited   (constantly {:exited #{}})
                      :retry-ms 1})
    (is (= [["p/ws" "j"]] @asked))
    (is (empty? @submitted) "no outcome is committed for it: its awaiter records the one it ends with")))

(deftest a-container-kept-past-its-end-is-removed-once-its-job-has-ended
  (let [ended (-> (launched)
                  (step! {:command :record-outcome :job "j" :attempt 1 :outcome :completed :now 200}))
        removed (atom [])
        reap! (fn [st exited]
                (reconcile/reap! {:states   (constantly {"p/ws" st})
                                  :submit   (fn [_] nil)
                                  :alive?   (constantly true)
                                  :live     (constantly {:live #{}})
                                  :exited   (constantly {:exited exited})
                                  :remove   (fn [id] (swap! removed conj id) {:removed true})
                                  :retry-ms 1}))]
    (reap! (launched) #{"e1"})
    (is (empty? @removed) "a running Job's exited container holds the exit its awaiter has yet to read")
    (reap! ended #{"e1" "e-unknown"})
    (is (= ["e1"] @removed) "its outcome recorded, it goes; one no record names is another's")))

;; what a core knows of a killed CI is its record and the runtime's: a core that starts between the
;; Job's end and the clearing of what its CI left has both, and nothing else
(deftest a-core-that-starts-after-a-killed-cis-end-clears-what-it-left
  (let [job  "nido-ctr-aaaaaaaaaaaaaaaa" w1 "/nido/code/brian-worktrees/w1"
        open (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                 (step! {:command :open-job :job "j" :type :test-suite :owner {:kind :workstream :id "p/ws"}
                         :budget-ms 60000 :spec {} :now 100 :stream "p/ws"})
                 (step! {:command :admit-job :job "j" :now 110})
                 (step! {:command :record-attempt :job "j" :attempt 1 :enclosure job
                         :bound {:launcher launcher} :now 120}))
        of   (fn [by] {:owner (str "c1:" w1) :by by})
        full {:jobs {job {:dir w1 :status "exited" :ci? true}}
              :containers {"ci-pg" (of job) "ci-by-hand" (of "nido-c1-brian-w1")}
              :networks {} :volumes {"ci-pgdata" (of job)}}
        pass! (fn [store rt cut?]
                (let [answer (#'nido.platform.container-jobs-test/ci-runtime rt (atom []))
                      call   (fn [argv opts]
                               (if (and cut? (= ["volume" "rm"] (take 2 (rest argv)))) {:exit 1 :out "" :err "the core stopped here"} (answer argv opts)))]
                  (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false)
                                container/clutch-name (constantly "c1")]
                    (reconcile/reap! {:states   (fn [] {"p/ws" @store})
                                      :submit   (fn [e] (swap! store step! (assoc (:command e) :now 300)) nil)
                                      :alive?   (constantly false)
                                      :live     (constantly {:live #{}})
                                      :end!     (constantly {:ended true})
                                      :sample   (constantly {:usage {}})
                                      :kept     (constantly nil)
                                      :exited   (fn [] {:exited (set (keys (:jobs @rt)))})
                                      :remove   (fn [id] ((:remove! container/driver) call id))
                                      :retry-ms 1}))))]
    (testing "its outcome not recorded yet: the first passes record it and clear"
      (let [store (atom open) rt (atom full)]
        (pass! store rt false)
        (pass! store rt false)
        (is (= [{} #{"ci-by-hand"} {}] [(:jobs @rt) (set (keys (:containers @rt))) (:volumes @rt)]))))
    (testing "stopped half way through the clearing: the Job's container stands for what is left"
      (let [store (atom (step! open {:command :record-outcome :job "j" :attempt 1 :outcome :completed :now 200})) rt (atom full)]
        (pass! store rt true)
        (is (= #{job} (set (keys (:jobs @rt)))))
        (is (contains? (:volumes @rt) "ci-pgdata"))
        (pass! store rt false)
        (is (= [{} #{"ci-by-hand"} {}] [(:jobs @rt) (set (keys (:containers @rt))) (:volumes @rt)]))))))

(deftest an-enclosure-a-retired-driver-made-reads-gone-never-a-throw
  ;; review1 #2: a store kept from before the runtime names `nido-run-…` scopes no driver of the
  ;; runtime made; reading one threw out of the reaper's pass — and the core's start with it.
  (let [retired (fn [id] (throw (ex-info (str "No Enclosure driver made the id " (pr-str id)) {:enclosure id})))
        other   (fn [_] (throw (ex-info "the runtime did not answer" {:enclosure "x" :reason :unavailable})))]
    (is (= {:members []} ((reconcile/gone-when-retired retired {:members []}) "nido-run-x.scope")))
    (is (thrown? clojure.lang.ExceptionInfo ((reconcile/gone-when-retired other {:members []}) "x"))
        "any other failure is still one")))

(deftest a-process-start-is-read-off-proc-as-the-container-prints-it
  (is (= 1700000123450 (reconcile/proc-start-ms "1700000000 12345 100\n")))
  (is (nil? (reconcile/proc-start-ms "")))
  (is (nil? (reconcile/proc-start-ms "1700000000  100"))))

(deftest a-launcher-is-told-by-the-kernel-s-ticks-whatever-the-clock-says
  ;; the wall clock stepped an hour since the Launcher recorded itself: btime moved, its ticks did not
  (let [in  (fn [out] (fn [argv _] (if (= "exec" (second argv)) {:exit 0 :out out} {:exit 0 :out "true 2023-11-14T23:20:00Z"})))
        l   {:host "a-container" :pid 7 :process-started 1700000123450 :start-ticks 12345}
        alive? (fn [out l] (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false)
                                         launch/call! (in out)]
                             (reconcile/launcher-alive? l)))]
    (is (true? (alive? "1700003600 12345 100\n" l)))
    (is (false? (alive? "1700003600 99999 100\n" l)) "its pid is another process's now")
    (is (false? (alive? "1700003600 12345 100\n" (dissoc l :start-ticks))) "one that recorded none is told by the wall clock"))
  (let [me (launch/launcher)]
    (is (true? (reconcile/launcher-alive? me)))
    (when (:start-ticks me)
      (is (true? (reconcile/launcher-alive? (update me :process-started - 3600000))))
      (is (false? (reconcile/launcher-alive? (update me :start-ticks inc)))))))

(defn- asked-in-the-container
  "What `pid-running-in?` answers when its script, told of `proc` where it says /proc, is run by
   this machine's own sh in place of a container's."
  [proc pid since ticks]
  (let [real launch/call!]
    (with-redefs [launch/call! (fn [argv opts]
                                 (let [[sh c script :as run] (drop-while #(not= "sh" %) argv)]
                                   (assert (= 3 (count run)) (pr-str argv))
                                   (real [sh c (str/replace script "/proc" proc)] opts)))]
      (#'reconcile/pid-running-in? "a-container" pid since ticks))))

(deftest the-script-that-asks-a-container-for-a-pid-tells-its-process-from-another
  (testing "of a made-up /proc, on any machine"
    (let [root (str (fs/create-temp-dir))
          tck  (parse-long (str/trim (:out (launch/call! ["getconf" "CLK_TCK"] {:timeout-ms 5000}))))
          at   (+ 1700000000000 (quot (* 1000 12345) tck))]
      (try
        (spit (str (fs/path root "stat")) "cpu  1 2 3\nbtime 1700000000\nprocesses 9\n")
        (fs/create-dirs (fs/path root "7"))
        ;; the name is free text, a parenthesis and spaces in it
        (spit (str (fs/path root "7" "stat")) (str "7 (a) b (c) S " (str/join " " (range 4 22)) " 12345 99 98\n"))
        (is (true? (asked-in-the-container root 7 0 12345)))
        (is (false? (asked-in-the-container root 7 at 12346)) "its number was given to another start")
        (is (true? (asked-in-the-container root 7 at nil)))
        (is (false? (asked-in-the-container root 7 (- at 3600000) nil)))
        (is (false? (asked-in-the-container root 8 at 12345)) "there is no such process")
        (finally (fs/delete-tree root)))))
  (testing "of this machine's real processes"
    (if-not (fs/exists? "/proc/self/stat")
      (println "nido.core.reconcile-test: this machine has no /proc; asking after real processes checked nothing")
      (let [{:keys [pid process-started start-ticks]} (launch/launcher)
            ended (.start (ProcessBuilder. ["true"]))]
        (.waitFor ended)
        (is (pos-int? start-ticks))
        (is (true? (asked-in-the-container "/proc" pid 0 start-ticks)) "alive, by the ticks nido recorded of it")
        (is (true? (asked-in-the-container "/proc" pid process-started nil)) "alive, by the wall clock nido recorded")
        (is (false? (asked-in-the-container "/proc" pid process-started (inc start-ticks))) "its number was given to another start")
        (is (false? (asked-in-the-container "/proc" pid (- process-started 3600000) nil)))
        (is (false? (asked-in-the-container "/proc" (.pid ended) process-started start-ticks)) "gone")))))
