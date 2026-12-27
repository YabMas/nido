(ns nido.core.start-test
  "A core started whole, in a process and a home of its own: it serves before its derivation starts
   and whatever becomes of it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.derivation :as derivation]
            [nido.core.domain :as d]
            [nido.core.release :as release])
  (:import (java.nio.file Files Path)
           (java.nio.file.attribute FileAttribute)))

(defn- eventually [f ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) until) (Thread/sleep 50) (recur))))))

(defn- start-jvm!
  "A JVM over nido home `home` of `machine`, running `main` and its arguments, its output in file `out`."
  [machine home out & main]
  (let [pb (doto (ProcessBuilder. ^java.util.List
                                  (into [(str (System/getProperty "java.home") "/bin/java") "--enable-native-access=ALL-UNNAMED"
                                         ;; what encloses its children outside nido's runtime: the suite's driver, as this JVM's
                                         "-Dnido.host.enclosure.driver=nido.test.enclosure-driver/host"
                                         "-cp" (System/getProperty "java.class.path") "clojure.main" "-m"]
                                        main))
             (.redirectErrorStream true)
             (.redirectOutput (io/file out)))]
    (doto (.environment pb) (.put "NIDO_MACHINE" machine) (.put "NIDO_HOME" home) (.remove "NIDO_CORE_LOCAL"))
    (.start pb)))

(defn- end! [^Process p]
  (let [started (vec (.toList (.descendants p)))]
    (.destroyForcibly p) (.waitFor p)
    (run! #(.destroyForcibly ^java.lang.ProcessHandle %) started)))

(defn- with-started-core
  "Call `(f {:machine :home :paths :ask :out :core})` once a core whose derivation goes `how` (`start-drill`) has
   written release.edn, in a machine directory that lists its one clutch; the core is killed after."
  [how f]
  ;; under /tmp: a socket's path is capped near 104 bytes
  (let [machine (str (Files/createTempDirectory (Path/of "/tmp" (make-array String 0)) "nido-start-" (make-array FileAttribute 0)))
        home (str machine "/homes/t")
        ps (release/paths home)
        out (io/file machine "out")
        _ (io/make-parents (io/file home "x"))
        _ (spit (io/file machine "clutches.edn") (pr-str {:mothership "t" :clutches [{:name "t" :band [28800 28899]}]}))
        ^Process p (start-jvm! machine home out "nido.core.start-drill" home how)]
    (try
      (is (eventually #(or (.isFile (io/file (:release-file ps))) (not (.isAlive p))) 120000))
      (is (.isAlive p) (slurp out))
      (f {:machine machine :home home :paths ps :out #(slurp out) :core p
          :ask (fn [socket req] (let [c (api/connect (socket ps))]
                                  (try (api/request c req) (finally (api/disconnect c)))))})
      (finally
        (end! p)
        (doseq [f (reverse (file-seq (io/file machine)))] (io/delete-file f true))))))

(defn- served!
  "The core answers a command that starts nothing, and a read of what it committed: its position."
  [ask rev]
  (let [o (ask :socket {:op :command :key rev :ws d/release-stream
                        :command {:command :record-running-release :release rev}})]
    (is (int? (:position o)) (pr-str o))
    (is (= rev (get-in (ask :read-socket {:op :state :ws d/release-stream :at-least (:position o)})
                       [:state :running-release])))
    (:position o)))

(defn- stood-at-start [home]
  (let [f (io/file home "at-start.edn")]
    (is (eventually #(.isFile f) 20000) "the derivation was started")
    (Thread/sleep 100)
    (edn/read-string (slurp f))))

(deftest a-core-serves-before-its-derivation-starts
  (with-started-core "held"
    (fn [{:keys [home ask out]}]
      (let [{:keys [release command read]} (stood-at-start home)]
        (is (true? release) "it had recorded the release it serves")
        (is (int? (:position command)) "its command socket answered")
        (is (contains? read :workstreams) "its read socket answered"))
      (testing "and while the derivation gets nowhere it answers commands and reads"
        (served! ask "r1")
        (let [pos (served! ask "r2")]
          (is (nil? (:position (derivation/status home))) "nothing derived yet")
          (spit (io/file home "go") "")
          (is (eventually #(let [s (derivation/status home)] (and (= :running (:state s)) (<= pos (:position s)))) 60000)
              (out)))))))

(deftest a-core-serves-though-its-derivation-fails-to-start
  (with-started-core "fails"
    (fn [{:keys [home ask out]}]
      (is (true? (:release (stood-at-start home))))
      (served! ask "r1")
      (is (eventually #(str/includes? (out) "the readings' engine did not start: no engine") 10000) "it says why")
      (served! ask "r2")
      (is (nil? (derivation/status home))))))

(deftest a-second-core-waits-until-the-first-ends
  ;; two processes: a file lock is the process's, and one JVM asked twice throws
  (with-started-core "held"
    (fn [{:keys [machine home paths ask core]}]
      (let [out    (io/file machine "second")
            second (start-jvm! machine home out "nido.core.start-drill" home "held" "second")
            serves (fn [rev ms] (release/serving? (assoc paths :rev rev) ms))
            waits  #(count (re-seq #"this core waits until that one ends" (slurp out)))]
        (try
          (is (eventually #(= 1 (waits)) 60000) (slurp out))
          (Thread/sleep 2500)
          (is (= 1 (waits)) "said once")
          (is (.isAlive second))
          (is (not (serves "second" 1000)) "one that waits is not read as serving")
          (is (serves "drill" 5000))
          (served! ask "r1")
          (doseq [cmd [["setup"] ["gate" (System/getProperty "user.dir")]]]
            (let [o (io/file machine (first cmd)) p (apply start-jvm! machine home o "nido.core.release" cmd)]
              (is (= 1 (.waitFor ^Process p)) (slurp o))
              (is (re-find #"refused: another process, a core of this clutch, has the store" (slurp o)))))
          (end! core)
          (is (eventually #(serves "second" 0) 60000) (slurp out))
          (served! ask "r2")
          (finally (end! second)))))))
