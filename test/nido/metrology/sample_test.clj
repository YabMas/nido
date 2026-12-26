(ns nido.metrology.sample-test
  "Every figure the metric catalog names, read by its sampler from a fixture /proc or cgroup tree
   or a recorded tool output (test/fixtures/metrology), with the value expected stated — no live
   host. sample! is exercised over the same fixtures with its tools answered from recordings."
  (:require
   [babashka.fs :as fs]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.metrology.sample :as sut]))

(def ^:private fx "test/fixtures/metrology")
(def ^:private proc-root (str fx "/proc"))
(def ^:private cgroup-root (str fx "/cgroup"))
(defn- recorded [f] (slurp (str fx "/" f)))

(def ^:private run-unit "nido-run-p:ws1-t-1-0123456789abcdef.scope")
(def ^:private svc-unit "nido-service-brian_a-repl-fedcba9876543210.scope")
(def ^:private slices #{"nido-jobs.slice" "nido-sessions.slice"})

(defn- by [points]
  (into {} (map (fn [p] [[(:unit p) (:metric p) (:label p)] p])) points))

(defn- v
  "The value of the series `unit` `metric` — with `label`, where its points carry one."
  ([points unit metric] (v points unit metric nil))
  ([points unit metric label] (:v (get (by points) [unit metric label]))))

(defn- close? [a b] (and (some? a) (< (Math/abs (- (double a) (double b))) 1e-6)))

(def ^:private host (sut/host-points proc-root cgroup-root (recorded "df.txt") 7))
(def ^:private enclosures
  (sut/enclosure-points {"nido-enc-job-0123456789abcdef" {:mem-bytes {:value 3000 :partial true}
                                                          :cpu-pct   {:value 25 :partial true}}
                         "nido-jobs-job:x_0123456789abcdef.slice" {:mem-peak {:value 9 :partial false}
                                                                   :io-rbytes {:value nil :partial true}}}
                        7))

(def ^:private units (sut/unit-points (sut/unit-census cgroup-root) proc-root 7))
(def ^:private jvms (sut/jvm-points proc-root [{:unit "u1" :pid 11 :jstat-out (recorded "jstat-gc-snap.txt")}
                                               {:unit "u1" :pid 12 :jstat-out (recorded "jstat-gc-snap.txt")}
                                               {:unit "u2" :pid 21 :jstat-out (recorded "jstat-gc-snap.txt")}
                                               {:unit "u3" :pid 31 :jstat-out (recorded "jstat-no-hsperfdata.txt")}]
                                    7))
(def ^:private said
  "What a core says of its readings (`nido.core.derivation`)."
  {:at 5 :pid 1 :state :running :position 90 :lag 10 :step-ms {:n 4 :p50-ms 1.5 :p99-ms 15.0 :max-ms 20.0}
   :commit-ms {:n 9 :p50-ms 3.0 :p99-ms 16.0 :max-ms 40.0} :heap-after-collection-mb 2 :resident 12 :evicted 900
   :store-bytes 4096 :halts 1 :cpu-ms 700 :allocated-bytes 8000})
(def ^:private readings (sut/readings-points "nido-core.service" (pr-str said) 7))
(def ^:private pg (sut/pg-points "nido-pg-x.scope" (recorded "psql-test-pg.txt") 7))
(def ^:private dirs
  ;; du.txt records one `du -sk` answer per line, each for the path it names.
  (sut/dir-points (for [l (str/split-lines (recorded "du.txt"))] [(second (str/split l #"\t")) (str l "\n")]) 7))
(def ^:private agent-roots {:claude (str fx "/agents/claude") :codex (str fx "/agents/codex")})
(def ^:private agents (sut/agent-points agent-roots nil 7))

(deftest host-figures-from-proc-and-cgroup
  (testing "CPU time from /proc/stat's cpu line, in USER_HZ"
    (is (close? 12.0 (v host "host" :host/cpu-user-seconds)) "user 1000 + nice 200")
    (is (close? 4.3 (v host "host" :host/cpu-system-seconds)) "system 300 + irq 60 + softirq 70")
    (is (close? 5.0 (v host "host" :host/cpu-iowait-seconds)))
    (is (close? 400.0 (v host "host" :host/cpu-idle-seconds))))
  (testing "load"
    (is (close? 1.5 (v host "host" :host/load1)))
    (is (close? 0.75 (v host "host" :host/load5)))
    (is (close? 0.25 (v host "host" :host/load15))))
  (testing "PSI totals"
    (is (= 111111 (v host "host" :host/psi-cpu-some-us)))
    (is (= 2222 (v host "host" :host/psi-memory-some-us)))
    (is (= 1111 (v host "host" :host/psi-memory-full-us)))
    (is (= 3333 (v host "host" :host/psi-io-some-us)))
    (is (= 444 (v host "host" :host/psi-io-full-us))))
  (testing "memory and swap"
    (is (= (* 16000000 1024) (v host "host" :host/mem-total-bytes)))
    (is (= (* 6000000 1024) (v host "host" :host/mem-available-bytes)))
    (is (= (* 500000 1024) (v host "host" :host/swap-used-bytes)))
    (is (= 77 (v host "host" :host/swap-in-pages)))
    (is (= 88 (v host "host" :host/swap-out-pages))))
  (testing "disk I/O per whole block device; loop devices and partitions are not read"
    (is (= (* 2048 512) (v host "nvme0n1" :disk/read-bytes)))
    (is (= (* 4096 512) (v host "nvme0n1" :disk/write-bytes)))
    (is (= 1234 (v host "nvme0n1" :disk/io-ms)))
    (is (= (* 16 512) (v host "sda" :disk/write-bytes)))
    (is (not-any? #{"loop0" "nvme0n1p1" "sda1"} (map :unit host))))
  (testing "free space from the recorded df output"
    (is (= (* 553334104 1024) (v host "mapper/ubuntu--vg-nido" :disk/free-bytes)))
    (is (= (* 733644800 1024) (v host "mapper/ubuntu--vg-nido" :disk/size-bytes))))
  (is (= 14649 (v host "host" :host/open-fds)))
  (testing "the io controller, from nido.slice's cgroup.controllers"
    (is (= 0 (v host "host" :host/io-controller)) "cpu memory pids: not delegated")
    (is (= 1 (v (sut/host-points proc-root (str fx "/cgroup-io") "" 7) "host" :host/io-controller))
        "cpu io memory pids: delegated")
    (is (nil? (v (sut/host-points proc-root (str fx "/nowhere") "" 7) "host" :host/io-controller))
        "no nido.slice, no source: no point, never a zero"))
  (is (every? #(= 7 (:t %)) host)))

(deftest an-enclosures-usage-is-recorded-under-its-id
  (is (= #{["nido-enc-job-0123456789abcdef" :unit/mem-bytes 3000 true]
           ["nido-enc-job-0123456789abcdef" :unit/cpu-pct 25 true]
           ["nido-jobs-job:x_0123456789abcdef.slice" :unit/mem-peak-bytes 9 nil]}
         (set (map (juxt :unit :metric :v :partial) enclosures)))
      "each figure under the Enclosure's id, partial where the driver said so; a figure it could not read is no point"))

(deftest unit-figures-from-each-units-cgroup
  (is (= (into #{run-unit svc-unit "nido-core.service"} slices) (set (map :unit units)))
      "the job and session slices, the scopes under them and nido's services — nobody else's")
  (testing "a run scope with io.stat"
    (is (= 104857600 (v units run-unit :unit/mem-bytes)))
    (is (= 209715200 (v units run-unit :unit/mem-peak-bytes)))
    (is (= 5000000 (v units run-unit :unit/cpu-usec)))
    (is (= 42 (v units run-unit :unit/pids)))
    (is (= 10 (v units run-unit :unit/psi-cpu-some-us)))
    (is (= 20 (v units run-unit :unit/psi-memory-some-us)))
    (is (= 5 (v units run-unit :unit/psi-memory-full-us)))
    (is (= 30 (v units run-unit :unit/psi-io-some-us)))
    (is (= 6 (v units run-unit :unit/psi-io-full-us))))
  (testing "unit I/O from io.stat: summed over devices, and not partial"
    (is (= 1300 (v units run-unit :unit/io-read-bytes)))
    (is (= 2400 (v units run-unit :unit/io-write-bytes)))
    (is (not-any? :partial (filter #(= run-unit (:unit %)) units))
        "one source: the /proc of its member 103 is not added"))
  (testing "unit I/O without io.stat: /proc/<pid>/io over its live members, marked partial"
    (is (= 5096 (v units svc-unit :unit/io-read-bytes)) "101's 4096 + its child cgroup's 102's 1000")
    (is (= 8216 (v units svc-unit :unit/io-write-bytes)))
    (is (true? (:partial (get (by units) [svc-unit :unit/io-read-bytes nil]))))
    (is (true? (:partial (get (by units) [svc-unit :unit/io-write-bytes nil])))))
  (testing "OOM counters from memory.events: a scope's own, and its slice's, which keeps a kill
            the scope it happened in did not live to be read with"
    (is (= 1 (v units run-unit :unit/oom-events)))
    (is (= 2 (v units run-unit :unit/oom-kills)))
    (is (= 5 (v units "nido-jobs.slice" :unit/oom-kills)))
    (is (nil? (v units svc-unit :unit/oom-kills)) "no memory.events: no point, never a zero"))
  (testing "a figure with no source yields no point"
    (is (= 1073741824 (v units "nido-core.service" :unit/mem-bytes)))
    (is (nil? (v units "nido-core.service" :unit/io-read-bytes)) "no io.stat and no members")
    (is (nil? (v units "nido-core.service" :unit/psi-cpu-some-us)) "no cpu.pressure")))

(deftest jvm-figures-from-recorded-jstat
  (let [kib (fn [& xs] (* 1024 (reduce + xs)))]
    (is (close? (kib 0.0 128821.2 524288.0 2148008.8) (v jvms "u2" :jvm/heap-used-bytes "21")) "S0U + S1U + EU + OU")
    (is (close? (kib 0.0 131072.0 1064960.0 2490368.0) (v jvms "u2" :jvm/heap-capacity-bytes "21")) "S0C + S1C + EC + OC")
    (is (close? (kib 60248.1) (v jvms "u2" :jvm/metaspace-used-bytes "21")) "MU")
    (is (close? 0.731 (v jvms "u2" :jvm/gc-seconds "21")) "GCT")
    (is (= 7 (v jvms "u2" :jvm/threads "21")) "java.threads.live")
    (is (close? 0.731 (v jvms "u1" :jvm/gc-seconds "11")) "two JVMs in one unit are two series, by pid")
    (is (close? 0.731 (v jvms "u1" :jvm/gc-seconds "12")))
    (is (= 7 (v jvms "u1" :jvm/threads "12")))
    (is (nil? (v jvms "u1" :jvm/threads)) "never summed into an unlabelled series")
    (is (every? :label (remove #(= :jvm/live-count (:metric %)) jvms)) "every JVM figure carries its pid")
    (is (not-any? #(= "u3" (:unit %)) jvms) "a JVM without hsperfdata yields no point, never a zero")
    (is (= 2 (v jvms "host" :jvm/live-count)) "pids 101 and 103 run java; a non-pid entry is not counted")))

(deftest pg-figures-from-a-test-pg-clusters-recorded-output
  (is (= 7771827 (v pg "nido-pg-x.scope" :pg/db-size-bytes "postgres")) "one series per database, by name")
  (is (= 23451315 (v pg "nido-pg-x.scope" :pg/db-size-bytes "nido_test_template")))
  (is (= 28694195 (v pg "nido-pg-x.scope" :pg/db-size-bytes "brian_test_brian_ws_1")))
  (is (nil? (v pg "nido-pg-x.scope" :pg/connections "postgres")) "a cluster-wide figure carries no label")
  (is (= 6 (v pg "nido-pg-x.scope" :pg/connections)))
  (is (= 200 (v pg "nido-pg-x.scope" :pg/max-connections)))
  (is (= [] (sut/pg-points "u" "" 7)) "a cluster that refused the login: no point"))

(deftest dir-figures-from-recorded-du
  (is (= (* 4096 1024) (v dirs "/home/u/.nido/review" :dir/size-bytes)))
  (is (= (* 6152 1024) (v dirs "/home/u/.nido/coordinator" :dir/size-bytes)))
  (is (= 0 (v dirs "/home/u/.nido/bin" :dir/size-bytes))))

(deftest a-name-no-line-can-hold-is-measured-as-itself-or-not-at-all
  (let [hex (fn [s] (apply str (map #(format "%02x" (bit-and % 0xff)) (.getBytes ^String s "UTF-8"))))
        odd "a\ndb|postgres"
        pts (sut/pg-points "u.scope" (str "db|" (hex odd) "|123\n" "db|" (hex "postgres") "|7\n") 7)]
    (is (= {odd 123 "postgres" 7} (into {} (map (juxt :label :v) pts)))
        "a newline in a database's name splits no line: postgres's series gains no point of it")
    (is (= {"données" 5} (into {} (map (juxt :label :v) (sut/pg-points "u.scope" (str "db|" (hex "données") "|5") 7))))
        "a name's UTF-8 bytes read back as the name"))
  (let [odd "/home/u/.nido/a\nb"]
    (is (= [{:unit odd :metric :dir/size-bytes :t 7 :v 4096}]
           (sut/dir-points [[odd (str "4\t" odd "\n")]] 7))
        "a directory's size lands under the path asked about, never the truncated line du printed")
    (is (empty? (sut/dir-points [["/x" "du: cannot read\n"]] 7)) "output with no size yields no point"))
  (let [df (fn [out] (filter #(#{:disk/free-bytes :disk/size-bytes} (:metric %))
                             (sut/host-points proc-root cgroup-root out 7)))
        header "Filesystem 1024-blocks Used Available Capacity Mounted on\n"]
    (is (= 2 (count (df (str header "/dev/sda1 100 40 60 40% /home/u\n")))))
    (is (empty? (df (str header "/dev/a\nb 100 40 60 40% /home/u\n")))
        "a device whose name a newline splits is not read as its tail \"b\"")
    (is (empty? (df (str header "my fs 100 40 60 40% /m\n")))
        "a device name with a space is not read as its first word")))

(deftest the-core-s-readings-from-what-it-says-of-them
  (is (= {:readings/lag 10 :readings/step-p99-ms 15.0 :readings/commit-p50-ms 3.0 :readings/commit-p99-ms 16.0
          :readings/heap-after-collection-bytes 2097152 :readings/resident-streams 12 :readings/store-bytes 4096
          :readings/halts 1 :readings/cpu-ms 700 :readings/allocated-bytes 8000}
         (into {} (map (juxt :metric :v)) readings)))
  (is (= #{["nido-core.service" 7]} (set (map (juxt :unit :t) readings))))
  (testing "an old word, half a file or none is no sample"
    (is (= [] (sut/readings-points "u" (pr-str said) 60006)))
    (is (= [] (sut/readings-points "u" "{:at 5 :lag" 7)))
    (is (= [] (sut/readings-points "u" nil 7))))
  (testing "a figure it has not got yet is no point"
    (is (= #{:readings/lag} (set (map :metric (sut/readings-points "u" "{:at 5 :lag 0 :commit-ms nil}" 7)))))))

(deftest every-catalogued-metric-states-its-source-and-is-read-here
  (let [cat (sut/metric-catalog)
        read (set (map :metric (concat host units enclosures readings jvms pg dirs agents
                                       ;; macOS's own host figures, which /proc has no file for
                                       (sut/darwin-host-points "" "" "" "" 7 4.5))))
        labelled (set (keep #(when (:label %) (:metric %)) (concat host units jvms pg dirs agents)))]
    (doseq [[m e] cat]
      (is (#{:host :unit :jvm :pg :dir :agent} (:layer e)) (str m " has a layer"))
      (is (#{:counter :gauge} (:kind e)) (str m " is a counter or a gauge"))
      (is (not (str/blank? (:uom e))) (str m " has a unit of measure"))
      (is (not (str/blank? (:source e))) (str m " has a source"))
      (is (= (contains? labelled m) (some? (:label e)))
          (str m ": the catalog says what its label names exactly when its points carry one")))
    (is (= #{} (set/difference (set (keys cat)) read)) "a catalogued figure no fixture test reads")
    (is (= #{} (set/difference read (set (keys cat)))) "a figure read that the catalog does not name")))

;; ── sample!, over the fixtures, its tools answered from recordings ───────────

(defn- answering
  "A stand-in for the sampler's tool runner: records each argv and env, answers by tool."
  [calls answers]
  (fn [argv & [opts]]
    (swap! calls conj {:argv argv :env (:env opts) :limit-ms (:limit-ms opts)})
    (some (fn [[re out]] (when (re-find re (str/join " " argv)) out)) answers)))

(deftest a-fast-pass-covers-every-unit-its-walk-found
  (let [calls (atom [])]
    (with-redefs [sut/tool (fn [n] n)
                  sut/run (answering calls [[#"^df " (recorded "df.txt")]])]
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/home/u/.nido"})]
        (is (= :fast (:kind r)))
        (is (int? (:at r)))
        (is (= (into #{run-unit svc-unit "nido-core.service"} slices) (:covered r)))
        (is (= (* 553334104 1024) (v (:points r) "mapper/ubuntu--vg-nido" :disk/free-bytes))
            "free space from the df it captured")
        (is (= ["df" "-Pk" "/home/u/.nido"] (:argv (first @calls))))
        (is (= 5000 (:limit-ms (first @calls))) "df runs under its limit"))
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root (str fx "/nowhere") :home "/h"})]
        (is (= #{} (:covered r)) "no nido.slice: the empty set, covered"))
      (with-redefs [fs/list-dir (fn [& _] (throw (java.io.IOException. "Permission denied")))]
        (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h"})]
          (is (= :fast (:failed r)) "a walk that does not complete fails the pass")
          (is (str/includes? (:why r) "Permission denied"))
          (is (not (contains? r :points))))))))

(deftest a-fast-pass-reads-the-units-its-coverage-names
  (let [census (sut/unit-census cgroup-root)
        walks (atom 0)]
    (with-redefs [sut/tool (fn [n] n)
                  sut/run (answering (atom []) [[#"^df " (recorded "df.txt")]])
                  ;; A scope that starts between two walks of the tree is in the second alone.
                  sut/unit-census (fn [_] (if (zero? (dec (swap! walks inc))) (dissoc census run-unit) census))]
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h"})
            measured (set (keep #(when (str/starts-with? (str (namespace (:metric %))) "unit") (:unit %)) (:points r)))]
        (is (= 1 @walks) "one walk of the tree per pass")
        (is (= (into #{svc-unit "nido-core.service"} slices) (:covered r)))
        (is (set/subset? measured (:covered r)) "no point of a unit the pass does not cover")))))

(deftest a-jvm-pass-reads-each-java-under-its-units-name
  (let [calls (atom [])]
    (with-redefs [sut/tool (constantly "jstat")
                  sut/run (answering calls [[#"jstat -gc 101" (recorded "jstat-gc-snap.txt")]
                                            [#"jstat -gc 103" (recorded "jstat-no-hsperfdata.txt")]])]
      (let [r (sut/sample! :jvm {:proc-root proc-root :cgroup-root cgroup-root})]
        (is (= #{svc-unit} (:covered r)) "103 has no hsperfdata: read, but yields nothing")
        (is (= 7 (v (:points r) svc-unit :jvm/threads "101")))
        (is (= 2 (v (:points r) "host" :jvm/live-count)))))))

(deftest a-jvm-in-a-child-cgroup-is-measured-under-its-containing-unit
  (let [tmp (fs/create-temp-dir)
        procs (str tmp "/proc")]
    (try
      (fs/create-dirs (str procs "/201"))
      (spit (str procs "/201/comm") "java\n")
      (spit (str procs "/201/cgroup")
            (str "0::/user.slice/user-1000.slice/user@1000.service/nido.slice/nido-sessions.slice/" svc-unit "/child\n"))
      (with-redefs [sut/tool (constantly "jstat")
                    sut/run (answering (atom []) [[#"jstat -gc 201" (recorded "jstat-gc-snap.txt")]])]
        (let [r (sut/sample! :jvm {:proc-root procs :cgroup-root cgroup-root})]
          (is (= #{svc-unit} (:covered r)) "the scope that holds the child cgroup, never \"child\"")
          (is (= 7 (v (:points r) svc-unit :jvm/threads "201")))))
      (finally (fs/delete-tree tmp)))))

(defn- pg-fixture!
  "A cgroup root holding one session Enclosure's slice per home, named as the systemd driver names
   them, each with a postmaster started on that home's cluster in a scope inside it, a /proc root
   giving each postmaster's argv, and a nido home whose clusters' postmaster.pid record ports
   6001.. — answers [cgroup-root home {home unit} proc-root]."
  [tmp]
  (let [cg (str tmp "/cgroup") home (str tmp "/home") procs (str tmp "/proc")
        homes [["state" "brian--a"] ["shared" "brian"] ["templates" "brian"] ["test-pg" "brian"]]]
    [cg home
     (into {} (map-indexed
               (fn [i [h id]]
                 (let [unit (format "nido-sessions-operator-o_%016x.slice" i)
                       pid  (+ 4000 i)
                       data (str (fs/path home h id "pg-data"))
                       d (fs/path cg "user.slice/user-1000.slice/user@1000.service/nido.slice/nido-sessions.slice"
                                  unit "nido-in-0.scope")]
                   (fs/create-dirs d)
                   (spit (str (fs/path d "cgroup.procs")) (str pid "\n"))
                   (fs/create-dirs (fs/path procs (str pid)))
                   (spit (str (fs/path procs (str pid) "cmdline"))
                         (str/join "\u0000" ["/usr/lib/postgresql/16/bin/postgres" "-D" data "-p" (str (+ 6001 i)) ""]))
                   (fs/create-dirs data)
                   (spit (str (fs/path data "postmaster.pid"))
                         (str "4242\n" data "\n1796000000\n" (+ 6001 i) "\n/tmp\n127.0.0.1\n"))
                   [h unit]))
               homes))
     procs]))

(deftest a-pg-pass-logs-in-to-each-cluster-as-its-homes-db-user
  (let [tmp (str (fs/create-temp-dir)) calls (atom [])]
    (try
      (let [[cg home units procs] (pg-fixture! tmp)
            users {"state" "u-state" "shared" "u-shared" "templates" "u-templates" "test-pg" "u-test"}]
        (with-redefs [sut/tool (constantly "psql")
                      sut/run (answering calls [[#"^psql " (recorded "psql-test-pg.txt")]])]
          (let [r (sut/sample! :pg {:cgroup-root cg :proc-root procs :home home :db-user-by-home users})]
            (is (= (set (vals units)) (:covered r))
                "each of the four homes, test-pg's included, under the Enclosure its postmaster runs in — never also under the class slice above it")
            (is (= 6 (v (:points r) (units "test-pg") :pg/connections)))
            (doseq [[i h] (map-indexed vector ["state" "shared" "templates" "test-pg"])
                    :let [{:keys [argv env]} (some #(when (some #{(str (+ 6001 i))} (:argv %)) %) @calls)]]
              (testing h
                (is (= ["psql" "-h" "127.0.0.1" "-p" (str (+ 6001 i)) "-U" (users h) "-d" "postgres"]
                       (subvec argv 0 9))
                    "TCP to 127.0.0.1 at the postmaster.pid port, database postgres, as the home's :db-user")
                (is (not-any? #{"-W" "--password"} argv))
                (is (contains? env "PGPASSWORD") "an inherited password is removed")
                (is (nil? (get env "PGPASSWORD")))))))
        (reset! calls [])
        (with-redefs [sut/tool (constantly "psql")
                      sut/run (answering calls [[#"^psql " ""]])]
          (let [r (sut/sample! :pg {:cgroup-root cg :proc-root procs :home home :db-user-by-home {"shared" "user"}})]
            (is (= [(units "shared")] (vec (:covered r))) "a home with no :db-user is not logged in to")
            (is (= 1 (count @calls))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-dirs-pass-reads-each-directory-under-the-nido-home
  (let [tmp (str (fs/create-temp-dir)) calls (atom [])]
    (try
      (doseq [d ["state" "core"]] (fs/create-dirs (fs/path tmp d)))
      (with-redefs [sut/tool (fn [n] n)
                    sut/run (answering calls [[#"^du -sk .*/core$" (str "8\t" tmp "/core\n")]
                                              [#"^du -sk .*/state$" (str "16\t" tmp "/state\n")]])]
        (let [r (sut/sample! :dirs {:home tmp})]
          (is (= #{["du" "-sk" (str tmp "/core")] ["du" "-sk" (str tmp "/state")]} (set (map :argv @calls)))
              "one du per directory")
          (is (= (* 16 1024) (v (:points r) (str tmp "/state") :dir/size-bytes)))
          (is (= #{(str tmp "/core") (str tmp "/state")} (:covered r)))))
      (finally (fs/delete-tree tmp)))))

;; ── a tool that hangs ────────────────────────────────────────────────────────
;; Real subprocesses: fixture tools, shell scripts that answer for one argument and hang on
;; another, so the sampler's own runner and its limits are what is exercised.

(defn- fixture-tool!
  "An executable `name` under `dir` running `body` (sh). Answers its path."
  [dir name body]
  (let [f (str (fs/path dir name))]
    (spit f (str "#!/bin/sh\n" body "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    f))

(defn- elapsed-ms [f] (let [t0 (System/currentTimeMillis) r (f)] [r (- (System/currentTimeMillis) t0)]))

(defn- gone?
  "Whether the process whose pid `pid-file` records has exited, waiting up to `ms` for it — asked
   of the OS, so it reads the same where there is no /proc (macOS)."
  [pid-file ms]
  (let [pid      (some-> (when (fs/exists? pid-file) (slurp pid-file)) str/trim parse-long)
        deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (and pid (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 50) (recur))))))

;; Bounds, not timings: the property is that a pass ends at its hung calls' limit rather than when
;; they would, that the calls run at once, and that each costs its own directory's point alone.
;; So the hung du would run for ten minutes; several directories hang; and the pass must end
;; before twice the limit — what it takes when the limit holds and the calls run at once, plus
;; room for a loaded host's slow spawns (a fixture shell script has taken over 300 ms), and short
;; of what one call run after another, or a fallback to `run`'s 10 s default, would take. The limit
;; leaves the calls that answer at once that same room; where every call hangs none answers, so
;; there it can be short.
(def ^:private never-on-its-own
  "How long a hung du would take: far past any bound the test sets."
  "600")

(def ^:private limit-ms
  "The limit where some calls answer at once: a healthy fixture script has taken over a second on a
   loaded host, and one read as hung leaves its unit uncovered."
  4500)

(def ^:private within-ms
  "Before this a pass whose hung calls run at once has ended, and one that runs them one after
   another has not."
  (* 2 limit-ms))

(def ^:private hung-dirs ["hung-a" "hung-b" "hung-c" "hung-d"])

(defn- hung-pid [bin d] (str bin "/pid-" d))

(deftest a-hung-du-costs-only-its-directorys-point
  (let [tmp (str (fs/create-temp-dir)) home (str tmp "/home") bin (str tmp "/bin")
        gone-ms 60000
        all-gone? (fn [] (every? #(gone? (hung-pid bin %) gone-ms) hung-dirs))]
    (try
      (doseq [d (into ["core" "state"] hung-dirs)] (fs/create-dirs (fs/path home d)))
      (fs/create-dirs bin)
      (let [du (fixture-tool! bin "du"
                              (str "case \"$2\" in */hung-*) echo $$ > " bin "/pid-$(basename \"$2\"); exec sleep " never-on-its-own ";; esac\n"
                                   "printf '4\\t%s\\n' \"$2\""))]
        (with-redefs [sut/tool (fn [n] (when (= "du" n) du))]
          (let [[r ms] (elapsed-ms #(sut/sample! :dirs {:home home :tool-limits-ms {"du" limit-ms}}))]
            (is (< ms within-ms) "the pass ends at the hung calls' limit, run at once, not when they would")
            (is (= :dirs (:kind r)) "the pass is not failed")
            (is (= #{(str home "/core") (str home "/state")} (:covered r)))
            (doseq [d hung-dirs]
              (is (nil? (v (:points r) (str home "/" d) :dir/size-bytes)) "a missing point, never a zero"))
            (is (= 4096 (v (:points r) (str home "/state") :dir/size-bytes)))
            (is (= 4096 (v (:points r) (str home "/core") :dir/size-bytes)))
            (is (all-gone?) "every hung call is killed")))
        (testing "every du hanging: the pass still completes and appends, every point missing"
          (with-redefs [sut/tool (fn [n] (when (= "du" n) du))]
            (fs/delete-tree (fs/path home "core"))
            (fs/delete-tree (fs/path home "state"))
            (doseq [d hung-dirs] (fs/delete-if-exists (hung-pid bin d)))
            (let [[r ms] (elapsed-ms #(sut/sample! :dirs {:home home :tool-limits-ms {"du" 500}}))]
              (is (< ms within-ms))
              (is (= {:kind :dirs :covered #{} :points []} (dissoc r :at)))
              (is (all-gone?) "its hung calls are killed too")))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hung-df-costs-only-the-free-space-points
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (let [df (fixture-tool! tmp "df" "exec sleep 30")]
        (with-redefs [sut/tool (fn [n] (when (= "df" n) df))]
          (let [[r ms] (elapsed-ms #(sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root
                                                        :home tmp :tool-limits-ms {"df" 300}}))]
            (is (< ms 3000) "the :fast pass is not stalled")
            (is (= (into #{run-unit svc-unit "nido-core.service"} slices) (:covered r)))
            (is (some? (v (:points r) "host" :host/load1)) "every other host figure is read")
            (is (some? (v (:points r) svc-unit :unit/mem-bytes)) "and every unit's")
            (is (not-any? #(#{:disk/free-bytes :disk/size-bytes} (:metric %)) (:points r))
                "no free-space point, never a zero"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hung-jstat-costs-only-its-jvms-points
  (let [tmp (str (fs/create-temp-dir)) procs (str tmp "/proc")]
    (try
      (doseq [[pid unit] [[301 svc-unit] [302 run-unit]]]
        (fs/create-dirs (str procs "/" pid))
        (spit (str procs "/" pid "/comm") "java\n")
        (spit (str procs "/" pid "/cgroup")
              (str "0::/user.slice/user-1000.slice/user@1000.service/nido.slice/nido-sessions.slice/" unit "\n")))
      (let [jstat (fixture-tool! tmp "jstat"
                                 (str "for a; do last=$a; done\n"
                                      "[ \"$last\" = 302 ] && exec sleep " never-on-its-own "\n"
                                      "cat " (fs/absolutize (str fx "/jstat-gc-snap.txt"))))]
        (with-redefs [sut/tool (fn [n] (when (= "jstat" n) jstat))]
          (let [[r ms] (elapsed-ms #(sut/sample! :jvm {:proc-root procs :cgroup-root cgroup-root
                                                       :tool-limits-ms {"jstat" limit-ms}}))]
            (is (< ms within-ms) "two hung calls, ended together at their limit")
            (is (= #{svc-unit} (:covered r)) "the hung JVM's unit is not covered")
            (is (= 7 (v (:points r) svc-unit :jvm/threads "301")))
            (is (not-any? #(= run-unit (:unit %)) (:points r))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hung-psql-costs-only-its-clusters-points
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (let [[cg home units procs] (pg-fixture! tmp)
            ;; port 6002 is the shared home's cluster (pg-fixture! numbers them in home order)
            psql (fixture-tool! tmp "psql"
                                (str "[ \"$4\" = 6002 ] && exec sleep " never-on-its-own "\n"
                                     "cat " (fs/absolutize (str fx "/psql-test-pg.txt"))))]
        (with-redefs [sut/tool (fn [n] (when (= "psql" n) psql))]
          (let [[r ms] (elapsed-ms #(sut/sample! :pg {:cgroup-root cg :proc-root procs :home home
                                                      :db-user-by-home (zipmap (keys units) (repeat "user"))
                                                      :tool-limits-ms {"psql" limit-ms}}))]
            (is (< ms within-ms))
            (is (= (disj (set (vals units)) (units "shared")) (:covered r)))
            (is (= 6 (v (:points r) (units "test-pg") :pg/connections))))))
      (finally (fs/delete-tree tmp)))))

(deftest hung-calls-in-one-pass-wait-out-their-limits-together
  ;; Serially, four hung du calls cost four limits, and a :dirs pass of several hung directories
  ;; outlives the store's hold and loses the one directory that did answer.
  (let [tmp (str (fs/create-temp-dir)) home (str tmp "/home") bin (str tmp "/bin")]
    (try
      (doseq [d ["core" "hung-1" "hung-2" "hung-3" "hung-4"]] (fs/create-dirs (fs/path home d)))
      (fs/create-dirs bin)
      (let [du (fixture-tool! bin "du" (str "case \"$2\" in */hung-*) exec sleep " never-on-its-own ";; esac\n"
                                            "printf '4\\t%s\\n' \"$2\""))]
        (with-redefs [sut/tool (fn [n] (when (= "du" n) du))]
          (let [[r ms] (elapsed-ms #(sut/sample! :dirs {:home home :tool-limits-ms {"du" limit-ms}}))]
            (is (< ms within-ms) "the pass waits one limit, not one per hung call")
            (is (= #{(str home "/core")} (:covered r))))))
      (finally (fs/delete-tree tmp))))
  (let [tmp (str (fs/create-temp-dir)) procs (str tmp "/proc")]
    (try
      (doseq [[pid unit] [[301 svc-unit] [302 run-unit]]]
        (fs/create-dirs (str procs "/" pid))
        (spit (str procs "/" pid "/comm") "java\n")
        (spit (str procs "/" pid "/cgroup")
              (str "0::/user.slice/user-1000.slice/user@1000.service/nido.slice/nido-sessions.slice/" unit "\n")))
      (let [jstat (fixture-tool! tmp "jstat" (str "exec sleep " never-on-its-own))]
        (with-redefs [sut/tool (fn [n] (when (= "jstat" n) jstat))]
          (let [[_ ms] (elapsed-ms #(sut/sample! :jvm {:proc-root procs :cgroup-root cgroup-root
                                                       :tool-limits-ms {"jstat" limit-ms}}))]
            (is (< ms within-ms) "four hung jstat calls, two per JVM, end together at one limit"))))
      (finally (fs/delete-tree tmp)))))

(deftest every-tool-has-a-limit
  (is (= #{"df" "jstat" "psql" "du" "sysctl" "vm_stat" "launchctl" "ps"} (set (keys @#'sut/tool-limits))))
  (is (every? pos-int? (vals @#'sut/tool-limits))))

;; ── agent conversations, from fixture transcripts and rollouts ──────────────

(def ^:private conv-1 "agent/claude/conv-1")
(def ^:private explore "agent/claude/conv-1/Explore/a1")
(def ^:private no-meta "agent/claude/conv-1/unknown/a2")
(def ^:private codex-1 "agent/codex/0199aaaa-bbbb-cccc-dddd-eeeeffff0000")
(def ^:private codex-2 "agent/codex/0199aaaa-bbbb-cccc-dddd-eeeeffff0001")
(def ^:private opus "claude-opus-5-5")
(def ^:private sonnet "claude-sonnet-5")

(defn- tokens [points unit label]
  (into {} (for [[k m] {:in :agent/input-tokens :out :agent/output-tokens
                        :cr :agent/cache-read-tokens :cw :agent/cache-write-tokens}
                 :let [x (v points unit m label)] :when (some? x)]
             [k x])))

(deftest a-claude-message-counts-once-by-its-id
  (testing "a message written across two lines counts once, at the most complete usage it shows"
    (is (= {:in 10 :out 50 :cr 100 :cw 20} (tokens agents conv-1 opus))))
  (testing "each model is a series of its own; the synthetic model is never counted"
    (is (= {:in 3 :out 7 :cr 200 :cw 0} (tokens agents conv-1 sonnet)))
    (is (= #{opus sonnet}
           (set (keep #(when (and (= conv-1 (:unit %)) (:label %)) (:label %)) agents)))))
  (testing "a message in both the parent transcript and a subagent's counts once, as the subagent's"
    (is (= {:in 3 :out 5 :cr 70 :cw 4} (tokens agents explore opus))
        "msg_S at its subagent copy (1 2 30 4) and msg_T (2 3 40 0); its parent copy (1 1 1 1) nowhere")
    (is (= {:in 4 :out 4 :cr 4 :cw 4} (tokens agents no-meta opus))
        "a subagent no meta file names is of agent type unknown"))
  (testing "a line that does not parse costs only itself, and keeps its file unread"
    (is (= 8 (count (filter #(= conv-1 (:unit %)) (filter :label agents))))
        "conv-1 holds an unreadable line, and still every figure of its two models")
    (reset! @#'sut/unread #{})
    (sut/agent-points agent-roots nil 7)
    (is (contains? @@#'sut/unread (str fx "/agents/claude/-proj-a/conv-1.jsonl"))
        "so no figure holding conv-1's spend reads as complete")
    (is (not-any? #(re-find #"conv-2" %) @@#'sut/unread) "a file whose every line reads is not")))

(deftest a-line-whose-usage-or-time-does-not-read-keeps-its-file-unread
  (let [tmp (str (fs/create-temp-dir))
        line (fn [m] (str (cheshire.core/generate-string m) "\n"))]
    (try
      (let [claude (str tmp "/claude/-p")
            codex (str tmp "/codex/2026/01/01")
            ok {"type" "assistant" "timestamp" "2026-01-01T00:00:00Z"
                "message" {"id" "m1" "model" "opus" "usage" {"input_tokens" 1 "output_tokens" 2}}}]
        (fs/create-dirs claude) (fs/create-dirs codex)
        (spit (str claude "/good.jsonl") (line ok))
        (spit (str claude "/count.jsonl") (line (assoc-in ok ["message" "usage" "input_tokens"] "12")))
        (spit (str claude "/time.jsonl") (line (assoc ok "timestamp" "yesterday")))
        (spit (str codex "/rollout-x-00000000-0000-0000-0000-000000000001.jsonl")
              (line {"type" "token_usage_record" "timestamp" "2026-01-01T00:00:00Z" "payload" {"usage" "lots"}}))
        (reset! @#'sut/unread #{})
        (sut/agent-points {:claude (str tmp "/claude") :codex (str tmp "/codex")} nil 7)
        (is (= #{"count.jsonl" "time.jsonl" "rollout-x-00000000-0000-0000-0000-000000000001.jsonl"}
               (set (map #(str (fs/file-name %)) @@#'sut/unread)))))
      (finally (fs/delete-tree tmp)))))

(defn- at [s] (.toEpochMilli (java.time.Instant/parse s)))

(deftest busy-time-counts-only-gaps-under-five-minutes
  (is (= 60000 (v agents conv-1 :agent/busy-ms))
      "5 s + 1 s + 2 s + 52 s; the 9-minute gap and the gap of exactly 5 minutes are not busy")
  (is (= 31000 (v agents explore :agent/busy-ms)) "a subagent's busy time is its own messages'")
  (is (= (at "2026-12-01T10:00:00.000Z") (v agents conv-1 :agent/first-message-ms)))
  (is (= (at "2026-12-01T10:00:07.000Z") (v agents explore :agent/first-message-ms))))

(deftest codex-cached-input-is-cache-read-and-never-input
  (testing "usage records: each response once by its id; input less its cached part"
    (is (= {:in 300 :out 70 :cr 1200 :cw 0} (tokens agents codex-1 "gpt-5-codex"))
        "resp_1 (1000 in, 800 cached, 50 out) once though written twice, resp_2 (500, 400, 20); output_tokens as written, reasoning inside it"))
  (testing "a rollout without usage records is counted from its token_count events"
    (is (= {:in 100 :out 15 :cr 90} (tokens agents codex-2 "gpt-5"))
        "a repeated running total counts once; no cache-write point where the rollout carries none"))
  (is (= 10000 (v agents codex-1 :agent/busy-ms)) "its records' and events' times, 10:00:10 to 10:00:20"))

(deftest every-agent-point-is-stamped-at-the-pass
  (is (every? #(= 7 (:t %)) agents) "a point's time is the pass's, never a message's")
  (is (= 7 (v agents "agent-pass" :agent/pass)) "one point marks that the pass ran, its value the pass's own time")
  (is (= 1 (count (filter #(= "agent-pass" (:unit %)) agents)))))

(deftest only-conversations-changed-since-the-last-pass-are-read
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [old 1000000 recent 2000000
            touch (fn [p t] (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t)))
            roots {:claude (str tmp "/claude") :codex (str tmp "/codex")}]
        (doseq [f (fs/glob tmp "**") :when (fs/regular-file? f)] (touch f old))
        (touch (fs/path tmp "claude/-proj-a/conv-1/subagents/agent-a1.jsonl") recent)
        (let [pts (sut/agent-points roots 1500000 9)]
          (is (= #{conv-1 explore no-meta "agent-pass"} (set (map :unit pts)))
              "a conversation one of whose files changed is read whole, its unchanged files included")
          (is (= {:in 10 :out 50 :cr 100 :cw 20} (tokens pts conv-1 opus))
              "and answers its full-life figures"))
        (is (= #{"agent-pass"}
               (set (remove #(clojure.string/starts-with? % "agent/claude/conv-1")
                            (map :unit (sut/agent-points roots recent 9)))))
            "nothing changed since: only the pass marker — and conv-1, a line of which does not read, read again"))
      (finally (fs/delete-tree tmp)))))

(deftest a-file-written-in-the-millisecond-of-the-last-pass-is-read-again
  ;; The last pass read the file in the millisecond it was written to, before a later append in
  ;; that same millisecond: its time equals the pass's, and the pass after reads it again.
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [old 1000000 pass 2000000
            touch (fn [p t] (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t)))
            roots {:claude (str tmp "/claude") :codex (str tmp "/codex")}]
        (doseq [f (fs/glob tmp "**") :when (fs/regular-file? f)] (touch f old))
        (touch (fs/path tmp "claude/-proj-b/conv-2.jsonl") pass)
        (is (contains? (set (map :unit (sut/agent-points roots pass 9))) "agent/claude/conv-2")
            "a file whose time is the pass's own is read, not left behind the pass"))
      (finally (fs/delete-tree tmp)))))

(deftest a-transcript-whose-read-failed-is-read-again-though-it-has-not-changed-since
  ;; conv-2 changed before pass 1 but could not be read then; access comes back with no write, so
  ;; its mtime is older than pass 1's time, the watermark pass 2 is handed.
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [old 1000000 recent 2000000
            touch (fn [p t] (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t)))
            roots {:claude (str tmp "/claude")}
            f     (fs/path tmp "claude/-proj-b/conv-2.jsonl")]
        (doseq [x (fs/glob tmp "**") :when (fs/regular-file? x)] (touch x old))
        (touch f recent)
        (fs/set-posix-file-permissions f "---------")
        (is (not (contains? (set (map :unit (sut/agent-points roots 1500000 3000000))) "agent/claude/conv-2"))
            "pass 1 could not read it")
        (fs/set-posix-file-permissions f "rw-r--r--")
        (is (= {:in 1 :out 2 :cr 3 :cw 4} (tokens (sut/agent-points roots 3000000 4000000) "agent/claude/conv-2" opus))
            "pass 2 reads it, though it has not changed since pass 1"))
      (finally (fs/delete-tree tmp)))))

(deftest a-log-root-or-directory-that-cannot-be-listed-fails-the-pass
  ;; fs/glob reads a root it cannot stat as no directory, and skips a directory it cannot list,
  ;; without a word: a pass that answered then would move its watermark past the logs it missed.
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [roots {:claude (str tmp "/claude")}
            proj  (fs/path tmp "claude/-proj-b")]
        (is (= ["agent-pass"] (map :unit (sut/agent-points {:claude (str tmp "/absent")} nil 9)))
            "a root known to be absent holds nothing")
        (fs/set-posix-file-permissions proj "---------")
        (try
          (is (thrown? Exception (sut/agent-points roots nil 9)) "a directory under it that does not list")
          (finally (fs/set-posix-file-permissions proj "rwxr-xr-x")))
        (fs/set-posix-file-permissions tmp "---------")
        (try
          (is (thrown? Exception (sut/agent-points roots nil 9)) "a root that cannot be told to exist")
          (finally (fs/set-posix-file-permissions tmp "rwxr-xr-x")))
        (is (contains? (set (map :unit (sut/agent-points roots nil 9))) "agent/claude/conv-2")
            "and once it lists, the pass reads it"))
      (finally (fs/delete-tree tmp)))))

(deftest a-conversation-a-file-of-which-does-not-read-and-was-never-read-answers-nothing
  ;; A process that restarted, or a cache that dropped the file, has no last reading of it: the
  ;; conversation's counters without that file's messages would be lower than those kept, and
  ;; their recovery counted as new spend. Codex's two rollouts here are two conversations of
  ;; their own, so a two-rollout conversation is written for it.
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0009"
        tc  (fn [ts total in out]
              (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                   "{\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": "
                   "{\"input_tokens\": " in ", \"cached_input_tokens\": 0, \"output_tokens\": " out "}}}}"))
        meta (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                  "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n")
        codex (str "agent/codex/" id)]
    (try
      (fs/copy-tree (str fx "/agents/claude") (str tmp "/claude"))
      (fs/create-dirs (fs/path tmp "codex/2026/12/01"))
      (spit (str (fs/path tmp "codex/2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
            (str meta (tc "2026-12-01T10:00:10.000Z" 1100 1000 100) "\n"))
      (spit (str (fs/path tmp "codex/2026/12/01" (str "rollout-2026-12-01T11-00-00-" id ".jsonl")))
            (str meta (tc "2026-12-01T11:00:10.000Z" 1210 100 10) "\n"))
      (let [roots {:claude (str tmp "/claude") :codex (str tmp "/codex")}
            units #(set (map :unit %))
            first-read (sut/agent-points roots nil 1)]
        (is (= {:in 1100 :out 110 :cr 0} (tokens first-read codex "gpt-5")))
        (doseq [[what f unit] [["a transcript" "claude/-proj-b/conv-2.jsonl" "agent/claude/conv-2"]
                               ["a subagent's transcript" "claude/-proj-a/conv-1/subagents/agent-a2.jsonl" conv-1]
                               ["a subagent's meta file" "claude/-proj-a/conv-1/subagents/agent-a1.meta.json" conv-1]
                               ["a rollout" (str "codex/2026/12/01/rollout-2026-12-01T10-00-00-" id ".jsonl") codex]]]
          (testing what
            (let [f (fs/path tmp f)]
              (reset! @#'sut/file-cache {})
              (fs/set-posix-file-permissions f "---------")
              (try
                (let [pts (sut/agent-points roots nil 2)]
                  (is (not-any? #(str/starts-with? % unit) (units pts))
                      "its conversation answers nothing this pass, rather than counters without that file"))
                (finally (fs/set-posix-file-permissions f "rw-r--r--")))
              (is (= (set first-read) (set (sut/agent-points roots nil 1)))
                  "and once it reads, every figure is what it was")))))
      (finally (fs/delete-tree tmp)))))

(deftest a-subagent-s-meta-arriving-after-its-transcript-is-read-on-the-next-pass
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [old 1000000 recent 2000000
            touch (fn [p t] (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis t)))
            roots {:claude (str tmp "/claude") :codex (str tmp "/codex")}
            meta (fs/path tmp "claude/-proj-a/conv-1/subagents/agent-a2.meta.json")]
        (doseq [f (fs/glob tmp "**") :when (fs/regular-file? f)] (touch f old))
        (spit (str meta) "{\"agentType\": \"Plan\"}")
        (touch meta recent)
        (is (contains? (set (map :unit (sut/agent-points roots 1500000 9))) "agent/claude/conv-1/Plan/a2")
            "only its meta file changed since the last pass, and its unit takes the type it names"))
      (finally (fs/delete-tree tmp)))))

(deftest a-cold-read-and-a-resumed-one-agree
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (fs/copy-tree (str fx "/agents") tmp)
      (let [roots {:claude (str tmp "/claude")}
            f (str tmp "/claude/-proj-b/conv-2.jsonl")
            line (slurp (str fx "/agents/claude/-proj-a/conv-1.jsonl"))
            first-read (sut/agent-points roots nil 1)]
        (is (= {:in 1 :out 2 :cr 3 :cw 4} (tokens first-read "agent/claude/conv-2" opus)))
        (spit f (str (first (str/split-lines line)) "\n"
                     "{\"type\":\"assistant\",\"timestamp\":\"2026-12-01T09:01:00.000Z\",\"message\":{\"id\":\"msg_D\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":5,\"output_tokens\":5,\"cache_read_input_tokens\":5,\"cache_creation_input_tokens\":5}}}\n")
              :append true)
        (let [resumed (sut/agent-points roots nil 2)]
          (reset! @#'sut/file-cache {})
          (let [cold (sut/agent-points roots nil 2)]
            (is (= {:in 6 :out 7 :cr 8 :cw 9} (tokens resumed "agent/claude/conv-2" opus)))
            (is (= (set resumed) (set cold)) "what is cached changes no figure"))))
      (finally (fs/delete-tree tmp)))))

(deftest an-agent-unit-reads-back-and-nothing-else-does
  (is (= {:provider :claude :conversation "conv-1"} (sut/agent-unit conv-1)))
  (is (= {:provider :claude :conversation "conv-1/a1" :parent "conv-1" :agent-type "Explore" :agent-id "a1"}
         (sut/agent-unit explore)))
  (is (= {:provider :codex :conversation "0199aaaa-bbbb-cccc-dddd-eeeeffff0000"} (sut/agent-unit codex-1)))
  (testing "a part holding / or : or a space is encoded in the name and read back as itself"
    (let [weird (->> agents (map :unit) (filter #(str/starts-with? % "agent/")) set)]
      (is (every? sut/agent-unit weird)))
    (let [u (str "agent/claude/" (java.net.URLEncoder/encode "a/b:c d" "UTF-8") "/"
                 (java.net.URLEncoder/encode "type:x" "UTF-8") "/z")]
      (is (= {:provider :claude :conversation "a/b:c d/z" :parent "a/b:c d" :agent-type "type:x" :agent-id "z"}
             (sut/agent-unit u)))))
  (doseq [u ["host" "agent-pass" run-unit "nvme0n1" "/home/x/.nido/runs" "agent/gemini/x" "agent/claude"
             "agent/claude/a/b" "agent/claude//x/y" "agent/claude/%zz"]]
    (is (nil? (sut/agent-unit u)) (str u " names no conversation"))))

(deftest an-agents-pass-reads-the-roots-it-is-handed
  (let [r (sut/sample! :agents {:agent-roots agent-roots :since-ms nil})]
    (is (= :agents (:kind r)))
    (is (every? #(= (:at r) (:t %)) (:points r)))
    (is (= (set (map :unit (:points r))) (:covered r)))
    (is (contains? (:covered r) conv-1))))

(deftest a-codex-token-count-two-rollouts-hold-counts-once
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0009"
        tc  (fn [ts total in out]
              (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                   "{\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": "
                   "{\"input_tokens\": " in ", \"cached_input_tokens\": 0, \"output_tokens\": " out "}}}}"))
        meta (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                  "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n")]
    (fs/create-dirs (fs/path tmp "2026/12/01"))
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
          (str meta (tc "2026-12-01T10:00:10.000Z" 110 100 10) "\n"))
    ;; Resumed into a second rollout that carries the first's last token_count again.
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T11-00-00-" id ".jsonl")))
          (str meta (tc "2026-12-01T10:00:10.000Z" 110 100 10) "\n" (tc "2026-12-01T11:00:10.000Z" 165 50 5) "\n"))
    (is (= {:in 150 :out 15 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
        "the running total 110 both rollouts hold counts once; 165 adds its own")))

(deftest a-codex-response-held-as-a-token-count-and-as-a-record-counts-once
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0008"
        meta (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                  "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n")
        tc   "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 110}, \"last_token_usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"
        rec  "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"response_id\": \"r1\", \"usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"]
    (fs/create-dirs (fs/path tmp "2026/12/01"))
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl"))) (str meta tc))
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T11-00-00-" id ".jsonl"))) (str meta rec))
    (is (= {:in 100 :out 10 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
        "one rollout's token_count and another's record of the same response count it once")))

(deftest a-codex-token-count-written-before-its-record-counts-once
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0007"
        meta (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                  "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n")
        tc   "{\"timestamp\": \"2026-12-01T10:00:09.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 110}, \"last_token_usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"
        tc2  "{\"timestamp\": \"2026-12-01T10:00:20.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 140}, \"last_token_usage\": {\"input_tokens\": 20, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"
        rec  "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"response_id\": \"r1\", \"usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"]
    (fs/create-dirs (fs/path tmp "2026/12/01"))
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl"))) (str meta tc tc2))
    (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T11-00-00-" id ".jsonl"))) (str meta rec))
    (is (= {:in 120 :out 20 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
        "r1 counted by its record though its token_count is earlier; the token_count no record covers still counts")))

(deftest a-codex-token-count-tells-only-the-record-right-after-it
  ;; A's token_count (100 in, 10 out, total 110); a new response begins; B's record (10 in, 100
  ;; out); B's token_count (total 220). B's gap equals A's, but a line lies between A's token_count
  ;; and B's record, so B is not placed at 110 and A is not dropped.
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0005"
        tc  (fn [ts total in out]
              (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                   "{\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": "
                   "{\"input_tokens\": " in ", \"cached_input_tokens\": 0, \"output_tokens\": " out "}}}}\n"))]
    (try
      (fs/create-dirs (fs/path tmp "2026/12/01"))
      (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                 (tc "2026-12-01T10:00:10.000Z" 110 100 10)
                 "{\"timestamp\": \"2026-12-01T10:00:11.000Z\", \"type\": \"response_item\", \"payload\": {\"type\": \"message\", \"role\": \"user\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:20.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"usage\": {\"input_tokens\": 10, \"cached_input_tokens\": 0, \"output_tokens\": 100}}}\n"
                 (tc "2026-12-01T10:00:20.000Z" 220 10 100)))
      (is (= {:in 110 :out 110 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
          "A by its token_count, B by its record — each once")
      (finally (fs/delete-tree tmp)))))

(deftest a-codex-record-with-no-id-is-written-again-only-right-after-itself
  ;; Two responses with no id spent the same counts, stamped the same millisecond, a token_count
  ;; between them: they are two, not one line written again.
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0004"
        rec "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"]
    (try
      (fs/create-dirs (fs/path tmp "2026/12/01"))
      (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                 rec
                 "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 110}, \"last_token_usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"
                 rec rec))
      (is (= {:in 200 :out 20 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
          "the record at 110, the one after the token_count at 220, and its adjacent copy not again")
      (finally (fs/delete-tree tmp)))))

(deftest a-resumed-codex-rollout-that-records-before-any-running-total-is-kept-unread
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0003"
        meta (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                  "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n")
        rec  "{\"timestamp\": \"2026-12-01T11:00:10.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"
        first (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
        second (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T11-00-00-" id ".jsonl")))]
    (try
      (fs/create-dirs (fs/path tmp "2026/12/01"))
      (spit first (str meta rec))
      (spit second (str meta rec))
      (reset! @#'sut/unread #{})
      (sut/agent-points {:codex tmp} nil 7)
      (is (= #{second} @@#'sut/unread)
          "the first rollout begins the conversation; the resumed one cannot say where it begins in it")
      (finally (reset! @#'sut/unread #{}) (fs/delete-tree tmp)))))

(deftest a-repeated-codex-record-ends-a-token-count-s-match
  ;; A's record and token_count at 110; B's token_count at 220; A's record again; C's record;
  ;; C's token_count at 330. A and B spent 100 in / 10 out, C 10 in / 100 out. The repeated A
  ;; lies between B's token_count and C's record, so C is not placed at 220 over B.
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0002"
        tc  (fn [ts total in out]
              (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                   "{\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": "
                   "{\"input_tokens\": " in ", \"cached_input_tokens\": 0, \"output_tokens\": " out "}}}}\n"))
        rec (fn [ts rid in out]
              (str "{\"timestamp\": \"" ts "\", \"type\": \"token_usage_record\", \"payload\": {"
                   (when rid (str "\"response_id\": \"" rid "\", "))
                   "\"usage\": {\"input_tokens\": " in ", \"cached_input_tokens\": 0, \"output_tokens\": " out "}}}\n"))]
    (try
      (fs/create-dirs (fs/path tmp "2026/12/01"))
      (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                 (rec "2026-12-01T10:00:10.000Z" "A" 100 10)
                 (tc "2026-12-01T10:00:10.000Z" 110 100 10)
                 (tc "2026-12-01T10:00:20.000Z" 220 100 10)
                 (rec "2026-12-01T10:00:10.000Z" "A" 100 10)
                 (rec "2026-12-01T10:00:30.000Z" "C" 10 100)
                 (tc "2026-12-01T10:00:30.000Z" 330 10 100)))
      (is (= {:in 210 :out 120 :cr 0} (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5"))
          "A by its record, B by its token_count, C by its record — each once")
      (finally (fs/delete-tree tmp)))))

(deftest a-codex-running-total-or-record-total-that-does-not-read-keeps-its-file-unread
  (doseq [[what line]
          [["a token_count's running total"
            "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": \"110\"}, \"last_token_usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"]
           ["a record's total"
            "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"usage\": {\"total_tokens\": -1, \"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"]
           ["a turn's model"
            "{\"timestamp\": \"2026-12-01T10:00:02.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": 5}}\n"]
           ["a session_meta's time"
            "{\"timestamp\": \"yesterday\", \"type\": \"session_meta\", \"payload\": {}}\n"]]]
    (let [tmp (str (fs/create-temp-dir))
          id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0001"
          f   (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))]
      (try
        (fs/create-dirs (fs/path tmp "2026/12/01"))
        (spit f (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                     "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                     line))
        (reset! @#'sut/unread #{})
        (sut/agent-points {:codex tmp} nil 7)
        (is (= #{f} @@#'sut/unread) (str what " that does not read is a line not read"))
        (finally (reset! @#'sut/unread #{}) (fs/delete-tree tmp))))))

(deftest a-claude-model-that-does-not-read-keeps-its-file-unread
  (let [tmp (str (fs/create-temp-dir))
        f   (str (fs/path tmp "-proj" "conv-m.jsonl"))]
    (try
      (fs/create-dirs (fs/path tmp "-proj"))
      (spit f (str "{\"type\": \"assistant\", \"timestamp\": \"2026-12-01T10:00:00.000Z\", \"message\": {\"id\": \"m1\", \"model\": 7, "
                   "\"usage\": {\"input_tokens\": 1, \"output_tokens\": 1}}}\n"))
      (reset! @#'sut/unread #{})
      (sut/agent-points {:claude tmp} nil 7)
      (is (= #{f} @@#'sut/unread))
      (finally (reset! @#'sut/unread #{}) (fs/delete-tree tmp)))))

(deftest two-codex-responses-that-spent-the-same-counts-count-twice
  ;; A response is its place in the running total, never its counts: every response below spent
  ;; the same 100 in and 10 out. Each case writes its rollouts afresh, in a directory of its own.
  (let [id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0006"
        meta (fn [ts] (str "{\"timestamp\": \"" ts "\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                           "{\"timestamp\": \"" ts "\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"))
        tc   (fn [ts total] (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}}\n"))
        rec  (fn [ts r] (str "{\"timestamp\": \"" ts "\", \"type\": \"token_usage_record\", \"payload\": {\"response_id\": \"" r "\", \"usage\": {\"input_tokens\": 100, \"cached_input_tokens\": 0, \"output_tokens\": 10}}}\n"))
        spent (fn [& rollouts]
                (let [tmp (str (fs/create-temp-dir))]
                  (try
                    (fs/create-dirs (fs/path tmp "2026/12/01"))
                    (doseq [[n body] (map-indexed vector rollouts)]
                      (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T1" n "-00-00-" id ".jsonl"))) body))
                    (tokens (sut/agent-points {:codex tmp} nil 7) (str "agent/codex/" id) "gpt-5")
                    (finally (fs/delete-tree tmp)))))]
    (is (= {:in 200 :out 20 :cr 0}
           (spent (str (meta "2026-12-01T10:00:00.000Z") (rec "2026-12-01T10:00:10.000Z" "A"))
                  (str (meta "2026-12-01T11:00:00.000Z") (tc "2026-12-01T11:00:10.000Z" 220))))
        "A by its record at 110, B by its token_count at 220")
    (is (= {:in 200 :out 20 :cr 0}
           (spent (str (meta "2026-12-01T10:00:00.000Z") (tc "2026-12-01T10:00:10.000Z" 110))
                  (str (meta "2026-12-01T11:00:00.000Z") (tc "2026-12-01T10:00:10.000Z" 110) (rec "2026-12-01T11:00:10.000Z" "B"))))
        "a resumed rollout's copy of an earlier token_count is no response the record after it tells")
    (is (= {:in 200 :out 20 :cr 0}
           (spent (str (meta "2026-12-01T10:00:00.000Z") (tc "2026-12-01T10:00:10.000Z" 110) (rec "2026-12-01T10:00:10.000Z" "A")
                       (rec "2026-12-01T10:00:20.000Z" "B") (tc "2026-12-01T10:00:20.000Z" 220))))
        "a token_count and the record right after it in one rollout are one response, either way round")))

(deftest a-message-s-time-counts-once-as-its-tokens-do
  (let [tmp  (str (fs/create-temp-dir))
        dir  (str tmp "/-proj")
        line (fn [id ts] (str "{\"type\": \"assistant\", \"timestamp\": \"" ts "\", \"message\": {\"id\": \"" id
                              "\", \"model\": \"m\", \"usage\": {\"input_tokens\": 1}}}\n"))
        two  (str (line "msg_A" "2026-12-01T10:00:00.000Z") (line "msg_B" "2026-12-01T10:01:00.000Z"))]
    (try
      (fs/create-dirs (str dir "/c/subagents"))
      (spit (str dir "/c.jsonl") two)
      (spit (str dir "/c/subagents/agent-x.jsonl") two)
      (let [pts (sut/agent-points {:claude tmp} nil 9)]
        (is (= 60000 (v pts "agent/claude/c/unknown/x" :agent/busy-ms)) "the subagent whose messages they are")
        (is (= 0 (v pts "agent/claude/c" :agent/busy-ms)) "the parent, whose copies the subagent claimed, none")
        (is (= 60000 (v pts "agent/claude/c" :agent/conversation-busy-ms))
            "so the conversation is busy for the minute once, not twice"))
      (finally (fs/delete-tree tmp)))))

(deftest a-message-s-copies-in-several-files-are-merged-before-a-unit-claims-it
  ;; The subagent holds msg_A's first, partial line; the parent holds its completed one. The
  ;; subagent claims the message, and counts it as its most complete copy says.
  (let [tmp  (str (fs/create-temp-dir))
        dir  (str tmp "/-proj")
        line (fn [n] (str "{\"type\": \"assistant\", \"timestamp\": \"2026-12-01T10:00:00.000Z\", \"message\": "
                          "{\"id\": \"msg_A\", \"model\": \"m\", \"usage\": {\"input_tokens\": 1, \"output_tokens\": " n "}}}\n"))]
    (try
      (fs/create-dirs (str dir "/c/subagents"))
      (spit (str dir "/c.jsonl") (line 500))
      (spit (str dir "/c/subagents/agent-x.jsonl") (line 3))
      (let [pts (sut/agent-points {:claude tmp} nil 9)]
        (is (= {:in 1 :out 500} (tokens pts "agent/claude/c/unknown/x" "m")))
        (is (= 500 (v pts "agent/claude/c" :agent/conversation-output-tokens))))
      (finally (fs/delete-tree tmp)))))

(deftest a-conversation-s-first-message-names-the-directory-it-ran-in
  (is (= (at "2026-12-01T09:00:00.000Z") (v agents "agent/claude/conv-2" :agent/first-message-ms "/h/operator"))
      "the directory conv-2's transcript records it ran in, as the label of its first message's time")
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0042"]
    (try
      (fs/create-dirs (str tmp "/2026"))
      (spit (str tmp "/2026/rollout-2026-12-01T10-00-00-" id ".jsonl")
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\", \"cwd\": \"/w/x\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 5}, \"last_token_usage\": {\"input_tokens\": 5, \"output_tokens\": 0}}}}\n"))
      (is (= (at "2026-12-01T10:00:01.000Z")
             (v (sut/agent-points {:codex tmp} nil 9) (str "agent/codex/" id) :agent/first-message-ms "/w/x"))
          "a Codex rollout's session_meta names it")
      (finally (fs/delete-tree tmp)))))

(deftest a-repeated-codex-running-total-is-one-message-s-time
  (let [tmp (str (fs/create-temp-dir))
        id  "0199aaaa-bbbb-cccc-dddd-eeeeffff0043"
        tc  (fn [ts] (str "{\"timestamp\": \"" ts "\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 5}, \"last_token_usage\": {\"input_tokens\": 5, \"output_tokens\": 0}}}}\n"))]
    (try
      (fs/create-dirs (str tmp "/2026"))
      (spit (str tmp "/2026/rollout-2026-12-01T10-00-00-" id ".jsonl")
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}\n"
                 (tc "2026-12-01T10:00:00.000Z") (tc "2026-12-01T10:04:00.000Z") (tc "2026-12-01T10:08:00.000Z")))
      (let [pts (sut/agent-points {:codex tmp} nil 9)]
        (is (= 5 (v pts (str "agent/codex/" id) :agent/input-tokens "unknown")) "its tokens once, by the running total")
        (is (= 0 (v pts (str "agent/codex/" id) :agent/busy-ms)) "and its time once: no gap, so no busy time"))
      (finally (fs/delete-tree tmp)))))

(deftest a-terminal-codex-chat-is-read-by-its-directory-and-a-codex-exec-is-not
  ;; [session-row]: a person's terminal Codex names its conversation only once it runs, so its
  ;; Session's down reads its interactive rollouts in the Session's directories; a `codex exec`
  ;; rollout there is a headless Job's, counted on its own row alone.
  (let [tmp (str (fs/create-temp-dir))
        rollout (fn [id source cwd]
                  (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id
                       "\", \"cwd\": \"" cwd "\", \"source\": \"" source "\"}}\n"
                       "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                       "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                       "{\"total_token_usage\": {\"total_tokens\": 1100}, \"last_token_usage\": "
                       "{\"input_tokens\": 1000, \"cached_input_tokens\": 200, \"output_tokens\": 100}}}}\n"))
        put! (fn [id source cwd]
               (spit (str (fs/path tmp "2026/12/01" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
                     (rollout id source cwd)))
        chat "0199aaaa-bbbb-cccc-dddd-eeeeffff0101"
        job  "0199aaaa-bbbb-cccc-dddd-eeeeffff0102"
        away "0199aaaa-bbbb-cccc-dddd-eeeeffff0103"]
    (try
      (fs/create-dirs (fs/path tmp "2026/12/01"))
      (put! chat "cli" "/wt")
      (put! job "exec" "/wt")
      (put! away "cli" "/elsewhere")
      (is (= {chat {"gpt-5" {:input 800 :output 100 :cache-read 200}}}
             (sut/dir-codex-conversations tmp ["/wt"] nil)))
      (is (= {} (sut/dir-codex-conversations tmp ["/wt"] (inst-ms #inst "2026-12-01T11:00:00.000Z")))
          "nothing spent before the window counts")
      (finally (fs/delete-tree tmp)))))

(deftest the-census-walks-every-class-slice-the-driver-places-enclosures-in
  ;; An operator's Enclosures sit in nido-operator.slice, as the systemd driver places them: the
  ;; census walks it with the others, so they are measured like any other unit.
  (let [root (str (fs/create-temp-dir))
        ns   (str root "/user.slice/user-1000.slice/user@1000.service/nido.slice")]
    (try
      (doseq [d ["nido-jobs.slice/nido-jobs-a_0123456789abcdef.slice"
                 "nido-operator.slice/nido-operator-b_0123456789abcdef.slice"]]
        (fs/create-dirs (str ns "/" d)))
      (is (= #{"nido-jobs.slice" "nido-jobs-a_0123456789abcdef.slice"
               "nido-operator.slice" "nido-operator-b_0123456789abcdef.slice"}
             (set (keys (sut/unit-census root)))))
      (finally (fs/delete-tree root)))))

(deftest a-conversation-s-tokens-are-read-by-its-id-from-a-start-on
  ;; [every-attempt-is-metered]: an Attempt's end is metered from its conversation's transcript,
  ;; counting only what it spent from its own start, so a resumed conversation's earlier
  ;; messages stay its earlier Attempt's.
  (let [tmp    (str (fs/create-temp-dir))
        claude (str tmp "/claude")
        codex  (str tmp "/codex")
        id     "0199aaaa-bbbb-cccc-dddd-eeeeffff0201"
        cx     "0199aaaa-bbbb-cccc-dddd-eeeeffff0202"
        msg    (fn [mid ts out]
                 (str "{\"type\": \"assistant\", \"timestamp\": \"" ts "\", \"message\": {\"id\": \"" mid
                      "\", \"model\": \"m\", \"usage\": {\"input_tokens\": 1, \"output_tokens\": " out "}}}\n"))]
    (try
      (fs/create-dirs (str claude "/-proj/" id "/subagents"))
      (spit (str claude "/-proj/" id ".jsonl")
            (str (msg "a" "2026-12-01T10:00:00.000Z" 10) (msg "b" "2026-12-01T11:00:00.000Z" 20)))
      (spit (str claude "/-proj/" id "/subagents/agent-x.jsonl") (msg "c" "2026-12-01T11:00:05.000Z" 5))
      (fs/create-dirs (str codex "/2026/12/01"))
      (spit (str codex "/2026/12/01/rollout-2026-12-01T10-00-00-" cx ".jsonl")
            (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" cx
                 "\", \"cwd\": \"/wt\", \"source\": \"exec\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"gpt-5\"}}\n"
                 "{\"timestamp\": \"2026-12-01T10:00:10.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": "
                 "{\"total_token_usage\": {\"total_tokens\": 1100}, \"last_token_usage\": "
                 "{\"input_tokens\": 1000, \"cached_input_tokens\": 200, \"output_tokens\": 100}}}}\n"))
      (is (= {"m" {:input 3 :output 35}} (sut/conversation-tokens claude codex id nil))
          "the whole conversation, its subagent's messages with it")
      (is (= {"m" {:input 2 :output 25}}
             (sut/conversation-tokens claude codex id (inst-ms #inst "2026-12-01T10:30:00.000Z")))
          "only what it spent from the start on")
      (is (= {"gpt-5" {:input 800 :output 100 :cache-read 200}} (sut/conversation-tokens claude codex cx nil))
          "a `codex exec` conversation's rollout is read whole by its id")
      (is (= {} (sut/conversation-tokens claude codex "0199aaaa-bbbb-cccc-dddd-eeeeffff0299" nil))
          "none where the host holds no transcript of it")
      (is (= {} (sut/conversation-tokens claude codex "job/1" nil)) "nor for a name that is no conversation's")
      (finally (fs/delete-tree tmp)))))

(deftest a-transcript-that-does-not-read-is-never-counted-as-nothing-spent
  ;; [tokens-only-from-the-store]: the Attempt's end keeps what its executor reported where this
  ;; throws; an empty answer would replace it with no spend at all.
  (let [tmp    (str (fs/create-temp-dir))
        claude (str tmp "/claude")
        codex  (str tmp "/codex")
        id     "0199aaaa-bbbb-cccc-dddd-eeeeffff0203"
        cx     "0199aaaa-bbbb-cccc-dddd-eeeeffff0204"
        held   [(str claude "/-proj/" id ".jsonl")
                (str codex "/2026/12/01/rollout-2026-12-01T10-00-00-" cx ".jsonl")]]
    (try
      (doseq [f held]
        (fs/create-dirs (fs/parent f))
        (spit f "{}\n")
        (.setReadable (java.io.File. ^String f) false false))
      (is (thrown? Exception (sut/conversation-tokens claude codex id nil)) "a Claude Code transcript")
      (is (thrown? Exception (sut/conversation-tokens claude codex cx nil)) "a Codex rollout")
      (finally
        (doseq [f held] (.setReadable (java.io.File. ^String f) true false))
        (fs/delete-tree tmp)))))

(deftest a-transcript-read-only-in-part-is-never-counted-as-what-was-spent
  ;; [tokens-only-from-the-store]: a line that does not read may carry spend, so the part that
  ;; reads is no count of the Attempt: this throws, and the executor's report stands.
  (let [tmp    (str (fs/create-temp-dir))
        claude (str tmp "/claude")
        codex  (str tmp "/codex")
        id     "0199aaaa-bbbb-cccc-dddd-eeeeffff0205"
        cx     "0199aaaa-bbbb-cccc-dddd-eeeeffff0206"
        main   (str claude "/-proj/" id ".jsonl")
        sub    (str claude "/-proj/" id "/subagents/agent-x.jsonl")
        roll   (fn [h] (str codex "/2026/12/01/rollout-2026-12-01T" h "-00-00-" cx ".jsonl"))
        msg    (fn [mid out]
                 (str "{\"type\": \"assistant\", \"timestamp\": \"2026-12-01T10:00:00.000Z\", \"message\": {\"id\": \""
                      mid "\", \"model\": \"m\", \"usage\": {\"input_tokens\": 1, \"output_tokens\": " out "}}}\n"))
        meta-l (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" cx "\"}}\n")
        rec    (fn [rid]
                 (str "{\"timestamp\": \"2026-12-01T10:00:05.000Z\", \"type\": \"token_usage_record\", \"payload\": {\"response_id\": \""
                      rid "\", \"usage\": {\"input_tokens\": 10, \"output_tokens\": 5}}}\n"))
        tokens #(sut/conversation-tokens claude codex % nil)]
    (try
      (fs/create-dirs (fs/parent sub))
      (fs/create-dirs (fs/parent (roll "10")))
      (doseq [[what text] {"malformed JSON" (str (msg "a" 10) "{\"type\": \n")
                           "nothing but malformed JSON" "{\"type\": \n"
                           "a count that is none" (str (msg "a" 10) (msg "b" "\"many\""))
                           "a last line cut short" (str (msg "a" 10) "{\"type\": \"assis")}]
        (spit main text)
        (is (thrown? Exception (tokens id)) what))
      (spit main (msg "a" 10))
      (spit sub "not json\n")
      (is (thrown? Exception (tokens id)) "a subagent's file")
      (spit sub (msg "c" 5))
      (is (= {"m" {:input 2 :output 15}} (tokens id)) "read whole, it is the count")
      (spit (roll "10") (str meta-l (rec "r1") "not json\n"))
      (is (thrown? Exception (tokens cx)) "a Codex rollout")
      (spit (roll "10") (str meta-l (rec "r1")))
      (is (= 5 (reduce + (map :output (vals (tokens cx))))) "read whole, it is the count")
      (spit (roll "11") (str meta-l (rec "r2")))
      (is (thrown? Exception (tokens cx)) "a later rollout that does not place its responses")
      (finally (fs/delete-tree tmp)))))

(deftest macos-host-figures-from-sysctl-and-vm-stat
  (let [pts (sut/darwin-host-points "{ 8.87 17.55 28.88 }\n"
                                    "total = 2048.00M  used = 852.50M  free = 1195.50M  (encrypted)\n"
                                    "51539607552\n"
                                    (str "Mach Virtual Memory Statistics: (page size of 16384 bytes)\n"
                                         "Pages free:                                   289756.\n"
                                         "Pages active:                                1139440.\n"
                                         "Pages inactive:                              1104588.\n"
                                         "Pages speculative:                             37936.\n")
                                    7)
        by (into {} (map (juxt :metric :v)) pts)]
    (is (every? #(= "host" (:unit %)) pts))
    (is (= {:host/load1 8.87 :host/load5 17.55 :host/load15 28.88
            :host/swap-used-bytes (long (* 852.5 1024 1024))
            :host/mem-total-bytes 51539607552
            :host/mem-available-bytes (* 16384 (+ 289756 1104588 37936))}
           by))
    (testing "a figure its output lacks yields no point, never a zero"
      (is (empty? (sut/darwin-host-points "" "" "" "" 7)))
      (is (= [{:unit "host" :metric :host/cpu-busy :t 7 :v 4.5}] (sut/darwin-host-points "" "" "" "" 7 4.5))
          "the cores busy as the gate measured them, when given"))))

(deftest a-launchd-services-figures-are-recorded-under-its-label
  (let [svcs (sut/launchd-services (str "PID\tStatus\tLabel\n"
                                        "4294\t0\tdev.nido.mothership.core\n"
                                        "-\t0\tdev.nido.mothership.stopped\n"
                                        "512\t0\tcom.apple.something\n"
                                        "4504\t0\tdev.nido.mothership.dashboard\n"))]
    (is (= {"dev.nido.mothership.core" 4294 "dev.nido.mothership.dashboard" 4504} svcs)
        "only running dev.nido.* services")
    (let [pts (sut/service-points svcs " 4294 1687200   6.1\n 4504  465360   0.4\n 999 1 1.0\n" 7)]
      (is (= #{["dev.nido.mothership.core" :unit/mem-bytes (* 1024 1687200)]
               ["dev.nido.mothership.core" :unit/cpu-pct 6.1]
               ["dev.nido.mothership.dashboard" :unit/mem-bytes (* 1024 465360)]
               ["dev.nido.mothership.dashboard" :unit/cpu-pct 0.4]}
             (set (map (juxt :unit :metric :v) pts))))
      (is (every? :partial pts) "a service's own process, not its whole tree"))))
