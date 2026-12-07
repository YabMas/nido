(ns nido.core.conducting-test
  "The conductor end to end: writer, runner, rules and the api the conductor's tools speak to, with
   fake executors whose runs are shell scripts — a conductor's script acts through the real tools."
  (:require [clojure.data.json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.buffer :as buffer]
            [nido.core.feed :as feed]
            [nido.core.store :as store]
            [nido.core.turn :as turn]
            [nido.core.writer :as writer]
            [nido.platform.core :as pcore]
            [nido.platform.launch :as launch]
            [nido.test.sessions :as sessions])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def fake
  {:launch  (fn [{:keys [attempt spec]}]
              {:argv ["sh" "-c" (if (= 1 attempt) (:instructions spec) (:on-resume spec "echo '{:outcome :completed}'"))]})
   :outcome (fn [{:keys [stdout]}]
              (when-not (str/blank? stdout)
                (let [x (try (edn/read-string (last (str/split-lines stdout))) (catch Exception _ nil))]
                  (when (map? x) x))))})

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(defn- sh-quote [s] (str "'" (str/replace s "'" "'\\''") "'"))

(defn- tool-line [sock ws job tool args]
  (str "bb --classpath " (sh-quote (str (System/getProperty "user.dir") "/src")) " -m nido.core.buffer tool " (sh-quote sock) " " (sh-quote ws) " " (sh-quote job) " "
       tool " " (sh-quote (clojure.data.json/write-str args)) " >&2"))

