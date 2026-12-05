(ns nido.core.upgrade-lock-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]))

(defn- home-with-lock! [content]
  (let [ps (release/paths (str (fs/create-temp-dir {:prefix "lock"})))]
    (fs/create-dirs (:core ps))
    (when content (spit (str (fs/path (:core ps) "upgrade.lock")) content))
    ps))

(def ^:private dead-pid 999999)

(deftest a-lock-whose-holder-is-gone-is-taken-and-released
  (doseq [content [(pr-str {:pid dead-pid}) "" "garbage{"]]
    (let [ps (home-with-lock! content)]
      (is (= :ran (release/with-upgrade-lock ps (constantly :ran))) (pr-str content))
      (is (not (fs/exists? (fs/path (:core ps) "upgrade.lock"))) "released once the body returns"))))

(deftest a-live-holder-refuses-another
  (let [proc (p/process ["sleep" "30"])
        ps   (home-with-lock! (pr-str {:pid (.pid ^Process (:proc proc))}))]
    (try
      (let [r (release/with-upgrade-lock ps (constantly :ran))]
        (is (:refused r))
        (is (= (.pid ^Process (:proc proc)) (:held-by r))))
      (finally (p/destroy proc)))))

(deftest reclaimers-of-one-dead-holder-never-hold-it-at-once
  (testing "processes reclaiming the same stale lock run their bodies one at a time"
    (let [ps    (home-with-lock! (pr-str {:pid dead-pid}))
          trace (str (fs/path (:home ps) "trace"))
          form  (pr-str `(do (require '[nido.core.release :as ~'r])
                             (~'r/with-upgrade-lock (~'r/paths ~(:home ps))
                              (fn [] (spit ~trace "in\n" :append true)
                                (Thread/sleep 300)
                                (spit ~trace "out\n" :append true)))))
          procs (doall (for [_ (range 6)]
                         (p/process {:dir (str (fs/cwd)) :out :string :err :string}
                                    "bb" "-cp" "src" "-e" form)))]
      (run! deref procs)
      (let [lines (str/split-lines (slurp trace))]
        (is (seq lines))
        (is (every? #(= ["in" "out"] %) (partition 2 lines))
            (str "bodies overlapped: " lines))))))

(deftest a-lock-that-cannot-be-taken-is-a-refusal-not-a-throw
  (let [ps    (home-with-lock! nil)
        guard (fs/path (:core ps) "upgrade.lock.guard")
        ran   (atom false)]
    (spit (str guard) "")
    (.setWritable (.toFile guard) false)
    (try
      (let [r (release/with-upgrade-lock ps #(reset! ran true))]
        (is (str/starts-with? (str (:refused r)) "the upgrade lock could not be taken") (pr-str r))
        (is (false? @ran)))
      (finally (.setWritable (.toFile guard) true)))))

(deftest a-lock-that-cannot-be-read-is-never-reclaimed
  (let [proc (p/process ["sleep" "30"])
        ps   (home-with-lock! (pr-str {:pid (.pid ^Process (:proc proc))}))
        lock (fs/path (:core ps) "upgrade.lock")
        ran  (atom false)]
    (.setReadable (.toFile lock) false)
    (try
      (let [r (release/with-upgrade-lock ps #(reset! ran true))]
        (is (:refused r) (pr-str r))
        (is (false? @ran) "the body never runs beside a holder that may be live")
        (is (fs/exists? lock) "the live holder's lock is left in place"))
      (finally (.setReadable (.toFile lock) true) (p/destroy proc)))))
