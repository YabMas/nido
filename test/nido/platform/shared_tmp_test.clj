(ns nido.platform.shared-tmp-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.core :as core]
            [nido.platform.shared-tmp :as shared-tmp]))

(defn- in-runtime [f]
  (let [home (str (fs/create-temp-dir {:prefix "shared-tmp-home"}))]
    (with-bindings {#'shared-tmp/*shared?* (constantly true)}
      (with-redefs [core/nido-root (constantly home)] (f home)))))

(deftest outside-the-runtime-they-are-the-systems
  (with-bindings {#'shared-tmp/*shared?* (constantly false)}
    (let [d (shared-tmp/create-dir! "nido-x-")]
      (is (= (str (fs/canonicalize (fs/temp-dir))) (str (fs/canonicalize (fs/parent d)))))
      (fs/delete-tree d))))

(deftest in-the-runtime-they-lie-in-the-clutchs-home
  (in-runtime
   (fn [home]
     (let [d (shared-tmp/create-dir! "nido-x-") f (shared-tmp/create-file! "nido-y-" ".edn")]
       (is (str/starts-with? d (str home "/handed/")))
       (is (fs/directory? d))
       (is (str/ends-with? f ".edn"))
       (is (= (fs/parent d) (fs/parent f)) "one directory for the process")
       (testing "a sweep leaves a live process's own, however old"
         (is (= 0 (shared-tmp/sweep! (constantly "") 0 (+ 1000 (System/currentTimeMillis)))))
         (is (= 0 (shared-tmp/sweep! (constantly "") 0 (+ 1000 (System/currentTimeMillis)))))
         (is (fs/exists? d)))))))

(defn- maker
  "Another process that makes a directory in `home` and lives until killed: {:proc :dir}."
  [home]
  (let [proc (p/process {:err :inherit}
                        "bb" "--config" (str (fs/path (core/nido-source-dir) "bb.edn")) "-e"
                        (str "(require '[nido.platform.shared-tmp :as s] '[nido.platform.core :as c])"
                             "(with-bindings {#'s/*shared?* (constantly true)}"
                             "  (with-redefs [c/nido-root (constantly " (pr-str home) ")]"
                             "    (println (str \"dir \" (s/create-dir! \"k-\"))) (flush) (Thread/sleep 120000)))"))
        lines (line-seq (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc))))]
    {:proc proc :dir (subs (first (filter #(str/starts-with? % "dir ") lines)) 4)}))

(deftest what-a-killed-process-left-goes-once-no-live-job-names-it
  (in-runtime
   (fn [home]
     (let [{:keys [proc dir]} (maker home)
           id    (str (fs/file-name (fs/parent dir)))
           later #(+ (System/currentTimeMillis) %)
           sweep (fn [named at] (shared-tmp/sweep! named 60000 (later at)))]
       (try
         (is (= 0 (sweep (constantly "") 0)) "its maker lives")
         (is (= 0 (sweep (constantly "") 100000)))
         (is (fs/exists? dir))
         (.destroyForcibly ^Process (:proc proc))
         (.waitFor ^Process (:proc proc))
         (is (= 0 (sweep (constantly "") 0)) "seen gone for the first time")
         (is (= 0 (sweep (constantly "") 1000)) "too recently")
         (is (= 0 (sweep (constantly nil) 100000)) "the live Jobs cannot be read")
         (is (= 0 (sweep (constantly (str "[\"--src\" \"" dir "\"]")) 100000)) "a live Job names it")
         (is (fs/exists? dir))
         (is (= 1 (sweep (constantly "another") 100000)))
         (is (empty? (filter #(str/includes? (str %) id) (fs/list-dir (fs/path home "handed")))))
         (finally (.destroyForcibly ^Process (:proc proc))))))))
