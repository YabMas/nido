(ns nido.session.declared-test
  "A project's services as its session.edn declares them: templates, names, the argv a project
   service starts with, what a session reads of them, its config, and provisioning once."
  (:require [babashka.fs :as fs]
            [babashka.process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.core]
            [nido.platform.enclosure.container :as container]
            [nido.platform.runtime :as runtime]
            [nido.session.declared :as declared]
            [nido.test.containers :as containers]))

;; image records go where a test may write, never the control volume's path
(use-fixtures :each
  (fn [t] (let [d (str (fs/create-temp-dir {:prefix "image-records-"}))]
            (try (binding [runtime/*image-records* d] (t)) (finally (fs/delete-tree d))))))

(def ^:private decl
  {:services
   [{:name :pg :scope :project :image "pgvector/pgvector:0.8.7-pg18"
     :env {"POSTGRES_USER" "user"} :command ["postgres" "-c" "file_copy_method=clone"]
     :data "/var/lib/postgresql" :memory "1g" :port 5432
     :session {:provision [["psql" "-c" "CREATE DATABASE \"{{session.id}}\""]]
               :release ["psql" "-c" "DROP DATABASE \"{{session.id}}\""]
               :exports {:host "{{service.host}}" :db "{{session.id}}"}}}
    {:name :docs :scope :project :build {:repo "/r" :commit "abc"} :image "docs:{{build.commit}}"}
    {:name :repl :scope :session :port 7888 :command "bb nrepl-server 0.0.0.0:7888"}
    {:name :app :scope :session :port 8000 :exports {:url "http://{{service.host}}:8000"}}]})

(deftest a-session-id-is-a-database-identifier-one-name-to-one-id
  (let [id (declared/session-id "Feat/X-1")]
    (is (re-matches #"feat_x_1_[0-9a-f]{8}" id))
    (is (re-matches #"[a-z_][a-z0-9_]*" id) "unquoted, a database takes it"))
  (is (re-matches #"s_42_fix_[0-9a-f]{8}" (declared/session-id "42-fix")))
  (is (<= (+ 5 (count (declared/session-id (apply str (repeat 80 "a"))))) 63)
      "with a declaration's `_test` it still fits Postgres' 63")
  (testing "review2 #3: names that fold alike are two ids"
    (is (not= (declared/session-id "feat/x") (declared/session-id "feat-x")))
    (is (not= (declared/session-id "feat_x") (declared/session-id "Feat_X")))
    (is (not= (declared/session-id (str (apply str (repeat 50 "a")) "1"))
              (declared/session-id (str (apply str (repeat 50 "a")) "2")))
        "names alike up to the cut")
    (is (not= (str (declared/session-id "x") "_test") (declared/session-id (str (declared/session-id "x") "_test")))
        "no session's id is another's with the suffix a declaration adds")))

(deftest a-template-binds-every-name-or-throws-naming-it
  (is (= "a s1 \\ $1" (declared/render "a {{ session.id }} \\ $1" {"session.id" "s1"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\{\{nope\}\}" (declared/render "{{nope}}" {})))
  (is (= {:a ["x" 1]} (declared/render-all {:a ["{{v}}" 1]} {"v" "x"}))))

(deftest only-a-declared-scope-is-the-runtimes
  (is (= ["pg (postgresql)"] (declared/built-in-kinds {:services [{:type :postgresql :name :pg}]})))
  (is (= [] (declared/built-in-kinds decl)))
  (is (= [] (declared/built-in-kinds {:services []})) "a project with no services is valid")
  (is (= [:pg :docs] (map :name (declared/of-scope decl :project)))))

(deftest a-project-service-runs-labelled-on-the-clutch-network-with-its-pin
  (let [s    (first (:services decl))
        argv (declared/service-argv {:clutch "b" :project "brian"} s "pgvector/pgvector:0.8.7-pg18")
        pairs (fn [flag] (keep (fn [[a b]] (when (= a flag) b)) (partition 2 1 argv)))]
    (is (= ["nido-b-brian-pg"] (pairs "--name") (pairs "--hostname")))
    (is (= ["nido-b"] (pairs "--network")))
    (is (= ["pg.brian"] (pairs "--network-alias")))
    (is (= #{"nido.clutch=b" "nido.role=service" "nido.service=brian/pg" "nido.pin=pgvector/pgvector:0.8.7-pg18"
             "nido.ref=pgvector/pgvector:0.8.7-pg18"}
           (set (pairs "--label"))))
    (is (= ["type=volume,src=nido-b-brian-pg-data,dst=/var/lib/postgresql"] (pairs "--mount")))
    (is (= ["nido-b-brian-pg-data"] (runtime/data-volumes "b" {"brian" {:services [s]}}))
        "the volume a clutch taken down with its volumes removes")
    (is (not-any? #(re-find #"signer|gpgSign|JJ_CONFIG" (str %)) argv) "a service commits nothing: it is told of no signer")
    (is (= ["1g"] (pairs "--memory") (pairs "--memory-swap")))
    (is (= ["pgvector/pgvector:0.8.7-pg18" "postgres" "-c" "file_copy_method=clone"] (take-last 4 argv)))
    (is (= "docs:abc" (declared/image-of "brian" (second (:services decl)))) "a build's image names its pinned commit")))

(deftest a-session-reads-each-service-by-name
  (is (= {"services.pg.host" "pg.brian" "services.pg.db" (declared/session-id "s1")
          "services.repl.host" "nido-b-brian-s1" "services.repl.port" "7888"
          "services.app.host" "nido-b-brian-s1" "services.app.port" "8000"
          "services.app.url" "http://nido-b-brian-s1:8000"}
         (into {} (declared/session-exports decl "brian" "s1" "nido-b-brian-s1")))))

(deftest config-renders-into-the-worktree
  (let [wt (str (fs/create-temp-dir))]
    (try
      (let [vars {"services.pg.db" "s1"}
            [edn-file txt-file] (declared/write-config! {:config {"conf/local.edn" {:db "{{services.pg.db}}"}
                                                                  "x.txt" "db={{services.pg.db}}"}}
                                                        vars wt)]
        (is (str/starts-with? (slurp edn-file) ";; AUTO-GENERATED by nido"))
        (is (= {:db "s1"} (edn/read-string (slurp edn-file))))
        (is (= "db=s1" (slurp txt-file))))
      (finally (fs/delete-tree wt)))))

(defn- runtime-stub
  "A runtime call recording each argv: the service's container runs while `running?` holds, and a
   step whose argv contains `fail-on` fails."
  [calls & {:keys [running? fail-on] :or {running? (constantly true)}}]
  (fn [argv _]
    (swap! calls conj argv)
    (cond (containers/whose? argv)    {:exit 0 :out (str/join "\t" [(last argv) "b" "service" "" (str/replace (last argv) #"^nido-b-brian-" "brian/")])}
          (= "inspect" (second argv)) {:exit 0 :out (if (running?) "true pgvector/pgvector:0.8.7-pg18\n" "false x\n") :err ""}
          (and fail-on (some #(str/includes? (str %) fail-on) argv)) {:exit 1 :out "" :err "boom"}
          :else {:exit 0 :out "" :err ""})))

(defn- execs [calls] (filterv #(= "exec" (second %)) calls))

(deftest a-copy-is-provisioned-once-and-released-every-time
  (let [state (str (fs/create-temp-dir))
        calls (atom [])
        call  (runtime-stub calls)
        sid   (declared/session-id "s1")
        where {:clutch "b" :project "brian"}]
    (try
      (is (= ["pg"] (declared/provision! call where decl "s1" state)))
      (is (= [(container/own-exec :works "docker" "nido-b-brian-pg" ["psql" "-c" (str "CREATE DATABASE \"" sid "\"")] {})] (execs @calls)))
      (is (= [] (declared/provision! call where decl "s1" state)) "a later up makes no second copy")
      (reset! calls [])
      (is (= ["pg"] (declared/release! call where decl "s1" state)))
      (is (= [(container/own-exec :works "docker" "nido-b-brian-pg" ["psql" "-c" (str "DROP DATABASE \"" sid "\"")] {})] (execs @calls)))
      (reset! calls [])
      (is (= ["pg"] (declared/release! call where decl "s1" state))
          "review2 #4: a release runs whatever was recorded — its release is idempotent")
      (finally (fs/delete-tree state)))))

(deftest a-provision-that-fails-partway-is-undone-and-the-next-up-provisions-again
  (let [state (str (fs/create-temp-dir))
        calls (atom [])
        decl2 (assoc-in decl [:services 0 :session :provision]
                        [["psql" "-c" "CREATE DATABASE \"{{session.id}}\""]
                         ["psql" "-c" "GRANT-STEP {{session.id}}"]])
        where {:clutch "b" :project "brian"}]
    (try
      (is (thrown? Exception (declared/provision! (runtime-stub calls :fail-on "GRANT-STEP") where decl2 "s1" state)))
      (is (some #(some (fn [a] (str/includes? (str a) "DROP DATABASE")) %) (execs @calls))
          "the step that failed is followed by the release, so no half-made copy is left")
      (reset! calls [])
      (is (= ["pg"] (declared/provision! (runtime-stub calls) where decl2 "s1" state)) "the next up provisions again")
      (testing "a provision a kill cut short is undone before the next one"
        (spit (str (fs/path state "provisioned-pg")) (pr-str {:state :started :container "nido-b-brian-pg"
                                                               :release [["psql" "-c" "DROP DATABASE \"x\""]]}))
        (reset! calls [])
        (is (= ["pg"] (declared/provision! (runtime-stub calls) where decl2 "s1" state)))
        (is (= ["psql" "-c" "DROP DATABASE \"x\""] (take-last 3 (first (execs @calls)))) "the recorded release first"))
      (finally (fs/delete-tree state)))))

(deftest a-release-whose-service-does-not-run-is-owed-to-its-next-up
  (let [state (str (fs/create-temp-dir))
        home  (str (fs/create-temp-dir))
        calls (atom [])
        said  (atom [])
        where {:clutch "b" :project "brian" :log #(swap! said conj %)}]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (is (= ["pg"] (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state))
            "never thrown")
        (is (some #(str/includes? % (str "remove " (#'declared/owed-file where "pg" (declared/session-id "s1")))) @said)
            "with the file that records it")
        (is (empty? (execs @calls)) "nothing is run in a container that does not run")
        (is (= 1 (count (fs/list-dir (fs/path home "runtime" "owed-releases" "b" "brian")))) "it is owed")
        (reset! calls [])
        (is (= [(declared/session-id "s1")] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
        (is (= [(container/own-exec :works "docker" "nido-b-brian-pg" ["psql" "-c" (str "DROP DATABASE \"" (declared/session-id "s1") "\"")] {})]
               (execs @calls)) "paid once the service answers")
        (is (empty? (fs/list-dir (fs/path home "runtime" "owed-releases" "b" "brian")))))
      (finally (fs/delete-tree state) (fs/delete-tree home)))))

;; what a read of a container answers where it told nothing of the container
(def ^:private unread-answers
  [{:exit 1 :err "Error response from daemon: nido gate: container nido-b-brian-pg could not be read, so nothing was done to it: the runtime answered 500"}
   {:exit 1 :err "Error response from daemon: nido gate: container nido-b-brian-pg is not one the gate acts on"}
   {:exit 1 :err "Cannot connect to the Docker daemon"}
   {:timed-out true}])

(defn- unread-stub
  "`runtime-stub`, whose every look at a container answers `res`."
  [calls res]
  (let [call (runtime-stub calls)]
    (fn [argv opts] (if (= "inspect" (second argv)) (do (swap! calls conj argv) res) (call argv opts)))))

(deftest a-service-that-could-not-be-read-is-not-taken-for-a-stopped-or-gone-one
  (let [where {:clutch "b" :project "brian"}
        sid   (declared/session-id "s1")]
    (doseq [res unread-answers]
      (testing (pr-str res)
        (let [state (str (fs/create-temp-dir))
              home  (str (fs/create-temp-dir))
              calls (atom [])
              said  (atom [])
              owed  (fs/path home "runtime" "owed-releases" "b" "brian" (str "pg--" sid ".edn"))]
          (try
            (with-redefs [nido.platform.core/nido-home (constantly home)]
              (testing "a release is owed, said as unread, and paid once the service can be read"
                (is (= ["pg"] (declared/release! (unread-stub calls res) (assoc where :log #(swap! said conj %)) decl "s1" state)))
                (is (empty? (execs @calls)))
                (is (fs/exists? owed))
                (is (some #(and (str/includes? % "could not be read") (str/includes? % (str "remove " owed))) @said))
                (is (not-any? #(str/includes? % "does not run") @said))
                (is (= [sid] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
                (is (not (fs/exists? owed))))
              (testing "a bring-up throws, and starts or makes no container"
                (reset! calls [])
                (with-redefs [declared/service-image! (fn [& _] "sha256:x")]
                  (is (thrown-with-msg? Exception #"nido-b-brian-pg could not be read"
                                        (declared/services-up! (unread-stub calls res) where
                                                               {:services [(first (:services decl))]}))))
                (is (not-any? #(#{"run" "start" "exec"} (second %)) @calls))))
            (finally (fs/delete-tree state) (fs/delete-tree home))))))))

(deftest a-wait-outlives-a-look-that-could-not-be-read
  (let [svc {:name "worker" :container "nido-b-brian-worker"}]
    (testing "one failed look does not end the wait"
      (let [answers (atom [{:timed-out true} {:exit 0 :out "true x\n"}])
            call    (fn [_ _] (let [a (first @answers)] (swap! answers rest) a))]
        (is (true? (declared/await-healthy! call {} svc 5000)))))
    (testing "where the last look still could not be read, that is what is said, without the container's name"
      (let [e (try (declared/await-healthy! (fn [_ _] (second unread-answers)) {}
                                            (assoc svc :container "nido-b-brian-pg") 0)
                   (catch Exception e e))]
        (is (str/includes? (ex-message e) "could not be read"))
        (is (not (str/includes? (ex-message e) "nido-b-brian-pg")))
        (is (= {:service "worker" :line "its container could not be read"} (:unhealthy (ex-data e))))))))

(deftest a-release-with-no-declaration-releases-what-was-recorded
  (let [state (str (fs/create-temp-dir))
        calls (atom [])
        where {:clutch "b" :project "brian"}]
    (try
      (spit (str (fs/path state "provisioned-oldpg")) (pr-str {:state :done :container "nido-b-brian-oldpg"
                                                               :release [["psql" "-c" "DROP DATABASE \"y\""]]}))
      (is (= ["oldpg"] (declared/release! (runtime-stub calls) where {} "s1" state)))
      (is (= [(container/own-exec :works "docker" "nido-b-brian-oldpg" ["psql" "-c" "DROP DATABASE \"y\""] {})] (execs @calls)))
      (finally (fs/delete-tree state)))))

(deftest a-container-on-another-image-is-refused-naming-the-advance
  (let [call (fn [argv _]
               (cond (= ["image" "inspect"] (take 2 (rest argv))) {:exit 0 :out (str "sha256:" (apply str (repeat 64 "a")))}
                     (= "inspect" (second argv)) {:exit 0 :out "true pgvector/pgvector:0.8.6-pg18\n"}
                     :else {:exit 0 :out ""}))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bb nido:service:advance :project brian pg"
                          (declared/services-up! (containers/owned call "service" "brian/pg") {:clutch "b" :project "brian"}
                                                 {:services [(first (:services decl))]})))))

(deftest a-builds-steps-run-as-one-job-and-the-image-is-built-from-what-it-left
  (let [jobs  (atom [])
        calls (atom [])
        home  (str (fs/create-temp-dir))
        run   (fn [argv opts] (swap! jobs conj [argv opts]) {:exit 0 :out "" :err ""})
        built (atom false)
        call  (fn [argv _] (swap! calls conj argv)
                (cond (= "buildx" (second argv)) (do (reset! built true) {:exit 0 :out ""})
                      (and @built (= ["docker" "image" "inspect" "-f" "{{.Id}}" "docs:abc"] argv))
                      {:exit 0 :out (str "sha256:" (apply str (repeat 64 "d")))}
                      (= ["docker" "image" "inspect"] (take 3 argv)) {:exit 1 :err "No such image"}
                      (= "inspect" (second argv)) {:exit 1 :err "No such object"}
                      :else {:exit 0 :out "true docs:abc"}))
        where {:clutch "b" :project "brian" :run-job run}]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)
                    declared/await-healthy! (fn [& _] true)]
        (declared/services-up! call where {:services [(second (:services decl))]})
        (let [[[argv {:keys [dir]}]] @jobs]
          (is (= 1 (count @jobs)) "the export and every step are one Job")
          (is (= ["sh" "-c"] (take 2 argv)))
          (is (str/includes? (last argv) "git -C '/r' archive 'abc' | tar -x -C"))
          (is (str/starts-with? dir (str home "/runtime/build/")) "on the home volume, which the build reads too")
          (is (some #(= ["docker" "buildx" "build" "--load" "-q" "--label" "nido.build=service" "-t" "docs:abc" dir] %) @calls)
              "the image is built from the Job's tree")
          (is (not-any? #(= "git" (first %)) @calls) "no step runs in the caller's own process")
          (is (not (fs/exists? dir)) "and the tree is removed after")))
      (finally (fs/delete-tree home)))))

(deftest a-persons-own-config-file-is-kept-aside-before-the-first-render
  ;; review2 #10: the old :config-file had :backup? true; an up overwrote local.edn whole
  (let [wt (str (fs/create-temp-dir))
        d  {:config {"local.edn" {:db "{{services.pg.db}}"}}}]
    (try
      (spit (str (fs/path wt "local.edn")) "{:mine true}")
      (declared/write-config! d {"services.pg.db" "a"} wt)
      (is (= "{:mine true}" (slurp (str (fs/path wt "local.edn.nido-backup")))))
      (declared/write-config! d {"services.pg.db" "b"} wt)
      (is (= "{:mine true}" (slurp (str (fs/path wt "local.edn.nido-backup")))) "nido's own render is never kept as one")
      (is (= {:db "b"} (edn/read-string (slurp (str (fs/path wt "local.edn"))))))
      (finally (fs/delete-tree wt)))))

(deftest nidos-own-render-of-a-string-config-is-not-taken-for-a-persons
  ;; r4-sessions N6 / r5-sessions N6: a string file carries no marker, so each change of its
  ;; rendering moved nido's own previous one aside as a person's
  (let [wt  (str (fs/create-temp-dir))
        rec (str (fs/create-temp-dir))
        d   {:config {"x.env" "DB={{services.pg.db}}"}}]
    (try
      (declared/write-config! d {"services.pg.db" "a"} wt rec)
      (declared/write-config! d {"services.pg.db" "b"} wt rec)
      (is (= "DB=b" (slurp (str (fs/path wt "x.env")))))
      (is (not (fs/exists? (fs/path wt "x.env.nido-backup"))) "nido's own earlier render is not backed up")
      (spit (str (fs/path wt "x.env")) "DB=mine")
      (declared/write-config! d {"services.pg.db" "c"} wt rec)
      (is (= "DB=mine" (slurp (str (fs/path wt "x.env.nido-backup")))) "a person's edit still is")
      (testing "a person's second edit is kept beside the first, never over it (r6-sessions N3)"
        (spit (str (fs/path wt "x.env")) "DB=mine-again")
        (declared/write-config! d {"services.pg.db" "d"} wt rec)
        (is (= "DB=mine" (slurp (str (fs/path wt "x.env.nido-backup")))))
        (is (= "DB=mine-again" (slurp (str (fs/path wt "x.env.nido-backup.2")))))
        (is (= "DB=d" (slurp (str (fs/path wt "x.env"))))))
      (finally (fs/delete-tree wt) (fs/delete-tree rec)))))

(defn- runtime-ignores
  "The patterns the runtime image installs as its system excludes file (/etc/nido/gitignore), read
   off resources/runtime/Dockerfile's printf of it."
  []
  (let [line (some #(when (str/includes? % "> /etc/nido/gitignore") %)
                   (str/split-lines (slurp "resources/runtime/Dockerfile")))
        body (second (re-find #"printf '([^']*)'" (str line)))]
    (remove str/blank? (str/split (str/replace (str body) "\\n" "\n") #"\n"))))

(deftest every-backup-a-config-write-leaves-is-ignored-in-the-runtime
  ;; r7-sessions I1: a person's second edit went to <path>.nido-backup.2, which `*.nido-backup`
  ;; did not match, so jj snapshotted it into the session's change. Every name write-config! can
  ;; leave is ignored by the excludes file the runtime installs.
  (let [wt  (str (fs/create-temp-dir))
        rec (str (fs/create-temp-dir))
        ex  (str (fs/create-temp-file))
        d   {:config {"local.edn" {:db "{{services.pg.db}}"} "x.env" "DB={{services.pg.db}}"}}
        git (fn [& args] (apply babashka.process/shell {:dir wt :out :string :err :string :continue true}
                                "git" "-c" (str "core.excludesFile=" ex) args))]
    (try
      (spit ex (str/join "\n" (runtime-ignores)))
      (is (some #{"*.nido-backup*"} (runtime-ignores)) "the image ignores every numbered backup")
      (git "init" "-q")
      (doseq [n ["a" "b" "c"]]
        (doseq [f ["local.edn" "x.env"]] (spit (str (fs/path wt f)) (str "mine-" n)))
        (declared/write-config! d {"services.pg.db" n} wt rec))
      (let [left (->> (fs/list-dir wt) (map (comp str fs/file-name)) (filter #(str/includes? % ".nido-backup")) sort)]
        (is (= ["local.edn.nido-backup" "local.edn.nido-backup.2" "local.edn.nido-backup.3"
                "x.env.nido-backup" "x.env.nido-backup.2" "x.env.nido-backup.3"] left))
        (doseq [f left]
          (is (zero? (:exit (git "check-ignore" "-q" f))) (str f " is ignored"))))
      (finally (fs/delete-tree wt) (fs/delete-tree rec) (fs/delete-if-exists ex)))))

(deftest a-release-that-fails-partway-stays-owed-and-the-next-provision-pays-it-first
  ;; r4-sessions I2: a failed release threw before the copy's record went, so the next up took the
  ;; (dropped) copy as made and never provisioned again; and the verb that released it was wedged.
  (let [state (str (fs/create-temp-dir))
        home  (str (fs/create-temp-dir))
        calls (atom [])
        where {:clutch "b" :project "brian"}
        sid   (declared/session-id "s1")]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (is (= ["pg"] (declared/provision! (runtime-stub calls) where decl "s1" state)))
        (is (= ["pg"] (declared/release! (runtime-stub calls :fail-on "DROP") where decl "s1" state))
            "never thrown")
        (is (not (fs/exists? (fs/path state "provisioned-pg"))) "the copy is no longer recorded as made")
        (is (fs/exists? (fs/path home "runtime" "owed-releases" "b" "brian" (str "pg--" sid ".edn"))) "it is owed")
        (testing "a provision while the release still fails is refused, naming it"
          (is (thrown-with-msg? Exception #"owed and failed again"
                                (declared/provision! (runtime-stub calls :fail-on "DROP") where decl "s1" state))))
        (testing "once the release can be made, the next provision makes it first, then the copy"
          (reset! calls [])
          (is (= ["pg"] (declared/provision! (runtime-stub calls) where decl "s1" state)))
          (is (= [(str "DROP DATABASE \"" sid "\"") (str "CREATE DATABASE \"" sid "\"")]
                 (mapv last (execs @calls))))
          (is (empty? (fs/list-dir (fs/path home "runtime" "owed-releases" "b" "brian"))))))
      (finally (fs/delete-tree state) (fs/delete-tree home)))))

(deftest a-project-service-runs-by-the-content-id-its-reference-first-resolved-to
  ;; r4-core 6 / r4-sessions I7: a service ran by tag, so a CI build tagging that name changed what
  ;; the next container of it ran, over the project's data.
  (let [ids   (atom {"pgvector/pgvector:0.8.7-pg18" (str "sha256:" (apply str (repeat 64 "1")))})
        calls (atom [])
        rec   (declared/ref-record "pgvector/pgvector:0.8.7-pg18")
        call  (fn [argv _]
                (swap! calls conj argv)
                (cond
                  (= ["image" "inspect" "-f" "{{.Id}}"] (take 4 (rest argv)))
                  (if-let [id (or (get @ids (last argv)) (when (re-matches #"sha256:[0-9a-f]{64}" (last argv)) (last argv)))]
                    {:exit 0 :out (str id "\n")} {:exit 1 :err "No such image"})
                  (= ["image" "inspect"] (take 2 (rest argv))) {:exit (if (get @ids (last argv)) 0 1) :out ""}
                  (= ["image" "tag"] (take 2 (rest argv))) (do (swap! ids assoc (last argv) (nth argv 3)) {:exit 0 :out ""})
                  (= "inspect" (second argv)) {:exit 1 :err "No such object"}
                  :else {:exit 0 :out ""}))
        where {:clutch "b" :project "brian"}
        svc   {:services [(dissoc (first (:services decl)) :session)]}
        runs  #(filterv (fn [a] (= "run" (second a))) @calls)]
    (binding [nido.platform.runtime/*image-records* (str (babashka.fs/create-temp-dir))]
     (with-redefs [declared/await-healthy! (fn [& _] true)]
      (declared/services-up! call where svc)
      (is (= (str "sha256:" (apply str (repeat 64 "1"))) (nido.platform.runtime/recorded-image call rec))
          "the reference's content is recorded, on the control volume")
      (testing "a build retagging even nido's own name for the record (BuildKit's /grpc) changes nothing"
        (swap! ids assoc rec (str "sha256:" (apply str (repeat 64 "7"))))
        (is (= (str "sha256:" (apply str (repeat 64 "1"))) (nido.platform.runtime/recorded-image call rec))))
      (is (= (str "sha256:" (apply str (repeat 64 "1"))) (nth (first (runs)) (- (count (first (runs))) 4)))
          "and the container runs that id, not the tag")
      (testing "a CI build tagging the reference afterwards changes nothing nido runs"
        (swap! ids assoc "pgvector/pgvector:0.8.7-pg18" (str "sha256:" (apply str (repeat 64 "6"))))
        (reset! calls [])
        (declared/services-up! call where svc)
        (is (= (str "sha256:" (apply str (repeat 64 "1"))) (nth (first (runs)) (- (count (first (runs))) 4)))))
      (testing "a person's advance resolves it anew"
        (reset! calls [])
        (is (= (str "sha256:" (apply str (repeat 64 "6"))) (:id (declared/advance! call where svc "pg")))))))))

(deftest service-images-are-built-one-at-a-time-in-a-clutch
  ;; the image build is no Job, so nothing else holds two projects' builds apart
  (let [home  (str (fs/create-temp-dir))
        held  (atom [])
        build (fn [project]
                (#'declared/build-image!
                 (fn [argv _]
                   (when (= "buildx" (second argv))
                     (swap! held conj (:label (nido.platform.lock/holder "service-image-b"))))
                   {:exit 0 :out ""})
                 {:clutch "b" :project project :run-job (fn [_ _] {:exit 0})}
                 {:repo "/r" :commit "abc"} (str project ":abc") (fn [_])))]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (build "p") (build "q")
        (is (= ["image p:abc" "image q:abc"] @held) "each under the clutch's one lock")
        (is (nil? (nido.platform.lock/holder "service-image-b")) "given up after"))
      (finally (fs/delete-tree home)))))

(deftest an-advance-builds-its-image-before-it-takes-the-services-lock
  ;; A build waits for its Job's admission; an admitted start waits on the lock. Held together the
  ;; two could wait for each other.
  (let [seen (atom [])]
    (with-redefs [declared/ensure-image!     (fn [& _] (swap! seen conj :image))
                  declared/with-services-lock (fn [_ _] (swap! seen conj :lock) {})]
      (declared/advance! (containers/owned (fn [_ _] {:exit 0 :out ""}) "service" "p/pg") {:clutch "b" :project "p"}
                         {:services [{:name "pg" :scope :project :image "x:1"}]} "pg"))
    (is (= [:image :lock] @seen))))

(deftest a-service-is-reported-by-a-run-of-this-bring-up
  ;; r11-sessions N2: the last run that ended was quoted over the one under way, whatever its age
  (let [at    #(.toEpochMilli (java.time.Instant/parse %))
        old   "nido: app starting 2026-12-23T00:00:00Z\nOLD boom\nnido: app exited 1 — again in 3s\n"
        lines #(declared/run-lines "app" % (at "2026-12-24T10:00:00Z"))]
    (is (= ["hung waiting for the database"]
           (lines (str old "nido: app starting 2026-12-24T09:59:50Z\nhung waiting for the database\n")))
        "the run under way")
    (is (= [] (lines (str old "nido: app starting 2026-12-24T09:59:50Z\n"))) "which printed nothing")
    (is (= ["boom"]
           (lines (str old "nido: app starting 2026-12-24T10:00:01Z\nboom\nnido: app exited 1 — again in 3s\n"
                       "nido: app starting 2026-12-24T10:00:05Z\nwarming up\n")))
        "one that keeps exiting is reported by the run that ended")))

(deftest what-acts-on-a-services-container-leaves-one-that-is-anothers
  (let [n     "nido-b-brian-pg"
        whose {:id "i1" :clutch "b" :role "session" :of "brian/pg"}
        held  (atom {n whose})
        calls (atom [])
        home  (str (fs/create-temp-dir))
        state (str (fs/create-temp-dir))
        where {:clutch "b" :project "brian"}
        pg    {:services [(first (:services decl))]}
        call  (containers/runtime held calls)]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)
                    declared/service-image! (fn [& _] "sha256:x")
                    declared/ensure-image! (fn [& _] nil)
                    declared/await-healthy! (fn [& _] true)]
        (doseq [act [#(declared/services-up! call where pg) #(declared/advance! call where pg "pg")]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is session brian/pg of clutch b, not service brian/pg" (act))))
        (is (= ["pg"] (declared/release! call where pg "s1" state)))
        (is (= 1 (count (fs/glob home "**/pg--*.edn"))) "its release is owed to the service's own container"))
      (is (= {n whose} @held))
      (is (= [] (remove #(= "inspect" (second %)) @calls)))
      (finally (run! fs/delete-tree [home state])))))

(deftest a-copy-made-under-an-earlier-declaration-is-released-as-it-was-made-and-as-declared-now
  (let [home  (str (fs/create-temp-dir)) state (str (fs/create-temp-dir)) calls (atom [])
        where {:clutch "b" :project "brian"}
        of    (fn [suffix] {:services [{:name :pg :scope :project :image "x:1"
                                        :session {:provision [["make" (str "{{session.id}}_" suffix)]]
                                                  :release ["drop" (str "{{session.id}}_" suffix)]}}]})
        sid   (declared/session-id "s1")
        drops #(into [] (comp (map (partial take-last 2)) (filter (comp #{"drop"} first)) (map second)) (execs @calls))
        both  [(str sid "_old") (str sid "_new")]]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (declared/provision! (runtime-stub calls) where (of "old") "s1" state)
        (testing "its service stopped: both are owed, and a later release owes no less"
          (reset! calls [])
          (declared/release! (runtime-stub calls :running? (constantly false)) where (of "new") "s1" state)
          (declared/release! (runtime-stub calls :running? (constantly false)) where (of "new") "s1" state)
          (is (= [] (drops)))
          (is (= [sid] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
          (is (= both (drops))))
        (testing "its service running"
          (declared/provision! (runtime-stub calls) where (of "old") "s1" state)
          (reset! calls [])
          (is (= ["pg"] (declared/release! (runtime-stub calls) where (of "new") "s1" state)))
          (is (= both (drops)))))
      (finally (run! fs/delete-tree [home state])))))

(deftest a-release-that-can-no-longer-run-holds-neither-the-declared-one-nor-the-next-up-back
  (let [home (str (fs/create-temp-dir)) state (str (fs/create-temp-dir)) calls (atom []) said (atom [])
        where {:clutch "b" :project "brian" :log #(swap! said conj %)}
        of    (fn [verb] {:services [{:name :pg :scope :project :image "x:1"
                                      :session {:provision [["make" "{{session.id}}"]]
                                                :release [[verb "{{session.id}}"] [verb "{{session.id}}_role"]]}}]})
        sid   (declared/session-id "s1")
        owed  (str (fs/path home "runtime" "owed-releases" "b" "brian" (str "pg--" sid ".edn")))
        ran   #(let [r (mapv (partial take-last 2) (execs @calls))] (reset! calls []) r)
        old   ["olddrop" sid] new ["newdrop" sid] role ["newdrop" (str sid "_role")] made ["make" sid]
        dead  (runtime-stub calls :fail-on "olddrop")
        says  (fn [] (let [s @said] (reset! said []) (some #(str/includes? % (str "remove " owed)) s)))]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (declared/provision! dead where (of "olddrop") "s1" state)
        (ran)
        (testing "each is tried, and only the one that failed is owed"
          (declared/release! dead where (of "newdrop") "s1" state)
          (is (= [old new role] (ran)))
          (is (= [[old ["olddrop" (str sid "_role")]]] (:releases (edn/read-string (slurp owed)))))
          (is (says) "with what to remove where it never can be made"))
        (testing "the next up makes the copy again, the declared release made"
          (is (= ["pg"] (declared/provision! dead where (of "newdrop") "s1" state)))
          (is (= [old new role made] (ran)))
          (is (says)))
        (testing "and that copy is not taken by the old release, should it run after all"
          (is (= [] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
          (is (= [] (ran)))
          (is (fs/exists? owed)))
        (testing "until its own release, which makes the old one with it"
          (declared/release! (runtime-stub calls) where (of "newdrop") "s1" state)
          (is (= [old ["olddrop" (str sid "_role")] new role] (ran)))
          (is (not (fs/exists? owed))))
        (testing "a provision cut short under the old declaration is undone the same way"
          (spit (str (fs/path state "provisioned-pg")) (pr-str {:state :started :container "nido-b-brian-pg" :release [old]}))
          (is (= ["pg"] (declared/provision! dead where (of "newdrop") "s1" state)))
          (is (= [old new role made] (ran))))
        (testing "where the declared one fails too, no copy is made, and the file is named"
          (declared/release! dead where (of "newdrop") "s1" state)
          (ran)
          (is (thrown-with-msg? Exception (re-pattern (java.util.regex.Pattern/quote (str "remove " owed)))
                                (declared/provision! (runtime-stub calls :fail-on "drop") where (of "newdrop") "s1" state)))
          (is (not-any? #{made} (ran)))))
      (finally (run! fs/delete-tree [home state])))))

(deftest an-owed-release-is-never-made-while-its-session-gets-a-copy
  (let [home (str (fs/create-temp-dir)) state (str (fs/create-temp-dir)) calls (atom [])
        where {:clutch "b" :project "brian"} stub (runtime-stub calls)
        paying (promise) go (promise)
        slow  (fn [argv opts] (when (= "exec" (second argv)) (deliver paying true) @go) (stub argv opts))]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state)
        (let [payer (future (#'declared/pay-owed-releases! slow where "pg"))
              _     @paying
              up    (future (declared/provision! stub where decl "s1" state))]
          (is (= :waits (deref up 300 :waits)))
          (deliver go true)
          (is (= [(declared/session-id "s1")] @payer))
          (is (= ["pg"] @up))
          (is (str/includes? (last (last (execs @calls))) "CREATE DATABASE") "the copy is made last")))
      (finally (deliver go true) (run! fs/delete-tree [home state])))))

;; ── a command whose end nobody saw ─────────────────────────────────────────────

(defn- exec-id [c] (apply str (repeat 64 c)))

(defn- outliving
  "`runtime-stub` over a container whose run and commands under way are `rt`'s ({:start :execs}): a command whose
   argv holds `slow` goes on there while its caller gets `(answer)`."
  [calls rt slow answer & opts]
  (let [stub (apply runtime-stub calls opts)]
    (fn [argv o]
      (cond (some #(str/includes? (str %) "ExecIDs") argv)
            {:exit 0 :out (str "true id " (:start @rt) "\t" (if-let [e (seq (:execs @rt))] (str "[\"" (str/join "\",\"" e) "\"]") "null") "\n")}
            (and (= "exec" (second argv)) (some #(str/includes? (str %) slow) argv))
            (do (swap! calls conj argv) (swap! rt update :execs conj (exec-id "a")) (answer))
            :else (stub argv o)))))

(defn- with-homes [f]
  (let [home (str (fs/create-temp-dir)) state (str (fs/create-temp-dir))]
    (try (with-redefs [nido.platform.core/nido-home (constantly home)] (f home state))
         (finally (run! fs/delete-tree [home state])))))

(def ^:private pg-decl {:services [(first (:services decl))]})

(deftest a-release-not-seen-to-end-holds-every-other-command-on-that-copy-back-until-it-is-over
  (doseq [[how answer] {"its deadline ran out"      (constantly {:timed-out true})
                        "its client was ended"      (constantly {:exit 143 :err ""})
                        "it lost the runtime"       (constantly {:exit 1 :err "error during connect: EOF"})
                        "the runtime went"          (constantly {:exit 255 :err ""})
                        "nido was stopped meanwhile" #(throw (ex-info "stopped" {}))}
          [over end!] {"it ended" #(swap! % assoc :execs #{(exec-id "c")})
                       "its container was started again" #(swap! % assoc :start "t2")}]
    (testing (str how ", then " over)
      (with-homes
        (fn [_ state]
          (let [calls (atom []) said (atom []) rt (atom {:start "t1" :execs #{}})
                where {:clutch "b" :project "brian" :log #(swap! said conj %)}
                call  (outliving calls rt "DROP" answer)
                well  (outliving calls rt "nothing" answer)
                ran   #(let [r (mapv last (execs @calls))] (reset! calls []) r)
                sid   (declared/session-id "s1")]
            (declared/provision! well where decl "s1" state)
            (ran)
            (try (declared/release! call where decl "s1" state) (catch Exception _ nil))
            (is (= [(str "DROP DATABASE \"" sid "\"")] (ran)))
            (testing "while it may run"
              (swap! rt update :execs conj (exec-id "b"))
              (is (= [] (#'declared/pay-owed-releases! well where "pg")))
              (is (thrown-with-msg? Exception #"may still run in nido-b-brian-pg: wait for it, or end it with docker restart nido-b-brian-pg"
                                    (declared/provision! well where decl "s1" state)))
              (declared/release! well where decl "s1" state)
              (is (= [] (ran)) "neither a new copy nor another release")
              (is (some #(str/includes? % "docker restart nido-b-brian-pg") @said)))
            (end! rt)
            (is (= ["pg"] (declared/provision! well where decl "s1" state)))
            (is (= [(str "DROP DATABASE \"" sid "\"") (str "CREATE DATABASE \"" sid "\"")] (ran)))))))))

(deftest what-the-clutchs-gate-says-for-a-runtime-that-did-not-answer-is-no-end
  (doseq [[err over?] {"unable to upgrade to tcp, received 502" false
                       "Error response from daemon: nido gate: the runtime closed the connection without an answer" false
                       "Error response from daemon: nido gate: exec 5f0c could not be read, so nothing was done to it: the runtime did not answer" false
                       "Error response from daemon: nido gate: container i1 could not be read, so nothing was done to it: the runtime answered 500" false
                       "Error response from daemon: nido gate: the runtime did not say which clutches it holds, so whose a name is cannot be told: ask again" false
                       "Error response from daemon: nido gate: the clutch's gate answers only a container of its clutch on its API network" false
                       ;; refused before it was started
                       "unable to upgrade to tcp, received 403" true
                       "Error response from daemon: nido gate: container i1 is not one the gate acts on" true
                       "Error response from daemon: No such container: i1" true
                       "psql: error: could not connect" true}]
    (testing err
      (with-homes
        (fn [_ state]
          (let [calls (atom []) rt (atom {:start "t1" :execs #{}}) where {:clutch "b" :project "brian"}
                call  (outliving calls rt "DROP" (constantly {:exit 1 :out "" :err err}))
                mark  (str (#'declared/owed-file where "pg" (declared/session-id "s1")) ".running")]
            (declared/release! call where decl "s1" state)
            (is (= over? (not (fs/exists? mark))))
            (reset! calls [])
            (is (= [] (#'declared/pay-owed-releases! call where "pg")) "it stays owed")
            (is (= (if over? 1 0) (count (execs @calls))) "tried again beside none that may still run")))))))

(deftest a-release-cut-off-between-its-commands-is-made-at-the-services-next-bring-up
  (doseq [cut ["DROP" "ROLE"]]
    (with-homes
      (fn [_ state]
        (let [calls (atom []) rt (atom {:start "t1" :execs #{}}) where {:clutch "b" :project "brian"}
              two   (assoc-in pg-decl [:services 0 :session :release] [["psql" "DROP"] ["psql" "ROLE"]])
              stops (outliving calls rt cut #(throw (ex-info "stopped" {})))
              well  (outliving calls rt "nothing" nil)
              f     (#'declared/owed-file where "pg" (declared/session-id "s1"))
              up!   #(with-redefs [declared/service-image! (fn [& _] "pgvector/pgvector:0.8.7-pg18") declared/await-healthy! (constantly true)]
                       (reset! calls [])
                       (declared/services-up! well where two)
                       (mapv last (execs @calls)))]
          (declared/provision! well where two "s1" state)
          (is (thrown-with-msg? Exception #"stopped" (declared/release! stops where two "s1" state)))
          (is (= [] (up!)) "not beside the one that may still run")
          (swap! rt assoc :execs #{})
          (is (= ["DROP" "ROLE"] (up!)))
          (is (not-any? fs/exists? [f (str f ".running")]))
          (is (= [] (up!))))))))

(deftest a-bring-up-leaves-a-release-under-way-to-the-destroy-that-makes-it
  (with-homes
    (fn [_ state]
      (let [calls (atom []) stub (runtime-stub calls) where {:clutch "b" :project "brian"} begun (promise) go (promise)
            slow  (fn [argv o] (when (and (= "exec" (second argv)) (not (realized? begun))) (deliver begun true) @go) (stub argv o))
            one   (future (declared/release! slow where decl "s1" state))]
        (try
          @begun
          (is (= [] (deref (future (#'declared/pay-owed-releases! stub where "pg")) 5000 :waits)))
          (is (= [] (execs @calls)))
          (finally (deliver go true)))
        (is (= ["pg"] (deref one 5000 :waits)))
        (is (= 1 (count (execs @calls))))
        (is (not (fs/exists? (#'declared/owed-file where "pg" (declared/session-id "s1")))))))))

(deftest a-list-of-commands-under-way-that-does-not-read-is-not-taken-for-none
  (with-homes
    (fn [_ state]
      (let [calls (atom []) rt (atom {:start "t1" :execs #{}}) where {:clutch "b" :project "brian"}
            call  (outliving calls rt "DROP" (constantly {:timed-out true}))
            says  (fn [tail] (fn [argv o] (if (some #(str/includes? (str %) "ExecIDs") argv) {:exit 0 :out (str "true id t1" tail "\n")} (call argv o))))]
        (declared/release! call where decl "s1" state)
        (reset! calls [])
        (doseq [tail ["" "\t" "\t<no value>" "\t[\"x\"]" "\t{}"]]
          (is (thrown-with-msg? Exception #"may still run" (declared/provision! (says tail) where decl "s1" state)) (pr-str tail))
          (is (= [] (execs @calls))))
        (is (= ["pg"] (declared/provision! (outliving calls (atom {:start "t1" :execs #{}}) "nothing" nil) where decl "s1" state))
            "null is none")))))

(deftest a-declared-release-that-was-made-gives-no-copy-while-an-earlier-one-may-still-run
  (with-homes
    (fn [_ state]
      (let [calls (atom []) rt (atom {:start "t1" :execs #{}}) where {:clutch "b" :project "brian"}
            of    (fn [verb] (assoc-in pg-decl [:services 0 :session] {:provision [["make" "x"]] :release [[verb "x"]]}))
            slow  (outliving calls rt "olddrop" (constantly {:timed-out true}))
            verbs #(let [r (mapv (comp first (partial take-last 2)) (execs @calls))] (reset! calls []) r)]
        (declared/provision! slow where (of "olddrop") "s1" state)
        ;; the service was away when the session went, so both are owed, in this order
        (declared/release! (runtime-stub calls :running? (constantly false)) where (of "newdrop") "s1" state)
        (verbs)
        (is (thrown-with-msg? Exception #"may still run" (declared/provision! slow where (of "newdrop") "s1" state)))
        (is (= ["olddrop"] (verbs)))
        (testing "nor where the earlier one is tried last"
          (swap! rt assoc :execs #{})
          (spit (str (fs/path state "provisioned-pg")) (pr-str {:state :started :container "nido-b-brian-pg" :release [["olddrop" "x"]]}))
          (let [f (#'declared/owed-file where "pg" (declared/session-id "s1"))]
            (spit f (pr-str {:service "pg" :session-id (declared/session-id "s1") :container "nido-b-brian-pg" :releases [[["newdrop" "x"]]]})))
          (is (thrown-with-msg? Exception #"may still run" (declared/provision! slow where (of "newdrop") "s1" state)))
          (is (= ["newdrop" "olddrop"] (verbs))))))))

(deftest a-provision-step-not-seen-to-end-is-undone-only-once-it-is-over
  (with-homes
    (fn [_ state]
      (let [calls (atom []) rt (atom {:start "t1" :execs #{}}) where {:clutch "b" :project "brian"}
            slow (outliving calls rt "CREATE" (constantly {:timed-out true})) well (outliving calls rt "nothing" nil)
            words #(let [r (mapv (comp first (fn [s] (str/split s #" ")) last) (execs @calls))] (reset! calls []) r)]
        (is (thrown-with-msg? Exception #"deadline; .*may still run" (declared/provision! slow where decl "s1" state)))
        (is (= ["CREATE"] (words)) "no undo beside it")
        (is (thrown-with-msg? Exception #"may still run" (declared/provision! well where decl "s1" state)))
        (is (= [] (words)))
        (swap! rt assoc :execs #{})
        (is (= ["pg"] (declared/provision! well where decl "s1" state)))
        (is (= ["DROP" "CREATE"] (words)))))))

(deftest one-sessions-release-that-hangs-holds-no-other-session-back
  (doseq [owed? [false true]]
    (testing (if owed? "one owed already" "one of its own destroy")
      (with-homes
        (fn [home state]
          (let [calls (atom []) stub (runtime-stub calls) where {:clutch "b" :project "brian"}
                hung (promise) go (promise)
                sid   (declared/session-id "s1")
                slow (fn [argv o] (when (and (= "exec" (second argv)) (str/includes? (last argv) sid)) (deliver hung true) @go) (stub argv o))
                soon #(deref (future (%)) 5000 :waits)]
            (when owed? (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state))
            (with-redefs [declared/service-image! (fn [& _] "pgvector/pgvector:0.8.7-pg18") declared/await-healthy! (constantly true)]
              (let [one (future (declared/release! slow where decl "s1" state))]
                (try
                  @hung
                  (is (= [{:name "nido-b-brian-pg" :did :running}] (soon #(declared/services-up! slow where pg-decl))))
                  (is (= ["pg"] (soon #(declared/provision! slow where decl "s2" (str home "/s2")))))
                  (is (= ["pg"] (soon #(declared/release! slow where decl "s2" (str home "/s2")))))
                  (finally (deliver go true)))
                (is (= ["pg"] (deref one 5000 :waits)))))))))))

(deftest a-bring-up-gives-the-releases-owed-of-others-ten-seconds-and-runs-them-outside-the-services-lock
  (with-homes
    (fn [_ state]
      (let [calls (atom []) given (atom []) stub (runtime-stub calls) where {:clutch "b" :project "brian"} locked (atom nil)
            call (fn [argv o] (when (= "exec" (second argv)) (swap! given conj (:timeout-ms o) @locked)) (stub argv o))]
        (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state)
        (with-redefs [declared/service-image! (fn [& _] "pgvector/pgvector:0.8.7-pg18") declared/await-healthy! (constantly true)
                      nido.platform.lock/with-lock* (fn [_ _ _ f] (reset! locked true) (try (f) (finally (reset! locked false))))]
          (declared/services-up! call where pg-decl))
        (is (= 2 (count @given)))
        (is (<= 1000 (first @given) 10000))
        (is (false? (second @given)))))))

(deftest no-release-is-begun-once-a-bring-ups-time-for-them-is-out
  (with-homes
    (fn [_ state]
      (let [calls (atom []) where {:clutch "b" :project "brian"}
            three (assoc-in decl [:services 0 :session :release] [["DROP" "a"] ["DROP" "b"] ["DROP" "c"]])
            slow  (fn [argv o] (when (= "exec" (second argv)) (Thread/sleep 2100)) ((runtime-stub calls) argv o))]
        (declared/release! (runtime-stub calls :running? (constantly false)) where three "s1" state)
        (with-redefs [declared/pay-ms 3000]
          (is (= [] (#'declared/pay-owed-releases! slow where "pg"))))
        (is (= ["a"] (mapv last (execs @calls))))
        (reset! calls [])
        (is (= [(declared/session-id "s1")] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg"))
            "it stays owed, and is made with time enough")))))

(deftest a-record-of-what-is-owed-that-does-not-read-is-kept-by-a-release
  (doseq [fail-on [nil "DROP"]]
    (with-homes
      (fn [_ state]
        (let [calls (atom []) said (atom []) where {:clutch "b" :project "brian" :log #(swap! said conj %)}
              f (#'declared/owed-file where "pg" (declared/session-id "s1"))]
          (fs/create-dirs (fs/parent f))
          (spit f "{:service \"pg\" :rel")
          (is (= ["pg"] (declared/release! (runtime-stub calls :fail-on fail-on) where decl "s1" state)))
          (is (= 1 (count (execs @calls))) "what is known is made")
          (is (= "{:service \"pg\" :rel" (slurp f)))
          (is (some #(and (str/includes? % "does not read") (str/includes? % (str "remove " f))) @said))
          (when fail-on (is (some #(str/includes? % "DROP DATABASE") @said) "and what could not be, said"))
          (is (thrown-with-msg? Exception #"does not read" (declared/provision! (runtime-stub calls) where decl "s1" state))))))))

(deftest a-release-held-for-a-copy-that-was-undone-is-made-at-the-next-bring-up
  (with-homes
    (fn [_ state]
      (let [calls (atom []) where {:clutch "b" :project "brian"}
            of    (fn [verb] (assoc-in pg-decl [:services 0 :session] {:provision [["make" "x"]] :release [[verb "x"]]}))
            verbs #(let [r (mapv (comp first (partial take-last 2)) (execs @calls))] (reset! calls []) r)
            dead  (runtime-stub calls :fail-on "olddrop")
            f     (#'declared/owed-file where "pg" (declared/session-id "s1"))
            both  (fn [argv o] (if (some #{"make"} argv) (do (swap! calls conj argv) {:exit 1 :err "boom"}) (dead argv o)))]
        (declared/provision! dead where (of "olddrop") "s1" state)
        (declared/release! dead where (of "newdrop") "s1" state)
        (verbs)
        (is (thrown-with-msg? Exception #"boom" (declared/provision! both where (of "newdrop") "s1" state)))
        (is (= ["olddrop" "newdrop" "make" "newdrop"] (verbs)) "the copy it was held for is undone")
        (is (not (fs/exists? (fs/path state "provisioned-pg"))))
        (is (= [(declared/session-id "s1")] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
        (is (= ["olddrop"] (verbs)))
        (is (not (fs/exists? f)))
        (testing "and stays held where the undoing failed, since the copy may be there"
          (declared/provision! dead where (of "olddrop") "s1" state)
          (declared/release! dead where (of "newdrop") "s1" state)
          (let [made? (atom false)
                worse (fn [argv o] (cond (some #{"make"} argv) (do (reset! made? true) {:exit 1 :err "boom"})
                                         (and @made? (some #{"newdrop"} argv)) {:exit 1 :err "no"}
                                         :else (dead argv o)))]
            (is (thrown? Exception (declared/provision! worse where (of "newdrop") "s1" state))))
          (is (= [] (#'declared/pay-owed-releases! (runtime-stub calls) where "pg")))
          (is (fs/exists? f)))))))

(deftest a-bring-ups-looks-share-its-time-for-owed-releases
  (with-homes
    (fn [_ state]
      (let [calls (atom []) given (atom []) stub (runtime-stub calls) where {:clutch "b" :project "brian"}
            call  (fn [argv o] (swap! given conj [(second argv) (:timeout-ms o)]) (stub argv o))]
        (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state)
        (is (= [(declared/session-id "s1")] (#'declared/pay-owed-releases! call where "pg")))
        (is (some (comp #{"inspect"} first) @given))
        (is (every? #(<= 1000 (second %) 10000) @given) (pr-str @given))
        (testing "a look the time ran out on leaves the release owed, no command begun"
          (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state)
          (reset! calls [])
          (with-redefs [declared/pay-ms 1500]
            (is (= [] (#'declared/pay-owed-releases!
                       (fn [argv o] (Thread/sleep (long (min 700 (:timeout-ms o)))) (stub argv o)) where "pg"))))
          (is (= [] (execs @calls)))
          (is (fs/exists? (#'declared/owed-file where "pg" (declared/session-id "s1")))))))))

(deftest a-bring-up-says-what-stays-owed-but-not-what-it-had-no-time-to-begin
  (with-homes
    (fn [_ state]
      (let [calls (atom []) said (atom []) stub (runtime-stub calls)
            where {:clutch "b" :project "brian" :log #(swap! said conj %)}
            quiet (dissoc where :log)
            f     (#'declared/owed-file where "pg" (declared/session-id "s1"))
            owe!  #(declared/release! (runtime-stub calls :running? (constantly false)) quiet % "s1" state)
            slow  (fn [argv o] (when (= "exec" (second argv)) (Thread/sleep 2100)) (stub argv o))
            pay   (fn [call ms] (reset! said []) (reset! calls [])
                    (with-redefs [declared/pay-ms ms] (#'declared/pay-owed-releases! call where "pg")))
            tells #(some (fn [s] (and (str/includes? s %) (str/includes? s (str "remove " f)))) @said)]
        (testing "no time to begin it"
          (owe! decl)
          (is (= [] (pay (fn [argv o] (Thread/sleep 700) (stub argv o)) 1500)))
          (is (= [] (execs @calls)))
          (is (= [] @said))
          (is (fs/exists? f)))
        (testing "begun, and its time out before its last command"
          (fs/delete f)
          (owe! (assoc-in decl [:services 0 :session :release] [["DROP" "a"] ["DROP" "b"] ["DROP" "c"]]))
          (is (= [] (pay slow 3000)))
          (is (tells "stays owed")))
        (testing "one that fails, with why where nothing was run"
          (is (= [] (pay (runtime-stub calls :fail-on "DROP") 10000)))
          (is (tells "stays owed"))
          (is (= [] (pay (unread-stub calls {:exit 1 :err "Cannot connect to the Docker daemon"}) 10000)))
          (is (tells "could not be read")))
        (testing "a record that does not read is kept, and said"
          (doseq [text ["{:service \"pg\" :rel" "{}" "[]"]]
            (spit f text)
            (is (= [] (pay stub 10000)))
            (is (tells "does not read") text)
            (is (= text (slurp f)))
            (is (= [] (execs @calls)))))))))

(deftest a-release-runs-in-no-container-that-is-anothers-by-now
  (with-homes
    (fn [_ state]
      (let [calls (atom []) said (atom []) stub (runtime-stub calls) n "nido-b-brian-pg"
            where {:clutch "b" :project "brian" :log #(swap! said conj %)}
            whose (fn [role of id] (fn [argv o]
                                     (if (containers/whose? argv)
                                       (do (swap! calls conj argv)
                                           {:exit 0 :out (str/join "\t" [id "b" role (if (= role "session") of "") (if (= role "service") of "")])})
                                       (stub argv o))))
            f     (#'declared/owed-file where "pg" (declared/session-id "s1"))
            away  (runtime-stub calls :running? (constantly false))
            other (whose "session" "brian/pg" "i1")
            ours  (whose "service" "brian/pg" "i2")]
        (declared/release! away where decl "s1" state)
        (reset! calls [])
        (testing "a bring-up's"
          (is (= [] (#'declared/pay-owed-releases! other where "pg")))
          (is (= [] (execs @calls)))
          (is (fs/exists? f))
          (is (some #(and (str/includes? % "is session brian/pg of clutch b") (str/includes? % (str "remove " f))) @said)))
        (testing "a provision's, nor the copy's own steps"
          (is (thrown-with-msg? Exception #"owed and failed again.*is session brian/pg of clutch b, not service brian/pg" (declared/provision! other where decl "s1" state)))
          (fs/delete f)
          (is (thrown-with-msg? Exception #"is session brian/pg of clutch b" (declared/provision! other where decl "s1" state)))
          (is (= [] (execs @calls))))
        (testing "its own is run in by the id read with its labels"
          (is (= ["pg"] (declared/provision! ours where decl "s1" state)))
          (declared/release! ours where decl "s1" state)
          (is (seq (execs @calls)))
          (is (every? #(and (some #{"i2"} %) (not-any? #{n} %)) (execs @calls))))))))
