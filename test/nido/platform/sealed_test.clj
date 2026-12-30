(ns nido.platform.sealed-test
  "What a link a Job leaves where nido writes can change: nothing on the clutch's control volume. A
   directory stands for the volume (`sealed/*volume*`); every case leaves the link a Job would, then
   has nido write as it does."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.source.start-failures :as start-failures]
            [nido.core.turn :as turn]
            [nido.metrology.store :as metrology]
            [nido.platform.admission :as admission]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]
            [nido.platform.sealed :as sealed]
            [nido.platform.test-slot :as test-slot]
            [nido.platform.vcs-guard :as vcs-guard]
            [nido.session.declared :as declared]
            [nido.ui.side-chat :as side-chat]))

(defn- with-volume
  "`f` of a scratch directory, whose ctl/ is the control volume."
  [f]
  (let [d (str (fs/canonicalize (fs/create-temp-dir {:prefix "sealed-"})))]
    (try (fs/create-dirs (str d "/ctl"))
         (binding [sealed/*volume* (str d "/ctl")
                   runtime/*image-records* (str d "/ctl/images")]
           (with-redefs [runtime/aside-file   (constantly (str d "/ctl/upgrades/aside.edn"))
                         runtime/origin-store (str d "/ctl/origin.git")]
             (f d)))
         (finally (fs/delete-tree d {:force true})))))

(defn- id [c] (str "sha256:" (str/join (repeat 64 c))))
(def ^:private held (fn [argv & _] {:exit 0 :out (last argv)}))
(defn- tried [f] (try (f) (catch Exception _ nil)))

(defn- astray
  "Write `text` as any of nido's processes may, in place, through a link a Job left to `target`."
  [d target text]
  (let [l (str d "/link-" (random-uuid))]
    (fs/create-sym-link l target)
    (tried #(spit l text))))

(defn- git! [dir & args]
  (let [r (launch/call! (into ["git" "-C" (str dir) "-c" "user.name=a" "-c" "user.email=a@x" "-c" "commit.gpgSign=false"] args) {:timeout-ms 30000})]
    (when-not (= 0 (:exit r)) (throw (ex-info (str (:err r)) {:args args})))
    (str/trim (:out r))))

(def ^:private no-maintenance
  "What every git call in nido's runtime is given (`vcs-guard/program-settings`) that keeps a fetch from
   starting a detached `git maintenance`, which writes in the store while it is sealed. This process is
   guarded only where the suite runs in that runtime."
  (let [pairs (for [{:keys [key value]} vcs-guard/program-settings :when (#{"gc.auto" "maintenance.auto"} key)] [key value])]
    (assert (= 2 (count pairs)) "the guard names both settings")
    (vcs-guard/config-env pairs)))

(defn- call! [argv opts] (launch/call! argv (update opts :env merge no-maintenance)))

(defn- repo! [dir text]
  (fs/create-dirs dir)
  (git! dir "init" "-q" "-b" "main")
  (spit (str dir "/bb.edn") (pr-str text))
  (git! dir "add" "bb.edn")
  (git! dir "commit" "-q" "-m" text)
  (git! dir "rev-parse" "HEAD"))

(deftest a-link-changes-nothing-kept-on-the-control-volume
  (with-volume
    (fn [d]
      (testing "which content id an image is"
        (runtime/record-image! "k" (id "a"))
        (let [f (str (#'runtime/record-file "k"))]
          (astray d f (id "b"))
          (is (= (id "a") (runtime/recorded-image held "k")))
          (astray d (str (#'runtime/record-file "new")) (id "b"))
          (is (nil? (runtime/recorded-image held "new")) "nor is a record made that was not there"))
        (runtime/record-image! "k" (id "c"))
        (is (= (id "c") (runtime/recorded-image held "k")) "and nido still replaces its own"))
      (testing "what an upgrade recorded"
        (#'runtime/write-releases! {:current (id "a")})
        (#'runtime/write-aside! {:id "u" :roles [:core]})
        (astray d (runtime/releases-file) (pr-str {:current (id "b")}))
        (astray d (runtime/aside-file) (pr-str {:roles [:gate]}))
        (is (= {:current (id "a")} (#'runtime/read-releases)))
        (is (= [:core] (:roles (#'runtime/read-aside))))
        (#'runtime/settle-aside! :core)
        (is (nil? (#'runtime/read-aside)) "and it is forgotten once settled")))))

(deftest a-link-changes-nothing-in-the-store-a-release-is-built-from
  (with-volume
    (fn [d]
      (let [real (str d "/real") jobs (str d "/jobs") store (str d "/ctl/origin.git")
            landed (repo! real "landed") planted (repo! jobs "a Job's")
            fetch! #(runtime/fetch-origin! call!)
            alternate (str store "/objects/info/alternates")]
        (git! real "tag" "release/1")
        (with-redefs [runtime/origin-url (constantly real)]
          (is (nil? (fetch!)))
          (testing "no file or directory of it can be written, what git made it with included"
            (is (= [] (for [f (file-seq (fs/file store))
                            :when (some #(str/ends-with? (str %) "WRITE") (fs/posix-file-permissions f))]
                        (str (fs/relativize store f))))))
          (let [conf (slurp (str store "/config"))]
            (astray d (str store "/config") (str conf "[url \"" jobs "\"]\n\tinsteadOf = " real "\n"))
            (astray d (str store "/refs/heads/main") (str planted "\n"))
            (astray d alternate (str jobs "/.git/objects\n"))
            (astray d (str store "/hooks/reference-transaction") "#!/bin/sh\n")
            (is (= conf (slurp (str store "/config"))))
            (is (not (fs/exists? alternate)))
            (is (not (fs/exists? (str store "/hooks/reference-transaction")))))
          (is (= landed (runtime/origin-commit call! nil)))
          (testing "and a fetch still takes what origin gained, moved and dropped"
            (spit (str real "/x") "2") (git! real "add" "x") (git! real "commit" "-q" "-m" "2")
            (git! real "tag" "-d" "release/1") (git! real "tag" "release/2")
            (is (nil? (fetch!)))
            (is (= (git! real "rev-parse" "HEAD") (runtime/origin-commit call! nil)))
            (is (= "release/2" (str/trim (:out (call! ["git" (str "--git-dir=" store) "tag"] {:timeout-ms 30000}))))))
          (testing "nor while a fetch runs, when git must write there: what is there it replaces, never writes in place"
            (let [head (slurp (str store "/HEAD")) during (atom 0)]
              (spit (str real "/x") "3") (git! real "commit" "-q" "-am" "3")
              (is (nil? (runtime/fetch-origin!
                         (fn [argv opts]
                           (when (some #{"fetch"} argv)
                             (swap! during inc)
                             (doseq [f ["HEAD" "config" "refs/heads/main" "nido-fetch.succeeded"]]
                               (is (fs/exists? (str store "/" f)))
                               (astray d (str store "/" f) "{:cpu 1}")))
                           (call! argv opts)))))
              (is (= 1 @during))
              (is (= head (slurp (str store "/HEAD"))))
              (is (= (git! real "rev-parse" "HEAD") (runtime/origin-commit call! nil)))
              (is (int? (:succeeded (runtime/origin-fetched))))
              (is (nil? (fetch!)) "and the next one runs")))
          (testing "what is exported to be built is sealed too, and can be deleted"
            (let [dest (str d "/ctl/exports/u")]
              (is (nil? (runtime/export-origin! call! landed dest)))
              (astray d (str dest "/bb.edn") "a Job's")
              (astray d (str dest "/added.clj") "a Job's")
              (is (= "\"landed\"" (slurp (str dest "/bb.edn"))))
              (is (not (fs/exists? (str dest "/added.clj"))))
              (fs/delete-tree dest {:force true})
              (is (not (fs/exists? dest))))))))))

(deftest the-first-fetch-finds-the-store-as-sealed-as-any-later-one
  (with-volume
    (fn [d]
      (let [real   (str d "/real") store (str d "/ctl/origin.git") landed (repo! real "landed")
            kept   #(for [f (mapcat (fn [n] (file-seq (fs/file store n))) ["config" "hooks" "info" "objects/info"])
                          :when (some (fn [p] (str/ends-with? (str p) "WRITE")) (fs/posix-file-permissions f))]
                      (str (fs/relativize store f)))
            seen   (atom nil)
            fetch! #(runtime/fetch-origin! (fn [argv opts]
                                             (when (some #{"fetch"} argv) (reset! seen (vec (kept))))
                                             (call! argv opts)))
            fetched? #(= [nil landed []] [(fetch!) (runtime/origin-commit call! nil) @seen])
            gone!  #(fs/delete-tree store {:force true})]
        (with-redefs [runtime/origin-url (constantly real)]
          (is (fetched?) (str "made and fetched into at once, what could be written: " @seen))
          (testing "one a kill left before it was sealed"
            (gone!)
            (call! ["git" "init" "-q" "--bare" store] {:timeout-ms 30000})
            (is (fetched?) (str @seen)))
          (testing "one a kill left half made is made anew"
            (doseq [left [[] ["HEAD"] ["HEAD" "config"]]]
              (gone!)
              (fs/create-dirs (str store "/hooks"))
              (doseq [f left] (spit (str store "/" f) ""))
              (is (fetched?) (str left @seen))))
          (testing "and what a kill left of a making is gone after the next"
            (gone!)
            (is (thrown? Exception (runtime/fetch-origin! (fn [argv opts] (call! argv opts) (throw (ex-info "killed" {}))))))
            (is (not (fs/exists? store)) "none stands under its name before it is whole")
            (fs/create-dirs (str store ".making-x/hooks"))
            (is (fetched?))
            (is (= ["origin.git" "origin.git.lock"] (sort (map fs/file-name (fs/list-dir (str d "/ctl"))))))))))))

(deftest a-directory-in-a-files-place-takes-no-write
  ;; the file was put into that directory, and the write was lost unsaid
  (with-volume
    (fn [d]
      (let [f (str d "/w/f") in (str d "/in")]
        (doseq [write! [#(sealed/write-new! f "x") #(sealed/write-below! (str d "/w") f "x")]]
          (fs/create-dirs f) (fs/create-dirs in)
          (is (thrown? Exception (write!)))
          (is (= [] (vec (fs/list-dir f))))
          (fs/delete f)
          (fs/create-sym-link f in)
          (write!)
          (is (= "x" (slurp f)))
          (is (not (fs/sym-link? f)) "the link is replaced")
          (is (= [] (vec (fs/list-dir in))))
          (fs/delete f))))))

(deftest a-tree-is-sealed-and-deleted-through-no-link
  ;; nido's own tree holds links to brian's live skills, whose files lost their write bits
  (with-volume
    (fn [d]
      (let [live (str d "/live") t (str d "/ctl/exports/t") modes #(mapv (fn [f] (fs/posix->str (fs/posix-file-permissions (str live f)))) ["" "/s.md" "/k" "/k/x.sh"])]
        (fs/create-dirs (str live "/k")) (fs/create-dirs (str t "/a"))
        (doseq [f [(str live "/s.md") (str live "/k/x.sh") (str t "/a/f")]] (spit f "x"))
        (fs/create-sym-link (str t "/skills") live)
        (fs/create-sym-link (str t "/a/s.md") (str live "/s.md"))
        (let [was (modes)]
          (sealed/seal-tree! t)
          (is (= was (modes)))
          (is (= ["r-xr-xr-x" "r--r--r--"] (mapv #(fs/posix->str (fs/posix-file-permissions (str t %))) ["/a" "/a/f"])))
          (fs/delete-tree t {:force true})
          (is (not (fs/exists? t)))
          (is (= was (modes)) "nor when it is deleted")
          (is (= "x" (slurp (str live "/k/x.sh")))))))))

(deftest what-a-run-leaves-behind-is-swept-through-no-link
  (with-volume
    (fn [d]
      (let [home (str d "/home") old (str home "/runtime/verbs/0123456789ab") live (str d "/live")]
        (fs/create-dirs old) (fs/create-dirs live) (spit (str live "/kept") "x")
        (fs/create-sym-link (str old "/l") live)
        (fs/set-last-modified-time old (java.nio.file.attribute.FileTime/fromMillis 0) {:nofollow-links true})
        (runtime/sweep! (fn [& _] {:exit 0 :out "" :err ""}) home)
        (is (not (fs/exists? old)))
        (is (fs/exists? (str live "/kept")))))))

(deftest an-attempts-usage-is-written-through-no-link
  (with-volume
    (fn [d]
      (with-redefs [core/nido-root (constantly d)
                    enclosure/sample (fn [& _] {:usage {:cpu-ms {:value 7}}})
                    launch/cgroup-pid-refusals (constantly 3)]
        (let [dir (#'launch/attempt-dir "ws/agent-1" 1) other (str d "/HEAD")]
          (fs/create-dirs dir)
          (spit other "ref: refs/heads/main")
          (fs/create-sym-link (fs/path dir "usage.edn") other)
          (is (= 7 (get-in (#'launch/retain-usage! dir {:id "e"}) [:cpu-ms :value])))
          (is (= "ref: refs/heads/main" (slurp other)))
          (is (= 7 (get-in (launch/kept-record "ws/agent-1" 1) [:usage :cpu-ms :value])) "and kept all the same")
          (fs/create-sym-link (fs/path dir "pid-refusals-after") other)
          (#'launch/keep-pid-refusals! dir "pid-refusals-after")
          (is (= "ref: refs/heads/main" (slurp other)))
          (is (= "3" (slurp (fs/file dir "pid-refusals-after")))))))))

(deftest writers-of-one-sealed-directory-take-turns
  (with-volume
    (fn [d]
      (let [f #(str d "/ctl/images/" %)]
        (run! deref (mapv #(future (sealed/store! (f %) %)) (range 24)))
        (is (= (mapv str (range 24)) (mapv #(slurp (f %)) (range 24))))
        (is (= "r-x------" (fs/posix->str (fs/posix-file-permissions (str d "/ctl/images")))))))))

(deftest a-file-rendered-into-a-worktree-follows-no-link
  (with-volume
    (fn [d]
      ;; as it is while one of nido's own is written: open. What is asked here is where the write goes
      (let [wt (str d "/wt") rec (str d "/rec") ctl (str d "/ctl/origin.git")
            render! #(declared/write-config! {:config {%1 %2}} {} wt rec)]
        (fs/create-dirs wt) (fs/create-dirs ctl) (spit (str ctl "/config") "nido's")
        (testing "in place of a directory: refused, and nothing there is moved aside either"
          (fs/create-sym-link (str wt "/cfg") ctl)
          (is (thrown-with-msg? Exception #"a link" (render! "cfg/config" "a Job's")))
          (is (= ["config"] (mapv fs/file-name (fs/list-dir ctl))))
          (is (= "nido's" (slurp (str ctl "/config")))))
        (testing "in place of a file that is not there yet"
          (fs/create-sym-link (str wt "/new") (str ctl "/hook"))
          (render! "new" "text")
          (is (not (fs/exists? (str ctl "/hook"))))
          (is (= "text" (slurp (str wt "/new")))))
        (testing "in place of a file whose text a Job says nido rendered"
          (let [r (#'declared/rendered-file rec (fs/path wt "again"))]
            (fs/create-dirs (fs/parent r)) (spit (str r) "nido's")
            (fs/create-sym-link (str wt "/again") (str ctl "/config"))
            (render! "again" "a Job's")
            (is (= "nido's" (slurp (str ctl "/config"))))))
        (testing "in place of the record of what was rendered"
          (let [r (#'declared/rendered-file rec (fs/path wt "plain"))]
            (fs/create-sym-link (str r) (str ctl "/config"))
            (render! "plain" "a Job's")
            (is (= "nido's" (slurp (str ctl "/config"))))))
        (testing "a plain path is written, its directories made, and nothing of the write is left"
          (render! "a/b/c.txt" "text")
          (is (= "text" (slurp (str wt "/a/b/c.txt"))))
          (is (empty? (fs/glob wt "**backup-tmp" {:hidden true}))))
        (is (thrown-with-msg? Exception #"is not below" (render! "../out" "text")))))))

(deftest a-turns-files-and-a-standard-input-follow-no-link
  (with-volume
    (fn [d]
      (let [target (str d "/ctl/target") reset! #(spit target "nido's")]
        (reset!)
        (testing "the files an executor names for a turn"
          (let [root (fs/file d "work")
                jdir (#'turn/job-dir root "w" "j")
                adir (#'turn/attempt-dir jdir 1)
                said (atom nil)
                run! (fn [] (with-redefs-fn {#'turn/submit-outcome! (fn [_ _ _ _ o] (clojure.core/reset! said o))
                                             #'launch/start-attempt! (fn [& _] {:started false :refused :host-refused :because "no"})}
                              #(#'turn/launch! {:root root :default-deadline-ms 1000 :live (atom {})
                                                :executors {:x {:launch (fn [{:keys [dir]}] {:argv ["true"] :env {} :files {(str dir "/prompt") "a Job's"}})}}
                                                :default-executor :x}
                                               "w" {:id "j" :attempt 1 :spec {}})))]
            (fs/create-dirs adir)
            (fs/create-sym-link (fs/path adir "prompt") target)
            (run!)
            (is (= "nido's" (slurp target)))
            (is (= "a Job's" (slurp (fs/file adir "prompt"))) (str "it is written all the same: " @said))
            (fs/delete-tree adir)
            (fs/create-dirs (str d "/ctl/dir"))
            (fs/create-sym-link adir (str d "/ctl/dir"))
            (tried run!)
            (is (empty? (fs/list-dir (str d "/ctl/dir"))))))
        (testing "an Attempt's standard input"
          (with-redefs [core/nido-root (constantly (str d "/home"))]
            (binding [launch/*recorder* {:attempt (fn [_] {:recorded :committed :committed-at 1})
                                         :owner   (fn [_] {:recorded :committed :committed-at 1})}]
              (let [f (#'launch/file-in (#'launch/attempt-dir "in" 1) "stdin")]
                (fs/create-dirs (fs/parent f))
                (fs/create-sym-link f target)
                (let [s (launch/start-attempt! {:id "in" :attempt 1 :argv ["cat"] :stdin "a Job's"}
                                               (enclosure/make {:kind :job :id "in"} :job {}))]
                  (is (:started s) (pr-str s))
                  (is (= {:ended :exited :exit 0} (launch/await-outcome! s)))
                  (is (= "a Job's" (:stdout (launch/kept-record "in" 1))) "and is what the program reads"))
                (is (= "nido's" (slurp target)))))))))))

(deftest a-name-a-job-can-guess-leads-no-write-astray
  (with-volume
    (fn [d]
      (let [target (str d "/ctl/target")
            seen! (fn [what link write! f]
                    (testing what
                      (spit target "nido's")
                      (fs/create-dirs (fs/parent link))
                      (fs/create-sym-link link target)
                      (write!)
                      (is (= "nido's" (slurp target)))
                      (is (and (fs/regular-file? f {:nofollow-links true}) (pos? (fs/size f))) "and it is written")))]
        (let [f (str d "/home/releases.edn")]
          (seen! "a record of the runtime's" (str f ".tmp") #(#'runtime/write-whole! f {:a 1}) f))
        (let [f (str d "/home/kept.edn")]
          (seen! "a kept failure" (str f ".tmp") #(#'start-failures/write-kept! f #{"a"}) f))
        (let [f (str (#'metrology/agents-unread-file (str d "/m")))]
          (seen! "what the :agents passes could not read" (str f ".tmp") #(metrology/keep-agents-unread! (str d "/m") {:paths #{"a"}}) f))
        (binding [admission/*root* (constantly (str d "/adm"))]
          (seen! "an admission's record" (str d "/adm/i.edn.tmp") #(#'admission/write-record! {:id "i"}) (str d "/adm/i.edn")))
        (binding [test-slot/*root* (constantly (str d "/slot"))]
          (seen! "the test slot's" (str d "/slot/i.edn.tmp") #(#'test-slot/write-record! {:id "i"}) (str d "/slot/i.edn")))
        (with-redefs-fn {#'side-chat/log-file (constantly (fs/path d "chat" "anchor.log"))}
          (fn [] (seen! "a chat's log" (str d "/chat/anchor.log.next") #(#'side-chat/append! "c" :started {:path "/"}) (str d "/chat/anchor.log"))))))))

(deftest what-a-job-wrote-is-read-through-no-link-and-from-no-pipe
  (with-volume
    (fn [d]
      (let [f (str d "/out") other (str d "/environ")]
        (is (nil? (sealed/read-text f)) "none there")
        (spit f "caf\u00e9 au lait")
        (is (= "caf\u00e9 au lait" (sealed/read-text f)))
        (is (= "au lait" (sealed/read-text f 6)) "from a byte on")
        (is (= "" (sealed/read-text f 600)))
        (is (= "caf\u00e9 au lait" (sealed/read-text f 0 13)) "of as many bytes as are allowed")
        (is (thrown-with-msg? Exception #"more than 12 bytes" (sealed/read-text f 0 12)))
        (spit other "TOKEN=t")
        (fs/delete f)
        (fs/create-sym-link f other)
        (is (thrown-with-msg? Exception #"a link" (sealed/read-text f)))
        (fs/delete f)
        (launch/call! ["mkfifo" f] {:timeout-ms 5000})
        (is (= "no file" (deref (future (try (sealed/read-text f) (catch Exception e (re-find #"no file" (ex-message e))))) 5000 :held)))
        (testing "nor is one put there right after it was looked at waited for without end"
          (binding [sealed/*read-ms* 300]
            (with-redefs [fs/regular-file? (constantly true)]
              (is (= "300 ms" (deref (future (try (sealed/read-text f) (catch Exception e (re-find #"300 ms" (ex-message e))))) 5000 :held))))))))))

(deftest an-interrupted-caller-still-reads-and-writes
  ;; what an interrupted caller ends its Attempt by is read and kept here
  (let [dir (fs/create-temp-dir {:prefix "sealed-interrupt"}) f (str dir "/spec.edn")]
    (try
      ;; nothing asserted in between: a report ends an interrupt
      (.interrupt (Thread/currentThread))
      (let [read  (try (sealed/write-new! f "{:enclosure 1}") (sealed/read-text f) (catch Throwable t t))
            still (Thread/interrupted)]
        (is (= "{:enclosure 1}" read))
        (is (true? still) "and the interrupt is still the caller's"))
      (finally (Thread/interrupted) (fs/delete-tree dir)))))

(deftest an-attempts-output-is-not-another-files
  ;; a Job that puts a link where its output is kept had the core read, as the Job's words, what the
  ;; core can read and the Job cannot
  (with-volume
    (fn [d]
      (with-redefs [core/nido-root (constantly d)]
        (let [dir (#'launch/attempt-dir "ws/agent-1" 1) other (str d "/credential")]
          (fs/create-dirs dir)
          (spit other "7")
          (doseq [n ["out" "err" "exit" "usage.edn" "pid-refusals"]] (fs/create-sym-link (fs/path dir n) other))
          (let [r (launch/kept-record "ws/agent-1" 1)]
            (is (= [nil nil {} nil] ((juxt :stdout :stderr :usage :forks-refused) r)))
            (is (= #{"out" "err" "usage.edn" "pid-refusals"} (set (map :file (:unreadable r)))) "and it says which")))))))
