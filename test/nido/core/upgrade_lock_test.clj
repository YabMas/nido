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

(deftest a-lock-file-a-gone-holder-left-holds-nothing
  (testing "whatever a holder that ended left in the file — a pid that may be live in this
            container's namespace among them — the kernel released its lock when it ended"
    (doseq [content [(pr-str {:pid 1}) (pr-str {:pid 7}) "" "garbage{" "nido-mothership-cli\n"]]
      (let [ps (home-with-lock! content)]
        (is (= :ran (release/with-upgrade-lock ps (constantly :ran))) (pr-str content))))))

(deftest a-step-under-the-hold-takes-it-again
  (let [ps (home-with-lock! nil)]
    (is (= :inner (release/with-upgrade-lock ps #(release/with-upgrade-lock ps (constantly :inner)))))))

(defn- holder-form [home trace ms]
  (pr-str `(do (require '[nido.core.release :as ~'r])
               (prn (~'r/with-upgrade-lock (~'r/paths ~home)
                     (fn [] (spit ~trace "in\n" :append true)
                       (Thread/sleep ~ms)
                       (spit ~trace "out\n" :append true)
                       :ran))))))

(deftest a-live-holder-in-another-process-refuses-another
  (let [ps    (home-with-lock! nil)
        trace (str (fs/path (:home ps) "trace"))
        proc  (p/process {:dir (str (fs/cwd)) :out :string :err :string}
                         "bb" "-cp" "src" "-e" (holder-form (:home ps) trace 4000))]
    (try
      (loop [i 0] (when (and (< i 100) (not (fs/exists? trace))) (Thread/sleep 100) (recur (inc i))))
      (let [r (release/with-upgrade-lock ps (constantly :ran))]
        (is (:refused r) (pr-str r))
        (is (:held-by r)))
      (finally @proc))))

(deftest processes-taking-the-lock-never-hold-it-at-once
  (let [ps    (home-with-lock! nil)
        trace (str (fs/path (:home ps) "trace"))
        procs (doall (for [_ (range 6)]
                       (p/process {:dir (str (fs/cwd)) :out :string :err :string}
                                  "bb" "-cp" "src" "-e" (holder-form (:home ps) trace 300))))]
    (run! deref procs)
    (let [lines (str/split-lines (slurp trace))]
      (is (seq lines))
      (is (every? #(= ["in" "out"] %) (partition 2 lines))
          (str "bodies overlapped: " lines)))))

(deftest a-lock-that-cannot-be-asked-for-names-no-holder
  ;; [landing-rebases-under-the-lock]: only another holder leaves the try uncounted
  (let [ps (home-with-lock! "nido-gone-cli\n")
        ch (java.nio.channels.FileChannel/open
            (fs/path (:core ps) "upgrade.lock")
            (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/WRITE]))]
    (.close ch)
    (is (thrown? java.io.IOException (#'release/try-lock ch)))
    (with-redefs [release/try-lock (fn [_] (throw (java.io.IOException. "no locks available")))]
      (let [r (release/with-upgrade-lock ps (constantly :ran))]
        (is (str/includes? (str (:refused r)) "no locks available") (pr-str r))
        (is (nil? (:held-by r)))))))

(deftest a-lock-that-cannot-be-opened-is-a-refusal-not-a-throw
  (let [ps   (home-with-lock! "")
        lock (fs/path (:core ps) "upgrade.lock")
        ran  (atom false)]
    (.setWritable (.toFile lock) false)
    (try
      (let [r (release/with-upgrade-lock ps #(reset! ran true))]
        (is (str/starts-with? (str (:refused r)) "the upgrade lock could not be taken") (pr-str r))
        (is (false? @ran)))
      (finally (.setWritable (.toFile lock) true)))))
