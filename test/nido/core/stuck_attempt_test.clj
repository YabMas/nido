(ns nido.core.stuck-attempt-test
  "An Attempt the runner ended whose process will not go reads stuck until it does, and its
   outcome is recorded only then [a-run-that-will-not-end-reads-stuck]."
  (:require [clojure.test :refer [deftest is]]
            [nido.core.policy :as policy]
            [nido.core.turn :as turn]
            [nido.platform.launch :as launch]))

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
                     #'turn/enclosure-ended? (fn [_] (> (swap! tries inc) 3))}
      (fn []
      (#'turn/await! runner exec "p/w" "j1" 1 "/tmp/nowhere" "enc-1" ::started)
      (is (true? (deref done 5000 false)) "the outcome is recorded once the Enclosure is confirmed empty")
      (is (= [:record-stuck :record-outcome] (mapv #(get-in % [:command :command]) @sent))
          "reported stuck once, before the outcome, which waits for the process to go")
      (is (= 4 @tries))))))

(deftest an-attempt-that-exits-is-never-stuck
  (let [sent (atom []) done (promise)
        runner {:live (atom {}) :submit (fn [c] (swap! sent conj c) (deliver done true)
                                          (doto (promise) (deliver {:events []})))}]
    (with-redefs [launch/await-outcome! (fn [_] {:ended :exited :exit 0})
                  launch/kept-record    (fn [_ _] {:stdout "x"})]
      (#'turn/await! runner {:outcome (fn [_] {:outcome :completed :summary "ok"})} "p/w" "j1" 1 "/tmp/x" "enc-1" ::s)
      (deref done 5000 nil)
      (is (= [:record-outcome] (mapv #(get-in % [:command :command]) @sent))))))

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
                     #'turn/enclosure-ended? (fn [_] (> (swap! tries inc) 2))}
      (fn []
        (#'turn/await! runner {:outcome (fn [_] {:outcome :asked :call {:id "c1" :content {:question "Which?" :explored "e"}}})}
                       "p/w" "j1" 1 "/tmp/x" "enc-1" ::s)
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
