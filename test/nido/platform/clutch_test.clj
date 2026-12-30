(ns nido.platform.clutch-test
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))

(defn- with-machine [f]
  (let [m (str (fs/create-temp-dir {:prefix "m-"}))]
    (try (f m)
         (finally (fs/delete-tree m)
                  (doseq [x (fs/glob (fs/parent m) (str (fs/file-name m) ".clutches*"))] (fs/delete x))))))

(def ^:private resolve-current #'clutch/resolve-current)

(deftest a-machine-without-clutches-edn-is-legacy
  (with-machine
    (fn [m]
      (is (= [:legacy m] (resolve-current {:machine m :home nil :cwd "/"})))
      (is (= [:legacy "/x/home"] (resolve-current {:machine m :home "/x/home" :cwd "/"}))
          "before adoption NIDO_HOME names the home, as today"))))

(deftest register-names-the-first-clutch-the-mothership
  (with-machine
    (fn [m]
      (let [a (clutch/register! {:name "mothership" :band [9000 9099]} m)
            b (clutch/register! {:name "brian" :band [9100 9199]} m)]
        (is (= (str m "/homes/mothership") (:home a)) "the home is derived, never stored")
        (is (:mothership? a))
        (is (not (:mothership? b)) "a later clutch never is")
        (let [raw (edn/read-string (slurp (clutch/clutches-file m)))]
          (is (= "mothership" (:mothership raw)))
          (is (not-any? :home (:clutches raw))))
        (is (= #{"clutches.edn"} (set (map fs/file-name (fs/list-dir m))))
            "the machine directory holds nothing else")))))

(deftest register-locks-beside-the-machine-directory-and-writes-inside-it
  (with-machine
    (fn [m]
      (let [tmpdir (System/getProperty "java.io.tmpdir")
            other  (str (fs/create-temp-dir {:prefix "other-tmp-"}))]
        (try
          (System/setProperty "java.io.tmpdir" other)
          (clutch/register! {:name "mothership" :band [9000 9099]} m)
          (is (fs/exists? (str m ".clutches.lock"))
              "the lock is beside the machine directory, whatever the process's temp directory")
          (is (empty? (fs/list-dir other)) "nothing of the list's is under the temp directory")
          (finally (System/setProperty "java.io.tmpdir" tmpdir) (fs/delete-tree other))))
      ;; the temp file is written inside the machine directory, so its rename never crosses a
      ;; filesystem; a machine directory that cannot be written is left as it was
      (fs/set-posix-file-permissions m "r-xr-xr-x")
      (try
        (is (thrown? Exception (clutch/register! {:name "brian" :band [9100 9199]} m)))
        (finally (fs/set-posix-file-permissions m "rwxr-xr-x")))
      (is (= #{"clutches.edn"} (set (map (comp str fs/file-name) (fs/list-dir m))))
          "the machine directory holds nothing but clutches.edn")
      (is (empty? (fs/glob (fs/parent m) (str (fs/file-name m) ".clutches.edn.tmp-*")))
          "nothing is written beside it but the lock"))))

(deftest remove-machine-leaves-nothing-of-a-machine-directory
  (let [m (str (fs/create-temp-dir {:prefix "m-"}))
        outside (str (fs/create-temp-dir {:prefix "outside-"}))]
    (try
      (spit (str outside "/keep") "x")
      (clutch/register! {:name "t" :band [9000 9099]} m)
      (fs/create-sym-link (fs/path m "link") outside)
      (spit (str m ".clutches.edn.tmp-1") "debris")
      (clutch/remove-machine! m)
      (is (not (fs/exists? m)))
      (is (empty? (fs/glob (fs/parent m) (str (fs/file-name m) ".clutches*")))
          "the lock and a stray temp file beside it go too")
      (is (fs/exists? (str outside "/keep")) "a symlink inside is removed, not followed")
      (finally (fs/delete-tree outside) (fs/delete-tree m)))))

(deftest a-machine-directory-is-removed-only-under-its-lists-lock
  (with-machine
    (fn [m]
      (clutch/register! {:name "t" :band [9000 9099]} m)
      ;; the JVM refuses a second lock on a file this process holds, where another process waits
      (with-open [ch (java.nio.channels.FileChannel/open
                      (fs/path (str (fs/canonicalize m) ".clutches.lock"))
                      (into-array java.nio.file.StandardOpenOption [java.nio.file.StandardOpenOption/WRITE]))]
        (.lock ch)
        (is (thrown? Exception (clutch/remove-machine! m)))
        (is (fs/exists? (clutch/clutches-file m)) "nothing is removed while another holds the lock")))))

(deftest a-writer-holds-the-lock-against-other-processes-while-it-writes
  (with-machine
    (fn [m]
      (let [lock  (str (fs/canonicalize m) ".clutches.lock")
            ;; whether another process can take the lock now
            free? (fn []
                    (-> (babashka.process/shell
                         {:out :string}
                         "bb" "-e" (pr-str '(with-open [ch (java.nio.channels.FileChannel/open
                                                            (.toPath (java.io.File. (first *command-line-args*)))
                                                            (into-array java.nio.file.StandardOpenOption
                                                                        [java.nio.file.StandardOpenOption/WRITE]))]
                                              (println (some? (.tryLock ch)))))
                         lock)
                        :out str/trim parse-boolean))
            write @#'clutch/write-registry!
            seen  (atom [])]
        (with-redefs-fn {#'clutch/write-registry! (fn [& args] (swap! seen conj (free?)) (apply write args))}
          (fn []
            (clutch/register! {:name "a" :band [9000 9099]} m)
            (clutch/register! {:name "b" :band [9100 9199]} m)))
        (is (= [false false] @seen) "held as the list is written, on a new lock file and on one there before")
        (is (true? (free?)) "and released after")))))

(deftest a-writer-that-waited-on-a-deleted-lock-file-locks-the-one-there-now
  (with-machine
    (fn [m]
      (let [lock  (str (fs/canonicalize m) ".clutches.lock")
            ;; another process: holds the lock, and once told, deletes its file and lets go
            other (babashka.process/process
                   {:in :pipe :out :pipe :err :inherit}
                   "bb" "-e" (pr-str '(with-open [ch (java.nio.channels.FileChannel/open
                                                      (.toPath (java.io.File. (first *command-line-args*)))
                                                      (into-array java.nio.file.StandardOpenOption
                                                                  [java.nio.file.StandardOpenOption/CREATE
                                                                   java.nio.file.StandardOpenOption/WRITE]))]
                                        (.lock ch)
                                        (println "held")
                                        (read-line)
                                        (.delete (java.io.File. (first *command-line-args*)))))
                   lock)
            told  (java.io.BufferedReader. (java.io.InputStreamReader. (:out other)))
            write @#'clutch/write-registry!
            there (atom nil)]
        (is (= "held" (.readLine told)))
        (with-redefs-fn {#'clutch/write-registry! (fn [& args] (reset! there (fs/exists? lock)) (apply write args))}
          (fn []
            (let [registered (future (clutch/register! {:name "t" :band [9000 9099]} m))]
              (Thread/sleep 500)
              (is (not (realized? registered)) "it waits for the lock")
              (doto (java.io.OutputStreamWriter. (:in other)) (.write "go\n") (.flush))
              (is (= "t" (:name (deref registered 20000 nil))))
              (is (true? @there) "it wrote holding the lock file a later writer would open"))))
        @other))))

