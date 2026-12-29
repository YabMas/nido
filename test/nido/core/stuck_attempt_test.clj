(ns nido.core.stuck-attempt-test
  "An Attempt the runner ended whose process will not go reads stuck until it does, and its
   outcome is recorded only then [a-run-that-will-not-end-reads-stuck]."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.core.reconcile :as reconcile]
            [nido.core.turn :as turn]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]))

(defn- await-until [f] (loop [n 0] (cond (f) true (> n 500) false :else (do (Thread/sleep 10) (recur (inc n))))))

(deftest an-attempt-left-running-is-stuck-until-its-enclosure-ends
  (let [sent    (atom [])
        tries   (atom 0)
        done    (promise)
        runner  {:live (atom {}) :submit (fn [c] (swap! sent conj c)
                                           (when (= :record-outcome (get-in c [:command :command])) (deliver done true))
                                           (doto (promise) (deliver {:events []})))}
        exec    {:outcome (fn [_] {:outcome :completed :summary "ok"})}]
    (with-redefs-fn {#'launch/await-outcome! (fn [_] {:ended :on-request})
                     #'launch/kept-record    (fn [_ _] {:stdout "x"})
                     #'policy/of             (let [real policy/of] (fn [k] (if (= k [:reaper :retry-ms]) 10 (real k))))
                     #'turn/still-held (fn [_] (when-not (> (swap! tries inc) 3) "no answer"))}
      (fn []
      (#'turn/await! runner exec "p/w" {:id "j1"} 1 "/tmp/nowhere" "enc-1" ::started nil)
      (is (true? (deref done 5000 false)) "the outcome is recorded once the Enclosure is confirmed empty")
      (is (= [:record-stuck :record-outcome] (mapv #(get-in % [:command :command]) @sent))
          "reported stuck once, before the outcome, which waits for the process to go")
      (is (= 4 @tries))))))

(deftest a-client-job-taken-back-has-no-outcome-until-its-container-is-gone
  (doseq [[ended outcome] [[{:ended :clock :clock :heartbeat} :cancelled] [{:ended :on-request} :failed]]]
    (testing ended
      (let [sent (atom []) gone? (atom false) k ["p/w" "j1" 1]
            sees (fn [c] (some #{c} (mapv (juxt #(get-in % [:command :command]) #(get-in % [:command :outcome])) @sent)))
            runner {:live (atom {}) :queue (java.util.concurrent.LinkedBlockingQueue.)
                    :submit (fn [c] (swap! sent conj c) (doto (promise) (deliver {:events []})))}]
        (with-redefs-fn {#'launch/await-outcome! (fn [_] ended)
                         #'launch/kept-record    (fn [_ _] {})
                         #'launch/release!       (constantly nil)
                         #'launch/unanswered?    (constantly false)
                         #'launch/apart-attempt? (constantly true)
                         #'enclosure/members     (fn [_ _] {:members [7]})
                         #'enclosure/end!        (fn [_ id] (is (= "nido-ctr-x" id)) (if @gone? {:ended true} {:ended false :why "no answer"}))
                         #'policy/of             (let [real policy/of] (fn [k] (if (= k [:reaper :retry-ms]) 10 (real k))))}
          (fn []
            (is (true? (turn/adopt! runner "p/w" {:id "j1" :owner {:kind :workstream} :launch {:attempt 1 :enclosure "nido-ctr-x"}})))
            (is (await-until #(sees [:record-stuck nil])) "it reads as not yet stopped")
            (Thread/sleep 60)
            (is (= 1 (count @sent)) "once, and with no outcome while it may run")
            (is (contains? @(:live runner) k) "still held")
            (reset! gone? true)
            (is (await-until #(sees [:record-outcome outcome])))
            (is (await-until #(not (contains? @(:live runner) k))))))))))

(deftest an-attempt-that-exits-is-never-stuck
  (let [sent (atom []) done (promise)
        runner {:live (atom {}) :submit (fn [c] (swap! sent conj c) (deliver done true)
                                          (doto (promise) (deliver {:events []})))}]
    (with-redefs [launch/await-outcome! (fn [_] {:ended :exited :exit 0})
                  launch/kept-record    (fn [_ _] {:stdout "x"})]
      (#'turn/await! runner {:outcome (fn [_] {:outcome :completed :summary "ok"})} "p/w" {:id "j1"} 1 "/tmp/x" "enc-1" ::s nil)
      (deref done 5000 nil)
      (is (= [:record-outcome] (mapv #(get-in % [:command :command]) @sent))))))

(deftest what-is-left-to-do-after-an-attempt-is-done-once-a-commit-carries-it
  ;; [effects-recorded-before-attempted]
  (let [left {:mark "a"}
        run! (fn [events]
               (let [log (atom []) done (promise) answer (promise)
                     runner {:live (atom {})
                             :submit (fn [{:keys [command]}] (swap! log conj command) (deliver done true) answer)}
                     exec {:outcome (fn [_] {:outcome :failed :detail {:reason :error}})
                           :after   (fn [a] (is (= {:executor-state {:handle "h"} :stdout "x"} a)) left)
                           :after!  (fn [l] (swap! log conj [:done l]))}]
                 (with-redefs [launch/await-outcome! (fn [_] {:ended :exited :exit 1})
                               launch/kept-record    (fn [_ _] {:stdout "x"})
                               launch/release!       (fn [& _] (swap! log conj :released))]
                   (#'turn/await! runner exec "p/w" {:id "j1"} 1 "/tmp/x" "enc-1" ::s {:handle "h"})
                   (deref done 5000 nil)
                   (Thread/sleep 50)
                   (is (= 1 (count @log)) "nothing is done before the outcome is committed")
                   (deliver answer {:events events})
                   (is (await-until #(some #{:released} @log))))
                 @log))
        [outcome & after] (run! [{:event :job-ended :detail {:reason :error :after left}}])]
    (is (= {:reason :error :after left} (:detail outcome)) "the outcome says it")
    (is (= [[:done left] :released] after))
    (is (= [:released] (rest (run! [{:event :attempt-exited}])))
        "and it is not done where what was committed does not say it")))

(deftest an-attempt-that-asked-leaves-nothing-running
  ;; [ask-ends-the-turn] it exited having asked, and something it started lives on: the ask is
  ;; recorded only once its Enclosure is confirmed empty, so nothing of it acts while it waits
  (let [sent (atom []) tries (atom 0) done (promise)
        runner {:live (atom {}) :submit (fn [c] (swap! sent conj c)
                                          (when (= :record-outcome (get-in c [:command :command])) (deliver done true))
                                          (doto (promise) (deliver {:events []})))}]
    (with-redefs-fn {#'launch/await-outcome! (fn [_] {:ended :exited :exit 0})
                     #'launch/kept-record    (fn [_ _] {:stdout "x"})
                     #'policy/of             (let [real policy/of] (fn [k] (if (= k [:reaper :retry-ms]) 10 (real k))))
                     #'turn/still-held (fn [_] (when-not (> (swap! tries inc) 2) "no answer"))}
      (fn []
        (#'turn/await! runner {:outcome (fn [_] {:outcome :asked :call {:id "c1" :content {:question "Which?" :explored "e"}}})}
                       "p/w" {:id "j1"} 1 "/tmp/x" "enc-1" ::s nil)
        (is (true? (deref done 5000 false)))
        (is (= [[:record-stuck nil] [:record-outcome :asked]]
               (mapv (juxt #(get-in % [:command :command]) #(get-in % [:command :outcome])) @sent)))
        (is (= 3 @tries))))))

(deftest an-attempt-its-clock-ended-keeps-its-last-words
  ;; [an-error-says-what-failed-stderr-kept]
  (is (= {:reason :deadline :stderr "Bun has crashed"}
         (:detail (#'turn/recorded-outcome {:outcome (fn [_] nil)} "/tmp/x" {:stderr "Bun has crashed\n"}
                                           {:ended :clock :clock :start-to-close})))))

(deftest a-record-refused-under-an-unknown-is-asked-again-once-it-settles
  ;; A record refused while an unknown held the unit is cached under its key by the writer: the
  ;; record asked for after the unknown settled must go under a new key, or the Job would never
  ;; start [effects-recorded-before-attempted-conductor-settles].
  (let [keys-sent (atom [])
        runner    {:submit (fn [c] (swap! keys-sent conj (:key c))
                             (doto (promise) (deliver {:refused {:reason :unit-has-unknowns}})))}
        record!   (fn [settled] ((:attempt (#'turn/recorder runner "p/w" "j1" 1 settled nil))
                                 {:enclosure "enc" :bound {:session "s"}}))]
    (is (= {:recorded :refused :reason :unit-has-unknowns} (record! 0)))
    (record! 1)
    (record! 2)
    (is (= ["attempt/p/w/j1/1" "attempt/p/w/j1/1/u1" "attempt/p/w/j1/1/u2"] @keys-sent)
        "the first key unchanged; each settlement since asks under its own")))

;; ── a start that was never answered for ─────────────────────────────────────

(defn- with-executor
  "Run `f` on an executor whose Attempts start as `start` (fn [launch-id]) answers, their unanswered
   starts over once `over?` answers true: `f` is handed {:feed :sent :runner :started}, `feed` its
   states' jobs by stream, `sent` each command's [name job outcome], `started` the launch ids."
  [{:keys [start over? open? settle-ms check-ms] :or {open? (constantly false) settle-ms 1000 check-ms 20}} f]
  (let [sent    (atom [])
        started (atom [])
        root    (str (fs/create-temp-dir {:prefix "unanswered"}))
        submit  (fn [{:keys [command]}]
                  (swap! sent conj ((juxt :command :job :outcome) command))
                  (doto (promise) (deliver {:events [{}]})))]
    (with-redefs-fn {#'policy/of              (let [real policy/of] (fn [k] (if (= k [:reaper :retry-ms]) 10 (real k))))
                     #'launch/start-attempt!  (fn [{:keys [id]} _] (swap! started conj id) (start id))
                     #'launch/end-unanswered! (fn [id _ _] (if (over? id) {:over true} {:over false :enclosure "e" :why "no answer"}))
                     #'launch/start-open?     (fn [id _] (open? id))}
      (fn []
        (let [runner (turn/start {:root root :submit submit :default-executor :x :settle-ms settle-ms :check-ms check-ms
                                  :executors {:x {:launch (fn [_] {:argv ["x"] :env {}})
                                                  :settled? (constantly true)
                                                  :outcome (fn [_] {:outcome :completed})}}})]
          (try (f {:sent sent :started started :runner runner
                   :feed (fn [ws jobs] (turn/changed! runner [{:ws ws :state {:jobs jobs}}]))})
               (finally
                 (turn/stop! runner)
                 ;; what it still starts or awaits ends under these stand-ins, never under the next test's
                 (.join ^Thread (:thread runner) 5000)
                 (let [awaiting (keep :thread (vals @(:live runner)))]
                   (doseq [t awaiting] (.interrupt ^Thread t))
                   (is (await-until #(empty? @(:live runner))) "nothing of it outlives its test")
                   ;; let go of before its outcome is submitted and its record released
                   (doseq [t awaiting] (.join ^Thread t 5000)))
                 (fs/delete-tree root))))))))

(defn- running [id] {:id id :unit "u" :status :running :attempt 1 :spec {}})

(def ^:private lost {:started false :refused :host-refused :because "its container did not start: no answer" :may-run "e"})

(deftest an-unanswered-start-has-no-outcome-until-it-is-gone
  (let [gone? (atom false)]
    (with-executor
      {:start #(if (= "p/a/j1" %) lost {:started false :refused :host-refused :because "No such image: x"})
       :over? (fn [_] @gone?)}
      (fn [{:keys [feed sent started runner]}]
        (feed "p/a" {"j1" (running "j1")})
        (is (await-until #(some #{[:record-stuck "j1" nil]} @sent)) "said to be stuck")
        (feed "p/b" {"j2" (running "j2")})
        (is (await-until #(some #{[:record-outcome "j2" :failed]} @sent))
            "the thread that starts Attempts took the next unit's Job, whose plain refusal failed at once")
        (feed "p/a" {"j1" (running "j1")})
        (Thread/sleep 200)
        (is (= [[:record-stuck "j1" nil]] (filter #(= "j1" (second %)) @sent)) "once, and no outcome")
        (is (= ["p/a/j1" "p/b/j2"] @started) "nor is it started again")
        (is (contains? @(:live runner) ["p/a" "j1" 1]) "held")
        (reset! gone? true)
        (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))
        (is (await-until #(empty? @(:live runner))))))))

(defn- while-awaited
  "Run `f` with every started Attempt awaited as `await` answers, its Enclosure held until `gone?`
   holds true, and what it kept read as output an executor calls settled."
  [await gone? f]
  (with-redefs [launch/await-outcome! await
                launch/kept-record    (constantly {:stdout "x" :last-write-ms 1})
                launch/release!       (constantly nil)
                enclosure/members     (fn [_ _] {:members [7]})
                enclosure/end!        (fn [_ _] (if @gone? {:ended true} {:ended false :why "no answer"}))]
    (f)))

(defn- started [id] {:started true :job id :attempt 1 :enclosure "e" :started-at 1})

(deftest a-cancelled-job-still-being-ended-keeps-its-unit
  ;; its start was answered, so no run directory says it is open: the executor still holds it
  (let [gone? (atom false)]
    (while-awaited (fn [_] (try (Thread/sleep 60000) {:ended :exited :exit 0}
                                (catch InterruptedException _ {:ended :on-request})))
                   gone?
      #(with-executor {:start started :over? (constantly false) :check-ms 600000}
         (fn [{:keys [feed started sent runner]}]
           (feed "p/a" {"j1" (running "j1")})
           (is (await-until (fn [] (get-in @(:live runner) [["p/a" "j1" 1] :thread]))))
           (feed "p/a" {"j1" (assoc (running "j1") :status :cancelled :ended-by :takeover :launch {:attempt 1})
                        "j2" (running "j2") "j3" (assoc (running "j3") :unit "other")})
           (is (await-until (fn [] (some #{"p/a/j3"} @started))) "another unit's starts")
           (is (await-until (fn [] (some #{[:record-stuck "j1" nil]} @sent))))
           (Thread/sleep 100)
           (is (not-any? #{"p/a/j2"} @started) "nothing starts beside what is still being ended")
           (reset! gone? true)
           (is (await-until (fn [] (some #{"p/a/j2"} @started)))
               "started as soon as it is confirmed gone: no commit, nor the check interval, is waited for"))))))

(deftest an-attempt-whose-await-throws-is-ended-and-lets-its-unit-go
  (let [gone? (atom false)
        out   (promise)]
    (while-awaited (fn [_] (throw (ex-info "the disk is full" {}))) (atom false)
      #(with-redefs-fn {#'turn/submit-outcome! (fn [_ _ job _ o] (when (= "j1" job) (deliver out o)) nil)}
         (fn []
           (with-executor {:start started :over? (fn [_] @gone?) :settle-ms 1}
             (fn [{:keys [feed sent runner started]}]
               (feed "p/a" {"j1" (running "j1")})
               (is (await-until (fn [] (some #{[:record-stuck "j1" nil]} @sent))))
               (Thread/sleep 200)
               (is (= {:unanswered true} (get @(:live runner) ["p/a" "j1" 1]))
                   "held, and no longer an awaited Attempt whose settled output would have it ended")
               (is (not (realized? out)))
               (feed "p/a" {"j1" (assoc (running "j1") :status :cancelled :ended-by :takeover :launch {:attempt 1})
                            "j2" (running "j2")})
               (Thread/sleep 100)
               (is (= ["p/a/j1"] @started))
               (reset! gone? true)
               (is (= [:failed :await-failed true]
                      ((juxt :outcome (comp :reason :detail) :actions-unknown?) (deref out 5000 nil))))
               (is (await-until (fn [] (some #{"p/a/j2"} @started))) "with no restart of the core"))))))))

(deftest a-start-that-throws-once-made-is-held
  (let [gone? (atom false)]
    (with-executor
      {:start (fn [_] (throw (ex-info "thrown past its start" {}))) :over? (fn [_] @gone?) :open? (fn [_] (not @gone?))}
      (fn [{:keys [feed sent]}]
        (feed "p/a" {"j1" (running "j1")})
        (is (await-until #(seq @sent)))
        (Thread/sleep 100)
        (is (= [[:record-stuck "j1" nil]] @sent) "no outcome while something of it may run")
        (reset! gone? true)
        (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))))))

(deftest what-holds-a-unit-is-said-once-per-reason
  (let [said (java.io.StringWriter.)]
    (binding [*err* said]
      (reduce (fn [told why] (#'turn/tell-held! told ["p/a" "j1" 1] "nido-ctr-0123456789abcdef" why))
              nil ["no answer" "no answer" "cannot remove" "cannot remove"]))
    (let [lines (str/split-lines (str said))]
      (is (= 2 (count lines)))
      (is (every? #(str/includes? % "docker rm -f nido-ctr-0123456789abcdef") lines))
      (is (str/includes? (second lines) "cannot remove")))))

(deftest a-cancelled-job-whose-start-was-not-answered-keeps-its-unit
  ;; a cancelled Job bars no other's admission: the executor holds the next one's start itself
  (let [gone? (atom false)]
    (with-executor
      {:start (fn [_] lost) :over? (fn [_] @gone?) :open? (fn [id] (and (= "p/a/j1" id) (not @gone?)))}
      (fn [{:keys [feed sent started]}]
        (feed "p/a" {"j1" (running "j1")})
        (is (await-until #(seq @sent)))
        (let [cancelled (assoc (running "j1") :status :cancelled :ended-by :takeover :launch {:attempt 1})]
          (is (d/attempt-awaited? cancelled))
          (feed "p/a" {"j1" cancelled "j2" (running "j2") "j3" (assoc (running "j3") :unit "other")})
          (is (await-until #(some #{"p/a/j3"} @started)) "another unit's starts")
          (Thread/sleep 200)
          (is (not-any? #{"p/a/j2"} @started) "nothing starts beside what may still run")
          (is (not-any? #{[:record-outcome "j1" :failed]} @sent) "its end asked for neither loses nor releases it")
          (reset! gone? true)
          (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))
          (is (await-until #(some #{"p/a/j2"} @started)) "started once it is gone, no commit needed"))))))

(deftest a-cancelled-job-nobody-could-read-yet-keeps-its-unit
  ;; a core started again whose runtime does not answer holds nothing in `live` yet
  (let [cancelled (assoc (running "j1") :status :cancelled :ended-by :takeover :launch {:attempt 1})
        beside?   (fn [open? live] (with-redefs [launch/start-open? (constantly open?)]
                                     (boolean (#'turn/held-beside? live "p/a" {:jobs {"j1" cancelled}} (running "j2")))))]
    (is (true? (beside? true {})) "its start was never answered for")
    (is (false? (beside? false {})))
    (is (true? (beside? false {["p/a" "j1" 1] {:adopted true}})))
    (is (false? (beside? false {["p/a" "j1" 1] {:unadmitted 1}})) "an admission given back started nothing")))

(deftest a-turn-cancelled-while-nobody-could-read-it-is-ended-once-taken-back
  (let [answer    (atom nil)
        taken     (assoc (running "j1") :launch {:attempt 1 :enclosure "e" :at 1})
        cancelled (assoc taken :status :cancelled :ended-by :takeover)]
    (while-awaited (fn [_] (try (Thread/sleep 60000) {:ended :exited :exit 0}
                                (catch InterruptedException _ {:ended :on-request})))
                   (atom true)
      (fn []
        (with-redefs [launch/unanswered?    (fn [_ _] @answer)
                      launch/apart-attempt? (constantly true)]
          (with-executor {:start started :over? (constantly true) :check-ms 600000}
            (fn [{:keys [feed sent runner]}]
              (is (true? (turn/adopt! runner "p/a" taken)) "the runtime did not answer: nothing is decided")
              (feed "p/a" {"j1" cancelled})
              (Thread/sleep 100)
              (is (= [{} []] [@(:live runner) @sent]) "nothing to end yet")
              (reset! answer false)
              (is (true? (turn/adopt! runner "p/a" cancelled)) "read to run")
              (is (await-until #(some (fn [[c j]] (= [:record-outcome "j1"] [c j])) @sent))
                  "ended at once: no commit, nor the check interval, is waited for")
              (is (await-until #(empty? @(:live runner)))))))))))

(deftest an-attempt-is-taken-back-with-its-record-s-executor-state
  (let [seen  (promise)
        taken (assoc (running "j1") :launch {:attempt 1 :enclosure "e" :at 1 :executor-state {:handle "h"}})]
    (with-redefs-fn {#'turn/await!           (fn [runner & args] (swap! (:live runner) empty) (deliver seen (last args)))
                     #'launch/unanswered?    (constantly false)
                     #'launch/apart-attempt? (constantly true)}
      (fn []
        (with-executor {:start started :over? (constantly true)}
          (fn [{:keys [runner]}]
            (is (true? (turn/adopt! runner "p/a" taken)))
            (is (= {:handle "h"} (deref seen 5000 nil)))))))))

(deftest the-executor-names-no-provider
  ;; [turn-knows-no-provider]
  (is (nil? (re-find #"(?i)claude|codex" (slurp (io/resource "nido/core/turn.clj"))))))

(deftest an-attempt-taken-back-with-no-thread-to-await-it-is-ended
  (let [gone? (atom false)
        taken (assoc (running "j1") :launch {:attempt 1 :enclosure "e" :at 1})]
    (with-redefs-fn {#'turn/await!           (fn [& _] (throw (ex-info "unable to create native thread" {})))
                     #'launch/unanswered?    (constantly false)
                     #'launch/apart-attempt? (constantly true)}
      (fn []
        (with-executor {:start started :over? (fn [_] @gone?)}
          (fn [{:keys [sent runner]}]
            (is (true? (turn/adopt! runner "p/a" taken)))
            (is (await-until #(seq @sent)))
            (is (= {["p/a" "j1" 1] {:unanswered true}} @(:live runner)) "held")
            (reset! gone? true)
            (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))
            (is (await-until #(empty? @(:live runner))) "and let go, with no restart of the core")))))))

(deftest an-explorer-whose-dashboard-is-gone-is-ended-and-no-other-job-taken-back-is
  ;; Its watch is a thread of the dashboard that started it: taken back by the core as any Attempt
  ;; that outlived its opener is, it stood unused, holding its memory, until its budget ran out.
  (let [pass (fn [type]
               (let [st     (assoc-in d/empty-state [:jobs "j1"]
                                      (assoc (running "j1") :type type :owner {:kind :operator :id "c"}
                                             :launch {:attempt 1 :enclosure "e1" :at 1 :bound {:launcher {:host "dashboard" :pid 7}}}))
                     ended  (atom []) reaped (atom [])]
                 (with-redefs [launch/unanswered?    (constantly false)
                               launch/apart-attempt? (constantly true)
                               launch/await-outcome! (fn [_] (Thread/sleep 60000))]
                   (with-executor {:start started :over? (constantly true)}
                     (fn [{:keys [runner]}]
                       (reconcile/reap! {:states (constantly {"operator:c" st})
                                         :submit (fn [c] (swap! reaped conj (:command c)) nil)
                                         :alive? (constantly false) :live (constantly {:live #{"e1"}})
                                         :end!   (fn [id] (swap! ended conj [id (count @reaped)]) {:ended true})
                                         :sample (constantly {:usage {}})
                                         :exited (constantly {:exited #{}}) :kept (constantly {})
                                         :adopt  (fn [ws t] (turn/adopt! runner ws t)) :retry-ms 1})
                       [@ended (mapv (juxt :job :outcome (comp :reason :detail)) @reaped) (boolean (seq @(:live runner)))])))))]
    (is (= [[["e1" 0]] [["j1" :failed :launcher-gone]] false] (pass :explorer))
        "its container is ended, and only then its Job")
    (is (= [[] [] true] (pass :fukan-check)) "a check's end is still awaited here")))

(deftest what-an-unanswered-start-did-is-unknown-and-a-landing-steps-asks-nobody
  (let [ended (fn [job over? start]
                (let [out (promise)]
                  (with-redefs-fn {#'turn/submit-outcome! (fn [_ _ _ _ o] (deliver out o) nil)}
                    #(with-executor {:start start :over? (constantly over?)}
                       (fn [{:keys [feed]}]
                         (feed "p/a" {"j1" job})
                         (deref out 5000 ::none))))))
        lost! (constantly lost)
        step  (assoc (running "j1") :spec {:job-type :landing-prepare})]
    (is (= [:failed :launch-failed true] ((juxt :outcome (comp :reason :detail) :actions-unknown?) (ended (running "j1") true lost!))))
    (is (= [:failed nil] ((juxt :outcome :actions-unknown?) (ended step true lost!))) "the queue tries it again")
    (testing "a start plainly refused, or never made, did nothing: it fails at once and leaves no unknown"
      (doseq [start [(constantly (dissoc lost :may-run)) (fn [_] (throw (ex-info "before its start" {})))]]
        (is (= [:failed nil] ((juxt :outcome :actions-unknown?) (ended (running "j1") false start))))))
    (testing "a start the host had no thread or process for is the host's refusal, though it was thrown"
      (is (= [:failed :resource-exhausted nil]
             ((juxt :outcome (comp :reason :detail) :actions-unknown?)
              (ended (running "j1") false (fn [_] (throw (ex-info "unable to create native thread" {}))))))))
    (testing "what the domain makes of it: the unit waits for its unknown, a rebase of the core's is one failed try"
      (let [end   (fn [job] (first (d/step (assoc d/empty-state :jobs {"j1" job}
                                                  :units {"u" {:id "u" :project "p" :status :open :unknowns #{}}})
                                           {:command :record-outcome :job "j1" :attempt 1 :outcome :failed :now 5
                                            :detail {:reason :launch-failed} :actions-unknown? true})))
            unknowns #(get-in % [:units "u" :unknowns])]
        (is (= #{(d/attempt-unknown-key "j1" 1)} (unknowns (end (running "j1")))))
        (is (empty? (unknowns (end (assoc (running "j1") :spec {:executor :command :job-type d/core-rebase :rebase-onto "c1"})))))))))

(deftest an-attempt-whose-await-cannot-begin-is-ended-before-it-is-over
  (let [gone? (atom false)]
    (with-redefs-fn {#'turn/await! (fn [& _] (throw (ex-info "unable to create native thread" {})))}
      (fn []
        (with-executor
          {:start (fn [_] {:started true :job "p/a/j1" :attempt 1 :enclosure "e" :started-at 1}) :over? (fn [_] @gone?)}
          (fn [{:keys [feed sent]}]
            (feed "p/a" {"j1" (running "j1")})
            (is (await-until #(seq @sent)))
            (Thread/sleep 100)
            (is (= [[:record-stuck "j1" nil]] @sent))
            (reset! gone? true)
            (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))))))))

(deftest a-core-started-again-holds-an-unanswered-start
  ;; the container is listed nowhere — not yet made, or made and not started — which is no word
  ;; that the start is over: the reaper commits nothing, and the executor holds it
  (let [gone? (atom false)
        open? (let [real launch/start-open?] #(real % 1))
        t     (assoc (running "j1") :launch {:attempt 1 :enclosure "e1" :at 1 :bound {:launcher {:host "h" :pid 1}}})
        reaped (atom [])]
    (with-executor
      {:start (fn [_] (throw (ex-info "started again" {}))) :over? (fn [_] @gone?) :open? open?}
      (fn [{:keys [sent runner]}]
        (let [members (atom {:unavailable true :why "the daemon is away"})
              dir     #'launch/attempt-dir
              home    (str (fs/create-temp-dir {:prefix "unanswered-home"}))]
         ;; `unanswered?` itself reads the record and the note a start leaves, and asks the runtime
         (with-redefs [nido.platform.core/nido-root (constantly home)
                       enclosure/members (fn [_ _] @members)]
          (fs/create-dirs (dir "p/a/j1" 1))
          (doseq [f ["spec.edn" "unanswered"]]
            (spit (fs/file (dir "p/a/j1" 1) f) (pr-str {:host "h" :enclosure {:id "e1" :driver :container :class :job}})))
          (let [pass! #(reconcile/reap! {:states (constantly {"p/a" (assoc d/empty-state :jobs {"j1" t})})
                                         :submit (fn [c] (swap! reaped conj c) nil)
                                         :alive? (constantly false) :live (constantly {:live #{}})
                                         :exited (constantly {:exited #{}}) :kept (constantly {})
                                         :adopt (fn [ws t] (turn/adopt! runner ws t)) :retry-ms 1})]
            (pass!) (pass!)
            (Thread/sleep 100)
            (is (= [[] []] [@reaped @sent]) "the runtime did not answer: neither ended nor failed")
            (is (empty? @(:live runner)))
            (reset! members {:members []})
            (pass!) (pass!)
            (is (await-until #(seq @sent)))
            (Thread/sleep 100)
            (is (empty? @reaped) "the reaper does not fail it")
            (is (= [[:record-stuck "j1" nil]] @sent) "taken back once, however many passes find it")
            (reset! gone? true)
            (is (await-until #(some #{[:record-outcome "j1" :failed]} @sent)))))
         (fs/delete-tree home))))
    (testing "its actions are unknown, as any Attempt's whose Launcher went"
      (is (:actions-unknown? (turn/launcher-gone-outcome t)))
      (is (not (:actions-unknown? (turn/launcher-gone-outcome (assoc t :spec {:job-type :landing}))))))))
