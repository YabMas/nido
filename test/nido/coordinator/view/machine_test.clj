(ns nido.coordinator.view.machine-test
  "view-machine against a MachineInput written here — points, events, records, AccountingRows and
   the Enclosures the core records, whose figures are worked out in advance — and gather against a
   store directory and records written here."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.accounting :as accounting]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.view.machine :as sut]
   [nido.metrology.store :as store]
   [nido.platform.project :as project]))

(defn- close? [a b] (and (number? a) (number? b) (< (Math/abs (- (double a) (double b))) 1e-6)))
(defn- fig-v [f] (if (map? f) (:value f) f))

(def ^:private T 1800000000000)
(def ^:private step 15000)
(defn- t [i] (- T (* (- 25 i) step)))

;; Units are named as Metrology records them: by the id of the Enclosure the core records — a
;; nonce, which says nothing of whose it is.
(def jvm-job "nido-enc-job-00000000000000a1")
(def run-scope "nido-enc-job-00000000000000a2")
(def failed-run "nido-enc-job-00000000000000a3")
(def agent-scope "nido-enc-job-00000000000000a4")
(def pg-scope "nido-enc-session-00000000000000b1")
(def trigger-scope "nido-enc-job-00000000000000a5")
(def legacy "nido-run-0123456789abcdef.scope")
(def ^:private pids-only "nido-enc-job-00000000000000e1")
(def ^:private unread-scope "nido-enc-job-00000000000000e2")

(def ^:private ws-1-chain [{:kind :unit-of-work :id "u-feat"} {:kind :workstream :id "nido/ws-1"}])
(def ^:private session-key "session:nido/nido--feat")

(defn- job-enc [job type owners] {:class :job :owners owners :of {:job job :type type}})
(defn- session-enc [] {:class :session :owners [{:kind :session :id session-key}] :of {:session session-key}})

(def enclosures
  "What the core records of each unit but `legacy`, which no recorded Enclosure is: Jobs of ws-1 —
   one running a JVM, a unit's agent, one that failed, a review loop's, and two the regressions
   below give readings of their own — a trigger run's Job, and the Session's cluster."
  {jvm-job (job-enc "j-jvm" :command ws-1-chain)
   run-scope (job-enc "j-abc" :agent ws-1-chain)
   failed-run (job-enc "j-bad" :agent ws-1-chain)
   agent-scope (job-enc "j-loop" :review [{:kind :workstream :id "nido/ws-1"}])
   pids-only (job-enc "j-pid" :agent ws-1-chain)
   unread-scope (job-enc "j-unread" :agent ws-1-chain)
   trigger-scope (job-enc "j-trig" :agent [{:kind :unit-of-work :id "work:nido/r-1"}])
   pg-scope (session-enc)})

(defn- row [m] (merge {:requests [] :queue-ms 0 :starved-ms 0 :held-ms 0 :running-ms 0 :attempts 1
                       :conversations {} :tokens {} :usage {} :project "nido"}
                      m))

(def rows
  "The AccountingRows that ended in the window: the failed Job, the loop's relaunch, the trigger
   run's Job, and a Session's down, which no Job wait counts."
  [{:ws "nido/ws-1" :ended-at (t 20)
    :row (row {:job "j-bad" :type :agent :owners ws-1-chain :outcome :failed :enclosures [failed-run]
               :queue-ms 30000 :starved-ms 10000 :usage {:cpu-usec {:value 6000000 :partial false}}})}
   {:ws "loop:nido/loop-7" :ended-at (t 24)
    :row (row {:job "j-loop-1" :type :review :owners [{:kind :workstream :id "nido/ws-1"}] :outcome :succeeded
               :review {:loop "loop-7" :round 1 :role :reviewer :attempt :relaunch} :enclosures [agent-scope]
               :usage {:cpu-usec {:value 2000000 :partial true}}})}
   {:ws "work:nido/r-1" :ended-at (t 15)
    :row (row {:job "j-trig" :type :agent :owners [{:kind :unit-of-work :id "work:nido/r-1"}] :outcome :succeeded
               :trigger "triage" :enclosures [trigger-scope] :queue-ms 30000 :starved-ms 15000})}
   {:ws session-key :ended-at (t 21)
    :row (row {:session session-key :type :session :owners [{:kind :session :id session-key}] :outcome :succeeded
               :attempts 0 :queue-ms 99000})}])

(defn- series [unit metric pts & [label]]
  [[unit metric label] (mapv (fn [[i v & [p]]] (cond-> {:t (t i) :v v} p (assoc :partial true))) pts)])

(defn- ramp
  "25 points of a counter that grows `per` every step from `from`."
  [from per]
  (mapv (fn [i] [i (+ from (* per i))]) (range 1 26)))

(defn- flat [v] (mapv (fn [i] [i v]) (range 1 26)))

(def host-series
  (into {}
        [(series "host" :host/cpu-user-seconds (ramp 0 30))
         (series "host" :host/cpu-system-seconds (ramp 0 15))
         (series "host" :host/cpu-idle-seconds (ramp 0 70))
         (series "host" :host/cpu-iowait-seconds (ramp 0 5))
         ;; load1 is 1.0 until the newest pass reads 9.0: a spike.
         (series "host" :host/load1 (conj (vec (butlast (flat 1.0))) [25 9.0]))
         (series "host" :host/load5 (flat 2.0))
         (series "host" :host/load15 (flat 4.0))
         (series "host" :host/psi-cpu-some-us (ramp 0 1500000))
         (series "host" :host/psi-memory-some-us (ramp 0 750000))
         (series "host" :host/psi-memory-full-us (flat 10))
         (series "host" :host/psi-io-some-us (ramp 0 3000000))
         (series "host" :host/psi-io-full-us (ramp 0 1500000))
         (series "host" :host/mem-available-bytes (flat 50e9))
         (series "host" :host/mem-total-bytes (flat 100e9))
         (series "host" :host/swap-used-bytes (flat 1e9))
         (series "nvme0n1" :disk/read-bytes (ramp 0 15e6))
         (series "dm-0" :disk/read-bytes (ramp 0 15e6))
         (series "nvme0n1" :disk/write-bytes (ramp 0 30e6))
         (series "mapper/vg" :disk/free-bytes (flat 200e9))
         (series "mapper/vg" :disk/size-bytes (flat 500e9))]))

(def unit-series
  (into {}
        [(series jvm-job :unit/mem-bytes [[11 2e9] [24 2e9] [25 3e9]])
         (series jvm-job :unit/mem-peak-bytes [[11 4e9] [24 4e9] [25 4e9]])
         (series jvm-job :unit/cpu-usec [[11 10e6] [24 18e6] [25 20e6]])
         (series jvm-job :unit/io-read-bytes [[11 100] [24 200] [25 300]])
         (series jvm-job :unit/io-write-bytes [[11 50] [24 70] [25 80]])
         (series jvm-job :jvm/heap-used-bytes [[25 1e8]] "4242")
         (series jvm-job :jvm/heap-capacity-bytes [[25 2e8]] "4242")
         (series jvm-job :jvm/gc-seconds [[25 3.5]] "4242")
         (series jvm-job :jvm/threads [[25 40]] "4242")
         (series run-scope :unit/mem-bytes [[24 1e9] [25 1e9]])
         (series run-scope :unit/mem-peak-bytes [[24 1.5e9] [25 1.5e9]])
         (series run-scope :unit/cpu-usec [[24 5e6] [25 8e6]])
         (series run-scope :unit/io-read-bytes [[24 10] [25 20]])
         (series run-scope :unit/io-write-bytes [[24 5] [25 6]])
         (series failed-run :unit/mem-bytes [[18 1.2e9] [19 1.2e9]])
         (series failed-run :unit/mem-peak-bytes [[18 1.3e9] [19 1.3e9]])
         (series failed-run :unit/cpu-usec [[18 4e6] [19 6e6]])
         (series failed-run :unit/io-read-bytes [[18 5] [19 5]])
         (series failed-run :unit/io-write-bytes [[18 1] [19 1]])
         (series agent-scope :unit/mem-bytes [[25 0.5e9]])
         (series agent-scope :unit/mem-peak-bytes [[25 0.6e9]])
         (series agent-scope :unit/cpu-usec [[25 2e6]])
         (series agent-scope :unit/io-read-bytes [[25 9 true]])
         (series agent-scope :unit/io-write-bytes [[25 2 true]])
         (series pg-scope :unit/mem-bytes [[24 0.25e9] [25 0.25e9]])
         (series pg-scope :unit/mem-peak-bytes [[24 0.3e9] [25 0.3e9]])
         (series pg-scope :unit/cpu-usec [[24 3e6] [25 3e6]])
         (series pg-scope :unit/io-read-bytes [[24 1] [25 1]])
         (series pg-scope :unit/io-write-bytes [[24 1] [25 1]])
         (series trigger-scope :unit/mem-bytes [[10 0.1e9] [11 0.1e9]])
         (series trigger-scope :unit/mem-peak-bytes [[10 0.2e9] [11 0.2e9]])
         (series trigger-scope :unit/cpu-usec [[10 1e6] [11 2e6]])
         (series legacy :unit/mem-bytes [[25 1e8]])
         (series legacy :unit/cpu-usec [[25 1e6]])]))

(def events
  [{:at (t 1) :unit jvm-job :event :appeared}
   {:at (t 1) :unit pg-scope :event :appeared}
   {:at (t 1) :unit legacy :event :appeared}
   {:at (t 1) :unit failed-run :event :appeared}
   {:at (t 10) :unit trigger-scope :event :appeared}
   {:at (t 15) :unit trigger-scope :event :vanished}
   {:at (t 20) :unit failed-run :event :vanished}
   {:at (t 22) :unit run-scope :event :appeared}
   {:at (t 25) :unit agent-scope :event :appeared}])

