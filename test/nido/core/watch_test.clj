(ns nido.core.watch-test
  "A watch: a standing wait a workstream holds in the core, set, fired, withdrawn and lapsed by the
   domain's rules alone."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]))

(def ^:private t0 1000000)

(defn- step!
  "Apply `command` to `state`, asserting it is admitted; the new state."
  [state command]
  (let [[s _ r] (d/step state command)]
    (is (nil? r) (str "refused " (pr-str command) " -> " (pr-str r)))
    s))

(defn- refusal [state command] (:reason (nth (d/step state command) 2)))

(defn- events-of [state command] (second (d/step state command)))

(def ^:private ws
  "A workstream with one unit whose session is up."
  (-> d/empty-state
      (step! {:command :create-workstream :identity {:project :nido :created-at "2026-12-05"}})
      (step! {:command :open-unit :unit "u" :project "nido" :goal "g"})))

(defn- watch [state on & {:as more}]
  (step! state (merge {:command :set-watch :on on :why "because" :by :conductor :now t0} more)))

(defn- only-watch [state] (first (vals (:watches state))))

(deftest a-watch-is-set-numbered-and-lapses-by-default-in-a-day
  (let [s (watch ws {:kind "review-claim-free"})
        w (only-watch s)]
    (is (= "w1" (:id w)) "the fold numbers it")
    (is (= {:kind :review-claim-free} (:on w)) "its condition is held as parsed")
    (is (= (+ t0 d/default-lapse-ms) (:lapses-at w)))
    (is (= :conductor (:by w)))
    (is (= "w2" (:id (get (:watches (watch s {:kind :time :at (+ t0 5)})) "w2"))))))

(deftest a-condition-is-parsed-once-at-set
  (testing "an unregistered kind or a field that does not parse is refused"
    (is (= :watch-condition-malformed (refusal ws {:command :set-watch :on {:kind :weather} :why "w" :by :person :now t0})))
    (is (= :watch-condition-malformed (refusal ws {:command :set-watch :on {:kind :time :at "soon"} :why "w" :by :person :now t0})))
    (is (= :watch-condition-malformed (refusal ws {:command :set-watch :on {:kind :time :at 5 :extra 1} :why "w" :by :person :now t0})))
    (is (= :watch-condition-malformed (refusal ws {:command :set-watch :on {:kind :session :unit "u" :status :flying} :why "w" :by :person :now t0}))))
  (testing "strings from a tool's JSON become the keywords a watch holds"
    (is (= {:kind :session :unit "u" :status :ready}
           (:on (only-watch (watch ws {:kind "session" :unit "u" :status "ready"}))))))
  (testing "a why, a setter and the time are required"
    (is (= :watch-needs-a-why (refusal ws {:command :set-watch :on {:kind :review-claim-free} :why " " :by :person :now t0})))
    (is (= :watch-needs-a-setter (refusal ws {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :core :now t0}))
        "the core sets its own watches only through the commands that open its waits")
    (is (= :watch-needs-the-time (refusal ws {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :person}))))
  (testing "a session watch on its own workstream names a unit it holds"
    (is (= :no-such-unit (refusal ws {:command :set-watch :on {:kind :session :unit "x" :status :ready} :why "w" :by :person :now t0})))))

(deftest every-watch-lapses-within-seven-days
  (is (= :lapse-beyond-seven-days
         (refusal ws {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :person :now t0
                      :lapse-ms (inc d/max-lapse-ms)})))
  (let [s (watch ws {:kind :entry :entry-kind :design :after 0} :lapse-ms 60000)
        w (only-watch s)]
    (is (nil? (d/watch-fires s w (+ t0 59999))))
    (is (= {:how :lapsed} (d/watch-fires s w (+ t0 60000))))
    (is (= :watch-not-lapsed (refusal s {:command :fire-watch :watch "w1" :how :lapsed :now (+ t0 1)})))
    (let [s2 (step! s {:command :fire-watch :watch "w1" :how :lapsed :now (+ t0 60000)})
          item (first (vals (:inbox s2)))]
      (is (empty? (:watches s2)))
      (is (= {:kind :watch-fired :watch "w1" :why "because" :how :lapsed} (select-keys item [:kind :watch :why :how])))
      (is (not (d/person-input-kinds (:kind item))) "a fired watch is not a person's input"))))

(deftest at-most-eight-open
  (let [s (reduce (fn [s i] (watch s {:kind :time :at (+ t0 i)})) ws (range 8))]
    (is (= 8 (count (:watches s))))
    (is (= :too-many-watches (refusal s {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :person :now t0})))))

(deftest a-core-decided-watch-fires-only-when-it-holds
  (let [held (step! ws {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now t0 :lease-ms 1000})
        s (watch held {:kind :review-claim-free})
        w (only-watch s)]
    (is (nil? (d/watch-fires s w (+ t0 1))) "the claim holds")
    (is (= :watch-does-not-hold (refusal s {:command :fire-watch :watch "w1" :how :fired :now (+ t0 1)})))
    (testing "released, it fires, and the conductor hears one item naming why"
      (let [s2 (step! s {:command :release-review-claim :loop "r"})
            f  (d/watch-fires s2 w (+ t0 2))]
        (is (= {:how :fired :observed {:review-claim :free}} f))
        (let [s3 (step! s2 {:command :fire-watch :watch "w1" :how :fired :now (+ t0 2)})]
          (is (empty? (:watches s3)))
          (is (= 1 (count (filter #(= :watch-fired (:kind %)) (vals (:inbox s3))))))
          (is (= :no-such-watch (refusal s3 {:command :fire-watch :watch "w1" :how :fired :now (+ t0 3)}))
              "its retirement is once only"))))
    (testing "the lease's end alone frees nothing; the claim's lapse does"
      (is (nil? (d/watch-fires s w (+ t0 5000))))
      (let [s2 (step! s {:command :lapse-review-claim :loop "r" :until (+ t0 1000)
                         :lease {:loop "r" :until (+ t0 1000)} :now (+ t0 5000)})]
        (is (= {:how :fired :observed {:review-claim :free}} (d/watch-fires s2 w (+ t0 5000))))))))

(deftest a-watch-on-another-workstream-or-an-event-is-attested
  (let [s (watch ws {:kind :entry :entry-kind :design-cleared :after 3 :ws "nido/ws-other"})]
    (is (nil? (d/watch-fires s (only-watch s) (+ t0 1))) "the domain cannot read another workstream")
    (is (= :not-its-observer (refusal s {:command :fire-watch :watch "w1" :how :fired :observer :intake
                                         :observed {} :now t0})))
    (is (= :fire-needs-an-observation (refusal s {:command :fire-watch :watch "w1" :how :fired :observer :core :now t0})))
    (is (seq (events-of s {:command :fire-watch :watch "w1" :how :fired :observer :core
                           :observed {:ws "nido/ws-other" :pos 7} :now t0})))))

(deftest an-event-watch-names-only-a-running-source
  (let [cmd {:command :set-watch :on {:kind :event :source "github:abc" :filter {:kind "pr-merged"}}
             :why "the PR merges" :by :conductor}]
    ;; :running-sources is what the writer stamps from the core's sources stream (commit-test)
    (is (= :source-not-running (refusal ws (assoc cmd :now t0))))
    (is (= :source-not-running (refusal ws (assoc cmd :now t0 :running-sources ["slack-channel:x"]))))
    (let [s (step! ws (assoc cmd :now t0 :running-sources ["github:abc"]))]
      (is (= {:kind :event :source "github:abc" :filter {:kind "pr-merged"}} (:on (only-watch s))))
      (is (= :not-its-observer (refusal s {:command :fire-watch :watch "w1" :how :fired :observer :core
                                           :observed {} :now t0}))))))

(deftest an-event-heard-from-the-lapse-on-ends-its-watch-as-lapsed
  ;; [every-watch-lapses]
  (let [s     (watch ws {:kind :event :source "github:abc"} :lapse-ms 1000 :running-sources ["github:abc"])
        seen  {:source "github:abc" :event-id "e1" :payload {}}
        fire  (fn [at] {:command :fire-watch :watch "w1" :how :fired :observer :intake :observed seen :now (+ t0 at)})
        ended (fn [at] (events-of s (fire at)))]
    (is (= [{:event :watch-fired :watch "w1" :how :fired :observed seen}] (ended 999)) "short of its lapse it fires")
    (is (= [{:event :watch-fired :watch "w1" :how :lapsed}] (ended 1000)) "at its lapse it has lapsed")
    (is (= [{:event :watch-fired :watch "w1" :how :lapsed}] (ended 1001)))
    (let [after (step! s (fire 1001))]
      (is (= [:watch-fired] (map :kind (vals (:inbox after)))) "its waiter is woken, once")
      (is (= :no-such-watch (refusal after {:command :fire-watch :watch "w1" :how :lapsed :now (+ t0 1002)}))))))

(deftest a-watch-on-another-workstream-that-holds-at-the-lapse-fires
  ;; [every-watch-lapses] the core decides it, over the other's state, and attests what it read
  (let [s    (watch ws {:kind :entry :entry-kind :design-cleared :after 3 :ws "nido/ws-other"} :lapse-ms 1000)
        seen {:ws "nido/ws-other" :pos 7}]
    (is (= [{:event :watch-fired :watch "w1" :how :fired :observed seen}]
           (events-of s {:command :fire-watch :watch "w1" :how :fired :observer :core :observed seen :now (+ t0 1000)})))))

(deftest a-filter-operand-the-filter-cannot-test-is-refused-at-set
  (let [cmd (fn [f] {:command :set-watch :on {:kind :event :source "github:abc" :filter f}
                     :why "w" :by :conductor :now t0 :running-sources ["github:abc"]})]
    (is (= :watch-condition-malformed (refusal ws (cmd {:title {:contains 42}}))))
    (is (= :watch-condition-malformed (refusal ws (cmd {:title {:contains nil}}))))
    (is (nil? (refusal ws (cmd {:title {:contains "fix"} :kind ["a" "b"] :n 3}))))))

(deftest a-moment-is-decided-at-the-core-s-clock-whichever-workstream-it-names
  (let [s (watch ws {:kind :time :at (+ t0 500) :ws "nido/ws-other"})]
    (is (= :watch-does-not-hold (refusal s {:command :fire-watch :watch "w1" :how :fired :observer :core
                                            :observed {} :now (+ t0 1)}))
        "an attestation cannot fire it before its moment")
    (is (= :fired (:how (d/watch-fires s (only-watch s) (+ t0 500)))))
    (is (seq (events-of s {:command :fire-watch :watch "w1" :how :fired :now (+ t0 500)})))))

(deftest a-condition-naming-the-watching-workstream-is-decided-over-its-own-state
  (let [s (watch ws {:kind :review-claim-free :ws "nido/ws-me"} :watcher "nido/ws-me")
        held (step! ws {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now t0 :lease-ms 1000})
        s2 (watch held {:kind :review-claim-free :ws "nido/ws-me"} :watcher "nido/ws-me")]
    (is (= {:kind :review-claim-free} (:on (only-watch s))))
    (is (= :watch-does-not-hold (refusal s2 {:command :fire-watch :watch "w1" :how :fired :observer :core
                                             :observed {:ws "nido/ws-me" :pos 1} :now (+ t0 1)}))
        "no attestation fires it while its own claim holds")))

(deftest the-sources-stream-holds-only-the-running-set
  (let [src {:stream d/sources-stream}
        s (step! d/empty-state (merge src {:command :record-running-sources :sources ["b" "a" "a"]}))]
    (is (= #{"a" "b"} (:running-sources s)))
    (is (= #{"c"} (:running-sources (step! s (merge src {:command :record-running-sources :sources ["c"]}))))))
  (is (= :not-the-sources-stream (refusal ws {:command :record-running-sources :sources [] :stream d/sources-stream})))
  (is (= :not-the-sources-stream (refusal d/empty-state {:command :record-running-sources :sources [] :stream "nido/ws-1"}))
      "control keeps the running sources of the sources stream alone")
  (is (= :not-a-workstream (refusal (step! d/empty-state {:command :record-running-sources :sources [] :stream d/sources-stream})
                                    {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :person :now t0}))))

(deftest withdrawing-wakes-nobody
  (let [s  (watch ws {:kind :review-claim-free :ws "nido/ws-other"})
        s2 (step! s {:command :withdraw-watch :watch "w1"})]
    (is (empty? (:watches s2)))
    (is (= (:inbox s) (:inbox s2)) "nothing is put in the inbox")
    (is (= :no-such-watch (refusal s2 {:command :withdraw-watch :watch "w1"})))))

(deftest closing-ends-every-watch
  (let [s (-> ws
              (step! {:command :retract-unit-goal :unit "u"})
              (watch {:kind :time :at (+ t0 99)})
              (step! {:command :close-workstream}))]
    (is (empty? (:watches s)))
    (is (= :workstream-closed (refusal s {:command :set-watch :on {:kind :review-claim-free} :why "w" :by :person :now t0})))))

(def ^:private failed
  "`ws` with its unit's session failed to come up."
  (-> ws
      (step! {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :failed :detail "boom"})))

(defn- readiness [state] (filter #(= {:kind :session :unit "u" :status :ready} (:on %)) (vals (:watches state))))

(deftest a-retry-sets-the-core-s-readiness-watch-which-fires-when-the-session-comes-up
  (let [s (step! failed {:command :retry-provision :unit "u" :now t0})
        [w] (readiness s)]
    (is (= :core (:by w)))
    (is (= 1 (count (readiness s))))
    (let [up (-> s
                 (step! {:command :record-provision-outcome :unit "u" :attempt "p2" :want :up :outcome :done :cwd "/w"}))]
      (is (= {:how :fired :observed {:unit "u" :session :ready}} (d/watch-fires up w (+ t0 1))))
      (let [fired (step! up {:command :fire-watch :watch (:id w) :how :fired :now (+ t0 1)})]
        (is (some #(and (= :watch-fired (:kind %)) (= (:why w) (:why %))) (vals (:inbox fired))))))))

(deftest a-retried-session-coming-up-is-heard-once
  ;; [retry-sets-watch] nothing of the unit has run, so its coming up would be heard by itself too;
  ;; a turn started on that item before the watch fired would leave the firing to wake a second
  (let [up      {:command :record-provision-outcome :unit "u" :attempt "p2" :want :up :outcome :done :cwd "/w"}
        news    (fn [s] (remove #{:session-failed} (map :kind (vals (:inbox s)))))
        retried (step! failed {:command :retry-provision :unit "u" :now t0})
        s       (step! retried up)
        [w]     (readiness s)]
    (is (empty? (news s)) "nothing to hear until the watch fires")
    (is (= [:watch-fired] (news (step! s {:command :fire-watch :watch (:id w) :how :fired :now (+ t0 1)}))))
    (testing "with no watch waiting for it, its coming up is heard by itself"
      (is (= [:unit-ready] (news (-> retried
                                     (step! {:command :withdraw-watch :watch (:id w)})
                                     (step! up))))))
    (testing "a watch that lapsed before the session came up waits for nothing: the coming up is heard by itself"
      (let [late   (+ t0 d/default-lapse-ms)
            lapsed (step! retried {:command :fire-watch :watch (:id w) :how :lapsed :now late})]
        (is (= [:watch-fired] (news lapsed)))
        (is (= #{:watch-fired :unit-ready} (set (news (step! lapsed up)))))))
    (testing "a session up at its watch's lapse, before the watch fired, is heard once, as up"
      (let [fired (step! s {:command :fire-watch :watch (:id w) :how :lapsed :now (+ t0 d/default-lapse-ms)})]
        (is (= [:watch-fired] (news fired)))
        (is (= [:fired] (keep :how (vals (:inbox fired)))))))))

(deftest one-readiness-watch-per-unit-session
  (testing "a retry beside an open readiness watch sets none, whoever set it"
    (let [s  (watch failed {:kind :session :unit "u" :status :ready} :why "mine" :by :conductor)
          s2 (step! s {:command :retry-provision :unit "u" :now t0})]
      (is (= ["mine"] (map :why (readiness s2))))))
  (testing "a second retry after a second failure keeps the one open"
    (let [s (-> failed
                (step! {:command :retry-provision :unit "u" :now t0})
                (step! {:command :record-provision-outcome :unit "u" :attempt "p2" :want :up :outcome :failed})
                (step! {:command :retry-provision :unit "u" :now (+ t0 5)}))]
      (is (= 1 (count (readiness s))))))
  (testing "anyone else's readiness watch takes over the open one, in one slot"
    (let [s  (step! failed {:command :retry-provision :unit "u" :now t0})
          s2 (watch s {:kind :session :unit "u" :status :ready} :why "the person's" :by :person)]
      (is (= ["the person's"] (map :why (readiness s2))))
      (is (= 1 (count (:watches s2))))))
  (testing "a watch on any other status neither takes over nor is taken over"
    (let [s  (step! failed {:command :retry-provision :unit "u" :now t0})
          s2 (watch s {:kind :session :unit "u" :status :failed})]
      (is (= 2 (count (:watches s2))))
      (is (= 1 (count (readiness s2))))))
  (testing "a ninth watch from a retry is refused"
    (let [s (reduce (fn [s i] (watch s {:kind :time :at (+ t0 i)})) failed (range 8))]
      (is (= :too-many-watches (refusal s {:command :retry-provision :unit "u" :now t0}))))))

(deftest one-readiness-watch-per-session-of-another-workstream
  ;; [conductor-watch-replaces-core-watch] one wait per session waited for, whichever workstream's
  (let [on      (fn [w] {:kind :session :unit "u" :status :ready :ws w})
        others  (fn [s] (map (juxt :why (comp :ws :on)) (sort-by :id (vals (:watches s)))))
        waiting (watch ws (on "nido/a") :why "first")]
    (testing "a second one on the same session takes over the first, in one slot"
      (let [s (watch waiting (on "nido/a") :why "second" :by :person)]
        (is (= [["second" "nido/a"]] (others s)))
        (is (empty? (d/violations s)))))
    (testing "at eight open it still takes over"
      (let [full (reduce (fn [s i] (watch s {:kind :time :at (+ t0 i)})) waiting (range 7))]
        (is (= 8 (count (:watches (watch full (on "nido/a") :why "second")))))))
    (testing "the same unit id elsewhere is another session, and so is one of this workstream's own"
      (let [s (-> waiting (watch (on "nido/b") :why "b's") (watch {:kind :session :unit "u" :status :ready} :why "own"))]
        (is (= [["first" "nido/a"] ["b's" "nido/b"] ["own" nil]] (others s)))
        (is (empty? (d/violations s)))))
    (testing "a retry of this workstream's own session is waited for beside one on another's"
      (let [s (-> failed (watch (on "nido/a") :why "first") (step! {:command :retry-provision :unit "u" :now t0}))]
        (is (= 1 (count (readiness s))))
        (is (= 2 (count (:watches s))))))))

(deftest a-retry-between-phases-sets-no-watch
  ;; [retry-sets-watch] closed between phases, a job waiting on its answer still needs its session,
  ;; but the closed workstream's conductor is woken by nothing, so it holds no watch
  (let [s (-> ws
              (step! {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :done :cwd "/w"})
              (step! {:command :start-job :job "k" :unit "u" :spec {:instructions "x" :cwd "/w"} :now t0})
              (step! {:command :record-merge :unit "u"})
              (step! {:command :close-workstream :outcome :between-phases :now t0})
              (step! {:command :record-outcome :job "k" :outcome :asked :call {:id "c" :question "Healthy?"} :now t0})
              (step! {:command :record-session-lost :unit "u"})
              (step! {:command :record-provision-outcome :unit "u" :attempt "p2" :want :up :outcome :failed :detail "boom"}))
        retried (step! s {:command :retry-provision :unit "u" :now t0})]
    (is (= [{:unit "u" :want :up}] (map #(select-keys % [:unit :want]) (d/sessions-owed retried))) "it is owed up again")
    (is (empty? (:watches retried)))
    (is (empty? (d/violations retried)))
    (is (= :ready (get-in (step! retried {:command :record-provision-outcome :unit "u" :attempt "p3" :want :up
                                          :outcome :done :cwd "/w"})
                          [:units "u" :session :status])))))

(deftest next-due-is-the-earliest-moment-no-commit-announces
  (let [held (step! ws {:command :take-review-claim :loop "r" :kind :diff-review :target nil :now t0 :lease-ms 500})
        s    (-> held
                 (watch {:kind :review-claim-free})
                 (watch {:kind :time :at (+ t0 300)} :lapse-ms 10000))
        other (watch ws {:kind :review-claim-free :ws "nido/a"} :lapse-ms 100000)]
    (is (= (+ t0 300) (d/watch-next-due {"nido/b" s} t0)))
    (is (= (+ t0 10000) (d/watch-next-due {"nido/b" s} (+ t0 300)))
        "past the :time condition, the earliest lapse — never the claim's lease end, which a commit announces")
    (is (= (+ t0 100000) (d/watch-next-due {"nido/a" held "nido/c" other} (+ t0 300)))
        "a claim on another workstream is no moment either: only the watch's own lapse")
    (is (nil? (d/watch-next-due {"nido/x" ws} t0)))))
