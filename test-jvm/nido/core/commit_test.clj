(ns nido.core.commit-test
  "The commit stratum: writer, feed and api, against a real store."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.buffer :as buffer]
            [nido.core.domain :as d]
            [nido.core.feed :as feed]
            [nido.core.store :as store]
            [nido.core.writer :as writer]
            [nido.test.sessions :as sessions])
  (:import [java.lang.management ManagementFactory]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-commit-" (make-array FileAttribute 0))))

(defn- open-unit [ws key unit & {:as more}]
  (merge {:key key :ws ws :command {:command :open-unit :unit unit :project "p" :goal "g"}} more))

(defmacro with-writer [[w s db opts] & body]
  `(let [dir# (temp-dir)
         ~db (str dir# "/core.db")
         ~s (store/open ~db)
         ~w (writer/start ~s ~opts)]
     (try ~@body
          (finally (writer/stop! ~w) (store/close ~s)))))

(defn- answer [p] (deref p 60000 ::no-answer))

(defn- within
  "Whether `pred` holds within a minute, polled: for what a test sees only some time after the
   call that caused it."
  [pred]
  (let [deadline (+ (System/currentTimeMillis) 60000)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 10) (recur))))))

(defn- next-within
  "The next message on `conn`, or ::no-message when none comes within a minute — so a stream
   that ends short fails its test instead of hanging the suite."
  [conn]
  (deref (future (api/next-message conn)) 60000 ::no-message))

(deftest a-command-is-answered-with-what-committed-and-a-repeat-with-the-same
  (with-writer [w s db {}]
    (let [first-answer (answer (writer/submit! w (open-unit "ws" "k1" "u")))]
      (is (= [{:event :unit-opened :unit "u" :project "p" :goal "g"}] (:events first-answer)))
      (testing "a resent key is answered from the store, not decided again"
        (is (= first-answer (answer (writer/submit! w (open-unit "ws" "k1" "u")))))
        (is (= 1 (count (:units (store/state s "ws"))))))
      (testing "a refusal is an outcome committed under its key"
        (let [r (answer (writer/submit! w (open-unit "ws" "k2" "u")))]
          (is (:refused r))
          (is (= r (store/command-outcome s "k2")))))
      (testing "a malformed envelope is answered at once and never queued"
        (is (= {:error :key-missing} (answer (writer/submit! w {:ws "ws" :command {:command :open-unit}})))))
      (testing "what is committed is what the log folds to when it is read again"
        (let [r (store/open-reader db)]
          (try (is (= (store/state s "ws") (store/state r "ws")))
               (is (= first-answer (assoc (store/command-outcome r "k1") :position (:position first-answer))))
               (is (:refused (store/command-outcome r "k2")))
               (finally (store/close r))))))))

(deftest a-repeat-in-one-batch-is-answered-as-a-later-one-is
  ;; [commands-are-keyed]
  (let [gate (promise) held (promise)
        decide (fn [st c] (when (= "hold" (:unit c)) (deliver held true) (deref gate 10000 nil)) (d/step st c))]
    (with-writer [w s db {:decide decide}]
      (let [ws     "p/w"
            send!  (fn [k command] (writer/submit! w {:key k :ws ws :command command}))
            close  {:command :append-entry :after 0 :row {:kind :closed :at "t" :ext "edn"}
                    :content "{:format :closed :outcome :done}"}]
        (answer (send! "create" {:command :create-workstream :identity {:project :p :created-at "2026-12-24"}}))
        (send! "hold" {:command :open-unit :unit "hold" :project "p" :goal "g"})
        (is (deref held 10000 false) "the writer is busy, so what comes now is one batch")
        (let [[_ again] (let [ps [(send! "c" close) (send! "c" close)]] (deliver gate true) (mapv answer ps))
              later     (answer (send! "c" close))]
          (is (= later again))
          (is (= [{:event :entry-appended :row {:seq 1 :kind :closed :at "t" :ext "edn"}}] (:events later))
              "the entry named by its kind and seq, its content left out")
          (is (int? (:position later)))
          (is (= 1 (count (:ledger (store/state s ws)))) "and appended once"))))))

(deftest an-attempt-is-metered-under-its-own-key-alone
  ;; [every-attempt-is-metered]
  (with-writer [w s db {}]
    (let [ws    "p/w"
          send! (fn [k command] (answer (writer/submit! w {:key k :ws ws :command command})))
          end   {:command :record-outcome :job "j" :attempt 1 :outcome :failed
                 :measured {:conversation "conv-a" :tokens {"m" {:input 4}}}}
          own   "outcome/p/w/j/1"
          spent #(mapv :conversations (store/accounting s 0 Long/MAX_VALUE))]
      (send! "create" {:command :create-workstream :identity {:project :p :created-at "2026-12-24"}})
      (is (:events (send! "open" {:command :open-job :job "j" :type :review-judge :budget-ms 60000
                                  :owner {:kind :workstream :id ws} :spec {:cwd "/w"}})))
      (is (:events (send! "admit" {:command :admit-job :job "j"})))
      (is (= {:error :meter-under-another-key} (send! "mine" end)))
      (is (nil? (store/command-outcome s "mine")) "nothing is recorded under it")
      (let [o (send! own end)]
        (is (:events o))
        (is (= [{"conv-a" {"m" {:input 4}}}] (spent)))
        (is (= {:error :meter-under-another-key} (send! "mine" end)))
        ;; the repeat is read back from the log, which holds the facts of that commit and not the
        ;; row and the settling derived from them
        (let [again   (send! own end)
              logged #(filter (comp #{:job-ended :attempt-metered} :event) (:events %))]
          (is (= (:position o) (:position again)) "its own key answers what it committed, deciding nothing")
          (is (= (logged o) (logged again))))
        (is (= [{"conv-a" {"m" {:input 4}}}] (spent)) "its tokens counted once")))))

(deftest an-admitted-push-is-placed-at-its-own-commit
  ;; [owed-upgrade-names-the-newest-landing] whatever position its sender named
  (with-writer [w s db {}]
    (answer (writer/submit! w (open-unit "other" "k0" "u")))
    (let [a (answer (writer/submit! w {:key "p" :ws "ws" :command {:command :admit-push :commit "c" :by-hand? true :position 1}}))]
      (is (= [(:position a)] (map :place (:events a))))
      (is (= {"c" (:position a)} (:pushes (store/state s "ws"))))
      (let [r (store/open-reader db)]
        (try (is (= (store/state s "ws") (store/state r "ws")) "and the log folds to it")
             (finally (store/close r)))))))

(deftest every-commit-is-handed-on-and-each-stream-published-at-its-last
  (let [published (atom []) committed (atom [])]
    (with-writer [w s db {:publish #(swap! published conj (mapv (juxt :ws :pos) %))
                          :committed #(swap! committed conj (mapv (juxt :ws :pos :superseded? :followed?) %))}]
      (let [ps (doall (for [i (range 40)] (writer/submit! w (open-unit (str "ws" (mod i 2)) (str "k" i) (str "u" i)))))]
        (doseq [p ps] (answer p))
        (is (within #(= 40 (count (mapcat identity @committed)))))
        (let [all (mapcat identity @committed)]
          (is (= (sort (map second all)) (map second all)) "every commit, once, in commit order")
          (is (= (sort (map :position (map answer ps))) (map second all))))
        (doseq [[batch pub] (map vector @committed @published)]
          (let [last-of (into {} (map (fn [[ws pos]] [ws pos])) batch)]
            (is (= (sort-by second (vec last-of)) pub) "a batch publishes each stream at its last commit")
            (is (every? (fn [[ws pos sup?]] (= (boolean sup?) (not= pos (last-of ws)))) batch)
                "and marks every earlier commit of that stream superseded")
            (is (= (map (fn [[_ pos]] (not= pos (second (last batch)))) batch)
                   (map (fn [[_ _ _ followed?]] (boolean followed?)) batch))
                "and every commit but the batch's last followed")))))))

(deftest nothing-leaves-before-its-commit-is-durable
  ;; The gate is observed from a second connection: when a caller is answered, and when a change
  ;; is published, another reader already sees the command committed.
  (let [seen (atom [])
        db-holder (atom nil)
        publish (fn [changes]
                  (let [r (store/open-reader @db-holder)]
                    (try (swap! seen conj [:published (mapv :ws changes)
                                           (mapv #(= (:state %) (store/state r (:ws %))) changes)])
                         (finally (store/close r)))))]
    (let [dir (temp-dir) db (str dir "/core.db") _ (reset! db-holder db)
          s (store/open db) w (writer/start s {:publish publish})]
      (try
        (let [answers (doall (for [i (range 20)] (writer/submit! w (open-unit (str "ws" (mod i 3)) (str "k" i) (str "u" i)))))]
          (doseq [[i p] (map-indexed vector answers)]
            (answer p)
            ;; a reader opened now reads the log as it stands on disk
            (let [r (store/open-reader db)]
              (try (is (some? (store/command-outcome r (str "k" i))) "a caller is answered only once its outcome is durable")
                   (finally (store/close r)))))
          ;; A batch is published after its callers are answered, so the last publish may still
          ;; be on its way when the last answer is.
          (is (within #(seq @seen)) "each commit is published")
          (is (every? #(every? true? (nth % 2)) @seen) "a published change is the committed state"))
        (finally (writer/stop! w) (store/close s))))))

(deftest input-is-taken-ahead-of-the-background-backlog
  ;; The writer is held on a first command whose decision blocks; a backlog queues behind it,
  ;; then one person's input.
  (let [order (atom [])
        gate (promise)]
    (with-writer [w s db {:max-batch 8
                          :decide (fn [st c]
                                    (when (= "hold" (:unit c)) @gate)
                                    (swap! order conj (:unit c))
                                    (d/step st c))}]
      (let [held (writer/submit! w (open-unit "ws" "hold" "hold"))
            _    (Thread/sleep 100)
            bg   (doall (for [i (range 100)] (writer/submit! w (open-unit "ws" (str "bg" i) (str "bg" i)))))
            in   (writer/submit! w (open-unit "ws" "input" "input" :input? true))]
        (deliver gate true)
        (answer in) (run! answer bg) (answer held)
        (is (= ["hold" "input"] (take 2 @order))
            "the input waits on the batch in progress, and on nothing queued behind it")
        (is (= 102 (count @order)))))))

(deftest one-bad-command-does-not-sink-its-batch
  (let [dir (temp-dir) s (store/open (str dir "/core.db"))
        ;; A decision that yields an event the log has no fact for, so its commit throws.
        bad-decide (fn [st c]
                     (if (= "bad" (:unit c))
                       [st [{:event :no-such-event :unit "bad"}] nil]
                       (d/step st c)))
        gate (promise)
        w (writer/start s {:decide (fn [st c] (when (= "first" (:unit c)) @gate) (bad-decide st c))})]
    (try
      (let [p0 (writer/submit! w (open-unit "w0" "first" "first"))
            _  (Thread/sleep 100)
            ps (doall (for [u ["a" "bad" "b"]] (writer/submit! w (open-unit (str "ws-" u) u u))))]
        (deliver gate true)
        (answer p0)
        (let [[a bad b] (map answer ps)]
          (is (:events a)) (is (:events b))
          (is (:error bad) "the command whose commit is refused is answered an error")
          (is (nil? (store/command-outcome s "bad")) "and nothing is recorded under its key, so it may be resent")
          (is (= d/empty-state (store/state s "ws-bad")) "nor anything of it committed")))
      (finally (writer/stop! w) (store/close s)))))

(deftest an-idle-writer-executes-nothing
  (with-writer [w s db {}]
    (answer (writer/submit! w (open-unit "ws" "k" "u")))
    (Thread/sleep 200)
    (let [mx (ManagementFactory/getThreadMXBean)
          id (.getId ^Thread (:thread w))
          before (.getThreadCpuTime mx id)]
      (Thread/sleep 1000)
      (is (< (- (.getThreadCpuTime mx id) before) 2000000)
          "under 2ms of CPU in a second of idling: it blocks on its queue"))))

(deftest a-subscriber-catches-up-then-follows-and-resumes-after-a-cut-off
  (let [f (feed/create)]
    (with-writer [w s db {:publish #(feed/publish! f %)}]
      (let [p1 (:position (answer (writer/submit! w (open-unit "w1" "k1" "u1"))))
            p2 (:position (answer (writer/submit! w (open-unit "w2" "k2" "u2"))))
            r (store/open-reader db)
            sub (feed/subscribe! f s p1 {:buffer 2})]
        (is (< p1 p2) "each commit is given a later position")
        (testing "catch-up: what changed after the position it resumes from, then where it ends"
          (is (= [["w2" p2]] [((juxt :ws :pos) (feed/take! sub 100))]))
          (is (= {:caught-up true :pos p2} (feed/take! sub 50)))
          (is (nil? (feed/take! sub 50)) "the end of the catch-up is said once"))
        (testing "live, in commit order"
          (let [p3 (:position (answer (writer/submit! w (open-unit "w1" "k3" "u3"))))]
            (is (= ["w1" p3] ((juxt :ws :pos) (feed/take! sub 1000))))))
        (testing "a subscriber that falls behind is cut off, then resumes losing nothing"
          (let [ps (mapv (fn [i] (:position (answer (writer/submit! w (open-unit "w3" (str "c" i) (str "c" i)))))) (range 5))
                taken (loop [acc []] (let [m (feed/take! sub 100)] (if (or (nil? m) (:cut-off m)) (conj acc m) (recur (conj acc m)))))
                cut (last taken)]
            (is (:cut-off cut))
            (let [sub2 (feed/subscribe! f s (:resume-from cut) {})
                  m (feed/take! sub2 100)]
              (is (= ["w3" (last ps)] ((juxt :ws :pos) m)) "the catch-up carries the latest state of what it missed")
              (is (= 5 (count (get-in m [:state :units])))))))
        (store/close r)
        (testing "a store opened again gives every stream the position it was given: its last transaction"
          (let [r (store/open-reader db)]
            (try (is (= (mapv (juxt :ws :pos) (store/changed-since s 0))
                        (mapv (juxt :ws :pos) (store/changed-since r 0))))
                 (is (= (store/position s) (store/position r)))
                 (is (empty? (store/changed-since r (store/position s))))
                 (finally (store/close r)))))))))

(deftest a-catch-up-ends-before-anything-live
  (let [f (feed/create)]
    (with-writer [w s db {:publish #(feed/publish! f %)}]
      (answer (writer/submit! w (open-unit "w1" "k1" "u1")))
      (answer (writer/submit! w (open-unit "w2" "k2" "u2")))
      (let [r (store/open-reader db)
            sub (feed/subscribe! f r 0 {})]
        ;; Committed after the subscription registered and before anything was taken: live, so it
        ;; comes after the marker, which a reader takes to mean it holds every workstream.
        (answer (writer/submit! w (open-unit "w3" "k3" "u3")))
        (let [ms (vec (take-while some? (repeatedly #(feed/take! sub 200))))]
          (is (= [:w1 :w2 :caught-up :w3]
                 (mapv #(if (:caught-up %) :caught-up (keyword (:ws %))) ms))))
        (store/close r)))))

(deftest the-feed-shows-as-awaiting-exactly-the-open-operator-asks
  (let [f (feed/create)
        ready {:question "Go?" :explored "x" :options [{:option "a" :consequence "That is what happens."} {:option "b" :consequence "That is what happens."}] :recommendation "a"}]
    (with-writer [w s db {:publish #(feed/publish! f %)}]
      (let [r (store/open-reader db)
            sub (feed/subscribe! f r 0 {})]
        (is (:caught-up (feed/take! sub 100)) "nothing committed yet: caught up at once")
        (let [cmds (concat (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/tmp")
                           [{:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}
                            {:command :record-outcome :job "t" :outcome :asked :call {:id "c" :question "Go?"}}])]
          (doseq [[i c] (map-indexed vector cmds)]
            (answer (writer/submit! w {:key (str "c" i) :ws "ws" :command c})))
          (let [ms (doall (repeatedly (count cmds) #(feed/take! sub 1000)))]
            (is (every? (comp empty? :awaiting) ms) "a unit's call is not shown as awaiting the person")))
        (answer (writer/submit! w {:key "4" :ws "ws" :command {:command :raise-operator-ask :ask "a" :binds ["t"] :concerns "u" :content ready}}))
        (is (= ["a"] (map :id (:awaiting (feed/take! sub 1000)))))
        (store/close r)))))

(deftest the-socket-answers-commands-reads-and-subscriptions
  (let [f (feed/create)
        sock (str "/tmp/nido-core-" (System/nanoTime) ".sock")]
    (with-writer [w s db {:publish #(feed/publish! f %)}]
      (let [srv (api/serve! {:socket sock :submit #(writer/submit! w %) :open-session #(feed/session f s)})]
        (try
          (let [c (api/connect sock) sub (api/connect sock)]
            (api/subscribe sub 0)
            ;; Nothing is committed yet, so the catch-up is empty and its marker comes at once —
            ;; which is also what says the subscription is registered before anything commits.
            (is (:caught-up (next-within sub)) "the subscription says where its catch-up ends")
            (testing "commands, through the writer"
              (is (:events (api/request c {:op :command :key "k1" :ws "ws" :command {:command :open-unit :unit "u" :project "p" :goal "g"}})))
              (is (:events (api/request c {:op :command :key "k2" :ws "ws" :command {:command :open-unit :unit "v" :project "p" :goal "g"} :input? true}))))
            (testing "reads, from committed state"
              (is (= :open (get-in (api/request c {:op :state :ws "ws"}) [:state :units "u" :status])))
              (is (= {:workstreams ["ws"]} (api/request c {:op :workstreams}))))
            (testing "what is not a request is refused, and the connection goes on"
              (is (= {:error :unknown-op :op :drop-tables} (api/request c {:op :drop-tables})))
              (.write ^java.io.BufferedWriter (:writer c) "not edn {\n")
              (.flush ^java.io.BufferedWriter (:writer c))
              (is (= {:error :malformed} (api/next-message c)))
              (is (= {:workstreams ["ws"]} (api/request c {:op :workstreams}))))
            (testing "the subscription streams each commit after its catch-up"
              (let [ms (vec (repeatedly 2 #(next-within sub)))]
                (is (not-any? #(and (map? %) (:caught-up %)) ms) "the catch-up ends once")
                (is (= [#{"u"} #{"u" "v"}]
                       (for [m ms] (when (map? m) (set (keys (:units (:state m))))))))))
            (api/disconnect c) (api/disconnect sub))
          (finally (api/close! srv)))))))

;; [session-enclosure] [session-row]: which of two Sessions' downs and moves came first is told by
;; their times, and a chat's spend by whether it was written before or after one.
(deftest a-sessions-commands-are-given-times-that-say-which-came-first
  (let [times (atom []) k "session:p/i"]
    (with-writer [w s db {:decide (fn [st c] (swap! times conj [(:stream c) (:now c) (System/currentTimeMillis)]) (d/step st c))}]
      (answer (writer/submit! w {:key "open" :ws k :command {:command :open-session :session {:id k :project "p" :instance-id "i"}}}))
      (run! answer (mapcat (fn [i] [(writer/submit! w (open-unit "ws" (str "k" i) (str "u" i)))
                                    (writer/submit! w {:key (str "c" i) :ws k :command {:command :record-chat-conversation :conversation (str i)}})])
                           (range 50)))
      (is (= 101 (count @times)))
      (is (apply < (map second (filter #(= k (first %)) @times))) "each later than every Session's before it")
      (is (apply <= (map second @times)) "none before the one before it")
      (is (every? (fn [[_ now wall]] (<= now wall)) @times) "a burst never runs the clock ahead"))))

(deftest a-burst-off-every-session-waits-for-nothing
  (let [given (#'writer/ticking 0)
        times (vec (repeatedly 20000 #(given false)))]
    (is (apply <= times))
    (is (not (apply < times)) "commands of one millisecond share it")))

(deftest a-clock-set-back-takes-no-time-back
  (let [ahead (+ (System/currentTimeMillis) 3600000)
        given (#'writer/ticking ahead)]
    (is (= [ahead ahead (+ ahead 1) (+ ahead 1) (+ ahead 2)]
           [(given false) (given false) (given true) (given false) (given true)]))))

(deftest a-writer-started-again-goes-on-from-the-times-its-sessions-hold
  (let [db    (str (temp-dir) "/core.db")
        ahead (+ (System/currentTimeMillis) 3600000)
        run   (fn [opts commands]
                (let [s (store/open db) w (writer/start s opts)]
                  (try (doseq [[k ws c] commands]
                         (is (:events (answer (writer/submit! w {:key k :ws ws :command c})))))
                       (into {} (map (fn [ws] [ws (:down-at (store/state s ws))])) ["session/a" "session/b"])
                       (finally (writer/stop! w) (store/close s)))))
        open  (fn [id] {:command :open-session :session {:id id :project "p" :instance-id id}})
        down  {:command :commit-session-down}]
    (is (= {"session/a" ahead "session/b" nil}
           (run {:clock (constantly ahead)} [["a" "session/a" (open "session/a")]
                                             ["b" "session/b" (open "session/b")]
                                             ["a-down" "session/a" down]])))
    (is (< ahead (get (run {} [["b-down" "session/b" down]]) "session/b"))
        "though the system's clock now stands before the first down")))

(deftest requests-that-waited-on-the-socket-take-nothing-from-a-newer-registration
  ;; each connection is served on a thread of its own, so those a core that stood still finds
  ;; waiting are taken in any order
  (with-writer [w s db {}]
    (doseq [round (range 20)]
      (let [k    (str "session:p/r" round) go (promise) sock (str (temp-dir) "/s")
            reg  (fn [at] {:command :record-session-member :name "a" :up? true :member {:worktree "/a" :registered-at at}})
            r1   "2026-01-01T00:00:00Z" r2 "2026-01-01T00:00:25Z"
            late [{:command :record-session-stopped :name "a" :registered-at r1}
                  {:command :commit-session-down :stopped {:name "a" :registered-at r1 :looked-at "2026-01-01T00:00:20Z"}}
                  {:command :record-session-member-left :name "a" :registered-at r1}
                  (reg r1) (reg r2)]]
        (doseq [[i c] (map-indexed vector [{:command :open-session :session {:id k :project "p" :instance-id "r"}} (reg r1)])]
          (is (:events (answer (writer/submit! w {:key (str k i) :ws k :command c})))))
        (let [taken (atom 0)
              srv   (api/serve! {:socket sock :submit (fn [e] @go (let [p (writer/submit! w e)] (swap! taken inc) p))})]
          (try
            (let [asked (doall (map-indexed (fn [i c] (future (let [conn (api/connect sock)]
                                                                (try (api/request conn {:op :command :key (str k "late" i) :ws k :command c})
                                                                     (finally (api/disconnect conn))))))
                                            late))]
              (Thread/sleep 5)
              (deliver go true)
              (doseq [f asked] (is (some? (deref f 20000 nil))))
              (is (= 5 @taken))
              (is (= [#{"a"} r2] ((juxt d/session-members-up #(get-in % [:members "a" :registered-at])) (store/state s k)))))
            (finally (api/close! srv))))))))

(deftest a-writer-started-again-goes-on-from-when-a-session-was-last-taken-down
  (let [db   (str (temp-dir) "/core.db") k "session:p/a"
        time (atom (+ (System/currentTimeMillis) 3600000))
        run  (fn [opts commands]
               (let [s (store/open db) w (writer/start s opts)]
                 (try (doseq [[i c] commands] (is (:events (answer (writer/submit! w {:key i :ws k :command c})))))
                      (get-in (store/state s k) [:presence "a" :at])
                      (finally (writer/stop! w) (store/close s)))))
        stop {:command :record-session-stopped :name "a"}
        at   (run {:clock #(swap! time + 60000)}
                  [["open" {:command :open-session :session {:id k :project "p" :instance-id "a"}}]
                   ["join" {:command :record-session-member :name "a" :member {:worktree "/a"} :up? true}]
                   ["stop" stop]])]
    (is (< at (run {} [["again" stop]])))))

(deftest a-lease-is-judged-at-the-writers-clock-not-the-senders
  (let [clock (atom 1000)]
    (with-writer [w s db {:clock #(deref clock)}]
      (let [cmd (fn [key c] (answer (writer/submit! w {:key key :ws "ws" :command c})))]
        (cmd "create" {:command :create-workstream
                       :identity {:project :nido :external-refs [] :created-at "2026-11-30T00:00:00Z"}})
        (testing "a take is granted a lease from the time it is decided"
          (reset! clock 1010)
          (is (= 1110 (get-in (cmd "take" {:command :take-review-claim :loop "r1" :kind :diff-review
                                            :target nil :now 1000 :lease-ms 100})
                              [:events 0 :claim :lease-until])))
          (is (= {:loop "r1" :until 1110} (store/lease s "ws"))))
        (reset! clock 1200)
        (testing "a renewal is leased from the time it is decided, and the lease is control's"
          (is (= 1300 (get-in (cmd "renew" {:command :renew-review-claim :loop "r1" :now 1000 :lease-ms 100})
                              [:events 0 :lease-until])))
          (is (= {:loop "r1" :until 1300} (store/lease s "ws"))))
        (testing "no time frees the claim: another taker is refused until it lapses"
          (reset! clock 5000)
          (is (= :claim-held (get-in (cmd "take2" {:command :take-review-claim :loop "r2" :kind :design-round
                                                   :target nil :now 5000 :lease-ms 100})
                                     [:refused :reason]))))))))

(deftest a-lapse-is-decided-with-the-lease-control-holds
  (let [clock (atom 1000)]
    (with-writer [w s db {:clock #(deref clock)}]
      (let [cmd (fn [key c] (answer (writer/submit! w {:key key :ws "ws" :command c})))]
        (cmd "create" {:command :create-workstream
                       :identity {:project :nido :external-refs [] :created-at "2026-11-30T00:00:00Z"}})
        (cmd "take" {:command :take-review-claim :loop "r1" :kind :diff-review :target nil :lease-ms 100})
        (reset! clock 1050)
        (cmd "renew" {:command :renew-review-claim :loop "r1" :lease-ms 100})
        (reset! clock 2000)
        (testing "a lapse of the lease a renewal replaced is refused, whatever lease its sender names"
          (is (= {:reason :lease-renewed :lease {:loop "r1" :until 1150}}
                 (:refused (cmd "lapse1" {:command :lapse-review-claim :loop "r1" :until 1100
                                          :lease {:loop "r1" :until 1100}})))))
        (testing "one of the lease control holds, once passed, ends the claim"
          (is (= [{:event :review-claim-lapsed :loop "r1" :lease-until 1150}]
                 (:events (cmd "lapse2" {:command :lapse-review-claim :loop "r1" :until 1150}))))
          (is (nil? (:review-claim (store/state s "ws"))))
          (is (nil? (store/lease s "ws"))))
        (testing "and the workstream is free to take"
          (is (:events (cmd "take2" {:command :take-review-claim :loop "r2" :kind :design-round
                                     :target nil :lease-ms 100}))))))))

(deftest a-set-watch-is-decided-with-the-sources-the-core-holds-running
  (with-writer [w s db {}]
    (let [watch (fn [k src] {:key k :ws "ws" :command {:command :set-watch :why "it arrives" :by :conductor
                                                       :on {:kind :event :source src}
                                                       ;; a sender's own list is never read
                                                       :running-sources [src]}})]
      (is (:events (answer (writer/submit! w (open-unit "ws" "k0" "u")))))
      (is (= :source-not-running (get-in (answer (writer/submit! w (watch "k1" "github:abc"))) [:refused :reason]))
          "before the intake host records any, no source is running")
      (is (:events (answer (writer/submit! w {:key "src1" :ws d/sources-stream
                                              :command {:command :record-running-sources :sources ["github:abc"]}}))))
      (is (= :watch-set (:event (first (:events (answer (writer/submit! w (watch "k2" "github:abc"))))))))
      (is (= :source-not-running (get-in (answer (writer/submit! w (watch "k3" "slack-channel:x"))) [:refused :reason])))
      (testing "the sources stream names no project and takes no workstream's commands"
        (is (= :not-a-workstream
               (get-in (answer (writer/submit! w (open-unit d/sources-stream "k4" "u"))) [:refused :reason]))))
      (testing "the running sources are control's: read again from it, never written to the log"
        (let [r (store/open-reader db)]
          (try (is (= #{"github:abc"} (:running-sources (store/state r d/sources-stream))))
               (finally (store/close r))))))))

(deftest no-two-commands-on-a-session-are-decided-at-one-time
  (with-writer [w s db {}]
    (let [k "session:p/i" ids (mapv #(str "c" %) (range 500))]
      (answer (writer/submit! w {:key "open" :ws k
                                 :command {:command :open-session :session {:id k :project "p" :instance-id "i"}}}))
      (run! answer (mapv #(writer/submit! w {:key % :ws k :command {:command :record-chat-conversation :conversation %}})
                         ids))
      (is (apply < (map (:chat-conversations (store/state s k)) ids))))))

;; ── a rule's command refused over a state it had not read ────────────────────

(defn- ruled
  "Over store `s` and writer `w` on stream `ws`: {:cmd! submits a command under a key of its own,
   asserting it committed; :send! submits a rule's envelope as it is; :states what the rules are
   handed, {ws {:state :pos}}}."
  [s w ws]
  {:cmd!   (fn [c] (let [o (answer (writer/submit! w {:key (str (random-uuid)) :ws ws :command c}))]
                     (is (:events o) (pr-str c o))
                     o))
   :send!  (fn [envelope] (answer (writer/submit! w envelope)))
   :states (fn [] {ws {:state (store/state s ws) :pos (store/stamp s ws)}})})

(defn- dispatched
  "The one command of kind `kind` the dispatcher issues at `now` over `states`, or nil."
  [states now kind]
  (let [found (filter #(= kind (get-in % [:command :command]))
                      (remove nil? (#'buffer/dispatch states now (constantly true))))]
    (is (<= (count found) 1))
    (first found)))

(deftest an-admission-refused-under-a-rebase-it-had-not-read-is-asked-for-again
  (with-writer [w s db {}]
    (let [ws "p/w"
          {:keys [cmd! send! states]} (ruled s w ws)
          now  #(System/currentTimeMillis)
          note (fn [commit at] {:command :note-main-moved :project "p" :commit commit :observed-at at :holding []})
          job  #(get-in (store/state s ws) [:jobs "t"])]
      (run! cmd! (concat [{:command :create-workstream :identity {:project :p :created-at "2026-12-25"}}
                          (note "c0" 1)]
                         (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"} "/w")
                         [{:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}]))
      (let [read-before (states)]
        (cmd! (note "c1" 10))
        (let [[rebase] (buffer/rebases {:now (now) :rebase-argv vector} (states))]
          (is (:events (send! rebase)))
          (let [asked (dispatched read-before (now) :admit-job)]
            (is (= :unit-is-rebasing (get-in (send! asked) [:refused :reason])))
            (is (= (send! asked) (send! (dispatched read-before (now) :admit-job)))
                "over the same state it is the same command, answered as it was"))
          (is (nil? (dispatched (states) (now) :admit-job)) "none is asked for while the rebase runs")
          (cmd! {:command :record-outcome :job (get-in rebase [:command :job]) :attempt 1 :outcome :completed
                 :output {:outcome :rebased :onto "c1" :from "c0"}})
          (is (:events (send! (dispatched (states) (now) :admit-job))))
          (is (= :running (get-in (job) [:machine :state])))
          (testing "asked for again over the state before its admission, it is not admitted twice"
            (is (= :job-not-waiting
                   (get-in (send! (assoc (dispatched read-before (now) :admit-job) :key "again")) [:refused :reason])))
            (is (= 1 (count (get-in (job) [:machine :admissions]))))))))))

(deftest a-budget-whose-expiry-an-ask-overtook-still-runs-out
  (let [clock (atom 1000)]
    (with-writer [w s db {:clock #(deref clock)}]
      (let [ws "p/w"
            {:keys [cmd! send! states]} (ruled s w ws)
            at!    (fn [t c] (reset! clock t) (cmd! c))
            expiry #(dispatched %1 %2 :expire-job)]
        (run! (partial at! 1000)
              (concat [{:command :create-workstream :identity {:project :p :created-at "2026-12-25"}}]
                      (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g" :limits {:budget-ms 1000}} "/w")
                      [{:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}]))
        (let [job "t"]
          (at! 1000 {:command :admit-job :job job})
          (let [read-before (states)]
            (at! 1990 {:command :record-outcome :job job :attempt 1 :outcome :asked
                       :call {:id "c" :question "Go?" :explored "x" :options [{:option "A" :consequence "x"}]}})
            (reset! clock 2000)
            (is (= :clock-not-run-out (get-in (send! (expiry read-before 2000)) [:refused :reason]))))
          (at! 3000 {:command :answer-call :job job :answer "A"})
          (at! 3000 {:command :resume-job :job job})
          (at! 3000 {:command :admit-job :job job})
          (reset! clock 3010)
          (is (:events (send! (expiry (states) 3010))) "its last ten milliseconds spent, it expires")
          (is (= :aborted (get-in (store/state s ws) [:jobs job :machine :state]))))))))

(deftest a-first-job-refused-under-a-hold-it-had-not-read-starts-once-released
  (with-writer [w s db {}]
    (let [ws "p/w"
          {:keys [cmd! send! states]} (ruled s w ws)
          first-job (fn [states]
                      (let [{:keys [state pos]} (states ws)]
                        (first (filter #(= "u first" (get-in % [:command :job]))
                                       (buffer/decisions {:max-failures 3 :wakes? false} ws state pos)))))]
      (run! cmd! (cons {:command :create-workstream :identity {:project :p :created-at "2026-12-25"}}
                       (sessions/ready {:command :open-unit :unit "u" :project "p" :goal "g"
                                        :first-job {:spec {:executor :fake :instructions "i"}}} "/w")))
      (let [read-before (states)]
        (cmd! {:command :hold-unit :unit "u"})
        (is (= :unit-held (get-in (send! (first-job read-before)) [:refused :reason])))
        (cmd! {:command :release-unit :unit "u"})
        (is (:events (send! (first-job (states)))))
        (is (contains? (:jobs (store/state s ws)) "u first"))))))
