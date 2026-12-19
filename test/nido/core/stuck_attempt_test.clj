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
