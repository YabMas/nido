(ns nido.platform.enclosure.darwin
  "The macOS Enclosure driver: userland, weaker than a kernel cap, and its Capabilities say so —
   enforcement :watchdog, membership :reconstructed.

   Each member carries NIDO_ENCLOSURE=<id> in its environment, and the launcher starts it in a
   process group of its own. Membership is the env-tagged processes (`ps -E` shows the tag for a
   binary that is not Apple's) united with their process groups and every descendant by the parent
   chain, because an Apple platform binary hides its environment — stopping at another
   Enclosure's member and all under it (`members-of`). A cap is enforced by the
   launcher's watchdog, which samples the Enclosure and ends it past its cap. A :job process runs
   niced (`nice -n 10` in front of its argv), so it yields to a person's own work under contention
   and runs at full speed when the cores are free. Never macOS's background policy
   (`taskpolicy -b`): it confines a process to the efficiency cores, four of fourteen on an M4 Pro,
   whatever the performance cores are doing, so a JVM under it runs several times slower. On a Linux
   host whose systemd driver declined, this driver is the fallback, runs no macOS-only command and
   sets no priority. An :operator Enclosure is its env tag like any other class, uncapped. This driver sets no OOM rank and adopts no running process,
   whose environment it cannot tag.

   HIDES ps/pgid/ppid reading, the env tag, the niceness and how an end escalates. Every
   command it makes — ps, kill — runs through the bounded call its caller hands it; it starts
   nothing itself. Its one public var is `driver`."
  (:require [clojure.string :as str]))

(def ^:private capabilities
  {:enforcement :watchdog :measures #{:mem-peak :cpu} :membership :reconstructed})

(def ^:private tag "NIDO_ENCLOSURE")

(def ^:private id-pattern #"nido-enc-[a-z]+-[0-9a-f]{16}")

(def ^:private call-ms 15000)

(defn- mac?
  "Whether this is macOS. The driver is also the fallback on a Linux host whose systemd driver
   declined (`no-manager-no-scope`), where ps's -E does not exist."
  []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac"))

(defn- nonce []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 16))

(defn- new-id [_owner class]
  (str "nido-enc-" (name class) "-" (nonce)))

(defn- class-of
  "The class id `id` names — a macOS Enclosure's id is its class and a nonce — or nil."
  [id]
  (some->> (re-matches #"nido-enc-([a-z]+)-[0-9a-f]{16}" (str id)) second keyword
           (#{:job :session :operator})))

(defn- default-caps [class]
  (if (= :job class) {:memory (* 12 1024 1024 1024)} {}))

(defn- wrap [{:keys [id class]} argv]
  {:argv (into (if (and (= :job class) (mac?)) ["/usr/bin/nice" "-n" "10"] []) argv)
   :env  {tag id}})

(defn- why-not
  "Why bounded call `res` gave no usable reading, or nil when it exited 0."
  [what res]
  (cond
    (:timed-out res) (str what " did not answer within its deadline")
    (:not-started res) (str what " could not be started: " (:message res))
    (not (zero? (:exit res))) (str what " exited " (:exit res) ": " (str/trim (str (:err res))))))

(defn- processes
  "Every process `ps` lists, as {:pid :ppid :pgid :rss-bytes :cpu-pct :tag} — :tag the Enclosure id
   its environment carries, nil when it shows none — or {:why …} when ps did not answer. The one
   command every reading of this driver makes, always the same, so a caller reading several
   Enclosures through a call that answers a repeated command from its first answer lists the
   processes once."
  [call]
  (let [res (call (if (mac?)
                    ["ps" "-axwwE" "-o" "pid=,ppid=,pgid=,rss=,%cpu=,command="]
                    ;; procps: BSD `e` prints the environment after the command.
                    ["ps" "axwwe" "-o" "pid=,ppid=,pgid=,rss=,%cpu=,command="])
                  {:timeout-ms call-ms})]
    (if-let [why (why-not "ps" res)]
      {:why why}
      {:procs (vec (keep (fn [line]
                           ;; ps prints %cpu with the locale's decimal sign, a comma in some
                           (when-let [[_ pid ppid pgid rss cpu rest]
                                      (re-matches #"\s*(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+([\d.,]+)\s(.*)" line)]
                             {:pid (parse-long pid) :ppid (parse-long ppid) :pgid (parse-long pgid)
                              :rss-bytes (* 1024 (parse-long rss))
                              :cpu-pct (or (parse-double (str/replace cpu "," ".")) 0.0)
                              :tag (second (re-find (re-pattern (str "(?:^|\\s)" tag "=(\\S+)")) rest))}))
                         (str/split-lines (:out res))))})))

(defn- members-of
  "The pids of `procs` in Enclosure `id`: those tagged with it, every process sharing a tagged
   one's process group, and every descendant of either — stopping at every process in another
   Enclosure, with all under it: one tagged with another's id, or one that shows no tag in the
   process group of one that is (an Apple binary of it), never one of this Enclosure's own groups.
   A Job opened from inside this one, or a Session's service started under it, is its own
   Enclosure's member alone [nested-work-runs-on-its-allocation]; an untagged helper is this one's."
  [procs id]
  (let [tagged  (filter #(= id (:tag %)) procs)
        groups  (set (map :pgid tagged))
        others  (into #{} (comp (filter #(and (:tag %) (not= id (:tag %)))) (map :pgid) (remove groups))
                      procs)
        other?  #(if (:tag %) (not= id (:tag %)) (contains? others (:pgid %)))
        seed    (into (set (map :pid tagged))
                      (comp (filter #(and (groups (:pgid %)) (not (other? %)))) (map :pid))
                      procs)
        kids    (group-by :ppid procs)]
    (loop [found seed, frontier (vec seed)]
      (if-let [p (peek frontier)]
        (let [new (->> (get kids p) (remove other?) (map :pid) (remove found))]
          (recur (into found new) (into (pop frontier) new)))
        (vec (sort found))))))

(defn- members [call id]
  (let [{:keys [procs why]} (processes call)]
    (if why
      {:unavailable true :why why}
      {:members (members-of procs id)})))

(defn- signal! [call sig pids]
  (when (seq pids)
    (call (into ["kill" (str "-" sig)] (map str pids)) {:timeout-ms call-ms})))

(defn- settle
  "Read the members again until none is left or `ms` has passed: the last reading."
  [call id ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [m (members call id)]
        (if (or (:unavailable m) (empty? (:members m)) (> (System/currentTimeMillis) until))
          m
          (do (Thread/sleep 200) (recur)))))))

(defn- end!
  "SIGTERM every member, wait up to three seconds, SIGKILL what is left, and confirm none is."
  [call id]
  (let [m (members call id)]
    (cond
      (:unavailable m) {:ended false :why (:why m)}
      (empty? (:members m)) {:ended true}
      :else
      (do (signal! call "TERM" (:members m))
          (let [m (settle call id 3000)]
            (cond
              (:unavailable m) {:ended false :why (:why m)}
              (empty? (:members m)) {:ended true}
              :else
              (do (signal! call "KILL" (:members m))
                  (let [m (settle call id 2000)]
                    (cond
                      (:unavailable m) {:ended false :why (:why m)}
                      (empty? (:members m)) {:ended true}
                      :else {:ended false
                             :why (str "members still live after SIGKILL: " (pr-str (:members m)))})))))))))

(defn- sample
  "Resident memory and CPU of the members now, from the listing that finds them. Resident memory is
   not a peak and membership is reconstructed, so every figure is partial."
  [call id]
  (let [{:keys [procs why]} (processes call)
        member? (when-not why (set (members-of procs id)))
        rows    (filter (comp (or member? #{}) :pid) procs)]
    (cond
      why           {:unavailable true :why why}
      (empty? rows) {:usage {}}
      :else         {:usage {:mem-bytes {:value (reduce + 0 (map :rss-bytes rows)) :partial true}
                             :cpu-pct   {:value (long (reduce + 0.0 (map :cpu-pct rows))) :partial true}}})))

(defn- live [call]
  (let [{:keys [procs why]} (processes call)]
    (if why
      {:unavailable true :why why}
      {:live (into #{} (keep #(when (and (:tag %) (re-matches id-pattern (:tag %))) (:tag %))) procs)})))

(defn- adopt! [_call _enclosure pids]
  {:adopted []
   :failed (mapv (fn [p] {:pid p :why "the macOS driver cannot tag a running process's environment"}) pids)})

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        #(boolean (re-matches id-pattern (str %)))
   :available?   (constantly true)
   :capabilities capabilities
   :new-id       new-id
   :class-of     class-of
   :default-caps default-caps
   :wrap         wrap
   :adopt!       adopt!
   :members      members
   :end!         end!
   :sample       sample
   :live         live})