(def work
  {:workstreams [{:project "nido" :ws-id "ws-1" :stage :in-progress :title "Feat"
                  :first-at (- (t 1) 3600000)
                  :sessions [{:name "feat" :cwd "/w/feat"}]
                  :turns [{:id "feat-abc" :unit "feat" :status :running}
                          {:id "feat-bad" :unit "feat" :status :failed}]
                  :landings [{:at (t 12) :landed-as "abc123" :title "first"}
                             {:at (t 24) :landed-as "owner/repo#5" :title "second"}]}]
   :loops [{:run-id "loop-7" :project "nido" :ws-id "ws-1" :kind :design-round :status :interrupted}]
   :runs [{:id "r-1" :project "nido" :trigger "triage" :status :done :fired-at (t 8)
           :turns [{:id "r-1 first" :status :completed}]}]
   :malformed []})

(def fleet
  {:readable? true
   :rows [{:instance-id "nido--feat" :project "nido" :session "feat" :bytes 0 :runtime-bytes 1.5e9 :idle-ms 7200000 :candidate? true}]
   :malformed []})

(def input
  (let [s (merge host-series unit-series)]
    {:now T :window :1h :tier :raw :store-from (t 1) :store-begun-by (t 1)
     :series s :history s :malformed [] :events events :records work :rows rows
     :enclosures enclosures :fleet fleet :gate nil}))

