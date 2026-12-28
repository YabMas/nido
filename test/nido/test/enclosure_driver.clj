(ns nido.test.enclosure-driver
  "The test harness's Enclosure driver: what encloses when nido's own suite runs it outside its
   runtime (`bb nido:test` on a host), registered through the port's harness seam
   (`nido.platform.enclosure/register-host-driver!`). No production process uses it — nido runs in
   its runtime, where the container driver encloses.

   Userland, and its Capabilities say so — enforcement :none, membership :reconstructed. Each
   member carries NIDO_ENCLOSURE=<id> in its environment, and the launcher starts it in a process
   group of its own. Membership is the env-tagged processes (`ps -E` on macOS, procps's `e`
   elsewhere) united with their process groups and every descendant by the parent chain, because
   an Apple platform binary hides its environment — stopping at another Enclosure's member and all
   under it (`members-of`). It caps nothing and adopts no running process.

   Every command it makes — ps, kill — runs through the bounded call its caller hands it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]))

(def ^:private capabilities
  {:enforcement :none :measures #{:mem-peak :cpu} :membership :reconstructed})

(def ^:private tag "NIDO_ENCLOSURE")

(def ^:private id-pattern #"nido-enc-[a-z]+-[0-9a-f]{16}")

(defn- enclosure-id
  "The Enclosure id marker `m` is, in the form of the driver that made it, or nil for one that names
   no Enclosure — a background boot's tag of its own — which places a process nowhere: such a
   process is where its group and its parent chain put it, as one that shows no marker is."
  [m]
  (when (or (re-matches id-pattern m) ((:owns? container/driver) m))
    m))

(def ^:private call-ms 15000)

(defn- mac?
  "Whether this is macOS: elsewhere procps's ps, which has no -E."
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

(defn- wrap [{:keys [id]} argv _opts]
  {:argv (vec argv) :env {tag id}})

(defn- why-not
  "Why bounded call `res` gave no usable reading, or nil when it exited 0."
  [what res]
  (cond
    (:timed-out res) (str what " did not answer within its deadline")
    (:not-started res) (str what " could not be started: " (:message res))
    (not (zero? (:exit res))) (str what " exited " (:exit res) ": " (str/trim (str (:err res))))))

(defn- processes
  "Every process `ps` lists, as {:pid :ppid :pgid :rss-bytes :cpu-pct :tag :zombie?} — :tag the
   Enclosure id its environment carries, nil when it shows none (`enclosure-id`); :zombie? one that has ended and
   whose parent has not read its exit — or {:why …} when ps did not answer. The one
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
                              :zombie? (boolean (re-find #"<defunct>\s*$" rest))
                              :tag (some-> (re-find (re-pattern (str "(?:^|\\s)" tag "=(\\S+)")) rest)
                                           second enclosure-id)}))
                         (str/split-lines (:out res))))})))

