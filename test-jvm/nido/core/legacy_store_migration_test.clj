(ns nido.core.legacy-store-migration-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [next.jdbc :as jdbc]
            [nido.core.legacy-store :as store]))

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

(deftest references-to-what-a-legacy-event-named-are-read-in-todays-names
  ;; [history-folds] [legacy-names-upcast]: a stored :hears names an inbox item by the kind its
  ;; legacy event gave it, and a stored settlement names an Attempt's unknown in turn terms; each is
  ;; read naming what today's fold of that event names, so the item is heard and the unknown settled.
  (let [upcast #'store/upcast]
    (is (= {:event :job-started :job "t" :hears ["#1 job-ended" "#2 job-asked" "#3 chat"]}
           (upcast {:event :turn-started :turn "t" :hears ["#1 turn-ended" "#2 turn-asked" "#3 chat"]})))
    (is (= {:event :unknown-settled :unit "u" :key ((requiring-resolve 'nido.core.domain/attempt-unknown-key) "t" 2)}
           (upcast {:event :unknown-settled :unit "u" :key "turn t run 2"})))
    (is (= {:event :unknown-recorded :unit "u" :key "a person's own"}
           (upcast {:event :unknown-recorded :unit "u" :key "a person's own"}))
        "a reference no rule names is kept")))
