(ns nido.platform.enclosure-linux-test
  "Which processes a bounded call's deadline and the end of a Session's chat reach, on a real Linux
   /proc: a zombie, a program that made itself undumpable, a child started with its environment
   cleared. A made-up directory in /proc's place shows none of the three, so these run where there is
   one, as a user other than root — in the runtime image — and a host without says it left them there."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]))

(defn- linux?
  "Whether this process can make the test here, saying so where it cannot."
  []
  (or (and (fs/exists? "/proc/self/environ") (not= "root" (System/getProperty "user.name")))
      (do (println "enclosure-linux-test: made on a Linux /proc by a user that is not root — the runtime image runs it")
          false)))

(def ^:private undumpable
  "Python that makes itself undumpable, so its environment cannot be read, then says so and sleeps."
  "import ctypes,sys,time; ctypes.CDLL(None).prctl(4,0,0,0,0); open(sys.argv[1],'w').write('x'); time.sleep(60)")

(def ^:private apart
  "Python that runs its argv in a session of its own, its output nowhere, its pid written to the first."
  "import os,sys; os.setsid(); open(sys.argv[1],'w').write(str(os.getpid())); n=os.open('/dev/null',2); os.dup2(n,1); os.dup2(n,2); os.execvp(sys.argv[2],sys.argv[2:])")

(defn- apart-sh [pid-file & argv]
  (str "python3 -c \"" apart "\" " pid-file " " (str/join " " (map #(str "'" (str/replace % "'" "'\\''") "'") argv)) " & "))

(defn- soon [f] (loop [n 0] (or (f) (when (< n 200) (Thread/sleep 50) (recur (inc n))))))
(defn- pid-of [f] (soon #(when (fs/exists? f) (parse-long (str/trim (slurp f))))))
(defn- state-of [pid] (try (second (re-find #"\) (\S)" (#'container/proc-file pid "stat"))) (catch Exception _ nil)))
(defn- lives? [pid] (not (contains? #{nil "Z" "X"} (state-of pid))))
(defn- ended? [pid] (boolean (soon #(not (lives? pid)))))
(defn- unreadable? [pid] (try (#'container/proc-file pid "environ") false (catch java.io.IOException _ true)))
(defn- kill! [pid] (some-> pid (java.lang.ProcessHandle/of) (.orElse nil) .destroyForcibly))

(defn- with-dir [f]
  (let [d (str (fs/create-temp-dir {:prefix "enc-linux"}))]
    (try (f #(str d "/" %)) (finally (fs/delete-tree d)))))

(defn- placed-in
  "The Enclosure process `pid`, else this one, is in by its place, or nil where nothing says one."
  ([] (placed-in (.pid (java.lang.ProcessHandle/current))))
  ([pid] (#'container/placed-by #{} pid)))

(defn- taken-in
  "The Enclosure of the process that took in orphan `pid`, or nil where that is the container's first,
   which is nobody's place, or one that is in none: a Job's own init, below the first, carries the Job's."
  [pid]
  (let [p (parse-long (second (#'container/stat-of pid)))]
    (when (< 1 p) (placed-in p))))

(defn- in-own
  "Call `f` as a process of the Enclosure this one is in, else of this container's own."
  [f]
  (with-redefs-fn {#'launch/placement (constantly {:env {"NIDO_ENCLOSURE" (or (placed-in) (container/self-id))}})} f))

(defn- called
  "What the bounded call of shell `script`, made in this container's own Enclosure, answers at a
   deadline of `ms`."
  [ms script]
  (in-own #(launch/call! ["sh" "-c" script] {:timeout-ms ms})))

(defn- chat-id [n] (str "nido-ctr-session-" (apply str (repeat 16 n)) "-" (subs (container/self-id) (count "nido-ctr-self-"))))

(deftest a-zombie-hides-none-of-what-a-deadline-ends
  (when (linux?)
    (with-dir
      (fn [at]
        (let [zombie "import os,sys,time\np=os.fork()\nif not p: os._exit(0)\nopen(sys.argv[1],'w').write(str(p)); time.sleep(60)"]
          (is (= {:timed-out true}
                 (called 3000 (str "python3 -c \"" zombie "\" " (at "z") " & " (apart-sh (at "own") "sleep" "60") "wait"))))
          (is (pid-of (at "z")) "there was one")
          (is (ended? (pid-of (at "own"))) "the call's own, in a group of its own, went"))))))

(deftest a-process-that-cannot-be-read-is-left-alone-and-the-rest-is-ended
  (when (linux?)
    (with-dir
      (fn [at]
        (let [said (java.io.StringWriter.)
              r    (binding [*err* said]
                     (called 4000 (str (apart-sh (at "dark") "python3" "-c" undumpable (at "is-dark")) (apart-sh (at "own") "sleep" "60") "wait")))
              dark (pid-of (at "dark"))]
          (try
            (is (= {:timed-out true} r))
            (is (and (fs/exists? (at "is-dark")) (unreadable? dark)) "its environment cannot be read")
            (is (ended? (pid-of (at "own"))) "the call's own went")
            (is (lives? dark) "the one that cannot be read is left")
            (is (str/includes? (str said) (str dark)) "and named")
            (finally (kill! dark))))))))

(deftest a-chat-beneath-a-call-keeps-what-it-started-with-its-environment-cleared
  (when (linux?)
    (with-dir
      (fn [at]
        (let [chat (str "env -i " (fs/which "sleep") " 60 & echo $! > " (at "bare") "; wait")
              r    (called 3000 (str "NIDO_ENCLOSURE=" (chat-id "c") " " (apart-sh (at "chat") "sh" "-c" chat)
                                     (apart-sh (at "own") "env" "-i" (str (fs/which "sleep")) "60") "wait"))
              [chat bare own] (map #(pid-of (at %)) ["chat" "bare" "own"])]
          (try
            (is (= {:timed-out true} r))
            (is (ended? own) "the call's own went, its environment cleared or not")
            (is (every? lives? [chat bare]) "the chat and its child live")
            (finally (run! kill! [chat bare]))))))))

(deftest a-chat-s-end-reaches-what-it-started-and-says-what-it-could-not-tell
  (when (linux?)
    (with-dir
      (fn [at]
        (let [id   (chat-id "c") other (chat-id "d")
              call (fn [argv opts] (in-own #(launch/call! argv opts)))
              ;; an orphan whose starter is gone: no ancestor places it
              orphan (str "(" (apart-sh (at "orphan") "python3" "-c" undumpable (at "o-dark")) ")")
              chat (str "env -i " (fs/which "sleep") " 60 & echo $! > " (at "bare") "; "
                        "python3 -c \"" undumpable "\" " (at "k-dark") " & echo $! > " (at "kept") "; wait")
              p    (.start (doto (ProcessBuilder. ["sh" "-c" (str "NIDO_ENCLOSURE=" id " " (apart-sh (at "chat") "sh" "-c" chat)
                                                                  "NIDO_ENCLOSURE=" other " " (apart-sh (at "other") "sleep" "60")
                                                                  orphan "; wait")])
                             (.inheritIO)
                             (-> .environment (.remove "NIDO_ENCLOSURE"))))
              [chat other-pid orphan bare kept] (map #(pid-of (at %)) ["chat" "other" "orphan" "bare" "kept"])]
          (try
            (is (soon #(and (fs/exists? (at "o-dark")) (fs/exists? (at "k-dark")))))
            (testing "its members"
              (let [m (set (:members (enclosure/members call id)))]
                (is (every? m [chat bare kept]))
                (is (not-any? m [other-pid orphan]))))
            (let [job (taken-in orphan)
                  r   (enclosure/end! call id)]
              (is (true? (:ended r)) (str (:why r)))
              ;; a Job is its container, so what is in the Job ends as its container does
              (if job
                (do (is (= (placed-in) job) "the Job's own init took in the one whose starter is gone: it is in the Job this runs in")
                    (is (not-any? #{orphan} (:undecided r)) "and is not said to be undecided"))
                (is (some #{orphan} (:undecided r)) "the one no ancestor places is said, and holds up no end"))
              (is (every? ended? [chat bare kept]))
              (is (every? lives? [other-pid orphan]) "another chat's, and what may be another's, are left"))
            (finally (run! kill! [chat other-pid orphan bare kept]) (.destroyForcibly p))))))))

(deftest what-is-started-past-its-starter-outlives-a-call-above-it
  (when (linux?)
    (let [self (container/self-id)
          past (:id (enclosure/past-itself {:id self :driver :container :class :operator :owner {:kind :operator :id "c"}}))]
      (with-dir
        (fn [at]
          (let [r    (called 2000 (str "NIDO_ENCLOSURE=" past " " (apart-sh (at "boot") "sleep" "60") (apart-sh (at "own") "sleep" "60") "wait"))
                boot (pid-of (at "boot"))]
            (try
              (is (= {:timed-out true} r))
              (is (ended? (pid-of (at "own"))))
              (is (lives? boot))
              (finally (kill! boot)))))))))