(defn- elsewhere?
  "Of one process of `procs`, whether it is in another Enclosure than `id`: tagged with another's id,
   or showing no tag in the process group of one that is (an Apple binary of it) — never one of
   Enclosure `id`'s own groups."
  [procs id]
  (let [groups (into #{} (comp (filter #(= id (:tag %))) (map :pgid)) procs)
        others (into #{} (comp (filter #(and (:tag %) (not= id (:tag %)))) (map :pgid) (remove groups))
                     procs)]
    #(if (:tag %) (not= id (:tag %)) (contains? others (:pgid %)))))

(defn- with-descendants
  "The pids `seed` and every descendant of theirs in `procs`, stopping at each process `other?`
   answers true of, with all under it."
  [procs other? seed]
  (let [kids (group-by :ppid procs)]
    (loop [found (set seed), frontier (vec seed)]
      (if-let [p (peek frontier)]
        (let [new (->> (get kids p) (remove other?) (map :pid) (remove found))]
          (recur (into found new) (into (pop frontier) new)))
        found))))

(defn- members-of
  "The pids of `procs` in Enclosure `id`: those tagged with it, every process sharing a tagged
   one's process group where no other Enclosure's tagged process does, and every descendant of
   either — stopping at every process in another Enclosure (`elsewhere?`), with all under it.
   A group two Enclosures share names neither: an Attempt starts in its launcher's group and leaves
   it a moment later, and until then an untagged process there is its parent chain's alone.
   A Job opened from inside this one, or a Session's service started under it, is its own
   Enclosure's member alone [nested-work-runs-on-its-allocation]; an untagged helper is this one's."
  [procs id]
  (let [tagged  (filter #(= id (:tag %)) procs)
        theirs  (into #{} (comp (filter #(and (:tag %) (not= id (:tag %)))) (map :pgid)) procs)
        groups  (into #{} (comp (map :pgid) (remove theirs)) tagged)
        other?  (elsewhere? procs id)
        seed    (into (set (map :pid tagged))
                      (comp (filter #(and (groups (:pgid %)) (not (other? %)))) (map :pid))
                      procs)]
    (vec (sort (with-descendants procs other? seed)))))

(defn- members-of-others
  "The pids of `procs` in any Enclosure but `id`, as that Enclosure's own `members-of` reads them —
   its untagged descendants included, whatever process group they are in."
  [procs id]
  (into #{} (mapcat #(members-of procs %)) (disj (into #{} (keep :tag) procs) id)))

(defn- members [call id]
  (let [{:keys [procs why]} (processes call)]
    (if why
      {:unavailable true :why why}
      {:members (members-of procs id)})))

(defn- signal! [call sig pids]
  (when (seq pids)
    (call (into ["kill" (str "-" sig)] (map str pids)) {:timeout-ms call-ms})))

(defonce ^:private ending
  ;; Enclosure id → pid → process group: what the last answered readings of each Enclosure being
  ;; ended left. It outlives one `end!`: a member whose tagged parent went at the SIGTERM is named
  ;; by nothing else when an end that was not confirmed is asked for again. An Enclosure with
  ;; nothing left has no entry.
  (atom {}))

(defn- remember!
  "Record that a reading made knowing `found` of Enclosure `id` left `here`, both pid → process
   group, and answer all that is left of it: what a concurrent end found meanwhile stays."
  [id found here]
  (get (swap! ending (fn [m]
                       (let [now (merge (reduce dissoc (get m id) (keys found)) here)]
                         (if (seq now) (assoc m id now) (dissoc m id)))))
       id {}))

(defn- left-in
  "What `procs` shows left of Enclosure `id`, as pid → process group: its members, and every one of
   `found` — pid → process group, as earlier readings of its end left them — still running where it
   was, each with every descendant it has started since. One that has since left its process group,
   or is another Enclosure's member (`members-of-others`), is not counted."
  [procs id found]
  (let [others (members-of-others procs id)
        kept?  #(and (not (:zombie? %))
                     (not (others (:pid %)))
                     (= (:pgid %) (get found (:pid %))))
        here   (with-descendants procs (comp boolean others :pid)
                 (into (set (members-of procs id)) (comp (filter kept?) (map :pid)) procs))]
    (into {} (comp (filter (comp here :pid)) (map (juxt :pid :pgid))) procs)))

(defn- elsewhere
  "Which of `pids` are in another Enclosure than `home`: an id, or the marker of what a process
   starts, since here the marker is what places it. What is left of an Enclosure being ended
   (`ending`) is still that one's, though the tagged parent that named it has gone."
  [call home pids]
  (let [id (if (map? home) (:marker home) home)
        {:keys [procs why]} (processes call)]
    (if why
      {:unavailable true :why why}
      ;; `ending` is read after the listing: an end records its members before it signals any, so a
      ;; listing that no longer shows a tagged parent is never read with a record made before it went
      {:elsewhere (filterv (into (members-of-others procs id)
                                 (mapcat (fn [[other found]] (keys (left-in procs other found))))
                                 (dissoc @ending id))
                           pids)})))

(defn- left
  "What is left of Enclosure `id`, as pid → process group (`left-in`): its members now, and every
   one found since its end was first asked for (`ending`) still running where it was: the process
   whose tag or parent chain named it may have gone at the SIGTERM. One not counted is dropped from
   `ending`, as one gone is, so no other Enclosure's process is ever signalled for having been this
   one's. {:unavailable true :why …} when ps did not answer, which drops nothing."
  [call id]
  (let [found (get @ending id {})
        {:keys [procs why]} (processes call)]
    (if why
      {:unavailable true :why why}
      {:left (remember! id found (left-in procs id found))})))

(defn- settle
  "Read what is left (`left`) again until nothing is or `ms` has passed: the last reading. One ps
   did not answer is made again."
  [call id ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [m (left call id)]
        (if (or (= {} (:left m)) (> (System/currentTimeMillis) until))
          m
          (do (Thread/sleep 200) (recur)))))))

(def ^:private grace-ms
  "How long the members of an Enclosure being ended have, after the SIGTERM, before what is left is
   killed: what the launcher gives an Attempt, whose end here is this driver's alone."
  10000)

(defn- end!
  "SIGTERM every member, wait up to `grace-ms`, SIGKILL what is left, and confirm none is. What
   is left is of every member found since the first reading (`left`), one an earlier end that was
   not confirmed found among them; where ps stops answering after the SIGTERM, the SIGKILL goes to
   those the last answered reading left."
  [call id]
  (let [verdict (fn [{:keys [unavailable why left]} otherwise]
                  (cond unavailable  {:ended false :why why}
                        (empty? left) {:ended true}
                        :else        (otherwise left)))]
    (verdict
     (left call id)
     (fn [found]
       (signal! call "TERM" (sort (keys found)))
       (let [m (settle call id grace-ms)]
         (if (= {} (:left m))
           {:ended true}
           (do (signal! call "KILL" (sort (keys (or (:left m) (get @ending id)))))
               (verdict (settle call id 2000)
                        #(hash-map :ended false
                                   :why (str "members still live after SIGKILL: "
                                             (pr-str (vec (sort (keys %))))))))))))))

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

(def driver
  "The operations of this driver, as the Enclosure port dispatches to them."
  {:owns?        #(boolean (re-matches id-pattern (str %)))
   :available?   (constantly true)
   :capabilities capabilities
   :new-id       new-id
   :class-of     class-of
   :reached-at   (constantly "localhost")
   :default-caps default-caps
   :wrap         wrap
   :members      members
   :elsewhere    elsewhere
   :end!         end!
   :sample       sample
   :live         live})

(def host
  "This driver under the key the harness registers it with, as NIDO_HOST_ENCLOSURE_DRIVER names it."
  {:key :process-group :driver driver})

(defn ^{:malli/schema [:=> [:cat] :nil]}
  register!
  "Register this driver as the one that encloses outside nido's runtime, in this process, and name
   it in this process's environment for every process the harness starts (`env`)."
  []
  (enclosure/register-host-driver! :process-group driver))

(def env
  "The environment naming this driver to every process the harness starts, and the path it is on to
   every bb among them: one that runs from src/ alone, as admission's wrapper does, has to know the
   Enclosure its marker names, which this driver made, or it takes itself to be in none."
  {"NIDO_HOST_ENCLOSURE_DRIVER" "nido.test.enclosure-driver/host"
   "BABASHKA_PRELOADS"
   (pr-str (list 'babashka.classpath/add-classpath
                 (-> (io/resource "nido/test/enclosure_driver.clj") io/file .getParentFile .getParentFile
                     .getParentFile str)))})
