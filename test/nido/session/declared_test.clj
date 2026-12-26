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
            [nido.session.declared :as declared]))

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
    (cond (= "inspect" (second argv)) {:exit 0 :out (if (running?) "true pgvector/pgvector:0.8.7-pg18\n" "false x\n") :err ""}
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
        where {:clutch "b" :project "brian"}]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly home)]
        (is (= ["pg"] (declared/release! (runtime-stub calls :running? (constantly false)) where decl "s1" state))
            "never thrown")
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
                (is (some #(str/includes? % "could not be read") @said))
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
                          (declared/services-up! call {:clutch "b" :project "brian"}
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

(deftest an-advance-builds-its-image-before-it-takes-the-services-lock
  ;; A build waits for its Job's admission; an admitted start waits on the lock. Held together the
  ;; two could wait for each other.
  (let [seen (atom [])]
    (with-redefs [declared/ensure-image!     (fn [& _] (swap! seen conj :image))
                  declared/with-services-lock (fn [_ _] (swap! seen conj :lock) {})]
      (declared/advance! (fn [_ _] {:exit 0 :out ""}) {:clutch "c" :project "p"}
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
