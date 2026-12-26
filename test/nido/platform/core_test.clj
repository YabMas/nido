(ns nido.platform.core-test
  "Which tree a process says it was loaded from."
  (:require
   [babashka.classpath :as cp]
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]))

(deftest a-service-knows-the-release-it-loaded-after-its-link-moves
  ;; A classpath that names a link, moved to the next tree while this process still runs the code it
  ;; loaded.
  (fs/with-temp-dir [d {}]
    (let [tree! (fn [n] (let [src (fs/path d "releases" n "src")]
                          (doseq [f ["nido/platform/core.clj" "nido/platform/clutch.clj"]]
                            (fs/create-dirs (fs/parent (fs/path src f)))
                            (fs/copy (fs/path (core/loaded-root) "src" f) (fs/path src f)))
                          (str (fs/canonicalize (fs/path d "releases" n)))))
          [r1 r2] (mapv tree! ["r1" "r2"])
          link    (str (fs/path d "current"))]
      (fs/create-sym-link link r1)
      (let [out (:out (p/shell {:out :string :err :string}
                               "bb" "--classpath" (str link "/src:" (cp/get-classpath)) "-e"
                               (pr-str '(require 'nido.platform.core)
                                       (list 'do (list 'babashka.fs/delete link) (list 'babashka.fs/create-sym-link link r2)
                                             '(println (nido.platform.core/loaded-root))))))]
        (is (= r1 (last (str/split-lines out))))))))
