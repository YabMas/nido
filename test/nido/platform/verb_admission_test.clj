(ns nido.platform.verb-admission-test
  "Every nido verb enters admission as its process starts unless bb.edn declares it light
   [admission-at-process-entry]: read off bb.edn itself."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(def ^:private bb-edn
  (delay (edn/read-string {:readers {}} (slurp "bb.edn"))))

(defn- tasks []
  (into {} (filter (fn [[k v]] (and (symbol? k) (map? v)))) (:tasks @bb-edn)))

(deftest every-verb-enters-admission-unless-declared-light
  (let [enter (pr-str (get-in @bb-edn [:tasks :enter]))]
    (is (str/includes? enter "nido.platform.admission/enter-verb!")
        "bb.edn's :enter hands every task to admission")
    (is (str/includes? enter ":light") "and passes over only a task declared light")
    (is (str/includes? enter ":self") "or one that enters admission itself"))
  (testing "every verb is classified: light, or the kind it waits as"
    (doseq [[n t] (tasks)]
      (is (keyword? (:admission t))
          (str "bb.edn task " n " declares no :admission. Add one key to its task map in bb.edn: "
               "`:admission :light` for a verb that only reads, orchestrates or talks to a "
               "service (it starts no heavy work in its own process); "
               "`:admission :session-start` for one that brings a session's services or JVM up "
               "in its own process; `:admission :nido-verb` for any other verb that does heavy "
               "work itself. A light verb waits for nothing; any other waits at the host's "
               "admission gate as its process starts [admission-at-process-entry].")))))

(deftest a-session-is-started-in-a-verb-container-that-is-admitted-as-a-session-start
  (testing "the verbs that ask for a session start only hand it to a verb container: light"
    (doseq [n '[nido:session:up nido:session:reset nido:session:revive nido:recovery:restore]]
      (is (= :light (:admission (get (tasks) n))) (str n))))
  (testing "the verb container's own task enters admission itself, as a session start"
    (is (= :self (:admission (get (tasks) 'nido:session:exec))))
    (is (str/includes? (slurp "src/tasks/nido_session.clj") ":session-start"))))

(deftest the-long-running-services-and-the-wrapper-are-light
  (doseq [n '[nido:ui nido:tui nido:intake:run nido:core:start nido:admission:run nido:desk]]
    (is (= :light (:admission (get (tasks) n))) (str n))))

(deftest the-core-s-session-verb-enters-admission-itself-only-to-bring-a-session-up
  (is (= :self (:admission (get (tasks) 'nido:session:provision))))
  (let [src (slurp "src/tasks/nido_session_provision.clj")]
    (is (str/includes? src "(admission/enter! :session-start"))))