(defn- unit-row [m unit] (some #(when (= unit (:unit %)) %) (:owners m)))
(defn- trend [m metric] (some #(when (= metric (:metric %)) %) (get-in m [:host :trends])))

(deftest owners-are-the-enclosures-the-core-records
  (is (= {:kind :job :lane :agent :job "j-abc" :owners ws-1-chain} (sut/owner-of run-scope enclosures))
      "a Job's, its JobType its lane, with the owner chain the core recorded")
  (is (= {:kind :session :lane :session :session session-key :owners [{:kind :session :id session-key}]}
         (sut/owner-of pg-scope enclosures)))
  (is (= {:kind :operator :lane :operator :clutch "operator:clutch"}
         (sut/owner-of "nido-enc-operator-00000000000000c1"
                       {"nido-enc-operator-00000000000000c1"
                        {:class :operator :owners [{:kind :operator :id "operator:clutch"}] :of {:operator "operator:clutch"}}})))
  (testing "a unit no recorded Enclosure is, is unattributed, saying why — whatever its name says"
    (doseq [u [legacy "nido-intake.service"
               "nido-jobs-job:nido\\x2fws\\x2d1\\x2fj\\x2d1_9b6eddb39d9749ff.slice"]]
      (let [o (sut/owner-of u enclosures)]
        (is (= :unattributed (:kind o)) u)
        (is (= :unattributed (:lane o)) u)
        (is (seq (:why o)) u)))))

(deftest unreadable-enclosures-leave-every-unit-unattributed-saying-why
  (let [m (sut/model (assoc input :enclosures {:unreadable "the core's Enclosures: the core did not answer: down"}))]
    (is (every? #(= {:kind :unattributed :lane :unattributed :why "the core's Enclosures: the core did not answer: down"}
                    (:owner %))
                (:owners m)))
    (is (= (count (:owners m)) (get-in m [:unattributed :units])) "counted, never dropped")
    (is (close? 3e9 (:mem-now (unit-row m jvm-job))) "each keeps its figures")))

(deftest the-host-now-and-over-the-window
  (let [m (sut/model input)
        now (get-in m [:host :now])]
    (is (= 8 (get-in m [:host :cores])) "120 CPU-seconds accrue every 15 s")
    (is (close? 0.375 (:cpu-busy now)) "user + system over every state: 45 / 120")
    (is (close? 1.125 (:load1-per-core now)))
    (is (close? 0.25 (:load5-per-core now)))
    (is (close? 0.5 (:load15-per-core now)))
    (is (close? 0.1 (:psi-cpu-some now)))
    (is (close? 0.05 (:psi-memory-some now)))
    (is (close? 0.0 (:psi-memory-full now)))
    (is (close? 0.2 (:psi-io-some now)))
    (is (close? 0.1 (:psi-io-full now)))
    (is (close? 50e9 (:mem-available now)))
    (is (close? 100e9 (:mem-total now)))
    (is (close? 1e9 (:swap-used now)))
    (is (close? 1e6 (:disk-read now)) "device-mapper volumes are not counted twice")
    (is (close? 2e6 (:disk-write now)))
    (is (= [{:unit "mapper/vg" :free 200e9 :size 500e9}] (get-in m [:host :mounts])))
    (testing "each trend's p50, p95 and max over the window"
      (let [l (trend m :load1-per-core)]
        (is (close? 0.125 (:p50 l)))
        (is (close? 0.125 (:p95 l)))
        (is (close? 1.125 (:max l))))
      (doseq [[k v] {:cpu-busy 0.375 :load5-per-core 0.25 :load15-per-core 0.5
                     :psi-cpu-some 0.1 :psi-memory-some 0.05 :psi-memory-full 0.0
                     :psi-io-some 0.2 :psi-io-full 0.1
                     :mem-available 50e9 :mem-total 100e9 :swap-used 1e9
                     :disk-read 1e6 :disk-write 2e6 :disk-free 200e9}]
        (let [tr (trend m k)]
          (is (some? tr) k)
          (is (close? v (:p50 tr)) k)
          (is (close? v (:p95 tr)) k)
          (is (close? v (:max tr)) k)))
      (is (= "mapper/vg" (:unit (trend m :disk-free))) "free space is a trend per mount"))
    (testing "a spike carries the lifecycle events of its own span"
      (is (= [{:t (t 25) :v 1.125
               :events [{:at (t 25) :unit agent-scope :event :appeared
                         :owner {:kind :job :lane :review :job "j-loop" :owners [{:kind :workstream :id "nido/ws-1"}]}}]}]
             (:spikes (trend m :load1-per-core))))
      (is (empty? (:spikes (trend m :cpu-busy)))))))

(def ^:private host-hour-buckets
  "Every host series as three hour buckets ending at T. A counter grows by the same amount each
   hour, so its rate is constant; a gauge's buckets have one mean and a larger maximum."
  (let [b (fn [i mean mx last] {:t (- T (* i 3600000)) :width 3600000 :min 0.0 :max mx
                                :sum (* 240 mean) :count 240 :last last})
        counter (fn [per-hour] (mapv (fn [i] (b i 0.0 0.0 (* per-hour (- 4 i)))) [3 2 1]))
        gauge (fn [mean mx] (mapv (fn [i] (b i mean mx mean)) [3 2 1]))]
    {["host" :host/cpu-user-seconds nil] (counter 7200)
     ["host" :host/cpu-system-seconds nil] (counter 3600)
     ["host" :host/cpu-idle-seconds nil] (counter 16800)
     ["host" :host/cpu-iowait-seconds nil] (counter 1200)
     ["host" :host/load1 nil] (gauge 8.0 16.0)
     ["host" :host/load5 nil] (gauge 4.0 8.0)
     ["host" :host/load15 nil] (gauge 2.0 4.0)
     ["host" :host/psi-cpu-some-us nil] (counter 3.6e8)
     ["host" :host/psi-memory-some-us nil] (counter 1.8e8)
     ["host" :host/psi-memory-full-us nil] (counter 0)
     ["host" :host/psi-io-some-us nil] (counter 7.2e8)
     ["host" :host/psi-io-full-us nil] (counter 3.6e8)
     ["host" :host/mem-available-bytes nil] (gauge 50e9 60e9)
     ["host" :host/mem-total-bytes nil] (gauge 100e9 100e9)
     ["host" :host/swap-used-bytes nil] (gauge 1e9 2e9)
     ["nvme0n1" :disk/read-bytes nil] (counter 3.6e9)
     ["dm-0" :disk/read-bytes nil] (counter 3.6e9)
     ["nvme0n1" :disk/write-bytes nil] (counter 7.2e9)
     ["mapper/vg" :disk/free-bytes nil] (gauge 200e9 250e9)}))

(deftest every-host-trend-over-hour-buckets
  (doseq [window [:24h :7d]]
    (let [m (sut/model (assoc input :window window :tier :1h :series host-hour-buckets))]
      (testing (str window ": a rate's p50 and p95 are its hourly rate, its maximum not retained")
        (doseq [[k v] {:cpu-busy 0.375 :psi-cpu-some 0.1 :psi-memory-some 0.05 :psi-memory-full 0.0
                       :psi-io-some 0.2 :psi-io-full 0.1 :disk-read 1e6 :disk-write 2e6}]
          (let [tr (trend m k)]
            (is (close? v (:p50 tr)) [window k])
            (is (close? v (:p95 tr)) [window k])
            (is (nil? (:value (:max tr))) [window k])
            (is (str/includes? (str (:unavailable (:max tr))) "not retained") [window k]))))
      (testing (str window ": a gauge's p50 and p95 are of its bucket means, its maximum the largest bucket maximum")
        (doseq [[k [mean mx]] {:load1-per-core [1.0 2.0] :load5-per-core [0.5 1.0] :load15-per-core [0.25 0.5]
                               :mem-available [50e9 60e9] :mem-total [100e9 100e9] :swap-used [1e9 2e9]
                               :disk-free [200e9 250e9]}]
          (let [tr (trend m k)]
            (is (close? mean (:p50 tr)) [window k])
            (is (close? mean (:p95 tr)) [window k])
            (is (close? mx (:max tr)) [window k])))))))

(deftest a-24h-window-says-its-last-hour-is-not-aggregated
  (let [b (fn [i v] {:t (- T (* i 3600000)) :width 3600000 :min v :max v :sum (* 240 v) :count 240 :last v})
        s {["host" :host/mem-available-bytes nil] [(b 3 40e9) (b 2 50e9)]}
        m (sut/model (assoc input :window :24h :tier :1h :series s))
        tr (trend m :mem-available)]
    (is (close? 50e9 (:value (:max tr))))
    (is (str/includes? (:partial (:max tr)) "not yet aggregated into hour buckets"))))

(deftest every-unit-with-its-figures
  (let [m (sut/model input)]
    (testing "a Job running a JVM"
      (let [u (unit-row m jvm-job)]
        (is (= ["nido" "ws-1"] (:workstream u)) "joined by the workstream its owner chain names")
        (is (close? 3e9 (:mem-now u)))
        (is (close? 4e9 (:mem-peak u)))
        (is (close? 20 (:cpu-seconds u)))
        (is (close? 300 (:io-read u)))
        (is (close? 80 (:io-write u)))
        (is (close? 20 (fig-v (:cpu-seconds-window u)))
            "it appeared in the window, so its counter counts from 0 there: 20 − 0")))
    (testing "a core run"
      (let [u (unit-row m run-scope)]
        (is (close? 1e9 (:mem-now u)))
        (is (close? 1.5e9 (:mem-peak u)))
        (is (close? 8 (:cpu-seconds u)))
        (is (close? 20 (:io-read u)))
        (is (close? 6 (:io-write u)))))
    (testing "a review-loop agent, its I/O partial with why"
      (let [u (unit-row m agent-scope)]
        (is (= ["nido" "ws-1"] (:workstream u)) "joined through the workstream its owner chain names")
        (is (close? 0.5e9 (:mem-now u)))
        (is (close? 0.6e9 (:mem-peak u)))
        (is (close? 2 (:cpu-seconds u)))
        (is (close? 9 (:value (:io-read u))))
        (is (str/includes? (:partial (:io-read u)) "exited members"))))
    (testing "a vanished unit has no memory now, saying why — never 0"
      (let [u (unit-row m failed-run)]
        (is (false? (:live? u)))
        (is (str/includes? (:unavailable (:mem-now u)) "not running"))
        (is (close? 6 (:cpu-seconds u)) "its newest reading is 15 s before it vanished: whole")))
    (testing "a lifetime figure whose series ended long before its unit vanished is partial"
      (let [u (unit-row m trigger-scope)]
        (is (close? 2 (:value (:cpu-seconds u))))
        (is (str/includes? (:partial (:cpu-seconds u)) "before it vanished"))))
    (testing "a Session's unit belongs to no workstream"
      (is (nil? (:workstream (unit-row m pg-scope))) "a Session's owner chain names no workstream"))
    (testing "a figure with no source is unavailable with why"
      (is (str/includes? (:unavailable (:mem-peak (unit-row m legacy))) "never read")))))

(deftest jvms-each-have-a-row-of-their-own
  (let [m (sut/model input)
        [jvm] (:jvms m)]
    (is (= [jvm-job "4242"] [(:unit jvm) (:label jvm)]))
    (is (close? 1e8 (get-in jvm [:figures :heap-used])))
    (is (close? 2e8 (get-in jvm [:figures :heap-capacity])))
    (is (close? 3.5 (get-in jvm [:figures :gc-seconds])))
    (is (= 40 (get-in jvm [:figures :threads])))
    (is (str/includes? (:unavailable (get-in jvm [:figures :metaspace-used])) "no jvm/metaspace-used-bytes reading")
        "a metric its series lacks is unavailable, the row kept")
    (doseq [row [jvm] k [:mem-now :mem-peak :cpu-seconds :io-read :io-write]]
      (is (str/includes? (:unavailable (get-in row [:figures k])) "samples memory, CPU and I/O per unit") k))))

(deftest a-jvm-that-stopped-is-not-shown-as-current
  ;; The session's jvm-job restarted: its old scope — the same owner, another scope name — ran
  ;; JVM 1111 and vanished; the live scope runs 4242 and ran 3333, which exited before the newest
  ;; JVM pass.
  (let [old-service "nido-enc-job-00000000000000d1"
        stale (into {}
                    [(series old-service :unit/mem-bytes [[2 1e9] [8 1e9]])
                     (series old-service :jvm/heap-used-bytes [[8 5e8]] "1111")
                     (series old-service :jvm/threads [[8 30]] "1111")
                     (series jvm-job :jvm/heap-used-bytes [[20 7e8]] "3333")
                     (series jvm-job :jvm/threads [[20 12]] "3333")])
        m (sut/model (-> input
                         (update :history merge stale)
                         (update :series merge stale)
                         (update :events into [{:at (t 1) :unit old-service :event :appeared}
                                               {:at (t 9) :unit old-service :event :vanished}])))]
    (is (= [[jvm-job "4242"]] (mapv (juxt :unit :label) (:jvms m)))
        "only the JVM running now: not the stopped scope's, nor the one that exited in a live scope")
    (is (not (:live? (unit-row m old-service))) "the stopped scope stays an owner, read as not running")
    (is (str/includes? (str (:unavailable (:mem-now (unit-row m old-service)))) "not running"))))

(deftest rollups-per-workstream-lane-and-stage
  (let [m (sut/model input)
        [ws] (get-in m [:rollups :workstreams :rows])
        [stage] (get-in m [:rollups :stages :rows])
        lanes (into {} (map (juxt :key identity)) (get-in m [:rollups :lanes]))]
    (doseq [[what r] {"the workstream" ws "its stage" stage}]
      (testing what
        (is (= 4 (:units r)) "the four units whose owner chain names it: the JVM's Job, two agents' and the loop's")
        (is (close? 4.5e9 (:mem-now r)) "the live units' memory: 3 + 1 + 0.5 GB")
        (is (close? 4e9 (:largest-unit-peak r)) "the largest unit's peak, never a sum of peaks")
        (is (close? 36 (:cpu-seconds r)) "20 + 8 + 6 + 2")
        (is (close? 334 (:value (:io-read r))) "300 + 20 + 5 + 9, partial for the loop's")
        (is (close? 89 (:value (:io-write r))))))
    (is (= ["nido" "ws-1"] (:key ws)))
    (is (= "Feat" (:title ws)))
    (is (= :in-progress (:key stage)))
    (is (= 3 (:units (lanes :agent))) "a JobType is one lane, whichever work its Jobs served")
    (is (= 1 (:units (lanes :session))))
    (is (= 1 (:units (lanes :unattributed))))
    (is (= #{:command :agent :review :session :unattributed} (set (keys lanes))))))

(deftest the-cost-of-each-landed-change
  (let [m (sut/model input)
        [second-landing first-landing] (get-in m [:landed :rows])]
    (is (= "owner/repo#5" (:landed-as second-landing)))
    (is (close? 15 (fig-v (:cpu-seconds second-landing)))
        "from the previous landing to this one: the service's 18 − 10, the failed run's 6 − 4, and the run that appeared in the span from 0 to 5")
    (is (str/includes? (:partial (:cpu-seconds second-landing)) "no reading of its counter covers")
        "the jvm-job and failed run were live through stretches no reading covers")
    (is (close? 2e9 (fig-v (:largest-unit-peak second-landing))) "the most memory one unit held in the span")
    (is (str/includes? (:unavailable (:disk second-landing)) "measured whole"))
    (testing "a landing whose span began before the store did is partial, saying so"
      (is (= "abc123" (:landed-as first-landing)))
      (is (some? (:value (:cpu-seconds first-landing))))
      (is (str/includes? (:partial (:cpu-seconds first-landing)) "the store began at")))
    (testing "one that landed before the store began has no cost"
      (let [m (sut/model (assoc-in input [:records :workstreams 0 :landings]
                                   [{:at (- (t 1) 1000) :landed-as "old" :title "old"}]))
            [row] (get-in m [:landed :rows])]
        (is (str/includes? (:unavailable (:cpu-seconds row)) "landed before the store began"))))))

(deftest waste-and-saturation
  (let [m (sut/model input)
        [idle] (get-in m [:waste :idle :rows])]
    (testing "an idle-resident session with its Session's live units' memory beside the fleet's RSS"
      (is (= ["nido" "feat"] [(:project idle) (:session idle)]))
      (is (close? 0.25e9 (:mem idle)))
      (is (close? 1.5e9 (:repl-rss idle)) "the repl's measured RSS, not what stopping it releases")
      (is (= [pg-scope] (:units idle))))
    (testing "spend on failed or redone work, from the AccountingRows"
      (let [f (get-in m [:waste :failed-or-redone-cpu])]
        (is (close? 8 (:value f)) "the failed Job's 6 s and the loop's relaunch's 2 s; a succeeded first attempt's is not")
        (is (str/includes? (:partial f) "could not see its CPU whole")))
      (is (= [[[failed-run] "it ended failed"] [[agent-scope] "its review loop ran it as a relaunch"]]
             (mapv (juxt :units :why) (get-in m [:waste :failed-or-redone :rows]))))
      (is (= {:kind :job :lane :agent :job "j-bad" :owners ws-1-chain}
             (get-in m [:waste :failed-or-redone :rows 0 :owner]))))
    (testing "Jobs' queue and Starved waits, overall and per trigger"
      (is (close? 20 (get-in m [:saturation :queue-wait])) "(30 + 0 + 30) / 3 Jobs; a Session's down waits for nothing")
      (is (close? (/ 25 3.0) (get-in m [:saturation :starved-wait])) "(10 + 0 + 15) / 3")
      (let [[w] (get-in m [:saturation :trigger-waits :rows])]
        (is (= ["triage" 1] [(:trigger w) (:jobs w)]))
        (is (close? 30 (:queue-wait w)))
        (is (close? 15 (:starved-wait w)))))
    (is (close? 0.375 (get-in m [:saturation :cpu-busy])))
    (is (str/includes? (get-in m [:saturation :slot-occupancy :unavailable]) "no host-wide cap"))
    (is (= [[(t 1) 2] [(t 10) 3] [(t 15) 2] [(t 20) 1] [(t 22) 2] [(t 25) 3]]
           (get-in m [:saturation :concurrency]))
        "the live :job Enclosures as a step at each fast pass that changed them; the Session's is not one")
    (testing "the unattributed total"
      (is (= 1 (get-in m [:unattributed :units])))
      (is (close? 1e8 (get-in m [:unattributed :mem-now])))
      (is (close? 1 (get-in m [:unattributed :cpu-seconds]))))
    (testing "every live session's units, named"
      (is (= [{:unit pg-scope :mem-now 0.25e9}]
             (get-in m [:live-sessions :rows 0 :scopes]))))))

(deftest unreadable-rows-cost-only-what-needs-them
  (let [why "the core's AccountingRows: the core did not answer: down"
        m (sut/model (assoc input :rows {:unreadable why}))]
    (doseq [path [[:waste :failed-or-redone] [:saturation :trigger-waits] [:jobs :by-pipeline]]]
      (is (= why (:unreadable (get-in m path))) path))
    (doseq [path [[:waste :failed-or-redone-cpu] [:saturation :queue-wait] [:saturation :starved-wait]]]
      (is (= why (:unavailable (get-in m path))) path))
    (is (= ["nido" "ws-1"] (:key (first (get-in m [:rollups :workstreams :rows])))) "the rollups keep theirs")))

(deftest unreadable-records-cost-only-what-needs-them
  (let [m (sut/model (assoc input :records {:unreadable "nido's records could not be read: down"}))]
    (doseq [path [[:rollups :workstreams] [:rollups :stages] [:landed]]]
      (is (= "nido's records could not be read: down" (:unreadable (get-in m path))) path))
    (is (close? 0.375 (get-in m [:host :now :cpu-busy])) "the host keeps its figures")
    (is (close? 3e9 (:mem-now (unit-row m jvm-job))) "so does every unit")
    (is (seq (get-in m [:waste :failed-or-redone :rows])) "and what is read from the AccountingRows")
    (is (seq (get-in m [:rollups :lanes])) "and the lane rollups")
    (is (= 1 (count (get-in m [:waste :idle :rows]))) "and the idle-resident list"))
  (is (= {:unreadable "gone"} (sut/model {:unreadable "gone"})) "an unreadable store: no figure"))

;; ── gather ───────────────────────────────────────────────────────────────────

(defn- pt [unit metric at v] {:unit unit :metric metric :t at :v v})

(deftest gather-reads-a-store-and-records-written-here
  (let [root (str (fs/create-temp-dir))
        now (System/currentTimeMillis)
        a (- now (* 5 60000))
        b (+ a 15000)
        read-from (atom nil)]
    (try
      (store/append! root {:kind :fast :at a :covered #{jvm-job}
                           :points [(pt jvm-job :unit/mem-bytes a 100) (pt "host" :host/load1 a 1.5)]})
      (store/append! root {:kind :fast :at b :covered #{jvm-job run-scope}
                           :points [(pt jvm-job :unit/mem-bytes b 200) (pt run-scope :unit/cpu-usec b 7)]})
      (with-redefs [project/list-projects (constantly {:nido {}})
                    workstream/project-work
                    (constantly [{:record {:id "ws-1" :project :nido :title {:text "Feat"}
                                           :created-at "2026-12-01T10:00:00Z"
                                           :entries [{:kind :activated :seq 1 :at "2026-12-01T10:00:01Z"}
                                                     {:kind :merged :seq 2 :at "2026-12-01T11:00:00Z"}
                                                     {:kind :merged :seq 3 :at "2026-12-01T12:00:00Z"}]}
                                  :sessions [{:name "feat" :unit "feat" :open? true :status :ready :cwd "/w/feat"}]
                                  :turns [{:id "feat-abc" :unit "feat" :status :running}]}])
                    workstream/entries-of (constantly [{:seq 2 :at "2026-12-01T11:00:00Z" :format :merged
                                                        :commit "abc" :title "first" :url "u"}])
                    workstream/closure (constantly nil)
                    standing/chosen-stage (constantly nil)
                    records/loops (constantly {"loop-7" {:loop {:run-id "loop-7" :ws "nido/ws-1" :kind :design-round}
                                                         :status :interrupted}})
                    records/run-work (constantly [{:id "r-1" :run {:trigger "triage" :fired-at "2026-12-01T09:00:00Z"}
                                                   :status :done :turns [{:id "r-1 first" :status :completed}]}])
                    accounting/rows (fn [_ _] {:rows (subvec rows 0 1)
                                               :malformed [{:source "accounting row x" :why "its usage does not read"}]})
                    accounting/enclosures (fn [from _] (reset! read-from from) {:enclosures (select-keys enclosures [jvm-job])})]
        (let [in (sut/gather root now :1h {:fleet {:readable? true
                                                   :rows [{:instance-id "nido--feat" :project "nido" :session "feat"
                                                           :bytes 0 :runtime-bytes 10 :idle-ms 5 :candidate? true :worktree "/w"}
                                                          {:project "nido"}]}
                                           :gate nil})]
          (is (= :raw (:tier in)))
          (is (= a (:store-from in)) "the store began at its first fast pass")
          (is (= [{:t a :v 100} {:t b :v 200}] (get-in in [:series [jvm-job :unit/mem-bytes nil]])))
          (is (= [{:t a :v 100} {:t b :v 200}] (get-in in [:history [jvm-job :unit/mem-bytes nil]]))
              "the last ten minutes of history are raw")
          (is (= [{:at a :unit jvm-job :event :appeared} {:at b :unit run-scope :event :appeared}] (:events in)))
          (let [[ws] (get-in in [:records :workstreams])]
            (is (= {:project "nido" :ws-id "ws-1" :stage :in-progress :title "Feat"
                    :first-at (.toEpochMilli (java.time.Instant/parse "2026-12-01T10:00:01Z"))
                    :sessions [{:name "feat" :cwd "/w/feat"}]
                    :turns [{:id "feat-abc" :unit "feat" :status :running}]
                    :landings [{:at (.toEpochMilli (java.time.Instant/parse "2026-12-01T11:00:00Z"))
                                :landed-as "abc" :title "first"}]}
                   ws)))
          (is (= [{:source "nido/ws-1 entry 3" :why "a :merged entry that does not read"}]
                 (get-in in [:records :malformed]))
              "a record that does not parse is left out and listed")
          (is (= [{:run-id "loop-7" :project "nido" :ws-id "ws-1" :kind :design-round :status :interrupted}]
                 (get-in in [:records :loops])))
          (is (= "triage" (get-in in [:records :runs 0 :trigger])))
          (is (= [{:instance-id "nido--feat" :project "nido" :session "feat" :runtime-bytes 10 :idle-ms 5 :candidate? true}]
                 (get-in in [:fleet :rows])))
          (is (= 1 (count (get-in in [:fleet :malformed]))) "a fleet row that does not parse is listed")
          (is (= (subvec rows 0 1) (:rows in)) "the AccountingRows that ended in the window")
          (is (= (select-keys enclosures [jvm-job]) (:enclosures in)))
          (is (= a @read-from) "the Enclosures of every Job the store's history can hold a unit of")
          (let [m (sut/model in)]
            (is (= 3 (count (:malformed m))) "the model carries what gather could not parse, the core's rows among it")
            (is (= 200 (:value (:mem-now (unit-row m jvm-job)))))
            (is (= "j-jvm" (:job (:owner (unit-row m jvm-job)))))
            (is (= :unattributed (:kind (:owner (unit-row m run-scope)))) "no Enclosure recorded for it"))))
      (testing "records that cannot be read are said to be, the store's facts kept"
        (with-redefs [project/list-projects (constantly {:nido {}})
                      workstream/project-work (fn [_] (throw (ex-info "core unreachable" {})))
                      accounting/rows (fn [_ _] {:unreadable "the core did not answer: down"})
                      accounting/enclosures (fn [_ _] (throw (ex-info "socket gone" {})))]
          (let [in (sut/gather root now :1h {:fleet nil :gate nil})]
            (is (str/includes? (get-in in [:records :unreadable]) "core unreachable"))
            (is (= {:unreadable "the core's AccountingRows: the core did not answer: down"} (:rows in)))
            (is (= {:unreadable "the core's Enclosures: socket gone"} (:enclosures in)))
            (is (seq (:history in))))))
      (finally (fs/delete-tree root))))
  (is (str/includes? (:unreadable (sut/gather "/nonexistent/metrology" 0 :1h {:fleet nil :gate nil}))
                     "holds nothing yet")))

;; ── regressions ──────────────────────────────────────────────────────────────

(deftest a-unit-whose-newest-memory-is-a-bucket-reads-its-last
  (let [b {:t (t 1) :width 60000 :min 1e9 :max 3e9 :sum 4e9 :count 2 :last 2.5e9}
        m (sut/model (assoc-in input [:history [jvm-job :unit/mem-bytes nil]] [b]))
        f (:mem-now (unit-row m jvm-job))]
    (is (close? 2.5e9 (:value f)))
    (is (str/includes? (:partial f) "the newest reading is from"))))

(deftest a-landing-s-memory-is-only-what-its-span-held
  (let [m (sut/model (assoc-in input [:history [jvm-job :unit/mem-bytes nil]]
                               (second (series jvm-job :unit/mem-bytes [[11 9e9] [24 2e9] [25 3e9]]))))
        [second-landing] (get-in m [:landed :rows])]
    (is (close? 2e9 (fig-v (:largest-unit-peak second-landing)))
        "the reading before the span is the previous change's, never this one's peak")))

(deftest a-landing-says-which-of-its-units-it-could-not-cost
  (let [m (sut/model (update input :history dissoc [failed-run :unit/cpu-usec nil]))
        [second-landing] (get-in m [:landed :rows])
        f (:cpu-seconds second-landing)]
    (is (close? 13 (:value f)) "the service's 18 − 10 and the new run's 5; the failed run held memory and no CPU reading")
    (is (str/includes? (:partial f) "hold no reading of it"))))

(deftest load-over-hour-buckets-keeps-its-maximum
  (let [b (fn [i] {:t (- T (* i 3600000)) :width 3600000 :min 4.0 :max 16.0 :sum 960.0 :count 240 :last 8.0})
        m (sut/model (assoc input :window :24h :tier :1h :series {["host" :host/load1 nil] [(b 3) (b 2)]}))
        tr (trend m :load1-per-core)]
    (is (close? 2.0 (:value (:max tr))) "the largest load measured, 16, over 8 cores — not the hourly mean")
    (is (close? 0.5 (:value (:p50 tr))))))


(deftest a-rate-s-maximum-over-hour-buckets-is-not-retained
  (let [b (fn [i v] {:t (- T (* i 3600000)) :width 3600000 :min v :max v :sum (* 240 v) :count 240 :last v})
        s {["host" :host/psi-io-some-us nil] [(b 4 0.0) (b 3 3.6e8) (b 2 1.08e9)]
           ["host" :host/load1 nil] [(b 3 8.0) (b 2 8.0)]}
        m (sut/model (assoc input :window :24h :tier :1h :series s))
        psi (trend m :psi-io-some)]
    (is (number? (fig-v (:p50 psi))) "p50 is still given")
    (is (nil? (:value (:max psi))))
    (is (str/includes? (:unavailable (:max psi)) "not retained")
        "an hour bucket keeps its average rate, not the peak any reading saw")
    (is (number? (fig-v (:max (trend m :load1-per-core)))) "a gauge keeps its bucket maximum")
    (testing "over raw points the max is the largest rate taken"
      (let [r (sut/model (assoc input :series {["host" :host/psi-io-some-us nil]
                                               [{:t (t 1) :v 0.0} {:t (t 2) :v 1.5e7} {:t (t 3) :v 1.5e7}]}))]
        (is (number? (fig-v (:max (trend r :psi-io-some)))))))))

(deftest concurrency-counts-scopes-live-since-before-the-window
  (let [m (sut/model (assoc input :events [{:at (- (t 1) 7200000) :unit failed-run :event :appeared}]))]
    (is (= [[(t 1) 1] [(t 25) 1]] (get-in m [:saturation :concurrency]))
        "counted from the store's first pass through its newest")))

(deftest coarse-window-concurrency-begins-at-the-store-s-first-pass
  (let [b (fn [i] {:t (- T (* i 3600000)) :width 3600000 :min 1.0 :max 1.0 :sum 240.0 :count 240 :last 1.0})
        m (sut/model (assoc input :window :24h :tier :1h :series {["host" :host/load1 nil] [(b 3) (b 2) (b 1)]}))]
    (is (= [[(t 1) 2] [(t 10) 3] [(t 15) 2] [(t 20) 1] [(t 22) 2] [(t 25) 3]]
           (get-in m [:saturation :concurrency]))
        "never at an hour bucket's start, which precedes the store's first pass")))

(deftest a-host-gauge-s-newest-value-is-its-last-reading
  (let [b {:t (t 1) :width 60000 :min 100.0 :max 300.0 :sum 400.0 :count 2 :last 300.0}
        m (sut/model (assoc-in input [:history ["host" :host/mem-available-bytes nil]] [b]))
        f (get-in m [:host :now :mem-available])]
    (is (close? 300 (:value f)) "the bucket's last, not its mean")
    (is (str/includes? (:partial f) "the newest reading is from"))))

(deftest the-store-begins-at-its-first-fast-pass
  (let [root (str (fs/create-temp-dir))
        now (System/currentTimeMillis)
        a0 (- now (* 8 60000))
        a (- now (* 5 60000))]
    (try
      (store/append! root {:kind :jvm :at (- a0 60000) :covered #{} :points [(pt "host" :jvm/live-count (- a0 60000) 2)]})
      (store/append! root {:kind :fast :at a0 :covered #{} :points [(pt "host" :host/load1 a0 1.0)]})
      (store/append! root {:kind :fast :at a :covered #{jvm-job}
                           :points [(pt jvm-job :unit/mem-bytes a 100) (pt "host" :host/load1 a 1.5)]})
      (with-redefs [project/list-projects (constantly {})]
        (is (= [a0 a0] ((juxt :store-from :store-begun-by) (sut/gather root now :1h {:fleet nil :gate nil})))
            "a pass that covered no unit recorded no event, and still began the store"))
      (finally (fs/delete-tree root)))))


(deftest a-jvm-pass-is-not-a-fast-pass
  (let [m (sut/model (assoc-in input [:history ["host" :jvm/live-count nil]] [{:t (+ T 60000) :v 3}]))]
    (is (= [(t 25) 3] (peek (get-in m [:saturation :concurrency])))
        "concurrency ends at the newest fast pass, not at a later JVM reading")))

(deftest a-landing-counts-a-unit-seen-only-through-another-series
  (let [m (sut/model (assoc-in input [:history [pids-only :unit/pids nil]] [{:t (t 20) :v 3}]))
        [second-landing] (get-in m [:landed :rows])]
    (is (close? 15 (:value (:cpu-seconds second-landing))))
    (is (str/includes? (:partial (:cpu-seconds second-landing)) "hold no reading of it"))))


(deftest a-scope-known-only-by-its-appearance-is-a-contributor
  (let [m (sut/model (update input :events conj {:at (t 20) :unit unread-scope :event :appeared}))
        [second-landing] (get-in m [:landed :rows])]
    (is (some #(= unread-scope (:unit %)) (:owners m)) "a unit of its own, with no figure")
    (is (close? 15 (:value (:cpu-seconds second-landing))))
    (is (str/includes? (:partial (:cpu-seconds second-landing)) "hold no reading of it"))))

(deftest a-store-start-known-only-to-its-bucket-is-said-so
  (let [m (sut/model (-> input
                         (assoc :store-from (t 1) :store-begun-by (t 13))
                         (assoc-in [:records :workstreams 0 :first-at] (t 2))
                         (assoc-in [:records :workstreams 0 :landings] [{:at (t 12) :landed-as "abc" :title "a"}])))
        [row] (get-in m [:landed :rows])]
    (is (str/includes? (:partial (:cpu-seconds row)) "may end before its first pass")
        "a span ending inside the bucket the first pass is known only to")
    (is (= [(t 13) 3] (first (get-in m [:saturation :concurrency])))
        "concurrency begins where a pass is known to have been read, never at a bucket's start")))

(deftest the-store-s-first-pass-from-a-bucket-is-a-range
  (let [cov #'sut/store-coverage
        b {:t (t 1) :width 60000 :min 1.0 :max 1.0 :sum 4.0 :count 4 :last 1.0}]
    (is (= {:store-from (t 1) :store-begun-by (+ (t 1) 60000)}
           (cov {["host" :host/load1 nil] [b]} [])))
    (is (= {:store-from (t 1) :store-begun-by (+ (t 1) 30000)}
           (cov {["host" :host/load1 nil] [b]} [{:at (+ (t 1) 30000) :unit jvm-job :event :appeared}]))
        "an event inside the bucket gives an exact pass")
    (is (= {:store-from (t 1) :store-begun-by (t 1)} (cov {["host" :host/load1 nil] [{:t (t 1) :v 1.0}]} [])))))

(deftest a-landing-s-mean-memory-is-over-the-buckets-it-counted
  (let [h 3600000
        h0 (* h (quot (- T (* 3 h)) h))
        b {:t h0 :width h :min 1e9 :max 1e9 :sum 240e9 :count 240 :last 1e9}
        m (sut/model (-> input
                         (assoc :history {[jvm-job :unit/mem-bytes nil] [b]}
                                :store-from h0 :store-begun-by h0)
                         (assoc-in [:records :workstreams 0 :first-at] (+ h0 60000))
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at (+ h0 600000) :landed-as "a" :title "a"}
                                    {:at (+ h0 660000) :landed-as "b" :title "b"}])))
        [second-landing] (get-in m [:landed :rows])]
    (is (= "b" (:landed-as second-landing)))
    (is (close? 1e9 (:mean-mem second-landing))
        "240 readings of 1 GB across the whole hour bucket counted, over that hour — not over the 60 s between landings")
    (is (close? 1e9 (:largest-unit-peak second-landing)))))

(deftest a-window-s-mean-memory-is-over-the-buckets-it-counted
  (let [h 3600000
        b (fn [i] {:t (- (* h (quot T h)) (* i h)) :width h :min 1e9 :max 1e9 :sum 240e9 :count 240 :last 1e9})
        m (sut/model (assoc input :window :24h :tier :1h
                            :series {[jvm-job :unit/mem-bytes nil] [(b 3) (b 2)]}))
        f (:mem-mean-window (unit-row m jvm-job))]
    (is (close? 1e9 (:value f)) "two hour buckets of 1 GB over the two hours they cover, not the whole day")
    (is (str/includes? (:partial f) "not yet aggregated"))))

(deftest a-landing-s-mean-memory-counts-a-raw-reading-only-inside-its-span
  (let [at (+ (t 20) 500)
        m (sut/model (-> input
                         (assoc :history {[jvm-job :unit/mem-bytes nil] [{:t (t 20) :v 1e9} {:t (t 21) :v 1e9}]})
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at (- at 1000) :landed-as "a" :title "a"}
                                    {:at at :landed-as "b" :title "b"}])))
        [second-landing] (get-in m [:landed :rows])]
    (is (= "b" (:landed-as second-landing)))
    (is (close? 0.5e9 (fig-v (:mean-mem second-landing)))
        "the reading at t20 counted only for the half second of its interval inside the span; the one at t21, taken after the landing, for none of it")
    (is (str/includes? (:partial (:mean-mem second-landing)) "no memory reading covers")
        "the half second after t20 nothing taken by the landing read")
    (is (close? 1e9 (fig-v (:largest-unit-peak second-landing))))))

(deftest gather-leaves-out-and-lists-a-point-that-is-not-one
  (let [bad (atom [])
        parsed (#'sut/parse-points {[jvm-job :unit/mem-bytes nil]
                                    [{:t 0 :min 1.0 :max 1.0 :sum 1.0 :count nil :last 1.0}
                                     {:t 3600000 :min 1.0 :max 1.0 :sum 1.0 :count 1 :last 1.0}]}
                                   :1h bad)]
    (is (= [{:t 3600000 :min 1.0 :max 1.0 :sum 1.0 :count 1 :last 1.0 :width 3600000}]
           (get parsed [jvm-job :unit/mem-bytes nil])))
    (is (= 1 (count @bad)))
    (is (str/includes? (:why (first @bad)) "count of readings"))
    (is (str/includes? (:source (first @bad)) jvm-job)))
  (testing "a run's turn that does not parse is listed, not silently dropped"
    (let [bad (atom [])
          r (#'sut/run-facts "nido" {:id "r-9" :run {} :status :done :turns [{:id "x" :status :completed} {:id nil}]} bad)]
      (is (= [{:id "x" :status :completed}] (:turns r)))
      (is (= ["run nido/r-9 turn ?"] (map :source @bad))))))

(defn- landing-between [from to hist]
  (let [m (sut/model (-> input
                         (assoc :history {[jvm-job :unit/mem-bytes nil] hist})
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at from :landed-as "a" :title "a"} {:at to :landed-as "b" :title "b"}])))]
    (first (get-in m [:landed :rows]))))

(deftest a-landing-s-mean-memory-counts-no-time-twice-where-tiers-meet
  (let [B (t 20)
        row (landing-between (- B 60000) (+ B 15000)
                             [{:t (- B 60000) :width 60000 :min 1e9 :max 1e9 :sum 4e9 :count 4 :last 1e9}
                              {:t B :v 1e9} {:t (+ B 15000) :v 1e9}])]
    (is (= "b" (:landed-as row)))
    (is (close? 1e9 (fig-v (:mean-mem row)))
        "a minute bucket ending at B and a raw reading at B cover [B − 15 s, B] once, not twice")))

(deftest a-mean-over-time-no-reading-covers-is-partial
  (let [row (landing-between (t 16) (t 20) [{:t (t 17) :v 1e9} {:t (t 18) :v 1e9}])
        f (:mean-mem row)]
    (is (close? 0.5e9 (fig-v f)) "30 s of 1 GB over the 60 s span")
    (is (str/includes? (:partial f) "no memory reading covers 30 s of the 60 s it was live")
        "the jvm-job was live throughout; the 30 s nothing read is not zero use")))

(deftest a-window-increase-over-time-its-counter-was-not-read-is-partial
  (let [m (sut/model (assoc input :events (into [{:at (- T 7200000) :unit jvm-job :event :appeared}]
                                                (remove #(= jvm-job (:unit %)) events))))
        f (:cpu-seconds-window (unit-row m jvm-job))]
    (is (close? 10 (fig-v f)) "20 − 10 over the readings the window holds")
    (is (str/includes? (:partial f) "no reading of its counter covers")
        "it was live the whole hour, and its counter was first read 56 min into it")))

(deftest growth-from-creation-counts-where-the-appearance-is-the-first-reading
  (let [m (sut/model (assoc input :events (conj (vec (remove #(= run-scope (:unit %)) events))
                                                {:at (t 24) :unit run-scope :event :appeared})))
        f (:cpu-seconds-window (unit-row m run-scope))]
    (is (close? 8 (fig-v f)) "0 at its creation, 5 at its first reading and 8 at its second — not 8 − 5")))

(deftest gather-lists-a-stored-row-whose-time-does-not-parse
  (let [root (str (fs/create-temp-dir))
        now (System/currentTimeMillis)
        a (- now (* 5 60000))]
    (try
      (store/append! root {:kind :fast :at a :covered #{jvm-job}
                           :points [(pt jvm-job :unit/mem-bytes a 100)]})
      (doseq [f (fs/glob root "raw/*.tsv")]
        (spit (str f) (str "not-a-time\t" jvm-job "\tunit/mem-bytes\t5\t0\t\n") :append true))
      (doseq [f (fs/glob root "events/*.tsv")]
        (spit (str f) (str "not-a-time\t" jvm-job "\tappeared\n") :append true))
      (with-redefs [project/list-projects (constantly {})]
        (let [in (sut/gather root now :1h {:fleet nil :gate nil})]
          (is (nil? (:unreadable in)) "one bad row leaves the store readable")
          (is (= [{:t a :v 100}] (get-in in [:series [jvm-job :unit/mem-bytes nil]])))
          (is (some #(str/includes? (:why %) "time is not an integer") (:malformed in)))
          (is (some #(str/starts-with? (:source %) "store event") (:malformed in)))))
      (finally (fs/delete-tree root)))))

(deftest a-mean-missing-one-reading-is-partial
  (let [row (landing-between (t 16) (t 18) [{:t (t 17) :v 1e9}])
        f (:mean-mem row)]
    (is (close? 0.5e9 (fig-v f)) "15 s of 1 GB over the 30 s span")
    (is (str/includes? (:partial f) "no memory reading covers 15 s of the 30 s it was live")
        "one reading's worth of live time unread is not zero use")))

(deftest a-pass-read-late-leaves-no-gap
  (let [row (landing-between (t 16) (t 20) [{:t (t 17) :v 1e9} {:t (+ (t 18) 2000) :v 1e9}
                                            {:t (t 19) :v 1e9} {:t (t 20) :v 1e9}])
        f (:mean-mem row)]
    (is (close? 1e9 (fig-v f)) "a reading 2 s late covers back to the one before it")
    (is (not (str/includes? (str (:partial f)) "no memory reading covers")))))

(defn- cpu-landing [from to unit pts evs]
  (let [m (sut/model (-> input
                         (assoc :history {[unit :unit/cpu-usec nil] pts} :events evs)
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at from :landed-as "a" :title "a"} {:at to :landed-as "b" :title "b"}])))]
    (first (get-in m [:landed :rows]))))

(deftest creation-at-the-span-s-start-counts-from-zero
  (let [row (cpu-landing (t 20) (t 22) run-scope [{:t (t 20) :v 5e6} {:t (t 21) :v 8e6}]
                         [{:at (t 20) :unit run-scope :event :appeared}])]
    (is (close? 8 (fig-v (:cpu-seconds row))) "0 at its creation, then 5 and 8 — not the first reading as baseline")))

(deftest a-raw-reading-after-a-landing-is-not-charged-to-it
  (let [pts [{:t (t 20) :v 0} {:t (t 21) :v 15e6}]
        evs [{:at (t 1) :unit jvm-job :event :appeared}]
        first-row (cpu-landing (t 20) (+ (t 20) 5000) jvm-job pts evs)
        second-row (cpu-landing (+ (t 20) 5000) (+ (t 20) 10000) jvm-job pts evs)]
    (is (not (close? 15 (fig-v (:cpu-seconds first-row)))) "growth read at t21 is after this landing")
    (is (not (close? 15 (fig-v (:cpu-seconds second-row)))) "nor after this one: neither charges it")))

(deftest coverage-before-a-unit-appeared-does-not-hide-a-gap-in-its-life
  (let [from (t 16) to (+ (t 16) 60000)
        appeared (+ from 30000)
        m (sut/model (-> input
                         (assoc :history {[run-scope :unit/mem-bytes nil] [{:t appeared :v 1e9} {:t (+ appeared 15000) :v 1e9}]}
                                :events [{:at appeared :unit run-scope :event :appeared}
                                         {:at to :unit run-scope :event :vanished}])
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at from :landed-as "a" :title "a"} {:at to :landed-as "b" :title "b"}])))
        row (first (get-in m [:landed :rows]))]
    (is (close? 0.25e9 (fig-v (:mean-mem row))) "15 s of 1 GB inside its life, over the 60 s span")
    (is (str/includes? (:partial (:mean-mem row)) "no memory reading covers 15 s of the 30 s it was live")
        "the reading at its appearance reaches back before it existed; that time covers no gap")
    (is (str/includes? (:partial (:largest-unit-peak row)) "no memory reading covers 15 s"))))

(deftest a-bucket-s-readings-are-not-clipped-to-a-life-again
  (let [B (* 60000 (quot (t 10) 60000))
        m (sut/model (-> input
                         (assoc :history {[run-scope :unit/mem-bytes nil]
                                          [{:t B :width 60000 :min 1e9 :max 1e9 :sum 2e9 :count 2 :last 1e9}]}
                                :events [{:at B :unit run-scope :event :appeared}
                                         {:at (+ B 45000) :unit run-scope :event :vanished}])
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at B :landed-as "a" :title "a"} {:at (+ B 60000) :landed-as "b" :title "b"}])))
        row (first (get-in m [:landed :rows]))]
    (is (close? 0.5e9 (fig-v (:mean-mem row)))
        "two 1 GB readings taken while it lived, 30 GB·s over the minute — not cut again to its 45 s life")))

(deftest an-earlier-life-in-the-span-is-a-contributor
  (let [row (cpu-landing (t 10) (t 14) jvm-job [{:t (t 10) :v 0} {:t (t 14) :v 4e6}]
                         [{:at (t 1) :unit jvm-job :event :appeared}
                          {:at (t 11) :unit unread-scope :event :appeared}
                          {:at (t 12) :unit unread-scope :event :vanished}
                          {:at (t 20) :unit unread-scope :event :appeared}])]
    (is (close? 4 (fig-v (:cpu-seconds row))))
    (is (str/includes? (str (:partial (:cpu-seconds row))) "hold no reading of it")
        "its earlier life ran in the span unread; the total is not whole")))

(deftest each-recreation-counts-its-counter-from-zero
  (let [row (cpu-landing (t 9) (t 15) run-scope [{:t (t 11) :v 10e6} {:t (t 14) :v 20e6}]
                         [{:at (t 10) :unit run-scope :event :appeared}
                          {:at (t 12) :unit run-scope :event :vanished}
                          {:at (t 13) :unit run-scope :event :appeared}])]
    (is (close? 30 (fig-v (:cpu-seconds row))) "10 in its first life, 20 in its second — no fall needed to see the restart")))

(deftest a-bucket-holding-two-lives-is-charged-to-neither
  (let [B (t 1)
        b (fn [i last] {:t (+ B (* i 60000)) :width 60000 :min 0 :max last :sum last :count 4 :last last})
        row (cpu-landing B (+ B 180000) run-scope [(b 0 10e6) (b 1 3e6) (b 2 8e6)]
                         [{:at B :unit run-scope :event :appeared}
                          {:at (+ B 70000) :unit run-scope :event :vanished}
                          {:at (+ B 90000) :unit run-scope :event :appeared}])]
    (is (close? 18 (fig-v (:cpu-seconds row)))
        "10 in its first life, 8 in its second: the middle bucket's last is the second life's, so it is neither's")
    (is (str/includes? (str (:partial (:cpu-seconds row))) "reading of its counter")
        "the first life's last 10 s are unread once that bucket is set aside")))

(deftest a-wholly-unread-life-is-counted-against-the-span
  (let [from (t 20) to (+ (t 20) 60000)
        row (cpu-landing from to run-scope [{:t (+ from 45000) :v 3e6} {:t (+ from 60000) :v 6e6}]
                         [{:at from :unit run-scope :event :appeared}
                          {:at (+ from 15000) :unit run-scope :event :vanished}
                          {:at (+ from 30000) :unit run-scope :event :appeared}])]
    (is (close? 6 (fig-v (:cpu-seconds row))) "0 at its second creation, then 3 and 6")
    (is (str/includes? (str (:partial (:cpu-seconds row))) "no reading of its counter covers 15 s of the 45 s")
        "its first life ran 15 s in the span and nothing read it")))

(deftest a-reading-after-a-landing-covers-none-of-its-mean
  (let [from (t 16) to (+ from 5000)
        row (landing-between from to [{:t (+ from 1000) :v 1e9} {:t (+ from 16000) :v 2e9}])]
    (is (close? 1e9 (fig-v (:largest-unit-peak row))))
    (is (close? 0.2e9 (fig-v (:mean-mem row)))
        "1 s of 1 GB over the 5 s span; the 2 GB reading taken after the landing covers none of it")))

(deftest a-bucket-holding-the-appearance-leaves-it-where-it-was-recorded
  (let [H (- (* 3600000 (quot T 3600000)) (* 2 3600000))
        m (fn [x] (+ H (* x 60000)))
        row (-> (sut/model (-> input
                               (assoc :history {[run-scope :unit/cpu-usec nil]
                                                [{:t H :width 3600000 :min 0 :max 60e6 :sum 60e6 :count 1 :last 60e6}]}
                                      :events [{:at (m 30) :unit run-scope :event :appeared}]
                                      :store-from H :store-begun-by H)
                               (assoc-in [:records :workstreams 0 :landings]
                                         [{:at (m 20) :landed-as "a" :title "a"} {:at (m 50) :landed-as "b" :title "b"}])))
                (get-in [:landed :rows])
                first)]
    (is (= "b" (:landed-as row)))
    (is (close? 60 (fig-v (:cpu-seconds row)))
        "created at 10:30, inside the span: its 60 s count from 0 — the 10:00 bucket's start is not its creation")))

(deftest history-reads-raw-where-the-minute-tier-has-not-aggregated
  (let [root (str (fs/create-temp-dir))
        now (System/currentTimeMillis)
        old (- now (* 40 60000))
        held (- now (* 13 60000))]
    (try
      (store/append! root {:kind :fast :at old :covered #{jvm-job} :points [(pt jvm-job :unit/mem-bytes old 100)]})
      (store/downsample! root (- now (* 20 60000)))
      (store/append! root {:kind :fast :at held :covered #{jvm-job} :points [(pt jvm-job :unit/mem-bytes held 300)]})
      (with-redefs [project/list-projects (constantly {})]
        (let [h (get-in (sut/gather root now :1h {:fleet nil :gate nil}) [:history [jvm-job :unit/mem-bytes nil]])]
          (is (<= (:t (first h)) old) "the reading the minute tier aggregated is read from it")
          (is (= {:t held :v 300} (peek h))
              "13 minutes old and not yet aggregated — an open pass can hold its minute back — so read raw")))
      (finally (fs/delete-tree root)))))

(deftest memory-now-is-read-from-the-current-life-alone
  (let [m (sut/model (assoc input
                            :history {[jvm-job :unit/mem-bytes nil] [{:t (t 20) :v 1e9}]}
                            :events [{:at (t 1) :unit jvm-job :event :appeared}
                                     {:at (t 21) :unit jvm-job :event :vanished}
                                     {:at (t 23) :unit jvm-job :event :appeared}]))
        f (:mem-now (unit-row m jvm-job))]
    (is (str/includes? (str (:unavailable f)) "not read since it appeared again")
        "the 1 GB was read in its earlier life; nothing has read what it holds now")
    (is (nil? (:value f)))))

(deftest a-landing-read-from-io-buckets-says-its-grain
  (let [B (* 60000 (quot (t 10) 60000))
        m (sut/model (-> input
                         (assoc :history {[jvm-job :unit/cpu-usec nil] [{:t (+ B 15000) :v 0} {:t (+ B 45000) :v 3e6}]
                                          [jvm-job :unit/io-read-bytes nil]
                                          [{:t B :width 60000 :min 0 :max 100 :sum 100 :count 4 :last 100}]})
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at (+ B 10000) :landed-as "a" :title "a"} {:at (+ B 50000) :landed-as "b" :title "b"}])))
        row (first (get-in m [:landed :rows]))]
    (is (= "b" (:landed-as row)))
    (is (str/includes? (str (:grain row)) "counted whole")
        "its I/O is read from a minute bucket, so the bucket each end falls in is counted whole")))

(deftest a-recreated-unit-s-gauges-are-read-from-its-current-life
  (let [m (sut/model (assoc input
                            :history {[pg-scope :jvm/threads "77"] [{:t (t 20) :v 12}]}
                            :events [{:at (t 1) :unit pg-scope :event :appeared}
                                     {:at (t 21) :unit pg-scope :event :vanished}
                                     {:at (t 23) :unit pg-scope :event :appeared}]))
        jvm (first (filter #(= pg-scope (:unit %)) (:jvms m)))]
    (is (= "77" (:label jvm)))
    (is (str/includes? (str (:unavailable (get-in jvm [:figures :threads]))) "not read since it appeared again")
        "its threads were read in the unit's earlier life")))

(deftest a-landing-after-the-newest-pass-counts-its-unread-tail
  (let [from (t 20) to (t 24)
        m (sut/model (-> input
                         (assoc :history {[jvm-job :unit/cpu-usec nil] [{:t (t 20) :v 0} {:t (t 21) :v 1e6} {:t (t 22) :v 2e6}]
                                          [jvm-job :unit/mem-bytes nil] [{:t (t 21) :v 1e9} {:t (t 22) :v 1e9}]}
                                :events [{:at (t 20) :unit jvm-job :event :appeared}])
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at from :landed-as "a" :title "a"} {:at to :landed-as "b" :title "b"}])))
        row (first (get-in m [:landed :rows]))]
    (is (= "b" (:landed-as row)))
    (is (close? 2 (fig-v (:cpu-seconds row))))
    (is (str/includes? (str (:partial (:cpu-seconds row))) "no reading of its counter covers 30 s of the 60 s")
        "the collector read nothing after t22; the 30 s to the merge are unread, not idle")
    (is (str/includes? (str (:partial (:mean-mem row))) "no memory reading covers 30 s of the 60 s"))))

(deftest a-rate-across-a-tier-handover-is-taken-from-each-value-s-end
  (let [B (- T 120000)
        m (sut/model (assoc input :history {["nvme0n1" :disk/read-bytes nil]
                                            [{:t B :width 60000 :min 0 :max 6e6 :sum 6e6 :count 4 :last 6e6}
                                             {:t T :v 12e6}]}))
        f (get-in m [:host :now :disk-read])]
    (is (close? 1e5 (fig-v f)) "6 MB over the 60 s from the bucket's end to the raw reading — not over 120 s from its start")
    (is (str/includes? (str (:partial f)) "not retained")
        "when the bucket's last reading was taken is not kept, so the rate is not whole")))

(deftest a-disk-total-missing-a-disk-is-partial
  (let [disks {["sda" :disk/read-bytes nil] [{:t (t 23) :v 0} {:t (t 24) :v 15e6} {:t (t 25) :v 30e6}]
               ["sdb" :disk/read-bytes nil] [{:t (t 22) :v 0} {:t (t 23) :v 15e6} {:t (t 25) :v 45e6}]}
        m (sut/model (assoc input :series disks :history disks))
        tr (trend m :disk-read)]
    (is (close? 2e6 (fig-v (get-in m [:host :now :disk-read]))) "both disks at t25: 1 MB/s each")
    (is (some #(and (= (t 24) (:t %)) (close? 1e6 (:v %))) (:points tr)) "only sda was read at t24")
    (is (str/includes? (str (:partial (:max tr))) "1 of 2 have no reading at this time")
        "sdb was read before and after t24, so its share there is missing, not 0")))

(deftest a-disk-read-once-is-missing-from-the-total
  (let [disks {["sda" :disk/read-bytes nil] [{:t (t 24) :v 0} {:t (t 25) :v 15e6}]
               ["sdb" :disk/read-bytes nil] [{:t (t 25) :v 9e6}]}
        m (sut/model (assoc input :series disks :history disks))
        f (get-in m [:host :now :disk-read])]
    (is (close? 1e6 (fig-v f)) "sda's 1 MB/s; sdb's first reading has no rate yet")
    (is (str/includes? (str (:partial f)) "1 of 2 have no reading at this time")
        "sdb is present and cannot contribute, so the total is not whole")
    (is (str/includes? (str (:partial (:max (trend m :disk-read)))) "1 of 2 have no reading at this time"))))

(deftest a-creation-in-the-bucket-a-landing-begins-in-counts-from-zero
  (let [H (- (* 3600000 (quot T 3600000)) (* 2 3600000))
        m (fn [x] (+ H (* x 60000)))
        row (-> (sut/model (-> input
                               (assoc :history {[run-scope :unit/cpu-usec nil]
                                                [{:t H :width 3600000 :min 0 :max 60e6 :sum 60e6 :count 1 :last 60e6}]}
                                      :events [{:at (m 10) :unit run-scope :event :appeared}]
                                      :store-from H :store-begun-by H)
                               (assoc-in [:records :workstreams 0 :landings]
                                         [{:at (m 20) :landed-as "a" :title "a"} {:at (m 50) :landed-as "b" :title "b"}])))
                (get-in [:landed :rows])
                first)]
    (is (= "b" (:landed-as row)))
    (is (close? 60 (fig-v (:cpu-seconds row)))
        "created at 10:10, inside the 10:00 bucket the span's start falls in and counts whole: its 60 s count from 0")))

(deftest cores-are-read-after-the-counters-reset
  (let [cpu (fn [pts] (mapv (fn [[i v]] {:t (t i) :v v}) pts))
        hist (merge (:history input)
                    {["host" :host/cpu-user-seconds nil] (cpu [[10 10000] [20 0] [21 60]])
                     ["host" :host/cpu-system-seconds nil] (cpu [[10 0] [20 0] [21 0]])
                     ["host" :host/cpu-idle-seconds nil] (cpu [[10 0] [20 0] [21 0]])
                     ["host" :host/cpu-iowait-seconds nil] (cpu [[10 0] [20 0] [21 0]])})
        m (sut/model (assoc input :history hist))]
    (is (= 4 (get-in m [:host :cores])) "60 CPU-seconds over the 15 s after the reboot — not a fall across it")))

(deftest a-reading-covers-only-its-own-life
  (let [from (t 20) to (+ (t 20) 30000)
        m (sut/model (-> input
                         (assoc :history {[run-scope :unit/mem-bytes nil] [{:t (+ from 5000) :v 1e9} {:t (+ from 25000) :v 2e9}]}
                                :events [{:at from :unit run-scope :event :appeared}
                                         {:at (+ from 10000) :unit run-scope :event :vanished}
                                         {:at (+ from 20000) :unit run-scope :event :appeared}
                                         {:at to :unit run-scope :event :vanished}])
                         (assoc-in [:records :workstreams 0 :landings]
                                   [{:at from :landed-as "a" :title "a"} {:at to :landed-as "b" :title "b"}])))
        row (first (get-in m [:landed :rows]))
        f (:mean-mem row)]
    (is (= "b" (:landed-as row)))
    (is (close? 0.5e9 (fig-v f))
        "1 GB over its first life's 0–5 s and 2 GB over its second's 20–25 s, over 30 s — the 2 GB reading covers none of the first life")
    (is (str/includes? (str (:partial f)) "no memory reading covers 10 s of the 20 s it was live"))))

(deftest a-creation-in-the-bucket-a-landing-ends-in-counts-from-zero
  (let [H (- (* 3600000 (quot T 3600000)) (* 2 3600000))
        m (fn [x] (+ H (* x 60000)))
        b (fn [v] [{:t H :width 3600000 :min 0 :max v :sum v :count 1 :last v}])
        row (-> (sut/model (-> input
                               (assoc :history {[run-scope :unit/cpu-usec nil] (b 60e6)
                                                [run-scope :unit/io-read-bytes nil] (b 500)}
                                      :events [{:at (m 40) :unit run-scope :event :appeared}]
                                      :store-from H :store-begun-by H)
                               (assoc-in [:records :workstreams 0 :landings]
                                         [{:at (m 20) :landed-as "a" :title "a"} {:at (m 30) :landed-as "b" :title "b"}])))
                (get-in [:landed :rows])
                first)]
    (is (= "b" (:landed-as row)))
    (is (close? 60 (fig-v (:cpu-seconds row)))
        "created at 10:40, inside the 10:00 bucket the merge falls in and counts whole: its 60 s count from 0")
    (is (close? 500 (fig-v (:io-read row))) "its I/O the same")))

;; ── Enclosures and AccountingRows [accounting-is-the-read] ──────────────────

(deftest the-slices-holding-every-enclosure-are-no-unit
  (let [m (sut/model (-> input
                         (assoc-in [:history ["nido-jobs.slice" :unit/mem-bytes nil]] [{:t (t 25) :v 9e9}])
                         (update :events conj {:at (t 1) :unit "nido-jobs.slice" :event :appeared})))]
    (is (nil? (unit-row m "nido-jobs.slice")) "its memory is its Enclosures' again")
    (is (= 1 (get-in m [:unattributed :units])) "and it is not counted as unattributed")))

(defn- row-fact [ws type outcome running peak]
  {:ws ws :ended-at T
   :row {:job (str "j-" running) :type type :owners [{:kind :workstream :id ws}] :outcome outcome
         :requests [] :queue-ms 10 :starved-ms 0 :held-ms 0 :running-ms running :attempts 1
         :tokens {"m" {:output 1}} :usage (if peak {:mem-peak {:value peak :partial false}} {})}})

(deftest what-jobs-used-is-read-from-their-rows-per-pipeline-and-owner
  (let [m (sut/model (assoc input :rows [(row-fact "nido/ws-1" :review-judge :succeeded 100 50)
                                         (row-fact "nido/ws-1" :review-judge :failed 200 70)
                                         (row-fact "nido/ws-2" :land :succeeded 300 nil)
                                         (row-fact "nido/ws-2" :agent :succeeded 400 90)]))
        by (fn [section] (into {} (map (juxt :key :figures)) (:rows (get-in m [:jobs section]))))]
    (is (= {:jobs 2 :outcomes {:succeeded 1 :failed 1} :running-ms 300 :mem-peak 70}
           (select-keys ((by :by-pipeline) :review-judge) [:jobs :outcomes :running-ms :mem-peak])))
    (is (= {:unavailable "none of these rows measured a peak memory"} (:mem-peak ((by :by-pipeline) :land)))
        "a peak no row measured is unavailable, saying why, never nil or 0")
    (is (= {:value 90 :partial "a row among these measured no peak memory, or only part of it"}
           (:mem-peak ((by :by-owner) "workstream:nido/ws-2")))
        "one some row did not measure is partial, saying why")
    (is (= #{"workstream:nido/ws-1" "workstream:nido/ws-2"} (set (keys (by :by-owner))))))
  (is (= {:unreadable "the core's AccountingRows: down"}
         (get-in (sut/model (assoc input :rows {:unreadable "the core's AccountingRows: down"})) [:jobs :by-owner]))))

(deftest the-history-of-a-store-moved-without-its-finer-segments-is-the-whole-store-s
  (let [d (str (fs/create-temp-dir)) whole (str (fs/path d "whole")) there (str (fs/path d "there"))
        minute 60000 hour (* 60 minute)
        ;; At half past. Between seven and ten past, the hour the history reads by the minute is still the
        ;; one the store left folded, in the first hours after a move: it is missing from it until then.
        now (- (* hour (quot (System/currentTimeMillis) hour)) (* 30 minute))
        pass (fn [root t] (store/append! root {:kind :fast :at t :covered #{"a"}
                                               :points [{:unit "a" :metric :unit/cpu-usec :t t :v (- t (- now (* 30 hour)))}]})
               (store/downsample! root t))]
    (try
      (doseq [t (range (- now (* 30 hour)) (- now (* 2 hour)) (* 5 minute))] (pass whole t))
      (fs/copy-tree whole there)
      (doseq [f (store/left-by-a-move there)] (fs/delete (fs/path there f)))
      (doseq [root [whole there] t (range (- now hour) now (* 5 minute))] (pass root t))
      (let [of (fn [root] (#'sut/read-history root now (atom [])))]
        (is (seq (of there)))
        (is (= (of whole) (of there)) "no reading lost, none twice, over the seam"))
      (finally (fs/delete-tree d)))))