(defn- run-core
  "Run `body-fn` against a whole core whose conductor jobs are `conductor-script` (fn [sock ws
   job state items] -> shell). `body-fn` gets {:s :cmd!}. `runner-opts` are the executor's. The
   launcher's count of refused forks never moves here unless a test redefines it, so no Attempt
   reads as refused by this test's host; the launcher keeps its records under a home of the
   core's own."
  ([conductor-script body-fn] (run-core conductor-script body-fn {}))
  ([conductor-script body-fn runner-opts]
  (let [dir (str (Files/createTempDirectory "nido-cond-" (make-array FileAttribute 0)))
        db (str dir "/core.db")
        sock (str "/tmp/nido-cond-" (System/nanoTime) ".sock")
        s (store/open db)
        f (feed/create)
        parts (atom nil)
        w (writer/start s {:publish (fn [cs] (feed/publish! f cs)
                                      (turn/changed! (:runner @parts) cs)
                                      (buffer/changed! (:buffer @parts) cs))})
        srv (api/serve! {:socket sock :submit #(writer/submit! w %) :open-session #(feed/session f db)})
        r (turn/start (merge {:root (str dir "/turns") :executors {:fake fake} :submit #(writer/submit! w %)}
                             runner-opts))
        b (buffer/start {:submit #(writer/submit! w %)
                         :spec-fn (fn [ws t state items]
                                    {:executor :fake :instructions (conductor-script sock ws t state items)})})
        n (atom 0)]
    (reset! parts {:runner r :buffer b})
    (try
      (with-redefs-fn {#'pcore/nido-root (constantly dir)
                       #'launch/cgroup-pid-refusals (or (:refusals runner-opts) (constantly nil))}
        #(body-fn {:s s :cmd! (fn [c] (deref (writer/submit! w {:key (str "person-" (swap! n inc)) :ws "ws" :command c}) 10000 nil))}))
      (finally (buffer/stop! b) (turn/stop! r) (api/close! srv) (writer/stop! w) (store/close s))))))

(defn- up!
  "Record unit `u`'s session up at `cwd` by resolving the attempt the buffer records for its owed
   :up as soon as the unit opens, rather than racing it with one of its own."
  [s cmd! u cwd]
  (let [attempt (await-until #(get-in (store/state s "ws") [:units u :session :attempt :id]) 10000)]
    (is attempt "the buffer recorded the attempt the unit's owed :up asks for")
    (is (:events (cmd! {:command :record-provision-outcome :unit u :attempt attempt :outcome :done :cwd cwd}))
        "the unit's session came up")))

(defn- open-up!
  "Open unit `u` with `first-turn-spec` as its first job and record its session up: the core's
   buffer then starts that job, as `\"u first\"`. A unit is never opened over a working copy.
   The buffer records the attempt the owed :up asks for as soon as the unit opens, so this
   resolves that attempt rather than racing it with one of its own — the loser of that race is
   refused, and nothing in this core makes the winner's."
  [s cmd! u goal first-turn-spec]
  (cmd! {:command :open-unit :unit u :project "p" :goal goal :first-job {:spec first-turn-spec}})
  (up! s cmd! u "/tmp"))

(defn- d-awaiting [s] (filter #(= :open (:status %)) (vals (:operator-asks (store/state s "ws")))))

(defn- conductor-turns [s] (filter #(nil? (:unit %)) (vals (get-in (store/state s "ws") [:jobs]))))

(deftest a-unit-s-ask-is-disposed-of-by-the-conductor-and-the-unit-finishes
  (run-core
   (fn [sock ws t _state items]
     (str/join "\n" (concat (for [i items :when (= :job-asked (:kind i))]
                              (tool-line sock ws t "answer_call" {:job (:job i) :answer "use Postgres"}))
                            ["echo '{:outcome :completed}'"])))
   (fn [{:keys [s cmd!]}]
     (open-up! s cmd! "u" "pick a database"
               {:executor :fake :instructions "echo '{:outcome :asked :call {:id \"c\" :question \"which db?\"}}'"
                :on-resume "echo \"{:outcome :completed :detail {:summary \\\"done\\\"}}\""})
     (is (await-until #(= :completed (get-in (store/state s "ws") [:jobs "u first" :status])) 30000)
         "the unit job asked, the conductor answered, the rules resumed it, and it finished")
     (is (= {:answered "use Postgres"} (get-in (store/state s "ws") [:jobs "u first" :resolution])))
     (is (await-until #(and (empty? (:inbox (store/state s "ws")))
                            (every? (comp #{:completed} :status) (conductor-turns s))
                            (= 2 (count (conductor-turns s))))
                      30000)
         "the conductor heard the ask, then the finish, each once")
     (is (empty? (d-awaiting s)) "nothing was put to the person"))))

(deftest a-conductor-s-own-ask-goes-to-the-person
  (run-core
   (fn [_sock _ws _t _state _items]
     "echo '{:outcome :asked :call {:id \"c\" :question \"open unit b?\" :explored \"x\" :options [\"yes\" \"no\"] :recommendation \"yes\"}}'")
   (fn [{:keys [s cmd!]}]
     (open-up! s cmd! "u" "g" {:executor :fake :instructions "echo '{:outcome :completed}'"})
     (is (await-until #(seq (d-awaiting s)) 30000) "the rules raised the conductor's ask to the person")
     (let [[a] (d-awaiting s)]
       (is (= "open unit b?" (get-in a [:content :question])))
       (cmd! {:command :answer-operator-ask :ask (:id a) :answer "yes"}))
     (is (await-until #(every? (comp #{:completed} :status) (conductor-turns s)) 30000)
         "the person's answer resumed the conductor job, which finished"))))

(deftest a-conductor-that-keeps-failing-stops-being-woken
  (run-core
   (fn [& _] "echo 'not an outcome'")
   (fn [{:keys [s cmd!]}]
     (open-up! s cmd! "u" "g" {:executor :fake :instructions "echo '{:outcome :completed}'"})
     (is (await-until #(= 3 (:conductor-failures (store/state s "ws"))) 30000))
     (Thread/sleep 1000)
     (is (= 3 (count (conductor-turns s))) "no fourth wake")
     (is (seq (:inbox (store/state s "ws"))) "and nothing it was told is lost"))))

(deftest a-conductor-the-host-refuses-is-retried-later-and-the-person-is-not-asked
  ;; Every run sees the host refuse a fork while it runs, as conductor-36575..36583 did when the
  ;; core's service cgroup sat at its TasksMax.
  (let [refused (atom 0)]
    (run-core
     (fn [& _] "echo 'no outcome, the host refused a thread' >&2")
     (fn [{:keys [s cmd!]}]
       (cmd! {:command :open-unit :unit "u" :project "p" :goal "g"})
       (up! s cmd! "u" "/tmp")
       (cmd! {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "echo '{:outcome :completed}'"}})
       (is (await-until #(= 1 (:conductor-exhaustions (store/state s "ws"))) 30000))
       (Thread/sleep 1500)
       (let [st (store/state s "ws")
             [k] (conductor-turns s)]
         (is (= 1 (count (conductor-turns s))) "no second wake inside the backoff")
         (is (= :resource-exhausted (get-in k [:detail :reason])))
         (is (= 0 (:conductor-failures st)))
         (is (> (:conductor-retry-at st) (System/currentTimeMillis)))
         (is (empty? (d-awaiting s)) "no stop ask to the person")
         (is (seq (:inbox st)) "and nothing it was told is lost")))
     {:refusals #(swap! refused inc)})))

(deftest a-run-the-host-will-not-start-is-reported-not-left-running
  (run-core
   (fn [& _] "echo '{:outcome :completed}'")
   (fn [{:keys [s cmd!]}]
     (cmd! {:command :open-unit :unit "u" :project "p" :goal "g"})
     (up! s cmd! "u" "/nonexistent/nido-test")
     (cmd! {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "true"}})
     (is (await-until #(= :failed (get-in (store/state s "ws") [:jobs "t" :status])) 30000)
         "a launch that throws ends the job rather than leaving it running")
     (is (= :launch-failed (get-in (store/state s "ws") [:jobs "t" :detail :reason])))
     (is (re-find #"No such file or directory" (str (get-in (store/state s "ws") [:jobs "t" :detail :message])))
         "carrying the exception's message, which classification reads"))))

(deftest a-launch-the-host-refuses-a-fork-is-resource-exhausted
  (let [refused {:outcome :failed
                 :detail {:reason :launch-failed
                          :message "Cannot run program \"sh\": error=11, Resource temporarily unavailable"}}]
    (is (= {:outcome :failed
            :detail {:reason :resource-exhausted :at 7
                     :message "Cannot run program \"sh\": error=11, Resource temporarily unavailable"
                     :was (:detail refused)}}
           (turn/classify-exhaustion refused (get-in refused [:detail :message]) nil 7))
        "the exception's message carries the refusal")
    (let [other (assoc-in refused [:detail :message] "Cannot run program \"sh\": error=2, No such file or directory")]
      (is (= other (turn/classify-exhaustion other (get-in other [:detail :message]) nil 7))
          "a launch that threw for another reason stays :launch-failed"))))

(deftest a-failed-run-is-exhausted-when-the-host-refused-it
  (let [failed {:outcome :failed :detail {:reason :ended-without-outcome}}]
    (is (= {:outcome :failed :detail {:reason :resource-exhausted :at 7 :pid-refusals 2
                                      :was {:reason :ended-without-outcome}}}
           (turn/classify-exhaustion failed "" 2 7))
        "the cgroup refused forks while it ran")
    (is (= :resource-exhausted
           (get-in (turn/classify-exhaustion failed "error: Failed to start HTTP Client thread: EAGAIN" nil 7)
                   [:detail :reason]))
        "its err says so")
    (is (= {:reason :resource-exhausted :message "pthread_create failed: Resource temporarily unavailable"}
           (select-keys (:detail (turn/classify-exhaustion
                                  failed (str (apply str (repeat 5000 "x")) "\npthread_create failed: Resource temporarily unavailable\n")
                                  nil 7))
                        [:reason :message]))
        "its err says so after any amount of output, and only the refusal's lines are kept")
    (doseq [err ["fork failed: errno 11" "Cannot run program \"x\": error=11, Resource temporarily unavailable"
                 "EAGAIN" "thread limit" "pthread_create failed" "unable to create native thread"
                 "bash: fork: retry: No child processes" "Cannot fork" "error: 11"]]
      (is (= :resource-exhausted (get-in (turn/classify-exhaustion failed err nil 7) [:detail :reason]))
          (str "every name of the refusal: " err)))
    (is (= failed (turn/classify-exhaustion failed "boom" 0 7)) "neither")
    (is (= failed (turn/classify-exhaustion failed "boom" nil 7)) "nor where nothing counts")
    (is (= {:outcome :completed} (turn/classify-exhaustion {:outcome :completed} "EAGAIN" 4 7))
        "a run that completed stays completed")))

(defn- heard-kinds [s]
  (set (for [t (conductor-turns s), i (vals (:hears t))] (:kind i))))

(deftest a-conductor-that-watched-the-review-claim-is-woken-by-its-release
  (run-core
   (fn [sock ws t _state items]
     (str/join "\n" (concat (when (some #(= :job-ended (:kind %)) items)
                              [(tool-line sock ws t "watch" {:condition {:kind "review-claim-free"}
                                                            :why "the review run lets go"})])
                            ["echo '{:outcome :completed}'"])))
   (fn [{:keys [s cmd!]}]
     (is (:events (cmd! {:command :create-workstream :identity {:project :p :created-at "2026-12-05"}})))
     (is (:events (cmd! {:command :take-review-claim :loop "r" :kind :diff-review :target nil :lease-ms 600000})))
     (open-up! s cmd! "u" "g" {:executor :fake :instructions "echo '{:outcome :completed}'"})
     (is (await-until #(seq (:watches (store/state s "ws"))) 60000)
         "the conductor ended its job by setting a watch, through its tool")
     (is (= {:kind :review-claim-free} (:on (first (vals (:watches (store/state s "ws")))))))
     (is (:events (cmd! {:command :release-review-claim :loop "r"})))
     (is (await-until #(contains? (heard-kinds s) :watch-fired) 60000)
         "the release woke it — nobody pressed Wake")
     (is (not (contains? (heard-kinds s) :woken)))
     (is (empty? (:watches (store/state s "ws")))))))

(deftest a-watch-on-a-moment-fires-with-no-commit-to-announce-it
  (run-core
   (fn [_sock _ws _t _state _items] "echo '{:outcome :completed}'")
   (fn [{:keys [s cmd!]}]
     (is (:events (cmd! {:command :create-workstream :identity {:project :p :created-at "2026-12-05"}})))
     (open-up! s cmd! "u" "g" {:executor :fake :instructions "echo '{:outcome :completed}'"})
     (is (await-until #(and (empty? (:inbox (store/state s "ws")))
                            (seq (conductor-turns s))
                            (every? (comp #{:completed} :status) (conductor-turns s)))
                      30000))
     (is (:events (cmd! {:command :set-watch :on {:kind :time :at (+ (System/currentTimeMillis) 1500)}
                         :why "a moment passes" :by :person})))
     (is (await-until #(contains? (heard-kinds s) :watch-fired) 30000)
         "the buffer woke at the moment, fired it, and the conductor heard it"))))

(deftest a-conductor-that-retried-a-session-is-woken-when-it-comes-up
  (run-core
   (fn [sock ws t _state items]
     (str/join "\n" (concat (for [i items :when (= :session-failed (:kind i))]
                              (tool-line sock ws t "retry_session" {:unit (:unit i)}))
                            ["echo '{:outcome :completed}'"])))
   (fn [{:keys [s cmd!]}]
     (is (:events (cmd! {:command :create-workstream :identity {:project :p :created-at "2026-12-05"}})))
     (cmd! {:command :open-unit :unit "u" :project "p" :goal "g"})
     (let [a1 (await-until #(get-in (store/state s "ws") [:units "u" :session :attempt :id]) 10000)]
       (is (:events (cmd! {:command :record-provision-outcome :unit "u" :attempt a1 :outcome :failed :detail "boom"}))))
     (is (await-until #(seq (:watches (store/state s "ws"))) 60000)
         "the conductor retried it, and the retry set the core's readiness watch")
     (is (= :core (:by (first (vals (:watches (store/state s "ws")))))))
     (up! s cmd! "u" "/tmp")
     (is (await-until #(contains? (heard-kinds s) :watch-fired) 60000)
         "the session coming up woke the conductor that waited — nobody pressed Wake")
     (is (empty? (:watches (store/state s "ws")))))))
