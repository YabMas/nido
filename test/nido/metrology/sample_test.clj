(ns nido.metrology.sample-test
  "Every figure the metric catalog names, read by its sampler from a fixture /proc or cgroup tree
   or a recorded tool output (test/fixtures/metrology), with the value expected stated — no live
   host. sample! is exercised over the same fixtures with its tools answered from recordings."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.metrology.sample :as sut]))

(def ^:private fx "test/fixtures/metrology")
(def ^:private proc-root (str fx "/proc"))
(def ^:private cgroup-root (str fx "/cgroup"))
(defn- recorded [f] (slurp (str fx "/" f)))

(defn- full-id [c] (apply str (repeat 64 c)))
(def ^:private run-unit "nido-ctr-0123456789abcdef")
(def ^:private svc-unit "nido-c-brian-a")
(def ^:private core-unit "nido-c-core")
(def ^:private containers
  "The clutch's containers as the runtime lists them, {full-id name}: a Job's, a session's and the
   core's. The fixture's fourth container (dddd…) is nobody of the clutch's."
  {(full-id "a") run-unit (full-id "b") svc-unit (full-id "c") core-unit})
(def ^:private slices #{"nido-jobs.slice" "nido-sessions.slice"})

(defn- by [points]
  (into {} (map (fn [p] [[(:unit p) (:metric p) (:label p)] p])) points))

(defn- v
  "The value of the series `unit` `metric` — with `label`, where its points carry one."
  ([points unit metric] (v points unit metric nil))
  ([points unit metric label] (:v (get (by points) [unit metric label]))))

(defn- close? [a b] (and (some? a) (< (Math/abs (- (double a) (double b))) 1e-6)))

(def ^:private host (sut/host-points proc-root cgroup-root (recorded "df.txt") 7))
(def ^:private units (sut/unit-points (sut/unit-census cgroup-root containers) proc-root 7))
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
  (testing "the io controller, from the runtime's root cgroup.subtree_control"
    (is (= 0 (v host "host" :host/io-controller)) "cpu memory pids: not handed down")
    (is (= 1 (v (sut/host-points proc-root (str fx "/cgroup-io") "" 7) "host" :host/io-controller))
        "cpu io memory pids: handed down")
    (is (nil? (v (sut/host-points proc-root (str fx "/nowhere") "" 7) "host" :host/io-controller))
        "no cgroup tree, no source: no point, never a zero"))
  (is (every? #(= 7 (:t %)) host)))

(deftest a-containers-usage-is-recorded-under-its-name
  ;; A Job's container is named by its Enclosure id, so a reader joins its usage to its Job
  ;; through the Enclosure port; found by its id, under either of Docker's cgroup drivers.
  (let [root (str (fs/create-temp-dir))]
    (try
      (doseq [d [(str "nido-jobs.slice/" (full-id "e"))                          ; cgroupfs (OrbStack)
                 (str "nido.slice/nido-sessions.slice/docker-" (full-id "f") ".scope")  ; systemd (devbox)
                 (str "docker/" (full-id "9"))]]                                 ; a role container, cgroupfs
        (fs/create-dirs (str root "/" d)))
      (is (= {"nido-jobs.slice" (str root "/nido-jobs.slice")
              "nido-ctr-00000000000000ee" (str root "/nido-jobs.slice/" (full-id "e"))
              "nido-sessions.slice" (str root "/nido.slice/nido-sessions.slice")
              "nido-c-p-s" (str root "/nido.slice/nido-sessions.slice/docker-" (full-id "f") ".scope")
              "nido-c-intake" (str root "/docker/" (full-id "9"))}
             (sut/unit-census root {(full-id "e") "nido-ctr-00000000000000ee"
                                    (full-id "f") "nido-c-p-s"
                                    (full-id "9") "nido-c-intake"
                                    (full-id "7") "nido-c-gone"})))
      (finally (fs/delete-tree root)))))

(deftest the-runtimes-listing-reads-as-the-clutchs-containers
  (is (= {(full-id "a") "nido-ctr-0123456789abcdef" (full-id "c") "nido-c-core"}
         (sut/containers (str (full-id "a") "\tnido-ctr-0123456789abcdef\n" (full-id "c") "\tnido-c-core\n\n"))))
  (is (= {} (sut/containers ""))))

(deftest unit-figures-from-each-units-cgroup
  (is (= (into #{run-unit svc-unit core-unit} slices) (set (map :unit units)))
      "the job and session slices and the clutch's containers — nobody else's")
  (testing "a Job's container with io.stat"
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
  (testing "OOM counters from memory.events: a container's own, and its slice's, which keeps a kill
            the container it happened in did not live to be read with"
    (is (= 1 (v units run-unit :unit/oom-events)))
    (is (= 2 (v units run-unit :unit/oom-kills)))
    (is (= 5 (v units "nido-jobs.slice" :unit/oom-kills)))
    (is (nil? (v units svc-unit :unit/oom-kills)) "no memory.events: no point, never a zero"))
  (testing "a figure with no source yields no point"
    (is (= 1073741824 (v units core-unit :unit/mem-bytes)))
    (is (nil? (v units core-unit :unit/io-read-bytes)) "no io.stat and no members")
    (is (nil? (v units core-unit :unit/psi-cpu-some-us)) "no cpu.pressure")))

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

(deftest dir-figures-from-recorded-du
  (is (= (* 4096 1024) (v dirs "/home/u/.nido/review" :dir/size-bytes)))
  (is (= (* 6152 1024) (v dirs "/home/u/.nido/coordinator" :dir/size-bytes)))
  (is (= 0 (v dirs "/home/u/.nido/bin" :dir/size-bytes))))

(deftest a-name-no-line-can-hold-is-measured-as-itself-or-not-at-all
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
        read (set (map :metric (concat host units readings jvms dirs agents)))
        labelled (set (keep #(when (:label %) (:metric %)) (concat host units jvms dirs agents)))]
    (doseq [[m e] cat]
      (is (#{:host :unit :jvm :dir :agent} (:layer e)) (str m " has a layer"))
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
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/home/u/.nido"
                                  :containers containers})]
        (is (= :fast (:kind r)))
        (is (int? (:at r)))
        (is (= (into #{run-unit svc-unit core-unit} slices) (:covered r)))
        (is (= (* 553334104 1024) (v (:points r) "mapper/ubuntu--vg-nido" :disk/free-bytes))
            "free space from the df it captured")
        (is (= ["df" "-Pk" "/home/u/.nido"] (:argv (first @calls))))
        (is (= 5000 (:limit-ms (first @calls))) "df runs under its limit"))
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h" :containers {}})]
        (is (= slices (:covered r)) "no container of the clutch's: its class slices alone, covered"))
      (with-redefs [fs/list-dir (fn [& _] (throw (java.io.IOException. "Permission denied")))]
        (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h" :containers containers})]
          (is (= :fast (:failed r)) "a walk that does not complete fails the pass")
          (is (str/includes? (:why r) "Permission denied"))
          (is (not (contains? r :points))))))
    (testing "in nido's runtime, the clutch's containers are the runtime's listing of them"
      (with-redefs [sut/tool (fn [n] n)
                    nido.platform.enclosure.container/runtime? (constantly true)
                    sut/run (answering calls [[#"^df " (recorded "df.txt")]
                                              [#" ps -a --no-trunc --filter label=nido.clutch="
                                               (str (full-id "a") "\t" run-unit "\n")]])]
        (is (= (into #{run-unit} slices)
               (:covered (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h"})))))
      (with-redefs [sut/tool (fn [n] n)
                    nido.platform.enclosure.container/runtime? (constantly true)
                    sut/run (answering calls [[#"^df " (recorded "df.txt")]])]
        (is (= :fast (:failed (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h"})))
            "a runtime that does not answer fails the pass: its coverage would vanish every unit")))))

(deftest a-fast-pass-reads-what-the-clutch-s-core-says-of-its-readings
  (fs/with-temp-dir [home {}]
    (fs/create-dirs (fs/path home "core"))
    (with-redefs [sut/tool (fn [n] n)
                  sut/run (answering (atom []) [[#"^df " (recorded "df.txt")]])]
      (let [lags (fn [clutch]
                   (spit (str (fs/path home "core" "derivation.edn"))
                         (pr-str (assoc said :at (System/currentTimeMillis))))
                   (for [p (:points (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home (str home)
                                                        :clutch clutch :containers {(full-id "a") "nido-x-core"}}))
                         :when (= :readings/lag (:metric p))]
                     [(:unit p) (:v p)]))]
        (is (= [["nido-x-core" 10]] (lags "x")) "under its core's container")
        (is (= [] (lags "other")) "and not where the pass found no container of that core")))))

(deftest a-fast-pass-reads-the-units-its-coverage-names
  (let [census (sut/unit-census cgroup-root containers)
        walks (atom 0)]
    (with-redefs [sut/tool (fn [n] n)
                  sut/run (answering (atom []) [[#"^df " (recorded "df.txt")]])
                  ;; A scope that starts between two walks of the tree is in the second alone.
                  sut/unit-census (fn [_ _] (if (zero? (dec (swap! walks inc))) (dissoc census run-unit) census))]
      (let [r (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root :home "/h" :containers containers})
            measured (set (keep #(when (str/starts-with? (str (namespace (:metric %))) "unit") (:unit %)) (:points r)))]
        (is (= 1 @walks) "one walk of the tree per pass")
        (is (= (into #{svc-unit core-unit} slices) (:covered r)))
        (is (set/subset? measured (:covered r)) "no point of a unit the pass does not cover")))))

(deftest a-jvm-pass-reads-each-java-under-the-container-it-runs-in
  ;; A container's /proc shows its own processes alone: every JVM it shows is its own.
  (let [calls (atom [])]
    (with-redefs-fn {#'sut/tool (constantly "jstat")
                     #'sut/own-unit (constantly svc-unit)
                     #'sut/run (answering calls [[#"jstat -gc 101" (recorded "jstat-gc-snap.txt")]
                                                 [#"jstat -gc 103" (recorded "jstat-no-hsperfdata.txt")]])}
      #(let [r (sut/sample! :jvm {:proc-root proc-root :cgroup-root cgroup-root})]
         (is (= #{svc-unit} (:covered r)) "103 has no hsperfdata: read, but yields nothing")
         (is (= 7 (v (:points r) svc-unit :jvm/threads "101")))
         (is (= 2 (v (:points r) "host" :jvm/live-count)))))))

(deftest a-hostname-names-the-unit-only-in-nido-s-runtime
  (doseq [[env unit] {{"NIDO_RUNTIME" "1" "HOSTNAME" "nido-c-core"} "nido-c-core"
                      {"HOSTNAME" "somebodys-machine"} "host"
                      {"NIDO_RUNTIME" "1"} "host"}
          :let [{:keys [out err]} (p/sh {:env (merge (dissoc (into {} (System/getenv)) "NIDO_RUNTIME" "HOSTNAME") env)}
                                        "bb" "-e" "(require 'nido.metrology.sample) (print (#'nido.metrology.sample/own-unit))")]]
    (is (= unit out) (str (pr-str env) " " err))))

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
                                                        :home tmp :tool-limits-ms {"df" 300}
                                                        :containers containers}))]
            (is (< ms 3000) "the :fast pass is not stalled")
            (is (= (into #{run-unit svc-unit core-unit} slices) (:covered r)))
            (is (some? (v (:points r) "host" :host/load1)) "every other host figure is read")
            (is (some? (v (:points r) svc-unit :unit/mem-bytes)) "and every unit's")
            (is (not-any? #(#{:disk/free-bytes :disk/size-bytes} (:metric %)) (:points r))
                "no free-space point, never a zero"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hung-listing-of-the-containers-fails-the-fast-pass
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (let [docker (fixture-tool! tmp "docker" (str "echo $$ > " tmp "/pid; exec sleep " never-on-its-own))]
        (with-redefs-fn {#'sut/runtime-cli (delay docker)
                         #'nido.platform.enclosure.container/runtime? (constantly true)}
          #(let [[r ms] (elapsed-ms (fn [] (sut/sample! :fast {:proc-root proc-root :cgroup-root cgroup-root
                                                               :home tmp :tool-limits-ms {"docker" limit-ms}})))]
             (is (< ms within-ms) "it ends at the listing's limit")
             (is (= :fast (:failed r)) "with no container known, every one would read as vanished")
             (is (not (contains? r :points)))
             (is (gone? (str tmp "/pid") 60000) "the hung listing is killed"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-hung-jstat-costs-only-its-jvms-points
  (let [tmp (str (fs/create-temp-dir)) procs (str tmp "/proc")]
    (try
      (doseq [pid [301 302]]
        (fs/create-dirs (str procs "/" pid))
        (spit (str procs "/" pid "/comm") "java\n"))
      (let [jstat (fixture-tool! tmp "jstat"
                                 (str "for a; do last=$a; done\n"
                                      "[ \"$last\" = 302 ] && exec sleep " never-on-its-own "\n"
                                      "cat " (fs/absolutize (str fx "/jstat-gc-snap.txt"))))]
        (with-redefs-fn {#'sut/tool (fn [n] (when (= "jstat" n) jstat))
                         #'sut/own-unit (constantly svc-unit)}
          #(let [[r ms] (elapsed-ms (fn [] (sut/sample! :jvm {:proc-root procs :cgroup-root cgroup-root
                                                              :tool-limits-ms {"jstat" limit-ms}})))]
             (is (< ms within-ms) "two hung calls, ended together at their limit")
             (is (= 7 (v (:points r) svc-unit :jvm/threads "301")))
             (is (nil? (v (:points r) svc-unit :jvm/threads "302")) "the hung JVM yields no point"))))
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
      (doseq [pid [301 302]]
        (fs/create-dirs (str procs "/" pid))
        (spit (str procs "/" pid "/comm") "java\n"))
      (let [jstat (fixture-tool! tmp "jstat" (str "exec sleep " never-on-its-own))]
        (with-redefs [sut/tool (fn [n] (when (= "jstat" n) jstat))]
          (let [[_ ms] (elapsed-ms #(sut/sample! :jvm {:proc-root procs :cgroup-root cgroup-root
                                                       :tool-limits-ms {"jstat" limit-ms}}))]
            (is (< ms within-ms) "four hung jstat calls, two per JVM, end together at one limit"))))
      (finally (fs/delete-tree tmp)))))

(deftest every-tool-has-a-limit
  (is (= #{"df" "docker" "jstat" "du"} (set (keys @#'sut/tool-limits))))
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

(deftest a-conversation-s-totals-count-its-subagents
  (is (= [20 66 374 28]
         (mapv #(v agents conv-1 %) [:agent/conversation-input-tokens :agent/conversation-output-tokens
                                     :agent/conversation-cache-read-tokens :agent/conversation-cache-write-tokens]))
      "both its models and its two subagents: 10+3+3+4, 50+7+5+4, 100+200+70+4, 20+0+4+4")
  (is (= [300 70 1200 0]
         (mapv #(v agents codex-1 %) [:agent/conversation-input-tokens :agent/conversation-output-tokens
                                      :agent/conversation-cache-read-tokens :agent/conversation-cache-write-tokens]))))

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
      (testing "a transcript that does not read is told to the one who asks, never only skipped"
        (let [told   (atom [])
              told!  (fn [conv why] (swap! told conj [conv (string? why)]))
              broken (fn [& _] (throw (java.io.IOException. "no")))
              dir    (fs/path tmp "claude" (#'sut/project-dir-name "/wt"))]
          (fs/create-dirs dir)
          (spit (str (fs/path dir "c1.jsonl")) "{}\n")
          (with-redefs-fn {#'sut/file-data broken}
            #(do (is (= {} (sut/dir-conversations (str (fs/path tmp "claude")) ["/wt"] nil nil told!)))
                 (is (= {} (sut/dir-codex-conversations tmp ["/wt"] nil nil told!)))))
          (is (= [["c1" true] [nil true] [nil true] [nil true]] @told))
          (testing "but where no such agent ever ran there is nothing to read, and nothing to tell"
            (reset! told [])
            (is (= {} (sut/dir-conversations (str (fs/path tmp "none")) ["/wt"] nil nil told!)
                   (sut/dir-conversations (str (fs/path tmp "claude")) ["/other"] nil nil told!)
                   (sut/dir-codex-conversations (str (fs/path tmp "none")) ["/wt"] nil nil told!)))
            (is (= [] @told)))))
      (finally (fs/delete-tree tmp)))))

(deftest the-census-walks-every-class-slice-the-runtime-places-containers-in
  ;; Docker's systemd driver nests a class slice under nido.slice, its cgroupfs driver puts it at
  ;; the root: either is measured under its own name, and a container under it under its name.
  (let [root (str (fs/create-temp-dir))]
    (try
      (doseq [d [(str "nido.slice/nido-jobs.slice/docker-" (full-id "a") ".scope")
                 (str "nido-sessions.slice/" (full-id "b"))]]
        (fs/create-dirs (str root "/" d)))
      (is (= #{"nido-jobs.slice" "nido-sessions.slice" run-unit svc-unit}
             (set (keys (sut/unit-census root {(full-id "a") run-unit (full-id "b") svc-unit})))))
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
