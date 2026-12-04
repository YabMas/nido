(ns nido.platform.presence-test
  "A path reads as absent only where it is known not to exist; one that cannot be looked at throws."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [nido.platform.presence :as presence]))

(deftest only-a-path-known-absent-reads-as-absent
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/create-dirs (str tmp "/d/e"))
      (spit (str tmp "/f") "x")
      (is (presence/absent? (str tmp "/nope")))
      (is (false? (presence/directory? (str tmp "/nope"))))
      (is (false? (presence/present? (str tmp "/nope"))))
      (is (true? (presence/directory? (str tmp "/d"))))
      (is (true? (presence/present? (str tmp "/f"))))
      (is (thrown? java.io.IOException (presence/directory? (str tmp "/f"))) "no directory")
      (fs/set-posix-file-permissions (str tmp "/d") "rw-------")
      (try
        (is (not (presence/absent? (str tmp "/d/e"))) "behind an ancestor that denies search")
        (is (thrown? java.io.IOException (presence/directory? (str tmp "/d/e"))))
        (is (thrown? java.io.IOException (presence/present? (str tmp "/d/e"))))
        (finally (fs/set-posix-file-permissions (str tmp "/d") "rwx------")))
      (finally (fs/delete-tree tmp)))))
