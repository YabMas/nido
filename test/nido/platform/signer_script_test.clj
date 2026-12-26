(ns nido.platform.signer-script-test
  "resources/runtime/nido-signer, run on directories of the test's own with the ownership programs and
   the passwd wrapper stood in for: what making or printing the clutch's key does to the two volumes,
   and what a signer without a usable key says."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(defn- with-signer
  "Calls `(f run)` with the script on a fresh pair of volumes: `(run owner & args)` runs it where every
   file is `owner`'s, answering its result with the files it handed over under :handed; `(run :key)`
   is the key's path. A signer that serves is ended after two seconds."
  [f]
  (let [d      (str (fs/create-temp-dir))
        at     #(str (fs/path d %))
        exe    (fn [n text] (spit (at n) (str "#!/bin/sh\n" text "\n")) (fs/set-posix-file-permissions (at n) "rwxr-xr-x"))
        script (-> (slurp "resources/runtime/nido-signer")
                   (str/replace "keys=/nido/signer-key" (str "keys=" (at "keys")))
                   (str/replace "out=/nido/signer" (str "out=" (at "out"))))]
    (try
      (run! #(fs/create-dirs (at %)) ["bin" "keys" "out"])
      (exe "bin/nido-nss" "exec \"$@\"")
      (exe "bin/stat" "echo \"$OWNER\"")
      (exe "bin/chown" (str "echo \"$2\" >> " (at "handed")))
      (spit (at "signer") script)
      (f (fn [owner & args]
           (if (= :key owner)
             (at "keys/id_ed25519")
             (do (fs/delete-if-exists (at "handed"))
                 (let [pr (apply p/process {:out (fs/file (at "said")) :err :string
                                            :extra-env {"PATH" (str (at "bin") ":" (System/getenv "PATH")) "OWNER" owner}}
                                 "sh" (at "signer") args)
                       ;; only one that serves runs on: any other ends, however slow the machine
                       r  (deref pr (if (= "serve" (first args)) 2000 60000) nil)]
                   (when-not r (p/destroy-tree pr) (deref pr 5000 nil))
                   {:exit (:exit r) :out (slurp (at "said"))
                    :handed (when (fs/exists? (at "handed")) (mapv fs/file-name (fs/read-all-lines (at "handed"))))})))))
      (finally (fs/delete-tree d)))))

(deftest printing-the-key-hands-over-only-what-is-not-its-users-already
  (with-signer
    (fn [run]
      (let [made (run "0:0" "key" "501:20")]
        (is (= 0 (:exit made)))
        (is (= ["keys" "out" "id_ed25519"] (:handed made)) "a key just made, and the volumes, are the user's")
        (let [again (run "501:20" "key" "501:20")]
          (is (= (:out made) (:out again)) "the key there is printed")
          (is (nil? (:handed again)) "and nothing of a live signer's volumes is touched"))))))

(deftest a-signer-says-whether-there-is-no-key-or-one-it-cannot-read
  (with-signer
    (fn [run]
      (testing "none made"
        (is (str/includes? (:out (run "501:20" "serve")) "up, with no key yet")))
      (testing "one there that is no readable key"
        (spit (run :key) "not a key")
        (let [out (:out (run "501:20" "serve"))]
          (is (str/includes? out "cannot read the key in its volume"))
          (is (not (str/includes? out "no key yet"))))))))
