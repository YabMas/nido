(ns nido.core.killed-job-test
  "A Job whose process is killed mid-Attempt still ends in one terminal state with exactly one
   AccountingRow [killed-job-accounted]: the Attempt executor (nido.core.turn) starts a real process
   through platform-launch, the test kills it with SIGKILL, and the outcome the executor reports is
   folded by the domain as the core's writer would fold it."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.core.domain :as d]
            [nido.core.turn :as turn]
            [nido.platform.core :as core]))

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "killed-job"}))]
      (with-redefs [core/nido-root (constantly root)]
        (try (t) (finally (fs/delete-tree root)))))))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(defn- admitted-unit
  "UnitOfWork `id`'s state, its session up in `cwd` and its first Job opened and admitted, now."
  [id cwd]
  (let [now (System/currentTimeMillis)
        s (reduce step! d/empty-state
                  [{:command :start-unit-of-work :now now
                    :unit-of-work {:id id :project "p" :goal "g"}
                    :spec {:executor :sleeper :instructions "i"}}
                   {:command :record-provision-attempt :unit id :attempt (str "a-" id) :want :up}
                   {:command :record-provision-outcome :unit id :attempt (str "a-" id) :outcome :done :cwd cwd}])
        s (step! s (merge {:command :start-job :now now} (first (d/first-jobs-owed s))))]
    (step! s {:command :admit-job :job (key (first (:jobs s))) :now now})))

(defn- writer
  "A stand-in for the core's writer over one stream held in `state`: each submitted command is
   decided and folded at the time it arrives, and every event it commits is kept in `events`."
  [state events]
  (fn [{:keys [command]}]
    (let [p (promise)]
      (locking state
        (let [[s2 evs r] (d/step @state (assoc command :now (System/currentTimeMillis)))]
          (if r
            (deliver p {:refused r})
            (do (reset! state s2)
                (swap! events into (map #(assoc % :command (:command command)) evs))
                (deliver p {:events evs :position (count @events)})))))
      p)))

(defn- await-until [pred ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred) (when (< (System/currentTimeMillis) until) (Thread/sleep 50) (recur))))))

(deftest a-killed-job-reaches-one-terminal-state-with-one-accounting-row
  (let [root    (str (core/nido-root))
        pidfile (str root "/attempt-pid")
        state   (atom (admitted-unit "u" root))
        events  (atom [])
        job     (key (first (:jobs @state)))
        sleeper {:launch  (fn [_] {:argv ["sh" "-c" (str "echo $$ > " pidfile "; exec sleep 30")]})
                 :outcome (fn [_] nil)}
        runner  (turn/start {:root root :executors {:sleeper sleeper} :default-executor :sleeper
                             :submit (writer state events) :check-ms 60000})]
    (try
      (turn/changed! runner [{:ws "u" :state @state}])
      (let [pid (await-until #(when (fs/exists? pidfile)
                                (let [s (str/trim (slurp pidfile))] (when (seq s) (parse-long s))))
                             15000)
            ph  (some-> pid (java.lang.ProcessHandle/of) (.orElse nil))]
        (is (some? ph) "the Attempt's process is running")
        (is (= :running (get-in @state [:jobs job :machine :state])))
        (is (empty? (filter #(= :job-accounted (:event %)) @events)) "a running Job has no row yet")
        (.destroyForcibly ph)
        (is (await-until #(some #{:record-outcome} (map :command @events)) 15000)
            "the executor reports the killed Attempt's outcome")
        (testing "the Job is terminal, and accounted exactly once"
          (let [t    (get-in @state [:jobs job])
                rows (filter #(= :job-accounted (:event %)) @events)]
            (is (contains? #{:failed :aborted :cancelled} (get-in t [:machine :state])))
            (is (= 1 (count rows)))
            (is (= job (:job (first rows))))
            (is (= 1 (get-in (first rows) [:row :attempts])))
            (testing "and a second report of the same Attempt adds no row"
              (let [[_ evs r] (d/step @state {:command :record-outcome :job job :attempt 1
                                              :outcome :failed :now (System/currentTimeMillis)})]
                (is (or r (empty? (filter #(= :job-accounted (:event %)) evs)))))))))
      (finally (turn/stop! runner)))))
