(ns nido.core.store-migration-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [next.jdbc :as jdbc]
            [nido.core.store :as store]))

(defn- legacy-store!
  "A store at a fresh path that holds a projection table of the old vocabulary."
  []
  (let [path (str (fs/path (fs/create-temp-dir {:prefix "store-migration"}) "core" "core.db"))]
    (store/close (store/open path))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname path})]
      (jdbc/execute! c ["CREATE TABLE turns(id TEXT)"]))
    path))

(deftest an-open-that-ends-before-it-rebuilds-leaves-the-rebuild-owed
  (let [path (legacy-store!)]
    (is (thrown? Exception
                 (with-redefs [store/rebuild! (fn [_] (throw (ex-info "killed mid-rebuild" {})))]
                   (store/open path))))
    (let [s (store/open path)]
      (try
        (is (:rebuilt? s) "the next open rebuilds what the interrupted one dropped [history-folds]")
        (finally (store/close s))))
    (let [s (store/open path)]
      (try
        (is (not (:rebuilt? s)) "once rebuilt, it is owed no more")
        (finally (store/close s))))))