(deftest register-refuses
  (with-machine
    (fn [m]
      (clutch/register! {:name "a" :band [9000 9099] :sources #{{:slack-channel "C1"}}} m)
      (testing "a name already listed"
        (is (= :name-taken (refusal #(clutch/register! {:name "a" :band [9500 9599]} m)))))
      (testing "a band sharing a port with another's"
        (is (= :band-overlap (refusal #(clutch/register! {:name "b" :band [9099 9200]} m)))
            "a band holds both its ends, so sharing the other's last port overlaps")
        (is (some? (clutch/register! {:name "b" :band [9100 9199]} m)) "an adjacent band shares none"))
      (testing "a source another clutch owns"
        (is (= :source-owned (refusal #(clutch/register! {:name "c" :band [9200 9299]
                                                          :sources #{{:slack-channel "C1"}}} m)))))
      (testing "a malformed request"
        (is (= :bad-clutch (refusal #(clutch/register! {:name "Bad Name" :band [1 2]} m))))
        (is (= :bad-clutch (refusal #(clutch/register! {:name "d" :band [9300 9299]} m))))
        (is (some? (clutch/register! {:name "d" :band [9300 9300]} m)) "a one-port band holds that port")))))

(deftest no-clutch-is-registered-whose-name-extends-anothers-or-is-extended-by-it
  (with-machine
    (fn [m]
      (clutch/register! {:name "a" :band [9000 9099]} m)
      (clutch/register! {:name "q-r" :band [9100 9199]} m)
      (doseq [[n other] {"a-b" "a" "q" "q-r"}
              [what f] {"asked" #(clutch/check-registration! {:name n :band [9200 9299]} m)
                        "registered" #(clutch/register! {:name n :band [9200 9299]} m)
                        "brought up" #(clutch/ensure-registered! {:name n :band [9200 9299]} m)}]
        (testing (str n " " what)
          (let [e (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= :name-taken (:refused (ex-data e))))
            (is (str/includes? (str (some-> e ex-message)) (str "clutch " n " cannot stand beside clutch " other)) "names both"))))
      (is (some? (clutch/register! {:name "ab" :band [9200 9299]} m)) "a name that only begins with another's letters is no such pair")
      (testing "a pair that is registered already is refused nothing of its own"
        (let [f (clutch/clutches-file m)]
          (spit f (pr-str (update (edn/read-string (slurp f)) :clutches conj {:name "a-b" :band [9300 9399]}))))
        (is (= ["a" "a-b"] (map #(:name (clutch/ensure-registered! {:name % :band [9400 9499]} m)) ["a" "a-b"])))))))

(deftest register-hands-over-the-current-clutchs-sources
  (with-machine
    (fn [m]
      (let [a (clutch/register! {:name "a" :band [9000 9099] :sources #{{:slack-channel "C1"}}} m)]
        (with-redefs [clutch/current (constantly [:clutch a])]
          (clutch/register! {:name "b" :band [9100 9199] :sources #{{:slack-channel "C1"} {:slack-app "f"}}} m))
        (is (= {{:slack-channel "C1"} "b" {:slack-app "f"} "b"}
               (:sources (edn/read-string (slurp (clutch/clutches-file m)))))
            "one owner per source, moved in the same write")))))

(deftest current-resolves-by-home-then-cwd
  (with-machine
    (fn [m]
      (clutch/register! {:name "a" :band [9000 9099]} m)
      (clutch/register! {:name "b" :band [9100 9199]} m)
      (is (= "b" (:name (second (resolve-current {:machine m :home (str m "/homes/b") :cwd "/"})))))
      (is (= "a" (:name (second (resolve-current {:machine m :home nil :cwd (str m "/homes/a/sessions/x")})))))
      (testing "an unregistered NIDO_HOME is refused as data, listing the clutches"
        (let [[tag {:keys [why clutches]}] (resolve-current {:machine m :home "/tmp/elsewhere" :cwd "/"})]
          (is (= :refused tag))
          (is (re-find #"NIDO_HOME /tmp/elsewhere names no clutch" why))
          (is (= #{"a" "b"} (set (map :name clutches))))))
      (testing "no home and a cwd in no clutch's home is refused, never defaulted"
        (is (= :refused (first (resolve-current {:machine m :home nil :cwd "/"})))))
      (testing "a caller that needs a clutch still refuses loudly"
        (let [refused (resolve-current {:machine m :home nil :cwd "/"})]
          (with-redefs [clutch/current (constantly refused)]
            (is (= :no-clutch (refusal #(clutch/child-env))))))))))

(deftest a-malformed-list-is-refused-at-its-parse-point
  (with-machine
    (fn [m]
      (spit (clutch/clutches-file m) (pr-str {:mothership "x" :clutches [{:name "a" :band [1 2]}]}))
      (is (= :malformed-clutches (refusal #(resolve-current {:machine m :home nil :cwd "/"})))))))

(deftest claim-source-takes-only-what-no-other-clutch-owns
  (with-machine
    (fn [m]
      (let [a (clutch/register! {:name "a" :band [9000 9099] :sources #{{:slack-channel "C1"}}} m)
            b (clutch/register! {:name "b" :band [9100 9199]} m)]
        (with-redefs [clutch/current (constantly [:clutch b])]
          (is (= :source-owned (refusal #(clutch/claim-source! {:slack-channel "C1"}))))
          (is (= {:source {:slack-app "f"} :owner "b"} (clutch/claim-source! {:slack-app "f"}))))
        (with-redefs [clutch/current (constantly [:clutch a])]
          (is (= "a" (:owner (clutch/claim-source! {:slack-channel "C1"}))) "its own source is answered")
          (is (= :source-owned (refusal #(clutch/claim-source! {:slack-app "f"})))))))))

(deftest a-child-is-handed-a-home-only-with-the-machine-directory-registering-it
  (is (= {"NIDO_HOME" "/m-c" "NIDO_MACHINE" "/m"} (clutch/child-env {:home "/m-c" :machine "/m"})))
  (is (= {"NIDO_HOME" "/legacy"} (clutch/child-env "/legacy")) "the legacy home has no registry")
  (is (= "/a b|/it's\n"
         (:out (babashka.process/shell {:out :string} "sh" "-c"
                                       (str (clutch/shell-env {"NIDO_HOME" "/a b" "NIDO_MACHINE" "/it's"})
                                            "sh -c 'echo \"$NIDO_HOME|$NIDO_MACHINE\"'"))))))

(deftest rehome-rebases-paths-under-another-home-of-the-machine
  ;; What adopt or split carried here names files under the home it was written in.
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "brian" :band [9100 9199]} m)
      (let [here (str m "/homes/brian")]
        (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home here :machine m}])]
          (is (= (str here "/runs/r/_run-status.edn")
                 (clutch/rehome (str m "/runs/r/_run-status.edn")))
              "the legacy home adopt moved")
          (is (= (str "status " m "/runs/r/_run-status.edn")
                 (clutch/rehome (str "status " m "/runs/r/_run-status.edn")))
              "a path inside a longer text is kept as written")
          (is (= (str here "/runs/r") (clutch/rehome (str m "/homes/mothership/runs/r")))
              "the home split moved it out of — a home inside the machine directory, not the legacy home")
          (is (= (str here "/runs/r") (clutch/rehome (str here "/runs/r"))) "its own home stays")
          (is (= (str m "/homes/brianx/x") (clutch/rehome (str m "/homes/brianx/x")))
              "a home it is no prefix of: under homes/, so never the legacy home's either")
          (is (= "/elsewhere/x" (clutch/rehome "/elsewhere/x"))))
        (with-redefs [clutch/current (constantly [:legacy m])]
          (is (= (str m "/runs/r") (clutch/rehome (str m "/runs/r"))) "not adopted: as it is"))
        ;; A defect another clutch phones home names its own home: evidence, never a record the
        ;; mothership was carried — split moves only into the clutch it registers.
        (let [mother (str m "/homes/mothership")]
          (with-redefs [clutch/current (constantly [:clutch {:name "mothership" :home mother :machine m}])]
            (is (= (str "failed under " here "/state/brian--x/pg.log")
                   (clutch/rehome (str "failed under " here "/state/brian--x/pg.log")))
                "a clutch registered later keeps its paths")
            (is (= (str mother "/runs/r") (clutch/rehome (str m "/runs/r"))) "the legacy home adopt moved")))))))

(deftest the-homes-records-can-have-come-from-are-one-list-whatever-their-order
  (let [origins (fn [names of]
                  (with-machine
                    (fn [m]
                      (doseq [[i n] (map-indexed vector names)]
                        (clutch/register! {:name n :band [(+ 9000 (* 100 i)) (+ 9099 (* 100 i))]} m))
                      (with-redefs [clutch/current (constantly [:clutch {:name of :home (str m "/homes/" of) :machine m}])]
                        (mapv #(subs % (count m)) (:origins (clutch/rehoming)))))))]
    (is (= ["" "/homes/a" "/homes/b"] (origins ["a" "b" "c"] "c") (origins ["b" "a" "c"] "c")))
    (is (= ["" "/homes/a" "/homes/b"] (origins ["a" "b" "c" "d"] "c"))
        "a clutch registered later held none of its records")
    (is (= [""] (origins ["a" "b"] "a")))
    (with-redefs [clutch/current (constantly [:legacy "/m"])]
      (is (= [] (:origins (clutch/rehoming))) "not adopted: nothing is rebased"))))

(deftest a-record-names-its-homes-files-relative-to-its-home
  ;; The person's answer: records carried between homes save home-relative paths when written.
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "brian" :band [9100 9199]} m)
      (let [mother (str m "/homes/mothership") here (str m "/homes/brian")
            rec    {:cwd (str mother "/sessions/nido/s") :home mother
                    :why (str "failed under " mother "/state/x.log")
                    :logs {(str mother "/state/x.log") "tail"}
                    :worktree "/home/me/Code/nido-worktrees/s"}
            enc    (clutch/home-refs mother rec)]
        (is (= {:cwd {:home-relative "sessions/nido/s"} :home {:home-relative ""}
                :why (str "failed under " mother "/state/x.log")
                :logs {{:home-relative "state/x.log"} "tail"}
                :worktree "/home/me/Code/nido-worktrees/s"}
               enc)
            "whole paths under the home are relative; prose and paths elsewhere are kept")
        (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home here :machine m}])]
          (is (= {:cwd (str here "/sessions/nido/s") :home here
                  :why (str "failed under " mother "/state/x.log")
                  :logs {(str here "/state/x.log") "tail"}
                  :worktree "/home/me/Code/nido-worktrees/s"}
                 (clutch/resolve-home-refs here enc))
              "resolved under the home that reads it")
          (is (= {:cwd (str here "/sessions/nido/s")}
                 (clutch/resolve-home-refs here {:cwd (str m "/sessions/nido/s")}))
              "a value written before the encoding, wholly under the legacy home, is rebased"))))))

(deftest serialized-text-is-rewritten-only-where-a-path-in-it-changes
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "brian" :band [9100 9199]} m)
      (let [here   (str m "/homes/brian")
            pretty #(with-out-str (pprint/pprint %))
            old    {:cwd (str m "/runs/r") :steps ["/elsewhere/x" "a"]}
            new    {:cwd (str here "/runs/r") :steps ["/elsewhere/x" "a"]}
            kept   {:cwd "/elsewhere/r" :why (str "failed under " here "/x")}
            loose  #(str "{:cwd   " (pr-str (:cwd %)) "}")]
        (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home here :machine m}])]
          (testing "a changed path is written again in the form the text was in"
            (doseq [form [pr-str pretty]]
              (is (= (form new) (clutch/resolve-home-refs here (form old))))
              (is (= (form (assoc new :cwd {:home-relative "runs/r"}))
                     (clutch/home-refs here (form new))))
              (is (= (form {:body (form new)}) (clutch/resolve-home-refs here (form {:body (form old)})))
                  "in text nested in text too")))
          (testing "text in no form nido writes is kept, whatever path it holds"
            (is (= (loose old) (clutch/resolve-home-refs here (loose old))))
            (is (= (loose new) (clutch/home-refs here (loose new))))
            (is (= (str (pr-str old) " :more") (clutch/resolve-home-refs here (str (pr-str old) " :more"))))
            (is (= (str (pr-str old) "}") (clutch/resolve-home-refs here (str (pr-str old) "}")))))
          (testing "text no path of which changes is kept without being printed"
            (with-redefs [clutch/printers (fn [& _] (throw (Error. "printed")))]
              (doseq [s [(pr-str kept) (pretty kept)]]
                (is (= s (clutch/resolve-home-refs here s)))
                (is (= s (clutch/home-refs here s)))))))))))

(deftest a-home-whose-path-holds-a-space-still-names-its-files-relatively
  (with-machine
    (fn [m0]
      (let [m (str m0 "/nido data")]
        (clutch/register! {:name "mothership" :band [9000 9099]} m)
        (clutch/register! {:name "brian" :band [9100 9199]} m)
        (let [mother (str m "/homes/mothership") here (str m "/homes/brian")
              rec    {:status (str mother "/failures/f.status")
                      :why    (str mother "/state/x.log could not be read")}]
          (is (= {:status {:home-relative "failures/f.status"}
                  :why    (str mother "/state/x.log could not be read")}
                 (clutch/home-refs mother rec))
              "a whole path under the home is relative though the home's path holds a space; prose is kept")
          (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home here :machine m}])]
            (is (= (str here "/failures/f.status") (clutch/rehome (str mother "/failures/f.status")))
                "a value written before the encoding is rebased")
            (is (= (str mother "/state/x.log could not be read")
                   (clutch/rehome (str mother "/state/x.log could not be read")))
                "a path inside prose is not")))))))

(deftest a-file-whose-name-holds-a-space-is-a-whole-path
  ;; Whitespace below the home does not make a value prose: a value naming a file that exists is a
  ;; path, and one naming none — `<path> could not be read` — stays prose.
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "brian" :band [9100 9199]} m)
      (let [mother (str m "/homes/mothership") here (str m "/homes/brian")
            rel    "runs/r/artifacts/final report.md"]
        (doseq [h [mother here]]
          (fs/create-dirs (fs/parent (fs/path h rel)))
          (spit (str (fs/path h rel)) "report"))
        (is (= {:artifact {:home-relative rel}
                :why      (str mother "/state/x.log could not be read")}
               (clutch/home-refs mother {:artifact (str mother "/" rel)
                                         :why      (str mother "/state/x.log could not be read")})))
        (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home here :machine m}])]
          (is (= (str here "/" rel) (clutch/rehome (str mother "/" rel)))
              "a value written before the encoding is rebased onto the file carried here"))))))

(deftest a-mothership-may-live-on-another-machine
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "brian" :band [9100 9199] :sources #{{:slack-app "f"}}} m)
      (testing "moving a clutch away needs, for the mothership, where it lives now"
        (is (= :bad-mothership (refusal #(clutch/move-away! "mothership" nil m))))
        (is (= :no-such-clutch (refusal #(clutch/move-away! "nope" nil m)))))
      (let [to {:host "laptop" :home "/Users/y/.nido/homes/mothership"}
            r  (clutch/move-away! "mothership" to m)]
        (is (= to (:mothership r)))
        (is (= ["mothership"] (:departed r)))
        (is (= {{:slack-app "f"} "brian"} (:sources r)))
        (with-redefs [clutch/machine-dir (constantly m)]
          (is (= [:remote to] (clutch/mothership)))
          (is (every? (complement :mothership?) (clutch/clutches)) "no local clutch is the mothership")
          (is (= ["brian"] (map :name (clutch/clutches)))))
        (is (= :name-taken (refusal #(clutch/register! {:name "mothership" :band [9200 9299]} m)))
            "a departed name is not taken again")
        (is (not (:mothership? (clutch/register! {:name "c" :band [9300 9399]} m)))
            "a later clutch is never the mothership")
        (testing "a departed clutch's home is still one brian's records can have been carried from"
          (with-redefs [clutch/current (constantly [:clutch {:name "brian" :home (str m "/homes/brian") :machine m}])]
            (is (= (str m "/homes/brian/runs/r") (clutch/rehome (str m "/homes/mothership/runs/r"))))))
        (is (= :not-the-mothership (refusal #(clutch/add-remote! {:host "h" :machine "/m"} m)))
            "a machine whose mothership is elsewhere takes no remotes")))))

(deftest a-mothership-lists-the-machines-that-phone-it
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (is (= :bad-remote (refusal #(clutch/add-remote! {:host "h" :machine "rel"} m))))
      (clutch/add-remote! {:host "devbox" :machine "/home/y/.nido"} m)
      (is (= [{:host "devbox" :machine "/home/y/.nido"}] (clutch/add-remote! {:host "devbox" :machine "/home/y/.nido"} m))
          "adding one listed changes nothing")
      (with-redefs [clutch/machine-dir (constantly m)]
        (is (= [{:host "devbox" :machine "/home/y/.nido"}] (clutch/remotes)))
        (is (= :here (first (clutch/mothership))))))))

(deftest a-malformed-remote-mothership-is-refused-at-its-parse-point
  (with-machine
    (fn [m]
      (doseq [raw [{:mothership {:host "h"} :clutches []}
                   {:mothership {:host "h" :home "rel"} :clutches []}
                   {:mothership "a" :clutches [{:name "a" :band [1 2]}] :remotes [{:host "h"}]}
                   {:mothership "a" :clutches [{:name "a" :band [1 2]}] :departed ["a"]}]]
        (spit (clutch/clutches-file m) (pr-str raw))
        (is (= :malformed-clutches (refusal #(resolve-current {:machine m :home nil :cwd "/"}))) (pr-str raw)))
      (spit (clutch/clutches-file m) (pr-str {:mothership {:host "h" :home "/x"} :clutches [{:name "b" :band [1 2]}]}))
      (is (= :clutch (first (resolve-current {:machine m :home (str m "/homes/b") :cwd "/"})))))))

(deftest a-relocator-moves-whole-paths-wherever-they-are-written
  (let [r (clutch/relocator {"/home/y/Code/nido"           "/Users/y/Code/nido"
                             "/home/y/Code/nido-worktrees" "/Users/y/Code/nido-worktrees"
                             "/home/y/.nido/homes"         "/home/y/.nido/homes"
                             "/home/y/.nido/homes/mother"  "/Users/y/.nido/homes/mother"
                             "/home/y/.nido"               "/Users/y/.nido/homes/mother"})]
    (is (= "/Users/y/Code/nido" (r "/home/y/Code/nido")))
    (is (= "{:dir \"/Users/y/Code/nido\", :wt \"/Users/y/Code/nido-worktrees/s/x\"}"
           (r "{:dir \"/home/y/Code/nido\", :wt \"/home/y/Code/nido-worktrees/s/x\"}")))
    (is (= "cd /Users/y/Code/nido && run in /Users/y/.nido/homes/mother/runs/1." (r "cd /home/y/Code/nido && run in /home/y/.nido/homes/mother/runs/1.")))
    (is (= "/home/y/Code/nido.bak /home/y/Code/nidox /x/home/y/Code/nido" (r "/home/y/Code/nido.bak /home/y/Code/nidox /x/home/y/Code/nido"))
        "a key matches only as whole path components")
    (is (= "/home/y/.nido/homes/brian/runs/2" (r "/home/y/.nido/homes/brian/runs/2"))
        "a longer key kept as itself keeps another clutch's paths")
    (is (= "/Users/y/.nido/homes/mother/runs/3" (r "/home/y/.nido/runs/3")) "a legacy path, as the rehomer reads it")
    (is (= "C:\\$1" ((clutch/relocator {"/a" "C:\\$1"}) "/a")) "a replacement is literal")
    (is (= 7 (r 7)))))

(deftest a-relocator-reads-a-path-to-the-end-of-its-last-name
  (let [r (clutch/relocator {"/work/tree"     "/nido/code/tree"
                             "/work/tree/foo" "/nido/code/foo"})]
    (testing "a sibling whose name goes on is its parent's, never the shorter one's"
      (doseq [n ["foo+data" "foo@2" "foo%20bar" "foo=x" "foo#1" "foo(1)" "foo\\ bar" "fooé" "foo.bak" "foo-worktrees" "foo&co" "foo[1]"]]
        (is (= (str "/nido/code/tree/" n "/input") (r (str "/work/tree/" n "/input"))) n)
        (is (= (str "/nido/code/tree/" n) (r (str "/work/tree/" n))) n)))
    (testing "what ends a path in prose, data or a list of paths still ends it"
      (doseq [[before after] [["in " ", and"] ["(" ")"] ["\"" "\""] ["in " "; then"] ["see " "."] ["see " ". Then"] ["see " "?"]
                              ["{\"cwd\":\"" "\"}"] ["{\"text\":\"in " ".\\n\"}"] ["{\"text\":\"in " "\\nnext\"}"] ["`" "`"] ["in " "…"]
                              ["" ":/dst"] ["cd " "&& ls"] ["cd " " && ls"] ["src=" ",dst=/x"] ["[" "]"] ["" "/bar+baz"]]]
        (is (= (str before "/nido/code/foo" after) (r (str before "/work/tree/foo" after))))))
    (is (= "a+/work/tree/foo" (r "a+/work/tree/foo")) "nor does a key begin inside a longer path")
    (is (= "+/nido/code/foo" (r "+/work/tree/foo")) "a diff's added line does")))

(deftest a-relocator-reads-the-path-of-a-file-url
  (let [r (clutch/relocator {"/x/nido" "/nido/code/nido" "/x/my app" "/nido/code/my app"})]
    (doseq [[before after] [["file:///x/nido/a" "file:///nido/code/nido/a"] ["file:///x/nido" "file:///nido/code/nido"]
                            ["git+file:///x/nido" "git+file:///nido/code/nido"] ["file://localhost/x/nido/a" "file://localhost/nido/code/nido/a"]
                            ["vscode://file/x/nido/a:3" "vscode://file/nido/code/nido/a:3"] ["file:/x/nido/a" "file:/nido/code/nido/a"]
                            ["\turl = file:///x/nido\n" "\turl = file:///nido/code/nido\n"] ["file:///x/my%20app/a" "file:///nido/code/my%20app/a"]
                            ["file:/x/my%20app/a" "file:/nido/code/my%20app/a"] ["cursor://file/x/my%20app" "cursor://file/nido/code/my%20app"]
                            ["file:///x/my app/a" "file:///nido/code/my app/a"]
                            ["file:///x/nido#main" "file:///nido/code/nido#main"] ["git+file:///x/nido?ref=a" "git+file:///nido/code/nido?ref=a"]
                            ["see file:///x/nido." "see file:///nido/code/nido."]]]
      (is (= after (r before))))
    (doseq [s ["//x/nido/a" "https://h/x/nido" "ssh://h/x/nido" "https://file/x/nido" "http://file/x/nido" "myfile:///x/nido" "git://file/x/nido" "ftp://file/x/nido" "svn+ssh://file/x/nido"
               "file://host/x/nido" "file:///x/nido-worktrees" "file:///x/nido%20old" "file:///x/nido.bak"]]
      (is (= s (r s)))))
  (testing "a name is written encoded in a URL alone"
    (let [r (clutch/relocator {"/w/my app" "/c/my app" "/w" "/c/archive"})]
      (is (= "/c/archive/my%20app/input" (r "/w/my%20app/input")) "a path whose name holds the three characters %20")
      (is (= "file:///c/my%20app/input" (r "file:///w/my%20app/input"))))
    (let [r (clutch/relocator {"/w/my%20app" "/c/lit%20app" "/w/my app" "/c/spaced app"})]
      (is (= ["/c/lit%20app/a" "file:///c/lit%2520app/a" "file:///c/spaced%20app/a"]
             (map r ["/w/my%20app/a" "file:///w/my%2520app/a" "file:///w/my%20app/a"]))))))

(def ^:private relocated-dirs
  "Directories nested in one another, and with what a pattern, a URL or a path's end is read by in their names."
  {"/x" "/n/x" "/x/nido" "/n/nido" "/x/nido-worktrees" "/n/wt" "/x/nido/sub" "/x/nido/sub"
   "/x/my app" "/n/my app" "/x/my%20app" "/n/lit%20app" "/x/é 漢" "/n/é" "/y/a+b(c)[d].e$^" "/n/marks"
   "/y/q\\Ez" "/n/q\\Ez" "rel/dir" "/n/rel" "😀/z" "/n/😀"})

(defn- unguarded-relocator
  "`relocator` by its pattern as it was before the lookahead in front of it, each alternative tried
   at every character."
  [moves]
  (let [any  (fn [ks] (str "(" (str/join "|" (map #(java.util.regex.Pattern/quote %) (sort-by (comp - count) ks))) ")"))
        urls (:urls (#'clutch/relocation moves))
        re   (re-pattern (str @#'clutch/file-url (any (keys urls)) "(?!" @#'clutch/url-path-goes-on ")"
                              "|(?<![\\p{L}\\p{N}\\p{M}_.~/-])(?<![\\p{L}\\p{N}\\p{M}_.~/-][+@%])(?<!(?<![\\p{L}\\p{N}_])file:)"
                              (any (keys moves)) "(?!" @#'clutch/path-goes-on ")"))]
    {:re re
     :relocate (fn [s] (str/replace s re (fn [[_ url plain]] (if url (get urls url) (get moves plain)))))}))

(deftest a-relocator-finds-what-its-pattern-found-without-its-guard
  (let [now    (clutch/relocator relocated-dirs)
        before (:relocate (unguarded-relocator relocated-dirs))
        forms  (clutch/written-forms relocated-dirs)
        fronts (into ["" "a" "Z" "7" "é" "漢" "\u0301" "_" "." "~" "/" "-" "+" "@" "%" "a+" "a@" "a%" " +" "=" "#" "$" "^" "*" "(" "[" "{" "<"
                      " " "\n" "\t" "\"" "'" "`" "," ";" ":" "|" "\\" "&" "!" "?" "😀" "//" "https://h" "ssh://h" "https://file" "git://file" "file://host"]
                     (for [u ["file:" "file://" "file://localhost" "vscode://file" "vscode-insiders://file" "vscodium://file"
                              "cursor://file" "windsurf://file" "zed://file"]
                           b ["" "git+" "my" "see "]]
                       (str b u)))
        backs  ["" "a" "Z" "7" "é" "漢" "\u0301" "😀" "_" "~" "-" "+" "@" "%" "%20" "=" "#" "#m" "$" "^" "*" "(" ")" "[" "]" "{" "}" "<" ">"
                " " "\n" "\t" "\"" "'" "`" "," ";" ":" "|" "\\" "\\ b" "\\n" "&" "&&" "& " "&b" "&amp;" "." ".." ". " ".bak" ".\"" "!" "!b" "?" "?b" "? "
                "…" "”" "»" "/" "/a" "/a b" "//"]
        same   (fn [s] (when (not= (before s) (now s)) [s (before s) (now s)]))]
    (testing "every form a directory is written in, between everything that can stand beside it"
      (let [ss (for [f fronts, k forms, b backs] (str f k b))]
        (is (= [] (vec (take 3 (keep same ss)))))
        (is (< 1000 (count (remove #(= % (before %)) ss))) "many of which are relocated")
        (is (< 1000 (count (filter #(= % (before %)) ss))) "and many of which are left")))
    (testing "and strings of many of them, one running into the next"
      (let [rnd  (java.util.Random. 20261230)
            pick (fn [xs] (nth xs (.nextInt rnd (count xs))))
            ss   (vec (repeatedly 3000 #(apply str (repeatedly (inc (.nextInt rnd 8)) (fn [] (pick [(pick fronts) (pick forms) (pick forms) (pick backs)]))))))]
        (is (= [] (vec (take 3 (keep same ss)))))))))

(deftest a-relocator-looks-a-few-times-at-a-character-that-begins-no-directory
  ;; counted, not timed: a home of gigabytes is read through this pattern
  (let [text  (str/join (repeat 200 "{:at 1700000000000, :said \"nothing here, or there\"}\n"))
        looks (fn [re]
                (let [n (atom 0)]
                  (re-find (re-matcher re (reify CharSequence
                                            (charAt [_ i] (swap! n inc) (.charAt ^String text i))
                                            (length [_] (count text))
                                            (subSequence [_ a b] (subs text a b))
                                            (toString [_] text))))
                  (/ @n (double (count text)))))
        moves (dissoc relocated-dirs "rel/dir" "😀/z")
        now    (looks (:re (#'clutch/relocation moves)))
        before (looks (:re (unguarded-relocator moves)))]
    (is (<= now (* 2 (count (clutch/written-forms moves)))) "no more than each directory's first character asks")
    (is (< (* 4 now) before) (str now " looks a character, where it was " before))))

(deftest a-registry-that-cannot-be-looked-at-is-never-read-as-none
  ;; .isFile answers false behind an ancestor that denies search: read as no registry, every home
  ;; would resolve to the legacy one, and the spend model would read the wrong store as complete.
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (is (= ["mothership"] (map :name (#'clutch/clutches-in m))))
      (fs/set-posix-file-permissions m "rw-------")
      (try
        (is (thrown? java.io.IOException (#'clutch/clutches-in m)))
        (finally (fs/set-posix-file-permissions m "rwx------")))
      (is (= [] (#'clutch/clutches-in (str m "/nowhere"))) "a machine known to have none has none"))))

(deftest a-runtime-clutch-is-registered-once-and-resolves-its-home
  (with-machine
    (fn [m]
      (let [a (clutch/ensure-registered! {:name "brian" :band [8800 8800]} m)]
        (is (= (str m "/homes/brian") (:home a)))
        (is (= a (clutch/ensure-registered! {:name "brian" :band [9000 9000]} m))
            "registered already: answered as it is, whatever band is asked")
        (is (= [:clutch a] (resolve-current {:machine m :home (str m "/homes/brian") :cwd "/"}))
            "NIDO_HOME=<machine>/homes/<c> resolves the registered clutch, never the legacy home")))))

(deftest a-clutch-phoning-a-remote-mothership-never-becomes-this-machines
  (with-machine
    (fn [m]
      (let [remote {:host "mac" :home "/nido/machine/homes/mothership"}
            b (clutch/register! {:name "brian" :band [8800 8800] :remote-mothership remote} m)]
        (is (false? (:mothership? b)))
        (is (= remote (:mothership (edn/read-string (slurp (str m "/clutches.edn"))))))
        (is (= :bad-clutch (refusal #(clutch/register! {:name "x" :band [9000 9000] :remote-mothership {:host "h"}} m))))))))

(deftest a-remote-in-the-runtime-names-its-machine-volume
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [8800 8800]} m)
      (is (= [{:host "devbox" :machine "/nido/machine" :volume "nido-machine"}]
             (clutch/add-remote! {:host "devbox" :machine "/nido/machine" :volume "nido-machine"} m)))
      (is (= [{:host "devbox" :machine "/nido/machine" :volume "nido-machine"}] (:remotes (#'clutch/read-registry m))))
      (is (= :bad-remote (refusal #(clutch/add-remote! {:host "d" :machine "/m" :volume "a b"} m)))))))

(deftest the-machine-lock-is-the-volumes-own-where-its-parent-is-no-containers-to-write
  (is (= "/usr/m/.clutches.lock" (str (#'clutch/beside-machine "/usr/m" ".clutches.lock")))
      "/usr is unwritable, as /nido is in every container: the lock lies in the machine volume")
  (with-machine
    (fn [m]
      (is (= (str (fs/canonicalize (fs/parent m)) "/" (fs/file-name m) ".clutches.lock")
             (str (#'clutch/beside-machine m ".clutches.lock")))))))

(deftest the-lock-inside-the-volume-holds-between-processes-and-goes-last
  ;; a container's machine directory: its own to write, its parent not. Each process here stands for
  ;; a container: both lock the one file of the one volume, in the one kernel.
  (let [top (str (fs/create-temp-dir {:prefix "volume-"}))
        m   (str (fs/create-dirs (fs/path top "machine")))
        lock (str (fs/canonicalize m) "/.clutches.lock")
        other (fn [n lo] (babashka.process/process
                          {:out :string :err :inherit}
                          "bb" "--config" (str (fs/absolutize "bb.edn"))
                          "-e" (pr-str `(do (require '~'nido.platform.clutch)
                                            (dotimes [i# 5]
                                              ((resolve '~'nido.platform.clutch/register!)
                                               {:name (str ~n i#) :band [(+ ~lo (* 100 i#)) (+ ~lo 99 (* 100 i#))]} ~m))))))]
    (try
      (fs/set-posix-file-permissions top "r-xr-xr-x")
      (if (.canWrite (fs/file top))
        (is true "run as root, no directory is unwritable")
        (do
          (is (= lock (str (#'clutch/beside-machine m ".clutches.lock"))))
          (testing "two processes registering at once lose none of each other's clutches"
            (let [ps [(other "a" 20000) (other "b" 30000)]]
              (is (every? zero? (map (comp :exit deref) ps)))
              (is (= (set (for [n ["a" "b"] i (range 5)] (str n i)))
                     (set (map :name (#'clutch/clutches-in m)))))
              (is (fs/exists? lock))))
          (testing "the directory is emptied, the lock file in it too"
            (fs/create-dirs (fs/path m "homes" "a0"))
            (clutch/remove-machine! m)
            (is (empty? (when (fs/exists? m) (fs/list-dir m))) "nothing of it is left but the volume's own root"))))
      (finally
        (fs/set-posix-file-permissions top "rwxr-xr-x")
        (fs/delete-tree top)))))

(defn- change-unseen!
  "Change `from` to `to`, as long, in `m`'s list, leaving its size and modification time as they
   were: `:replaced` by a rename, as every writer does, or `:in-place`, the inode kept too, as
   where the filesystem gave a freed one out again."
  [m how from to]
  (let [f     (clutch/clutches-file m)
        mtime (fs/last-modified-time f)
        text  (slurp f)
        new   (str/replace text from to)
        tmp   (str f ".other")]
    (assert (and (not= text new) (= (count text) (count new))))
    (if (= :in-place how)
      (spit f new)
      (do (spit tmp new)
          (fs/set-last-modified-time tmp mtime)
          (fs/move tmp f {:replace-existing true :atomic-move true})))
    (fs/set-last-modified-time f mtime)
    (assert (= mtime (fs/last-modified-time f)))))

(deftest a-list-replaced-at-the-same-size-and-time-is-read-as-it-stands
  (with-machine
    (fn [m]
      (clutch/register! {:name "mothership" :band [9000 9099]} m)
      (clutch/register! {:name "aa" :band [9100 9199]} m)
      (is (= ["mothership" "aa"] (map :name (#'clutch/clutches-in m))) "read, so cached")
      (change-unseen! m :replaced "\"aa\"" "\"bb\"")
      (is (= ["mothership" "bb"] (map :name (#'clutch/clutches-in m))))
      (is (= :name-taken (refusal #(clutch/check-registration! {:name "bb" :band [9200 9299]} m)))))))

(deftest a-writer-of-the-list-loses-no-update-it-cannot-tell-by-the-file
  (doseq [how [:replaced :in-place]
          [what write! wrote?]
          [["register!" #(clutch/register! {:name "cc" :band [9200 9299]} %)
            (fn [r] (some #(= "cc" (:name %)) (:clutches r)))]
           ["claim-source!" (fn [m] (with-redefs [clutch/current (constantly [:clutch {:name "mothership" :machine m}])]
                                      (clutch/claim-source! {:slack-channel "C9"})))
            (fn [r] (= "mothership" (get (:sources r) {:slack-channel "C9"})))]
           ["add-remote!" #(clutch/add-remote! {:host "devbox" :machine "/nido/machine"} %)
            (fn [r] (seq (:remotes r)))]
           ["move-away!" #(clutch/move-away! "dd" nil %)
            (fn [r] (= ["dd"] (:departed r)))]]]
    (testing (str what " after a change " (name how))
      (with-machine
        (fn [m]
          (clutch/register! {:name "mothership" :band [9000 9099] :sources #{{:slack-channel "C1"}}} m)
          (clutch/register! {:name "dd" :band [9100 9199]} m)
          (#'clutch/clutches-in m)
          (change-unseen! m how "\"C1\"" "\"C2\"")
          (write! m)
          (let [r (edn/read-string (slurp (clutch/clutches-file m)))]
            (is (wrote? r) "its own update is there")
            (is (= "mothership" (get (:sources r) {:slack-channel "C2"})) "and the other's")
            (is (nil? (get (:sources r) {:slack-channel "C1"})) "not written over")))))))
