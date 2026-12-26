(ns nido.core.presence-test
  "Which sessions of a Session are up, as its stream holds it: what is committed of a bring-up, a stop,
   a heartbeat and a silence, and the look that commits the last two."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.core.domain :as d]
   [nido.core.reconcile :as reconcile]
   [nido.core.release :as release]
   [nido.platform.heartbeat :as heartbeat]))

(def ^:private t0 1800000000000)
(defn- at [s] (+ t0 (* 1000 s)))
(defn- iso [s] (str (java.time.Instant/ofEpochMilli (at s))))

(defn- took
  "`state` after `cmds`, [seconds command] each, and the events of the last; its refusal instead."
  [state & cmds]
  (reduce (fn [[st _] [s c]]
            (let [[st' events refused] (d/step st (assoc c :now (at s)))]
              [st' (if refused (:reason refused) events)]))
          [state nil] cmds))

(defn- st [& cmds] (first (apply took cmds)))
(defn- said [& cmds] (second (apply took cmds)))
(defn- moves [events] (keep #(when (#{:session-came-up :session-went-down} (:event %)) [(:event %) (:name %) (:why %)]) events))

(def ^:private opened
  (st d/empty-state [0 {:command :open-session :session {:id "session:p/p--w" :project "p" :instance-id "p--w"}}]))

(defn- joins [n reg & [up?]]
  (cond-> {:command :record-session-member :name n :member {:worktree (str "/wt/" n) :lite? false :registered-at (iso reg)}}
    up? (assoc :up? true)))
(defn- beats [n s] {:command :record-session-beat :name n :beat-at (at s)})
(defn- silent [n s] {:command :record-session-silence :name n :heard-at (at s)})

(deftest a-session-comes-up-with-its-bring-up-or-a-heartbeat
  (is (= #{} (d/session-members-up (st opened [1 (joins "a" 0)]))) "one only registered has not been seen up")
  (is (= #{"a"} (d/session-members-up (st opened [1 (joins "a" 0 true)]))))
  (is (= #{"a"} (d/session-members-up (st opened [1 (joins "a" 0)] [2 (beats "a" 2)]))))
  (is (= #{"l"} (d/session-members-up (st opened [1 (assoc-in (joins "l" 0) [:member :lite?] true)])))
      "one that runs no service is up while it is a member")
  (testing "said again, nothing is committed"
    (is (= :member-recorded (said opened [1 (joins "a" 0 true)] [2 (joins "a" 0 true)])))
    (is (= :already-up (said opened [1 (joins "a" 0 true)] [2 (beats "a" 2)])))
    (is (= :not-a-member (said opened [2 (beats "a" 2)])))))

(deftest a-silence-takes-one-session-down-and-ends-nothing
  (let [two (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0 true)]
                [2 {:command :open-chat-enclosure :enclosure "e"}])
        r   (took two [70 (silent "a" 5)])]
    (is (= [[:session-went-down "a" :silence]] (moves (second r))))
    (is (= 1 (count (second r))) "no down of the Session, so no chat's end")
    (is (= #{"b"} (d/session-members-up (first r))))
    (is (= (d/session-chat-enclosure two) (d/session-chat-enclosure (first r))))
    (is (= :not-up (said (first r) [71 (silent "a" 5)])))
    (is (= [[:session-came-up "a" :beat]] (moves (said (first r) [90 (beats "a" 89)]))) "it is heard again"))
  (is (= :came-up-since (said opened [10 (joins "a" 0 true)] [70 (silent "a" 5)]))
      "a silence reckoned from before it came up says nothing"))

(deftest a-stop-is-down-in-its-own-commit-and-a-late-beat-does-not-undo-it
  (let [two  (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0 true)])
        one  (took two [10 {:command :record-session-stopped :name "a" :registered-at (iso 0)}])
        both (took (first one) [20 {:command :commit-session-down :stopped {:name "b" :registered-at (iso 0) :looked-at (iso 20)}}])]
    (is (= [[:session-went-down "a" :stopped]] (moves (second one))))
    (is (= #{"b"} (d/session-members-up (first one))) "the other on the runtime stays up")
    (is (= [:session-went-down :session-down] (take 2 (map :event (second both)))) "the last one's down holds its own")
    (is (= #{} (d/session-members-up (first both))))
    (testing "what is heard of a container being stopped"
      (is (= :beat-before-the-down (said (first one) [12 (beats "a" 9)])))
      (is (= :taken-down (said (first one) [30 (beats "a" 29)])))
      (is (= :member-recorded (said (first one) [30 (joins "a" 0)])) "its registry read once more"))
    (testing "one that beats on long after was not stopped"
      (is (= :taken-down (said (first one) [160 (beats "a" 160)])))
      (is (= [[:session-came-up "a" :beat]] (moves (said (first one) [161 (beats "a" 161)])))))
    (testing "a later registration is a new start"
      (is (= [[:session-came-up "a" :brought-up]] (moves (said (first one) [30 (joins "a" 25 true)]))))
      (is (= #{"a" "b"} (d/session-members-up (st (first one) [30 (joins "a" 25)] [31 (beats "a" 31)])))))
    (testing "one stopped before it was seen up stays down for its last beats"
      (is (= :taken-down (said opened [1 (joins "c" 0)] [2 {:command :record-session-stopped :name "c" :registered-at (iso 0)}]
                               [3 (beats "c" 3)]))))
    (testing "a stop made again gives its container as long again"
      (let [again (st (first one) [140 {:command :record-session-stopped :name "a" :registered-at (iso 0)}])]
        (is (= :taken-down (said again [170 (beats "a" 170)])))
        (is (= #{"a" "b"} (d/session-members-up (st again [291 (beats "a" 291)]))))))))

(deftest one-with-no-service-is-down-from-its-stop-until-it-is-registered-again
  (let [lite    (fn [r & more] (assoc-in (apply joins "l" r more) [:member :lite?] true))
        stopped (st opened [1 (lite 0 true)] [5 {:command :record-session-stopped :name "l" :registered-at (iso 0)}])
        owed    (fn [state s] (d/presence-owed state {:beats {} :now (at s) :floor (at 0) :span 60000}))]
    (is (= #{} (d/session-members-up stopped)))
    (doseq [s [6 156 4000]]
      (is (= [] (owed stopped s)) (str "it has no heartbeat to say its stop was cut off, at " s)))
    (is (= #{"l"} (d/session-members-up (st stopped [4001 (lite 4000)]))))))

(deftest one-with-no-service-is-down-after-a-host-boot-until-it-is-registered-again
  (let [lite  (fn [r & more] (assoc-in (apply joins "l" r more) [:member :lite?] true))
        state (st opened [1 (lite 0 true)])
        owed  (fn [state] (map (juxt :command :name) (d/presence-owed state {:beats {} :now (at 9000) :floor (at 0) :span 60000})))
        down  (st state [8000 {:command :record-session-silence :name "l" :heard-at (at 8000) :why :host-booted}])]
    (is (= [] (owed state)) "nothing beats for it, and it is up whatever the clock says")
    (is (= #{} (d/session-members-up down)) "the boot, told by its id, takes it down")
    (is (= [] (owed down)))
    (is (= #{"l"} (d/session-members-up (st down [8001 (lite 8001)]))))))

(deftest a-late-request-changes-nothing-of-a-newer-registration
  ;; a core that stood still takes the requests that waited in any order, those given up on among them
  (doseq [lite? [false true]]
    (let [reg   (fn [n r & more] (assoc-in (apply joins n r more) [:member :lite?] lite?))
          chat  {:command :open-chat-enclosure :enclosure {:id "e" :class :session :owner {:kind :session :id "session:p/p--w"}}}
          stop  {:command :record-session-stopped :name "a" :registered-at (iso 0)}
          down  {:command :commit-session-down :stopped {:name "a" :registered-at (iso 0) :looked-at (iso 20)}}
          again (st opened [1 (reg "a" 0 true)] [25 (reg "a" 25 true)] [26 chat])]
      (doseq [late [stop down (reg "a" 0) (reg "a" 0 true) {:command :record-session-member-left :name "a" :registered-at (iso 0)}]]
        (testing (pr-str lite? late)
          (is (= :newer-registration (said again [31 late])))))
      (testing "one that knows no registration is about any until it looked"
        (doseq [c [{:command :record-session-stopped :name "a"} {:command :commit-session-down :stopped {:name "a"}}]
                :let [with (fn [s] (if (:stopped c) (assoc-in c [:stopped :looked-at] (iso s)) (assoc c :looked-at (iso s))))]]
          (is (= :newer-registration (said again [31 (with 20)])))
          (is (= #{} (d/session-members-up (st again [31 (with 30)]))))
          (is (empty? (:presence (st opened [31 (with 30)]))) "and leaves nothing of one that is no member")))
      (testing "nor of a newer one stopped since"
        (let [stopped (st again [40 (assoc stop :registered-at (iso 25))])]
          (doseq [late [stop down (reg "a" 0 true)]]
            (is (= :newer-registration (said stopped [41 late])) (pr-str late)))))
      (testing "a down of the Session, where another came up since it looked who else is"
        (let [beside (st opened [1 (reg "a" 0 true)] [25 (reg "b" 25 true)] [26 chat])
              after  (st beside [31 down])]
          (is (= [:session-went-down] (map :event (said beside [31 down]))) "takes its own session down alone")
          (is (= #{"b"} (d/session-members-up after)))
          (is (= "e" (:id (d/session-chat-enclosure after))) "and ends no chat")))
      (testing "one that was up as it looked goes down with it"
        (is (= [["a" :stopped] ["b" :stopped]]
               (map (fn [[_ n w]] [n w]) (moves (said opened [1 (reg "a" 0 true)] [1 (reg "b" 10 true)] [31 down])))))))))

(deftest one-brought-up-since-the-stop-looked-keeps-its-session
  (let [down   (fn [s] {:command :commit-session-down :stopped {:name "a" :registered-at (iso 0) :looked-at (iso s)}})
        beside (st opened [1 (joins "a" 0 true)] [2 (joins "b" 2)] [25 (joins "b" 2 true)])]
    (is (= #{"b"} (d/session-members-up (st beside [31 (down 20)]))) "registered before the look, and up after it")
    (is (= #{} (d/session-members-up (st beside [31 (down 26)]))))))

(deftest a-down-ends-nothing-of-one-registered-since-its-stop-looked
  (let [chat {:command :open-chat-enclosure :enclosure {:id "e" :class :session :owner {:kind :session :id "session:p/p--w"}}}
        down {:command :commit-session-down :stopped {:name "a" :registered-at (iso 0) :looked-at (iso 20)}}
        ids  (comp :id d/session-chat-enclosure)]
    (testing "recorded, and not yet recorded brought up"
      (let [end (st opened [1 (joins "a" 0 true)] [2 chat] [26 (joins "b" 25)] [31 down])]
        (is (= "e" (ids end)))
        (is (nil? (:down-at end)))))
    (testing "not recorded yet at all, its chat opened"
      (let [before (st opened [1 (joins "a" 0 true)] [30 chat])]
        (is (= [:session-went-down] (map :event (said before [31 down]))))
        (let [end (st before [31 down] [32 (joins "b" 25 true)])]
          (is (= [#{"b"} "e"] [(d/session-members-up end) (ids end)])))
        (is (nil? (ids (st before [40 (assoc-in down [:stopped :looked-at] (iso 39))])))
            "a stop that looked after it opened ends it")))
    (testing "a chat opened before the look ends"
      (is (nil? (ids (st opened [1 (joins "a" 0 true)] [2 chat] [31 down])))))))

(deftest an-old-bring-up-taken-after-its-session-left-joins-it-again
  ;; as it is: leaving takes away that it was taken down, and the same registration is no later one.
  ;; Its registry entry is gone, so intake records it left again at its next reading of the core
  (let [end (st opened [1 (joins "a" 0 true)] [20 {:command :record-session-stopped :name "a" :registered-at (iso 0)}]
                [21 {:command :record-session-member-left :name "a" :registered-at (iso 0)}] [31 (joins "a" 0 true)])]
    (is (= #{"a"} (d/session-members-up end)))
    (is (= #{} (d/session-members-up (st end [32 {:command :record-session-member-left :name "a" :registered-at (iso 0)}]))))))

(deftest what-names-no-registration-decides-as-it-always-did
  ;; as a release from before this rule sends it
  (let [again (st opened [1 (joins "a" 0 true)] [25 (joins "a" 25 true)])]
    (is (= [:session-went-down :session-down] (take 2 (map :event (said again [31 {:command :commit-session-down}])))))
    (doseq [c [{:command :record-session-stopped :name "a"} {:command :record-session-member-left :name "a"}
               {:command :commit-session-down :stopped {:name "a"}}]]
      (is (= #{} (d/session-members-up (st again [31 c]))) (pr-str c)))))

(defn- orders [xs] (if (empty? xs) [[]] (for [x xs, more (orders (remove #{x} xs))] (cons x more))))

(deftest requests-that-waited-end-the-same-whatever-order-they-are-taken-in
  (doseq [lite? [false true]
          :let [reg   (fn [r] (assoc-in (joins "a" r true) [:member :lite?] lite?))
                start (st opened [1 (reg 0)])
                late  [{:command :record-session-stopped :name "a" :registered-at (iso 0)}
                       {:command :commit-session-down :stopped {:name "a" :registered-at (iso 0) :looked-at (iso 20)}}
                       {:command :record-session-member-left :name "a" :registered-at (iso 0)}
                       (reg 0) (reg 25)]]
          order (orders late)
          :let [end (reduce (fn [s [i c]] (st s [(+ 30 i) c])) start (map-indexed vector order))]]
    (is (= [#{"a"} (iso 25)] [(d/session-members-up end) (get-in end [:members "a" :registered-at])]) (pr-str lite? order))))

(deftest a-registration-older-than-one-that-left-does-not-come-back
  (let [gone (st opened [1 (joins "a" 0 true)] [25 (joins "a" 25 true)]
                 [30 {:command :record-session-member-left :name "a" :registered-at (iso 25)}])]
    (is (= :newer-registration (said gone [31 (joins "a" 0 true)])))
    (is (= #{"a"} (d/session-members-up (st gone [31 (joins "a" 40 true)]))))))

(deftest one-destroyed-leaves-nothing-and-its-session-opens-again
  (let [gone (st opened [1 (joins "a" 0 true)]
                 [5 {:command :commit-session-down :stopped {:name "a" :registered-at (iso 0) :looked-at (iso 5)}}]
                 [6 {:command :record-session-member-left :name "a" :registered-at (iso 0)}])]
    (is (= [{} {}] [(:presence gone) (:members gone)]))
    (is (= [] (d/presence-owed gone {:beats {} :now (at 7) :floor (at 0) :span 60000})))
    (is (= #{"a"} (d/session-members-up (st gone [8 (joins "a" 8 true)]))) "a Session that went down is brought up as it was")))

(deftest a-stop-names-the-registration-it-read
  (doseq [[why state] {"an earlier one is recorded" (st opened [1 (joins "a" 0 true)])
                       "none is"                    opened}
          stop [{:command :commit-session-down :stopped {:name "a" :registered-at (iso 5) :looked-at (iso 6)}}
                {:command :record-session-stopped :name "a" :registered-at (iso 5)}]]
    (testing why
      (let [s (st state [6 stop] [7 (joins "a" 5)])]
        (is (= :taken-down (said s [8 (beats "a" 8)])) "recorded while its container is still being stopped")
        (is (= #{} (d/session-members-up s)))
        (is (= #{"a"} (d/session-members-up (st s [9 (joins "a" 8)] [10 (beats "a" 10)]))) "a later one comes up")))))

(deftest a-down-of-the-session-takes-every-session-it-held-up
  (let [two (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0 true)])]
    (is (= #{["a" :stopped] ["b" :stopped]}
           (set (map (fn [[_ n w]] [n w]) (moves (said two [5 {:command :commit-session-down}]))))))
    (testing "committed by a release that writes no such fact"
      (let [st (d/evolve two {:event :session-down :at (at 5)})]
        (is (= #{} (d/session-members-up st)))
        (is (= :taken-down (said st [6 (beats "a" 6)])))))))

(deftest one-that-leaves-leaves-nothing-up-and-starts-afresh
  (let [stopped (st opened [1 (joins "a" 0 true)] [5 {:command :record-session-stopped :name "a" :registered-at (iso 0)}])
        left    {:command :record-session-member-left :name "a" :registered-at (iso 0)}]
    (is (= [[:session-went-down "a" :left]] (moves (said opened [1 (joins "a" 0 true)] [2 left]))))
    (is (= [:session-member-left] (map :event (said stopped [6 left]))) "one down already is not taken down again")
    (is (= {} (:presence (st stopped [6 left]))))
    (is (= #{"a"} (d/session-members-up (st stopped [6 left] [7 (joins "a" 0)] [8 (beats "a" 8)])))
        "under its name again, the stop before it left holds nothing, not even at the same registration")
    (is (= {} (:presence (d/evolve (st opened [1 (joins "a" 0 true)]) {:event :session-member-left :name "a" :at 2})))
        "nor where a release that writes no such fact let it go")))

(deftest what-is-owed-is-what-the-commands-take
  ;; `presence-owed` and the decisions read one rule: nothing it owes is refused, and nothing is
  ;; owed again once taken.
  (doseq [state [(st opened [1 (joins "a" 0 true)] [1 (joins "b" 0)])
                 (st opened [1 (joins "a" 0 true)] [5 {:command :commit-session-down}])
                 (st opened [1 (assoc-in (joins "a" 0) [:member :lite?] true)])]
          now   [2 30 64 66 100 156 200 400]
          beat  [nil 0 1 5 29 64 100 156 199 400]
          :when (or (nil? beat) (<= beat now))
          floor [0 50]]
    (let [heard {:beats {"a" (some-> beat at) "b" (some-> beat at)} :now (at now) :floor (at floor) :span 60000}
          cs    (d/presence-owed state heard)
          after (reduce (fn [st c] (let [[st' _ refused] (d/step st (assoc c :now (at now)))]
                                     (is (nil? refused) (pr-str c now beat floor refused))
                                     st'))
                        state cs)]
      (is (empty? (d/presence-owed after heard)) (pr-str cs now beat floor)))))

;; ── the look ─────────────────────────────────────────────────────────────────

(defn- looking
  "Call `(f {:keys [tick! state sent read]})`: a look over one Session that carries `a`, up since
   second 1, whose heartbeats `(read asked)` answers. `(tick! s)` looks at second `s`."
  [f & {:keys [read-ms] :or {read-ms 2000}}]
  (let [clock (atom (at 2)) state (atom (st opened [1 (joins "a" 0 true)])) sent (atom []) read (atom (constantly {["p" "a"] nil}))
        look  (reconcile/presence-look
               {:states (fn [] {"session:p/p--w" @state}) :now #(deref clock) :every 5000 :read-ms read-ms :log (constantly nil)
                :beats  (fn [asked] (@read asked))
                :submit (fn [{:keys [command]}]
                          (swap! sent conj (:command command))
                          (swap! state #(first (d/step % (assoc command :now @clock))))
                          (doto (promise) (deliver {:ok true})))})]
    (f {:tick! (fn [s] (reset! clock (at s)) (look)) :state state :sent sent :read read})))

(defn- up? [state] (contains? (d/session-members-up @state) "a"))

(deftest a-session-goes-down-a-span-after-its-last-heartbeat-and-once
  (looking
   (fn [{:keys [tick! state sent read]}]
     (reset! read (constantly {["p" "a"] (at 10)}))
     (doseq [s (range 5 71 5)] (tick! s) (is (up? state) (str "at " s)))
     (is (= [] @sent) "nothing is committed while nothing changed, one merely late neither")
     (tick! 75)
     (is (not (up? state)) "within a look of the span")
     (tick! 80)
     (is (= [:record-session-silence] @sent))
     (reset! read (constantly {["p" "a"] (at 84)}))
     (tick! 85) (tick! 90)
     (is (= [:record-session-silence :record-session-beat] @sent))
     (is (up? state)))))

(deftest a-core-just-started-hears-a-span-before-it-says-down
  (looking
   (fn [{:keys [tick! state]}]
     (swap! state assoc-in [:presence "a" :at] (at -5000))
     (doseq [s (range 5 61 5)] (tick! s) (is (up? state) (str "not known yet at " s)))
     (tick! 65)
     (is (not (up? state))))))

(deftest a-host-that-slept-is-heard-anew
  (looking
   (fn [{:keys [tick! state]}]
     (tick! 5) (tick! 1000)
     (is (up? state) "its heartbeats slept with the core")
     (doseq [s (range 1005 1061 5)] (tick! s))
     (is (up? state))
     (tick! 1065)
     (is (not (up? state))))))

(deftest a-stop-s-time-is-counted-only-while-the-core-listens
  (looking
   (fn [{:keys [tick! state read]}]
     (swap! state #(st % [5 {:command :record-session-stopped :name "a" :registered-at (iso 0)}]))
     (tick! 10)
     (reset! read (fn [_] {["p" "a"] (at 1000)}))
     (tick! 1000)
     (is (not (up? state)) "the host slept through the stop, which goes on")
     (doseq [s (range 1005 1156 5)] (reset! read (constantly {["p" "a"] (at s)})) (tick! s))
     (is (up? state) "it beats on long after: it was not stopped"))))

(deftest heartbeats-that-cannot-be-read-decide-nothing
  (doseq [[why broken read-ms] [["an error" (fn [_] (throw (ex-info "I/O error" {}))) 2000]
                                ["no answer in time" (fn [_] (Thread/sleep 300) {}) 20]]]
    (testing why
      (looking
       (fn [{:keys [tick! state sent read]}]
         (doseq [s (range 5 56 5)] (tick! s))
         (reset! read broken)
         (doseq [s [60 65 70]] (tick! s))
         (is (= [] @sent))
         (reset! read (constantly {["p" "a"] nil}))
         (Thread/sleep 350)
         (doseq [s (range 75 131 5)] (tick! s))
         (is (up? state) "the span starts anew once they are read again")
         (tick! 135)
         (is (not (up? state))))
       :read-ms read-ms))))

(deftest one-that-cannot-be-read-is-left-undecided-alone
  (let [a ["p" "a"] b ["p" "b"] logged (atom []) read (atom {}) t (atom (at 2))
        state (atom (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0 true)]))
        look  (reconcile/presence-look
               {:states (fn [] {"session:p/p--w" @state}) :now #(deref t) :every 5000 :read-ms 2000 :log #(swap! logged conj %)
                :beats (fn [_] @read)
                :submit (fn [{:keys [command]}]
                          (swap! state #(first (d/step % (assoc command :now @t)))) (doto (promise) (deliver {})))})
        ticks (fn [from to] (doseq [s (range from to 5)] (reset! t (at s)) (look)))]
    (reset! read {a nil})
    (ticks 5 101)
    (is (= #{"b"} (d/session-members-up @state)) "the one read is silent, the other is not known to be")
    (is (= 1 (count @logged)) "said once")
    (reset! read {a nil b nil})
    (ticks 105 160)
    (is (= #{"b"} (d/session-members-up @state)) "a span is waited after it was last not read")
    (ticks 160 170)
    (is (= #{} (d/session-members-up @state)))
    (is (= 2 (count @logged)) "and that it is read again")))

(deftest a-host-that-sleeps-during-a-look-is-heard-anew
  (doseq [where [:reading :submitting]]
    (testing where
      (let [t (atom (at 2)) sent (atom []) state (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0)])
            sleeps (atom false)
            nap   (fn [w] (when (and (= w where) @sleeps) (reset! sleeps false) (swap! t + 600000)))
            look  (reconcile/presence-look
                   {:states (fn [] {"session:p/p--w" state}) :now #(deref t) :every 5000 :read-ms 2000 :log (constantly nil)
                    :beats (fn [_] (let [r {["p" "a"] @t ["p" "b"] @t}] (nap :reading) r))
                    :submit (fn [{c :command}] (nap :submitting) (swap! sent conj [(:command c) (:name c)]) (doto (promise) (deliver {})))})]
        (look) (reset! sent [])
        (reset! sleeps true)
        (swap! t + 5000) (look)
        (swap! t + 5000)
        (with-redefs [d/presence-owed (let [f d/presence-owed] (fn [s h] (f s (assoc h :beats {"a" (at 12) "b" (at 12)}))))]
          (look))
        (is (not-any? #{[:record-session-silence "a"]} @sent))))))

(deftest a-look-goes-by-one-reading-of-the-clock
  ;; a clock set forward between two readings would count as silence
  (let [t (atom (at 2)) step (atom nil) sent (atom []) state (st opened [1 (joins "a" 0 true)])
        look (reconcile/presence-look
              {:states (fn [] {"session:p/p--w" state}) :every 5000 :read-ms 2000 :log (constantly nil)
               ;; the reading after `step` more of them finds it an hour on
               :now    (fn [] (when (and @step (neg? (swap! step dec))) (reset! step nil) (swap! t + 3600000)) @t)
               :beats  (fn [_] {["p" "a"] @t})
               :submit (fn [{c :command}] (swap! sent conj (:command c)) (doto (promise) (deliver {})))})]
    (doseq [n (range 5)]
      (swap! t + 5000) (look)
      (swap! t + 5000) (reset! step n) (look) (reset! step nil))
    (is (= [] @sent))))

(deftest what-the-writer-has-not-answered-is-not-sent-again
  (let [t (atom (at 2)) sent (atom []) state (st opened [1 (joins "a" 0 true)])
        look (reconcile/presence-look {:states (fn [] {"session:p/p--w" state}) :now #(deref t) :every 5000 :read-ms 20
                                       :beats (constantly {["p" "a"] nil}) :submit (fn [_] (let [p (promise)] (swap! sent conj p) p))})]
    (doseq [s (range 5 91 5)] (reset! t (at s)) (look))
    (is (= 1 (count @sent)))
    (deliver (first @sent) {:refused {}})
    (swap! t + 5000) (look)
    (is (= 2 (count @sent)))))

(deftest a-reading-that-hangs-is-not-started-twice
  (let [asked (atom 0) gate (promise)]
    (looking
     (fn [{:keys [tick! read]}]
       (reset! read (fn [_] (swap! asked inc) @gate {}))
       (tick! 5) (tick! 10) (tick! 15)
       (is (= 1 @asked))
       (deliver gate true))
     :read-ms 20)))

(deftest nobody-is-read-where-no-session-is-carried
  (let [asked (atom 0)
        look  (reconcile/presence-look {:states (constantly {"p/ws" {:units {}} "session:p/x" (dissoc opened :members)})
                                        :beats (fn [_] (swap! asked inc) {}) :submit (fn [_] (is false))})]
    (is (= 0 (look)))
    (is (= 0 @asked))))

;; ── the files ────────────────────────────────────────────────────────────────

(deftest a-missing-heartbeat-is-silence-and-a-missing-volume-is-not
  (let [home (str (fs/create-temp-dir))
        dir  (str home "/state/p--a~b")]
    (try
      (is (thrown? Exception (heartbeat/beats home [["p" "a/b"]])) "no state directory at all")
      (fs/create-dirs (str home "/state"))
      (is (thrown? Exception (heartbeat/beats home [["p" "a/b"]])) "nor an empty one: the volume is gone")
      (spit (str home "/state/sessions.edn") "{}")
      (is (thrown? Exception (heartbeat/beats home [["p" "a/b"]])) "nor one that holds the registry alone")
      (fs/create-dirs dir)
      (is (= {["p" "a/b"] nil} (heartbeat/beats home [["p" "a/b"]])))
      (spit (heartbeat/file dir) "")
      (fs/set-last-modified-time (heartbeat/file dir) (java.nio.file.attribute.FileTime/fromMillis t0))
      (is (= {["p" "a/b"] t0 ["p" "gone"] nil} (heartbeat/beats home [["p" "a/b"] ["p" "gone"]])))
      (testing "one the file system refuses is not silent, and is left out alone"
        (fs/set-posix-file-permissions dir "---------")
        (is (= {["p" "gone"] nil} (heartbeat/beats home [["p" "a/b"] ["p" "gone"]])))
        (fs/set-posix-file-permissions dir "rwx------"))
      (finally (fs/delete-tree home)))))

(deftest a-host-boot-takes-down-every-session-held-up
  (let [s  (st opened [1 (joins "a" 0 true)] [1 (joins "b" 0)])
        cs (release/presence-lost "B2" [{:ws "session:p/p--w" :state s} {:ws "p/x" :state {:units {}}}] (at 9))]
    (is (= [{:key "boot/B2/session:p/p--w/a" :ws "session:p/p--w"
             :command {:command :record-session-silence :name "a" :heard-at (at 9) :why :host-booted}}] cs))
    (is (= [[:session-went-down "a" :host-booted]] (moves (said s [9 (:command (first cs))]))))))
