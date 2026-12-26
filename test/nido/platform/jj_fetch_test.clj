(ns nido.platform.jj-fetch-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- checkout!
  "A checkout of an origin with one commit on main, which nothing has moved since."
  []
  (let [root   (fs/create-temp-dir {:prefix "jj-fetch"})
        origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))
        co     (str (fs/path root "co"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin seed)
    (spit (str (fs/path seed "base.txt")) "base\n")
    (sh! seed "jj" "commit" "-m" "base")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (sh! root "jj" "git" "clone" origin co)
    co))

(deftest a-fetch-of-origin-that-changes-nothing-is-recorded
  (let [co (checkout!)
        before (System/currentTimeMillis)
        r (jj/fetch-origin! co)
        {:keys [started succeeded]} (jj/origin-fetch co)]
    (is (zero? (:exit r)) (pr-str r))
    (is (and started (>= started before)))
    (is (and succeeded (>= succeeded started)))))

(deftest a-fetch-runs-under-the-bound-asked-for
  (let [co   (checkout!)
        seen (atom nil)
        real launch/sh!]
    (with-redefs [launch/sh! (fn [opts & args]
                               (when (some #{"fetch"} args) (reset! seen (:timeout-ms opts)))
                               (apply real opts args))]
      (jj/fetch-origin! co {:ignore-working-copy? true :timeout-ms 1234})
      (is (= 1234 @seen) "the bound asked for is the one the fetch runs under"))))
